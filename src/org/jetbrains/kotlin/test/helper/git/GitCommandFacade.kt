package org.jetbrains.kotlin.test.helper.git

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.coroutineToIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.VcsNotifier
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.reportProgressScope
import com.intellij.vcs.log.impl.VcsProjectLog
import com.intellij.vcs.log.visible.filters.VcsLogFilterObject
import git4idea.GitNotificationIdsHolder
import git4idea.GitReference
import git4idea.branch.GitBrancher
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitCommandResult
import git4idea.commands.GitLineHandler
import git4idea.config.GitSharedSettings
import git4idea.repo.GitRemote
import git4idea.repo.GitRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import org.jetbrains.kotlin.test.helper.MyBundle
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Instant

object Git {
    private val git by lazy { Git.getInstance() }
    private val logger by lazy { logger<Git>() }
    private const val GREEN_BRANCH_FETCH_URL = "https://kotl.in/green-dev-kotlin-aggregate"
    const val MAIN_BRANCH = "master"
    const val DEFAULT_ORIGIN = "origin"
    private const val FETCH_BRANCH_FAILED_NOTIFICATION_ID = "kotlin.compiler.devkit.fetch.branch.failed"

    val KOTLIN_MONOREPO_REMOTE = Regex(
        "(ssh://|https://)?(git@)?" +
        "((github\\.com[:/]JetBrains/kotlin)|" +
        "(git\\.jetbrains\\.team/kt/kotlin))" +
        "(\\.git)?")


    context(project: Project)
    suspend fun rebaseOnGreenMasterCommit(repository: GitRepository) {
        withBackgroundProgress(project, MyBundle.message("rebasing.on.green.master.revision"), cancellable = true) {
            reportProgressScope(4) { reporter ->
                val fetchSucceeded = reporter.sizedStep(1, MyBundle.message("fetching.master.updates")) {
                    performFetch(repository, DEFAULT_ORIGIN, MAIN_BRANCH)
                }

                if (!fetchSucceeded) {
                    notifyError(
                        GitNotificationIdsHolder.FETCH_ERROR,
                        "",
                        MyBundle.message("failed.to.fetch", "$DEFAULT_ORIGIN/$MAIN_BRANCH")
                    )
                    return@reportProgressScope
                }

                val latestGreenCommit = reporter.sizedStep(1, MyBundle.message("fetching.latest.green.master.revision")) {
                    fetchLatestGreenCommit()
                }

                if (latestGreenCommit == null) {
                    notifyError(
                        GitNotificationIdsHolder.FETCH_ERROR,
                        "",
                        MyBundle.message("failed.to.fetch.latest.green.master.revision")
                    )
                    return@reportProgressScope
                }

                val rebaseSucceeded = reporter.sizedStep(1, MyBundle.message("executing.rebase.on.green.master.revision")) {
                    performRebase(repository, latestGreenCommit, autoStash = true)
                }

                if (!rebaseSucceeded) {
                    notifyError(
                        GitNotificationIdsHolder.REBASE_FAILED,
                        "",
                        MyBundle.message("failed.to.rebase.on", latestGreenCommit)
                    )
                    return@reportProgressScope
                }

                notifyInfo(
                    GitNotificationIdsHolder.REBASE_SUCCESSFUL,
                    "",
                    MyBundle.message("rebase.successful")
                )

                reporter.sizedStep(1, MyBundle.message("updating.project")) {
                    repository.update()
                }
            }
        }
    }

    context(project: Project)
    suspend fun resetMasterToGreenCommit(repository: GitRepository, masterBranch: GitReference) {
        withBackgroundProgress(project, MyBundle.message("resetting.on.green.master.revision"), cancellable = true) {
            reportProgressScope(4) { reporter ->
                val fetchSucceeded = reporter.sizedStep(1, MyBundle.message("fetching.master.updates")) {
                    performFetch(repository, DEFAULT_ORIGIN, MAIN_BRANCH)
                }

                if (!fetchSucceeded) {
                    notifyError(GitNotificationIdsHolder.FETCH_ERROR, "", MyBundle.message("failed.to.fetch", "$DEFAULT_ORIGIN/$MAIN_BRANCH"))
                    return@reportProgressScope
                }

                val latestGreenCommit = reporter.sizedStep(1, MyBundle.message("fetching.latest.green.master.revision")) {
                    fetchLatestGreenCommit()
                }

                if (latestGreenCommit == null) {
                    notifyError(GitNotificationIdsHolder.FETCH_ERROR, "", MyBundle.message("failed.to.fetch.latest.green.master.revision"))
                    return@reportProgressScope
                }

                val resetSucceeded = reporter.sizedStep(1, MyBundle.message("executing.reset.to.green.master.revision")) {
                    performUpdateRef(repository, latestGreenCommit, masterBranch.fullName)
                }

                if (!resetSucceeded) {
                    notifyError(
                        GitNotificationIdsHolder.RESET_FAILED,
                        "",
                        MyBundle.message("failed.to.reset.on", latestGreenCommit))
                    return@reportProgressScope
                }

                notifyInfo(
                    GitNotificationIdsHolder.REBASE_SUCCESSFUL,
                    "",
                    MyBundle.message("reset.successful")
                )

                reporter.sizedStep(1, MyBundle.message("updating.project")) {
                    repository.update()
                }
            }
        }
    }

    context(project: Project)
    suspend fun performFetch(repository: GitRepository, originName: String, branchName: String): Boolean =
        coroutineToIndicator {
            git.runCommand {
                GitLineHandler(project, repository.root, GitCommand.FETCH).apply {
                    addParameters(originName, branchName)
                }
            }.success()
        }

    context(project: Project)
    suspend fun performUpdateRef(repository: GitRepository, revision: String, fullBranchName: String): Boolean =
        coroutineToIndicator {
            git.runCommand {
                GitLineHandler(project, repository.root, GitCommand.UPDATE_REF).apply {
                    addParameters(fullBranchName, revision)
                }
            }.success()
        }

    context(project: Project)
    suspend fun performRebase(repository: GitRepository, revision: String, autoStash: Boolean = false): Boolean =
        coroutineToIndicator {
            git.runCommand {
                GitLineHandler(project, repository.root, GitCommand.REBASE).apply {
                    if (autoStash) addParameters("--autostash")
                    addParameters(revision)
                }
            }.success()
        }

    suspend fun fetchLatestGreenCommit(): String? {
        try {
            val client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()

            val request = HttpRequest.newBuilder()
                .uri(URI.create(GREEN_BRANCH_FETCH_URL))
                .build()

            val result = client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
            val responseBody: String? = result.body()

            return responseBody?.trim()
        } catch (e: Throwable) {
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            logger.error(MyBundle.message("failed.to.fetch.latest.green.master.revision"), e)
            return null
        }
    }

    /**
     * Whether the repository points to the public Kotlin monorepo.
     * Shared by the TeamCity test launch and the master actions.
     */
    fun isPublicKotlinMonorepo(repository: GitRepository): Boolean =
        repository.remotes.any { remote -> remote.urls.any { it.matches(KOTLIN_MONOREPO_REMOTE) } }

    /**
     * Which remote the TeamCity test launch checks [branchName] against and pushes it to (see [chooseTeamCityRemote]).
     * This is deliberately not simply the branch upstream, which may point to a fork or the mirror.
     */
    internal fun teamCityRemoteChoice(repository: GitRepository, branchName: String): TeamCityRemoteChoice {
        val upstreamRemoteName = repository.getBranchTrackInfo(branchName)?.remote?.name

        return chooseTeamCityRemote(remoteCandidates(repository), upstreamRemoteName)
    }

    private fun remoteCandidates(repository: GitRepository): List<RemoteCandidate> =
        repository.remotes.map { remote -> RemoteCandidate(remote.name, remote.urls + remote.pushUrls) }

    /**
     * The name GitHub and TeamCity know the local branch [branchName] by: its upstream can have
     * another name. A branch that does not exist locally keeps its name. An upstream that was
     * deleted from the remote is unknown here, see [configuredRemoteBranchNames].
     */
    internal fun remoteBranchName(repository: GitRepository, branchName: String): String {
        val upstream = repository.getBranchTrackInfo(branchName)?.remoteBranch
            ?.let { branch -> UpstreamBranch(branch.remote.name, branch.nameForRemoteOperations) }

        return remoteBranchName(repository, branchName, upstream)
    }

    private fun remoteBranchName(repository: GitRepository, branchName: String, upstream: UpstreamBranch?): String =
        remoteBranchName(
            branchName,
            upstream,
            teamCityRemoteName = chooseTeamCityRemote(remoteCandidates(repository), upstream?.remoteName).remoteName,
            isProtected = GitSharedSettings.getInstance(repository.project)::isBranchProtected,
        )

    /**
     * The [remoteBranchName] of every local branch of [repository], by the name of the local one. As
     * it reads the Git configuration, it also finds upstreams that were deleted from the remote, as
     * those of merged branches often are.
     */
    context(project: Project)
    internal suspend fun configuredRemoteBranchNames(repository: GitRepository): Map<String, String> {
        val branchNames = repository.branches.localBranches.map { branch -> branch.name }
        val result = coroutineToIndicator {
            git.runCommand {
                GitLineHandler(project, repository.root, GitCommand.FOR_EACH_REF).apply {
                    setSilent(true)
                    addParameters("--format=%(refname) %(upstream:remotename) %(upstream:remoteref)", "refs/heads")
                }
            }
        }

        if (!result.success()) {
            logger.warn("Failed to read the upstreams of the local branches of ${repository.root}")
            return branchNames.associateWith { branchName -> remoteBranchName(repository, branchName) }
        }

        val upstreams = parseUpstreamBranches(result.output)
        return branchNames.associateWith { branchName -> remoteBranchName(repository, branchName, upstreams[branchName]) }
    }

    /**
     * How the local branch [branchName] relates to the branch [remoteBranchName] on [remote],
     * based on the remote-tracking ref (as fresh as the last fetch or push).
     */
    context(project: Project)
    internal suspend fun branchPushState(
        repository: GitRepository,
        remote: GitRemote,
        branchName: String,
        remoteBranchName: String,
    ): BranchPushState {
        val localRef = "refs/heads/$branchName"
        val remoteRef = "refs/remotes/${remote.name}/$remoteBranchName"

        val hasLocalBranch = repository.branches.findLocalBranch(branchName) != null
        val hasRemoteBranch = repository.branches.findRemoteBranch("${remote.name}/$remoteBranchName") != null

        val aheadCount = if (hasLocalBranch && hasRemoteBranch) revListCount(repository, "$remoteRef..$localRef") else null
        val behindCount = if (aheadCount != null) revListCount(repository, "$localRef..$remoteRef") else null

        return branchPushState(hasLocalBranch, hasRemoteBranch, aheadCount, behindCount)
    }

    /**
     * Fetches [branchName] from the remote [remoteName] into its remote-tracking ref, also when the
     * checkout is configured to fetch other branches only. Returns whether that ref is known now.
     */
    context(project: Project)
    internal suspend fun fetchRemoteBranch(repository: GitRepository, remoteName: String, branchName: String): Boolean {
        val refSpec = "+refs/heads/$branchName:refs/remotes/$remoteName/$branchName"
        if (!performFetch(repository, remoteName, refSpec)) return false

        repository.update()
        return repository.branches.findRemoteBranch("$remoteName/$branchName") != null
    }

    /**
     * Fetches [branchName], which does not exist locally, and checks it out as a new local branch
     * that tracks the fetched one. Like for every checkout, the Git plugin's own flow reports errors
     * and proposes the smart checkout when local changes conflict.
     */
    context(project: Project)
    internal suspend fun checkoutRemoteBranch(repository: GitRepository, branchName: String) {
        val remoteName = remoteNameOfBranch(repository, branchName)
        if (!fetchRemoteBranchWithProgress(repository, remoteName, branchName)) return

        withContext(Dispatchers.EDT) {
            GitBrancher.getInstance(project)
                .checkoutNewBranchStartingFrom(branchName, "$remoteName/$branchName", listOf(repository), null)
        }
    }

    /**
     * Shows only the commits of [branchName] in the main tab of the Git log, replacing the filters
     * set there. For a branch that does not exist locally, the log shows the remote one, which is
     * fetched if it isn't known yet.
     */
    @Suppress("UnstableApiUsage") // The type of the main log tab is experimental
    context(project: Project)
    internal suspend fun showBranchInLog(repository: GitRepository, branchName: String) {
        val shownBranchName = if (repository.branches.findLocalBranch(branchName) != null) {
            branchName
        } else {
            val remoteName = remoteNameOfBranch(repository, branchName)
            val isKnown = repository.branches.findRemoteBranch("$remoteName/$branchName") != null
            if (!isKnown && !fetchRemoteBranchWithProgress(repository, remoteName, branchName)) return
            "$remoteName/$branchName"
        }

        val filters = VcsLogFilterObject.collection(
            VcsLogFilterObject.fromBranch(shownBranchName),
            VcsLogFilterObject.fromRoot(repository.root),
        )
        withContext(Dispatchers.EDT) {
            /* Waits for the log to load, selects its main tab and reports a missing log itself. */
            VcsProjectLog.runInMainLog(project) { logUi -> logUi.filterUi.filters = filters }
        }
    }

    private fun remoteNameOfBranch(repository: GitRepository, branchName: String): String =
        teamCityRemoteChoice(repository, branchName).remoteName ?: DEFAULT_ORIGIN

    /**
     * Like [fetchRemoteBranch], but shows the progress and reports a failure to the user.
     */
    context(project: Project)
    private suspend fun fetchRemoteBranchWithProgress(
        repository: GitRepository,
        remoteName: String,
        branchName: String,
    ): Boolean {
        val isFetched = withBackgroundProgress(project, MyBundle.message("fetching.branch", "$remoteName/$branchName"), cancellable = true) {
            fetchRemoteBranch(repository, remoteName, branchName)
        }
        if (!isFetched) {
            notifyError(
                FETCH_BRANCH_FAILED_NOTIFICATION_ID,
                "",
                MyBundle.message("failed.to.fetch", "$remoteName/$branchName"),
            )
        }
        return isFetched
    }

    /**
     * Pushes the local branch [branchName] to the branch [remoteBranchName] on [remote] and waits for the result.
     * Never force-pushes. Registers [remote] as upstream only if the branch has no upstream yet.
     * The repository state is refreshed afterwards. Returns false when the push failed.
     */
    suspend fun pushBranchAndWait(
        repository: GitRepository,
        remote: GitRemote,
        branchName: String,
        remoteBranchName: String,
    ): Boolean {
        val pushUrl = remote.pushUrls.firstOrNull() ?: remote.firstUrl
        if (pushUrl == null) {
            logger.warn("Remote ${remote.name} has no URL to push $branchName to")
            return false
        }

        val setUpstream = repository.getBranchTrackInfo(branchName) == null
        val result = coroutineToIndicator {
            git.push(repository, remote.name, pushUrl, "refs/heads/$branchName:refs/heads/$remoteBranchName", setUpstream)
        }

        repository.update()

        if (!result.success()) {
            logger.warn("Failed to push $branchName to ${remote.name}/$remoteBranchName: ${result.errorOutputAsJoinedString}")
            return false
        }

        return true
    }

    /**
     * When the last commit of every local branch of [repository] was committed. Empty when git
     * couldn't answer.
     */
    context(project: Project)
    internal suspend fun localBranchCommitTimes(repository: GitRepository): Map<String, Instant> = coroutineToIndicator {
        val result = git.runCommand {
            GitLineHandler(project, repository.root, GitCommand.FOR_EACH_REF).apply {
                setSilent(true)
                addParameters("--format=%(committerdate:unix) %(refname)", "refs/heads")
            }
        }

        if (!result.success()) {
            logger.warn("Failed to read the last commits of the local branches of ${repository.root}")
            emptyMap()
        } else {
            parseBranchCommitTimes(result.output)
        }
    }

    /**
     * The worktrees of [repository], its own checkout included, by the name of the branch checked out
     * there. Empty when git couldn't answer.
     */
    internal suspend fun worktreesByBranch(repository: GitRepository): Map<String, List<BranchWorktree>> = coroutineToIndicator {
        val worktrees = try {
            git.listWorktrees(repository)
        } catch (exception: VcsException) {
            logger.warn("Failed to list the worktrees of ${repository.root}", exception)
            emptyList()
        }

        worktrees
            .filter { worktree -> worktree.currentBranch != null }
            .groupBy(
                keySelector = { worktree -> worktree.currentBranch!!.name },
                valueTransform = { worktree ->
                    BranchWorktree(
                        path = Path.of(worktree.path.path),
                        isCurrent = worktree.isCurrent,
                        isMissing = worktree.isPrunable,
                    )
                },
            )
    }

    /**
     * Switches the worktree at [worktreePath] from its branch to the commit it is at; uncommitted
     * changes are kept. Git refuses that while there are unresolved conflicts.
     */
    context(project: Project)
    internal suspend fun detachWorktree(worktreePath: Path): GitCommandResult = coroutineToIndicator {
        git.runCommand {
            GitLineHandler(project, worktreePath, GitCommand.CHECKOUT).apply { addParameters("--detach") }
        }
    }

    /**
     * The number of commits in [revisionRange] (e.g. "origin/main..main"), or null when git couldn't answer.
     */
    context(project: Project)
    private suspend fun revListCount(repository: GitRepository, revisionRange: String): Int? =
        coroutineToIndicator {
            val result = git.runCommand {
                GitLineHandler(project, repository.root, GitCommand.REV_LIST).apply {
                    addParameters("--count", revisionRange)
                }
            }

            if (!result.success()) {
                logger.warn("git rev-list --count failed for $revisionRange")
                null
            } else {
                result.output.firstOrNull()?.trim()?.toIntOrNull()
            }
        }

    context(project: Project)
    fun notifyError(displayId: String, title: String, message: String) {
        VcsNotifier.getInstance(project).notifyError(
            displayId,
            title,
            message
        )
    }

    context(project: Project)
    fun notifyInfo(displayId: String, title: String, message: String) {
        VcsNotifier.getInstance(project).notifyInfo(
            displayId,
            title,
            message
        )
    }
}

/**
 * How a branch relates to its counterpart on the TeamCity remote.
 */
internal enum class BranchPushState {
    /**
     * The branch exists locally only.
     */
    NotOnRemote,

    /**
     * Local and remote diverged; a plain push cannot fix this.
     */
    Diverged,

    /**
     * The local branch has commits that are not on the remote yet.
     */
    Unpushed,

    /**
     * Everything local is on the remote (the remote may still be ahead).
     */
    Pushed,

    /**
     * The branch exists on the remote only, so there is nothing to push.
     */
    RemoteOnly,

    /**
     * The branch exists neither locally nor on the remote.
     */
    Missing,

    /**
     * The ahead/behind counts could not be determined; callers should refuse to launch.
     */
    Unknown,
}

/**
 * Pure decision core of [Git.branchPushState]; the counts are null when they could not be read.
 */
internal fun branchPushState(
    hasLocalBranch: Boolean,
    hasRemoteBranch: Boolean,
    aheadCount: Int?,
    behindCount: Int?,
): BranchPushState = when {
    !hasLocalBranch && !hasRemoteBranch -> BranchPushState.Missing
    !hasLocalBranch -> BranchPushState.RemoteOnly
    !hasRemoteBranch -> BranchPushState.NotOnRemote
    aheadCount == null || behindCount == null -> BranchPushState.Unknown
    aheadCount > 0 && behindCount > 0 -> BranchPushState.Diverged
    aheadCount > 0 -> BranchPushState.Unpushed
    else -> BranchPushState.Pushed
}

/**
 * A worktree that has a branch checked out.
 *
 * @property isCurrent whether this is the checkout opened in the project.
 * @property isMissing whether the folder is gone, although git still knows the worktree.
 */
internal data class BranchWorktree(val path: Path, val isCurrent: Boolean = false, val isMissing: Boolean = false)

/**
 * Parses lines of a commit time in epoch seconds and the full name of a local branch; other lines
 * are skipped.
 */
internal fun parseBranchCommitTimes(lines: List<String>): Map<String, Instant> =
    lines.mapNotNull { line ->
        val epochSeconds = line.substringBefore(' ').toLongOrNull() ?: return@mapNotNull null
        val refName = line.substringAfter(' ', missingDelimiterValue = "")
        val branchName = refName.removePrefix("refs/heads/").takeIf { it.isNotEmpty() && it != refName }
            ?: return@mapNotNull null

        branchName to Instant.ofEpochSecond(epochSeconds)
    }.toMap()

/**
 * The branch [name] on the remote [remoteName] that a local branch tracks.
 */
internal data class UpstreamBranch(val remoteName: String, val name: String)

/**
 * Parses lines of the full name of a local branch, the name of its upstream remote and the full name
 * of its upstream there; other lines, as those of branches without an upstream, are skipped.
 */
internal fun parseUpstreamBranches(lines: List<String>): Map<String, UpstreamBranch> =
    lines.mapNotNull { line ->
        val (branchName, remoteName, upstreamName) = line.split(' ')
            .takeIf { parts -> parts.size == 3 && parts.none(String::isEmpty) }
            ?.map { part -> part.removePrefix("refs/heads/") }
            ?: return@mapNotNull null

        branchName to UpstreamBranch(remoteName, upstreamName)
    }.toMap()

/**
 * The name of the branch on the remote [teamCityRemoteName] that belongs to the local branch
 * [branchName]: that of its [upstream], or else the same name.
 *
 * An upstream on another remote, e.g. a fork, does not count. Neither does a protected one, such as
 * `master`: a branch created from `origin/master` tracks it, but must never be pushed to it.
 */
internal fun remoteBranchName(
    branchName: String,
    upstream: UpstreamBranch?,
    teamCityRemoteName: String?,
    isProtected: (branchName: String) -> Boolean,
): String {
    /* Spelled out: at top level, `Git` resolves to the imported git4idea class. */
    val mainBranch = org.jetbrains.kotlin.test.helper.git.Git.MAIN_BRANCH

    val isCounterpart = upstream != null &&
        upstream.remoteName == teamCityRemoteName &&
        upstream.name != mainBranch &&
        !isProtected(upstream.name)
    return if (isCounterpart) upstream.name else branchName
}

/**
 * The repository the TeamCity Kotlin VCS root builds branches from
 * (verified via the read-only TeamCity REST API: VCS root `Kotlin_KotlinDev_Kotlin`, git@github.com:JetBrains/kotlin.git).
 */
private val kotlinGitHubUrl = Regex("(ssh://|https://)?(git@)?github\\.com[:/]JetBrains/kotlin(\\.git)?/?", RegexOption.IGNORE_CASE)

/**
 * The JetBrains Git server copy of the monorepo; TeamCity sees its branches only once they are mirrored to GitHub.
 */
private val kotlinMirrorUrl = Regex("(ssh://|https://)?(git@)?git\\.jetbrains\\.team[:/]kt/kotlin(\\.git)?/?", RegexOption.IGNORE_CASE)

/**
 * A git remote reduced to what [chooseTeamCityRemote] needs: its name and all its fetch and push URLs.
 */
internal data class RemoteCandidate(val name: String, val urls: List<String>)

/**
 * The remote a TeamCity test launch checks and pushes the branch against.
 */
internal sealed interface TeamCityRemoteChoice {
    val remoteName: String?

    /**
     * A github.com/JetBrains/kotlin remote: the repository TeamCity builds from.
     */
    data class GitHubSource(override val remoteName: String) : TeamCityRemoteChoice

    /**
     * Only the git.jetbrains.team mirror is configured; launching needs an explicit confirmation.
     */
    data class MirrorOnly(override val remoteName: String) : TeamCityRemoteChoice

    /**
     * Neither (e.g. only a personal fork): launching is refused.
     */
    data object None : TeamCityRemoteChoice {
        override val remoteName: String? get() = null
    }
}

/**
 * Prefers a github.com/JetBrains/kotlin remote over the git.jetbrains.team mirror.
 * A remote qualifies only if all of its URLs point to the same repository, so a remote pushing to a fork never does.
 * Among several qualifying remotes, the branch's upstream remote wins, then `origin`, then the first by name.
 */
internal fun chooseTeamCityRemote(remotes: List<RemoteCandidate>, upstreamRemoteName: String?): TeamCityRemoteChoice {
    val gitHubRemotes = remotes.filter { remote -> remote.hasOnlyUrlsMatching(kotlinGitHubUrl) }
    if (gitHubRemotes.isNotEmpty()) {
        return TeamCityRemoteChoice.GitHubSource(preferredRemoteName(gitHubRemotes, upstreamRemoteName))
    }

    val mirrorRemotes = remotes.filter { remote -> remote.hasOnlyUrlsMatching(kotlinMirrorUrl) }
    if (mirrorRemotes.isNotEmpty()) {
        return TeamCityRemoteChoice.MirrorOnly(preferredRemoteName(mirrorRemotes, upstreamRemoteName))
    }

    return TeamCityRemoteChoice.None
}

private fun RemoteCandidate.hasOnlyUrlsMatching(pattern: Regex): Boolean =
    urls.isNotEmpty() && urls.all { url -> url.trim().matches(pattern) }

private fun preferredRemoteName(candidates: List<RemoteCandidate>, upstreamRemoteName: String?): String {
    val names = candidates.map { candidate -> candidate.name }

    /* Spelled out: at top level, `Git` resolves to the imported git4idea class. */
    val origin = org.jetbrains.kotlin.test.helper.git.Git.DEFAULT_ORIGIN

    return when {
        upstreamRemoteName != null && upstreamRemoteName in names -> upstreamRemoteName
        origin in names -> origin
        else -> names.min()
    }
}