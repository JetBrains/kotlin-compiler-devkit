package org.jetbrains.kotlin.test.helper.github

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal fun interface PullRequestsListener {
    fun pullRequestsChanged()
}

/**
 * How many branches a refresh resolves at the same time: GitHub rejects bursts of too many requests.
 */
internal const val MAX_PARALLEL_BRANCH_LOOKUPS: Int = 6

/**
 * Caches the pull request of every listed branch — its open JetBrains/kotlin pull request with the
 * code owners review or, without one, its merged pull request — for the Remote Run tree's GitHub
 * indicators and its "Open Pull Request" action.
 *
 * [requestRefresh] resolves each requested branch through the GitHub plugin, at most once per
 * [minimumRefreshInterval], and reads the code owners review of every open pull request it finds. It
 * also resolves the branches of the user's own open pull requests, which need not exist locally. A
 * branch whose lookup fails keeps its previously resolved pull request and review, and a review
 * that cannot be read keeps the previous one of the same pull request; failures only log: the
 * indicators are best effort, unlike the strict pull-request resolution the safe-merge launch
 * performs. Branches are resolved in parallel and every change is published on
 * [PULL_REQUESTS_CHANGED_TOPIC] right away, without waiting for the other branches; everything
 * lives in memory only.
 */
@Service(Service.Level.PROJECT)
internal class GitHubPullRequestService(private val project: Project, private val scope: CoroutineScope) {
    companion object {
        private val logger = Logger.getInstance(GitHubPullRequestService::class.java)

        val PULL_REQUESTS_CHANGED_TOPIC: Topic<PullRequestsListener> =
            Topic("GitHub pull requests changed", PullRequestsListener::class.java)

        fun getInstance(project: Project): GitHubPullRequestService = project.service()
    }

    /**
     * @property pullRequestsByBranch the open or merged pull request of every branch that has one.
     * @property ownBranchNames the head branches of the user's own open pull requests.
     */
    private data class State(
        val pullRequestsByBranch: Map<String, BranchPullRequest> = emptyMap(),
        val ownBranchNames: Set<String> = emptySet(),
    )

    /**
     * Replaced as a whole, so a pull request is never read together with the review of another one;
     * written only by [updateState].
     */
    @Volatile
    private var state = State()

    /**
     * Guarded by `this`, like [lastRefreshAtMillis]; a refresh that is already running makes
     * further requests return until it finishes.
     */
    private var refreshJob: Job? = null

    private var lastRefreshAtMillis: Long = 0

    /**
     * Replaced in tests to avoid network access.
     */
    internal var findBranchPullRequest: suspend (branchName: String) -> BranchPullRequestResult =
        ::findKotlinBranchPullRequest

    /**
     * Replaced in tests to avoid network access.
     */
    internal var findCodeOwnersReview: suspend (pullRequest: OpenKotlinPullRequest) -> CodeOwnersReviewResult =
        ::findKotlinCodeOwnersReview

    /**
     * Replaced in tests to avoid network access.
     */
    internal var findOwnPullRequestBranches: suspend () -> OwnPullRequestBranchesResult =
        ::findOwnKotlinPullRequestBranches

    /**
     * Replaced in tests to fetch on every request.
     */
    @Volatile
    internal var minimumRefreshInterval: Duration = 1.minutes

    fun pullRequest(branchName: String): OpenKotlinPullRequest? =
        (pullRequests()[branchName] as? BranchPullRequest.Open)?.pullRequest

    fun codeOwnersReview(branchName: String): CodeOwnersReview? =
        (pullRequests()[branchName] as? BranchPullRequest.Open)?.codeOwnersReview

    /**
     * The pull request of every branch that has an open or a merged one.
     */
    fun pullRequests(): Map<String, BranchPullRequest> = state.pullRequestsByBranch

    /**
     * The head branches of the user's own open pull requests, whether they exist locally or not.
     */
    fun ownPullRequestBranches(): Set<String> = state.ownBranchNames

    /**
     * Resolves the pull request of every branch in [branchNames] and of the user's own pull request
     * branches unless a refresh is already running or the last one started less than
     * [minimumRefreshInterval] ago. Failed lookups keep the previous pull requests.
     */
    @Synchronized
    fun requestRefresh(branchNames: Collection<String>) {
        if (refreshJob?.isActive == true) return
        if (System.currentTimeMillis() - lastRefreshAtMillis < minimumRefreshInterval.inWholeMilliseconds) return

        lastRefreshAtMillis = System.currentTimeMillis()
        refreshJob = scope.launch { refreshOnce(branchNames.distinct()) }
    }

    /**
     * Waits until the refresh that is running, if any, has resolved every branch.
     */
    suspend fun awaitRefresh() {
        synchronized(this) { refreshJob }?.join()
    }

    private suspend fun refreshOnce(branchNames: List<String>) {
        val branchLookups = Semaphore(MAX_PARALLEL_BRANCH_LOOKUPS)

        val resolvedBranchNames = coroutineScope {
            fun launchLookups(names: Collection<String>) = names.forEach { branchName ->
                launch { branchLookups.withPermit { refreshBranch(branchName) } }
            }

            val ownBranchNamesDeferred = async { resolveOwnBranchNames() }
            launchLookups(branchNames)

            val ownBranchNames = ownBranchNamesDeferred.await()
            updateState { state -> state.copy(ownBranchNames = ownBranchNames) }
            launchLookups(ownBranchNames - branchNames.toSet())

            branchNames.toSet() + ownBranchNames
        }

        /* Only now is it certain which of the previous branches are gone. */
        updateState { state ->
            state.copy(pullRequestsByBranch = state.pullRequestsByBranch.filterKeys { it in resolvedBranchNames })
        }
    }

    private suspend fun resolveOwnBranchNames(): Set<String> =
        when (val result = findOwnPullRequestBranches()) {
            is OwnPullRequestBranchesResult.Found -> result.branchNames

            is OwnPullRequestBranchesResult.Failed -> {
                logger.debug("Unable to find the user's own Kotlin pull requests: ${result.message}")
                state.ownBranchNames
            }
        }

    /**
     * Resolves one branch and publishes its pull request together with the review, so an open pull
     * request does not show up without its review status first.
     */
    private suspend fun refreshBranch(branchName: String) {
        val pullRequest = resolvePullRequest(branchName, previous = pullRequests()[branchName])

        updateState { state ->
            val pullRequestsByBranch = if (pullRequest == null) {
                state.pullRequestsByBranch - branchName
            } else {
                state.pullRequestsByBranch + (branchName to pullRequest)
            }
            state.copy(pullRequestsByBranch = pullRequestsByBranch)
        }
    }

    private suspend fun resolvePullRequest(branchName: String, previous: BranchPullRequest?): BranchPullRequest? =
        when (val result = findBranchPullRequest(branchName)) {
            is BranchPullRequestResult.Open -> BranchPullRequest.Open(
                result.pullRequest,
                readCodeOwnersReview(result.pullRequest, previous),
            )

            is BranchPullRequestResult.Merged -> BranchPullRequest.Merged(result.pullRequest)

            /* The branch moved on from a pull request closed without merging, so it shows none. */
            is BranchPullRequestResult.Closed,
            BranchPullRequestResult.NotFound,
            BranchPullRequestResult.Ambiguous,
            -> null

            /* An indeterminate outcome keeps the previous pull request, like a failed lookup. */
            is BranchPullRequestResult.Failed -> {
                logger.debug("Unable to resolve the Kotlin pull request for branch $branchName: ${result.message}")
                previous
            }

            BranchPullRequestResult.InvalidResponse -> {
                logger.debug("GitHub returned an unreadable pull request for branch $branchName")
                previous
            }
        }

    /**
     * Listeners run synchronously, so they are notified outside the lock.
     */
    private fun updateState(transform: (State) -> State) {
        val changed = synchronized(this) {
            val previous = state
            state = transform(previous)
            state != previous
        }

        if (!changed || project.isDisposed) return
        project.messageBus.syncPublisher(PULL_REQUESTS_CHANGED_TOPIC).pullRequestsChanged()
    }

    /**
     * Finds those of [branchNames] whose pull request is merged or closed and that have no open one.
     * Branches are removed based on the result, so it never comes from the cache: every branch is
     * looked up right now, and a branch whose lookup fails is only counted.
     */
    suspend fun findFinishedPullRequestBranches(branchNames: Collection<String>): FinishedPullRequestBranches {
        val branchLookups = Semaphore(MAX_PARALLEL_BRANCH_LOOKUPS)
        val results = coroutineScope {
            branchNames.distinct().map { branchName ->
                async { branchLookups.withPermit { branchName to findBranchPullRequest(branchName) } }
            }.awaitAll()
        }

        return FinishedPullRequestBranches(
            branches = results.mapNotNull { (branchName, result) -> finishedPullRequestBranch(branchName, result) },
            uncheckedBranchCount = results.count { (_, result) ->
                result is BranchPullRequestResult.Failed || result is BranchPullRequestResult.InvalidResponse
            },
        )
    }

    private fun finishedPullRequestBranch(
        branchName: String,
        result: BranchPullRequestResult,
    ): FinishedPullRequestBranch? = when (result) {
        is BranchPullRequestResult.Merged -> with(result.pullRequest) {
            FinishedPullRequestBranch(branchName, number, title, isMerged = true, closedAt)
        }

        is BranchPullRequestResult.Closed -> with(result.pullRequest) {
            FinishedPullRequestBranch(branchName, number, title, isMerged = false, closedAt)
        }

        is BranchPullRequestResult.Open,
        BranchPullRequestResult.NotFound,
        BranchPullRequestResult.Ambiguous,
        BranchPullRequestResult.InvalidResponse,
        is BranchPullRequestResult.Failed,
        -> null
    }

    /**
     * A review that cannot be read keeps the one read before for the same pull request; a new pull
     * request of the branch has none until it is read.
     */
    private suspend fun readCodeOwnersReview(
        pullRequest: OpenKotlinPullRequest,
        previous: BranchPullRequest?,
    ): CodeOwnersReview? = when (val result = findCodeOwnersReview(pullRequest)) {
        is CodeOwnersReviewResult.Found -> result.review

        is CodeOwnersReviewResult.Failed -> {
            logger.debug("Unable to read the code owners review of ${pullRequest.url}: ${result.message}")
            (previous as? BranchPullRequest.Open)
                ?.takeIf { openPullRequest -> openPullRequest.pullRequest.number == pullRequest.number }
                ?.codeOwnersReview
        }
    }
}
