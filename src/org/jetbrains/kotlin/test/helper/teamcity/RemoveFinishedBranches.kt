package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.MessageType
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.ui.CheckBoxList
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import git4idea.branch.GitBrancher
import git4idea.repo.GitRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.git.Git
import org.jetbrains.kotlin.test.helper.github.FinishedPullRequestBranch
import org.jetbrains.kotlin.test.helper.github.GitHubPullRequestService
import org.jetbrains.kotlin.test.helper.toast
import java.time.Instant
import javax.swing.JComponent

/**
 * A local branch whose pull request is merged or closed.
 *
 * @property mayHaveNewerCommits whether the branch may have been worked on after its pull request
 * was finished, e.g. because its name was reused.
 */
internal data class RemovableBranch(val branch: FinishedPullRequestBranch, val mayHaveNewerCommits: Boolean)

/**
 * The branches that can be removed at all: neither `master` nor the checked out branch, which git
 * refuses to delete.
 */
internal fun removalCandidates(localBranchNames: List<String>, currentBranchName: String?): List<String> =
    localBranchNames.filterNot { branchName -> branchName == MASTER_BRANCH_NAME || branchName == currentBranchName }

/**
 * Compares the time of the last commit with the end of the pull request, not the commits: the merge
 * bots rebase pull requests, so the commits of a merged branch differ from the merged ones anyway.
 * A branch with an unknown time counts as one with newer commits.
 */
internal fun removableBranches(
    finishedBranches: List<FinishedPullRequestBranch>,
    lastCommitTimes: Map<String, Instant>,
): List<RemovableBranch> = finishedBranches
    .sortedBy { branch -> branch.branchName }
    .map { branch ->
        val lastCommitTime = lastCommitTimes[branch.branchName]
        val isUntouched = lastCommitTime != null && branch.closedAt != null && lastCommitTime <= branch.closedAt
        RemovableBranch(branch, mayHaveNewerCommits = !isUntouched)
    }

/**
 * Looks up which local branches of [repository] have a merged or closed pull request and removes
 * those the user confirms. Only local branches are deleted, through the Git plugin, whose
 * notifications offer to restore them.
 */
internal suspend fun removeFinishedPullRequestBranches(project: Project, repository: GitRepository) {
    val candidates = removalCandidates(
        localBranchNames = repository.branches.localBranches.map { branch -> branch.name },
        currentBranchName = repository.currentBranch?.name,
    )

    val progressTitle = MyBundle.message("teamcity.remove.branches.progress")
    val (finished, removable) = withBackgroundProgress(project, progressTitle, cancellable = true) {
        val finished = GitHubPullRequestService.getInstance(project).findFinishedPullRequestBranches(candidates)
        val lastCommitTimes = context(project) { Git.localBranchCommitTimes(repository) }
        finished to removableBranches(finished.branches, lastCommitTimes)
    }

    withContext(Dispatchers.EDT) {
        if (removable.isEmpty()) {
            if (finished.uncheckedBranchCount > 0) {
                val message = MyBundle.message("teamcity.remove.branches.unchecked", finished.uncheckedBranchCount)
                project.toast(message, MessageType.ERROR)
            } else {
                project.toast(MyBundle.message("teamcity.remove.branches.none"))
            }
            return@withContext
        }

        val dialog = RemoveFinishedBranchesDialog(project, removable, finished.uncheckedBranchCount)
        if (!dialog.showAndGet()) return@withContext

        val branchNames = dialog.selectedBranchNames.filter { branchName ->
            repository.branches.findLocalBranch(branchName) != null && branchName != repository.currentBranch?.name
        }
        GitBrancher.getInstance(project).deleteBranches(branchNames.associateWith { listOf(repository) }, null)
    }
}

private class RemoveFinishedBranchesDialog(
    project: Project,
    private val branches: List<RemovableBranch>,
    private val uncheckedBranchCount: Int,
) : DialogWrapper(project) {

    private val branchList = object : CheckBoxList<RemovableBranch>() {
        override fun getSecondaryText(index: Int): String? = getItemAt(index)?.let(::pullRequestText)
    }

    val selectedBranchNames: List<String>
        get() = branchList.checkedItems.map { removableBranch -> removableBranch.branch.branchName }

    init {
        title = MyBundle.message("teamcity.remove.branches.dialog.title")
        setOKButtonText(MyBundle.message("teamcity.remove.branches.dialog.remove"))

        for (removableBranch in branches) {
            branchList.addItem(
                removableBranch,
                removableBranch.branch.branchName,
                !removableBranch.mayHaveNewerCommits,
            )
        }
        branchList.setCheckBoxListListener { _, _ -> updateOkAction() }

        init()
        updateOkAction()
    }

    private fun updateOkAction() {
        isOKActionEnabled = branchList.checkedItems.isNotEmpty()
    }

    override fun createCenterPanel(): JComponent = panel {
        row {
            label(MyBundle.message("teamcity.remove.branches.dialog.message"))
        }
        row {
            scrollCell(branchList).align(Align.FILL)
        }.resizableRow()
        if (branches.any { removableBranch -> removableBranch.mayHaveNewerCommits }) {
            row {
                comment(MyBundle.message("teamcity.remove.branches.dialog.newer.commits.comment"))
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
