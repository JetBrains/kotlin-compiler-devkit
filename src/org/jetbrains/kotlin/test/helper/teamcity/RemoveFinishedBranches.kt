package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.HtmlBuilder
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.CheckBoxList
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import git4idea.branch.GitBrancher
import git4idea.repo.GitRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.git.BranchWorktree
import org.jetbrains.kotlin.test.helper.git.Git
import org.jetbrains.kotlin.test.helper.github.FinishedPullRequestBranch
import org.jetbrains.kotlin.test.helper.github.GitHubPullRequestService
import org.jetbrains.kotlin.test.helper.toast
import java.awt.BorderLayout
import java.time.Instant
import javax.swing.BorderFactory
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.SwingConstants

/**
 * A local branch whose pull request is merged or closed.
 *
 * @property mayHaveNewerCommits whether the branch may have been worked on after its pull request
 * was finished, e.g. because its name was reused.
 * @property worktrees where the branch is checked out. Git refuses to delete such a branch, so these
 * worktrees are detached from it first.
 */
internal data class RemovableBranch(
    val branch: FinishedPullRequestBranch,
    val mayHaveNewerCommits: Boolean,
    val worktrees: List<BranchWorktree>,
) {
    /** A worktree whose folder is gone cannot be detached. */
    val isRemovable: Boolean
        get() = worktrees.none { worktree -> worktree.isMissing }

    val isSelectedByDefault: Boolean
        get() = !mayHaveNewerCommits && worktrees.isEmpty()
}

/**
 * The [finishedBranches], which are named as on GitHub, by the names of the local branches they
 * belong to; [remoteNamesByLocalBranch] has the remote name of every local branch.
 */
internal fun finishedLocalBranches(
    finishedBranches: List<FinishedPullRequestBranch>,
    remoteNamesByLocalBranch: Map<String, String>,
): List<FinishedPullRequestBranch> {
    val finishedBranchesByName = finishedBranches.associateBy { branch -> branch.branchName }
    return remoteNamesByLocalBranch.mapNotNull { (localName, remoteName) ->
        finishedBranchesByName[remoteName]?.copy(branchName = localName)
    }
}

/**
 * Compares the time of the last commit with the end of the pull request, not the commits: the merge
 * bots rebase pull requests, so the commits of a merged branch differ from the merged ones anyway.
 * A branch with an unknown time counts as one with newer commits.
 */
internal fun removableBranches(
    finishedBranches: List<FinishedPullRequestBranch>,
    lastCommitTimes: Map<String, Instant>,
    worktreesByBranch: Map<String, List<BranchWorktree>>,
): List<RemovableBranch> = finishedBranches
    .sortedBy { branch -> branch.branchName }
    .map { branch ->
        val lastCommitTime = lastCommitTimes[branch.branchName]
        val isUntouched = lastCommitTime != null && branch.closedAt != null && lastCommitTime <= branch.closedAt
        RemovableBranch(
            branch,
            mayHaveNewerCommits = !isUntouched,
            worktrees = worktreesByBranch[branch.branchName].orEmpty(),
        )
    }

/**
 * The worktrees to detach before [branch] is deleted, given the [currentWorktrees] it is checked out
 * in by now. Empty if there is one the user was not warned about: git then refuses to delete the
 * branch, so detaching the others would be useless.
 */
internal fun worktreesToDetach(branch: RemovableBranch, currentWorktrees: List<BranchWorktree>): List<BranchWorktree> {
    val announcedPaths = branch.worktrees.map { worktree -> worktree.path }
    return currentWorktrees.takeIf { worktrees -> worktrees.all { it.path in announcedPaths } }.orEmpty()
}

/**
 * Looks up which local branches of [repository] have a merged or closed pull request and removes
 * those the user confirms. Only local branches are deleted, through the Git plugin, whose
 * notifications offer to restore them. Worktrees that have one of them checked out are detached first.
 */
internal suspend fun removeFinishedPullRequestBranches(project: Project, repository: GitRepository) {
    val progressTitle = MyBundle.message("teamcity.remove.branches.progress")
    val (finished, removable) = withBackgroundProgress(project, progressTitle, cancellable = true) {
        val candidates = context(project) { Git.configuredRemoteBranchNames(repository) } - MASTER_BRANCH_NAME
        val finished = GitHubPullRequestService.getInstance(project).findFinishedPullRequestBranches(candidates.values)
        val finishedLocalBranches = finishedLocalBranches(finished.branches, candidates)
        val lastCommitTimes = context(project) { Git.localBranchCommitTimes(repository) }
        finished to removableBranches(finishedLocalBranches, lastCommitTimes, Git.worktreesByBranch(repository))
    }

    val selectedBranches = withContext(Dispatchers.EDT) {
        if (removable.isEmpty()) {
            if (finished.uncheckedBranchCount > 0) {
                val message = MyBundle.message("teamcity.remove.branches.unchecked", finished.uncheckedBranchCount)
                project.toast(message, MessageType.ERROR)
            } else {
                project.toast(MyBundle.message("teamcity.remove.branches.none"))
            }
            return@withContext emptyList()
        }

        val dialog = RemoveFinishedBranchesDialog(project, removable, finished.uncheckedBranchCount)
        if (dialog.showAndGet()) dialog.selectedBranches else emptyList()
    }
    if (selectedBranches.isEmpty()) return

    val branchNames = detachWorktrees(project, repository, selectedBranches)
        .map { removableBranch -> removableBranch.branch.branchName }
        .filter { branchName -> repository.branches.findLocalBranch(branchName) != null }
    withContext(Dispatchers.EDT) {
        GitBrancher.getInstance(project).deleteBranches(branchNames.associateWith { listOf(repository) }, null)
    }
}

/**
 * Detaches the worktrees that have one of [branches] checked out and returns the branches without
 * those for which that failed; the failures are reported to the user.
 */
private suspend fun detachWorktrees(
    project: Project,
    repository: GitRepository,
    branches: List<RemovableBranch>,
): List<RemovableBranch> {
    if (branches.all { removableBranch -> removableBranch.worktrees.isEmpty() }) return branches

    val progressTitle = MyBundle.message("teamcity.remove.branches.detach.progress")
    return withBackgroundProgress(project, progressTitle, cancellable = false) {
        /* The worktrees may have been switched to other branches while the dialog was open. */
        val worktreesByBranch = Git.worktreesByBranch(repository)
        val detachedBranches = branches.filter { removableBranch ->
            val branchName = removableBranch.branch.branchName
            worktreesToDetach(removableBranch, worktreesByBranch[branchName].orEmpty())
                .all { worktree -> detachWorktree(project, worktree, branchName) }
        }
        repository.update()
        detachedBranches
    }
}

private suspend fun detachWorktree(project: Project, worktree: BranchWorktree, branchName: String): Boolean =
    context(project) {
        val result = Git.detachWorktree(worktree.path)
        if (!result.success()) {
            Git.notifyError(
                DETACH_FAILED_NOTIFICATION_ID,
                MyBundle.message("teamcity.remove.branches.detach.failed.title", branchName),
                MyBundle.message(
                    "teamcity.remove.branches.detach.failed",
                    worktree.path.toString(),
                    result.errorOutputAsHtmlString,
                ),
            )
        }
        result.success()
    }

private const val DETACH_FAILED_NOTIFICATION_ID = "kotlin.compiler.devkit.detach.worktree.failed"

private class RemoveFinishedBranchesDialog(
    project: Project,
    private val branches: List<RemovableBranch>,
    private val uncheckedBranchCount: Int,
) : DialogWrapper(project) {

    private val branchList = object : CheckBoxList<RemovableBranch>() {
        override fun getSecondaryText(index: Int): String? = getItemAt(index)?.let(::pullRequestText)

        override fun isEnabled(index: Int): Boolean = getItemAt(index)?.isRemovable != false

        /* Moves the secondary text from the right of the branch name to below it, followed by the worktrees. */
        override fun adjustRendering(
            rootComponent: JComponent,
            checkBox: JCheckBox,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ): JComponent {
            val secondaryLabel = rootComponent.components.filterIsInstance<JLabel>().singleOrNull()
                ?: return rootComponent

            rootComponent.add(checkBox, BorderLayout.NORTH)
            secondaryLabel.horizontalAlignment = SwingConstants.LEADING
            val worktreesLabel = getItemAt(index)?.let { item -> checkedOutText(item.worktrees) }?.let { text ->
                JLabel(text).apply {
                    font = secondaryLabel.font
                    foreground = secondaryLabel.foreground
                }
            }
            if (worktreesLabel != null) rootComponent.add(worktreesLabel, BorderLayout.SOUTH)

            val labels = listOfNotNull(secondaryLabel, worktreesLabel)
            for (label in labels) {
                val bottomGap = if (label === labels.last()) JBUI.scale(4) else 0
                label.border = BorderFactory.createEmptyBorder(
                    0,
                    UIUtil.getCheckBoxTextHorizontalOffset(checkBox),
                    bottomGap,
                    0,
                )
            }
            return rootComponent
        }
    }

    private lateinit var detachWarningRow: Row
    private lateinit var detachWarning: JEditorPane

    val selectedBranches: List<RemovableBranch>
        get() = branchList.checkedItems

    init {
        title = MyBundle.message("teamcity.remove.branches.dialog.title")
        setOKButtonText(MyBundle.message("teamcity.remove.branches.dialog.remove"))

        for (removableBranch in branches) {
            branchList.addItem(
                removableBranch,
                removableBranch.branch.branchName,
                removableBranch.isSelectedByDefault,
            )
        }
        branchList.setCheckBoxListListener { _, _ -> selectionChanged() }

        init()
        selectionChanged()
    }

    private fun selectionChanged() {
        isOKActionEnabled = selectedBranches.isNotEmpty()

        val worktrees = selectedBranches.flatMap { removableBranch -> removableBranch.worktrees }
        detachWarning.text = HtmlBuilder()
            .append(MyBundle.message("teamcity.remove.branches.dialog.detach.warning", worktrees.size))
            .apply { worktrees.forEach { worktree -> br().append(worktreeText(worktree)) } }
            .toString()
        detachWarningRow.visible(worktrees.isNotEmpty())
    }

    override fun createCenterPanel(): JComponent = panel {
        row {
            label(MyBundle.message("teamcity.remove.branches.dialog.message"))
        }
        row {
            scrollCell(branchList).align(Align.FILL)
        }.resizableRow()
        detachWarningRow = row {
            icon(AllIcons.General.Warning).align(AlignY.TOP)
            detachWarning = text("").component
        }
        if (branches.any { removableBranch -> !removableBranch.isSelectedByDefault }) {
            row {
                comment(MyBundle.message("teamcity.remove.branches.dialog.not.selected.comment"))
            }
        }
        if (uncheckedBranchCount > 0) {
            row {
                comment(MyBundle.message("teamcity.remove.branches.unchecked", uncheckedBranchCount))
            }
        }
    }.apply {
        preferredSize = JBUI.size(640, 420)
    }

    override fun getPreferredFocusedComponent(): JComponent = branchList

    private fun pullRequestText(removableBranch: RemovableBranch): String {
        val branch = removableBranch.branch
        val messageKey = if (branch.isMerged) "teamcity.remove.branches.merged" else "teamcity.remove.branches.closed"
        val text = MyBundle.message(messageKey, branch.pullRequestNumber.toString(), branch.pullRequestTitle)
        if (!removableBranch.mayHaveNewerCommits) return text

        return MyBundle.message("teamcity.remove.branches.newer.commits", text)
    }
}

/**
 * Tells the paths of the [worktrees] a branch is checked out in, or null if there are none.
 */
internal fun checkedOutText(worktrees: List<BranchWorktree>): String? {
    if (worktrees.isEmpty()) return null

    return MyBundle.message("teamcity.remove.branches.checked.out", worktrees.joinToString(transform = ::worktreeText))
}

private fun worktreeText(worktree: BranchWorktree): String {
    val path = FileUtil.getLocationRelativeToUserHome(worktree.path.toString(), false)
    return when {
        worktree.isMissing -> MyBundle.message("teamcity.remove.branches.worktree.missing", path)
        worktree.isCurrent -> MyBundle.message("teamcity.remove.branches.worktree.current", path)
        else -> path
    }
}
