package org.jetbrains.kotlin.test.helper.teamcity

import org.jetbrains.kotlin.test.helper.git.BranchWorktree
import org.jetbrains.kotlin.test.helper.github.FinishedPullRequestBranch
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoveFinishedBranchesTest {
    private val closedAt = Instant.parse("2026-11-20T11:13:21Z")

    private val worktree = BranchWorktree(Path.of("worktree"))
    private val otherWorktree = BranchWorktree(Path.of("other"))

    @Test
    fun onlyUntouchedBranchesThatAreNotCheckedOutAreSelectedByDefault() {
        val removableBranches = removableBranches(
            listOf(finishedBranch("checked-out"), finishedBranch("newer"), finishedBranch("untouched")),
            lastCommitTimes = mapOf(
                "checked-out" to closedAt,
                "newer" to closedAt.plusSeconds(1),
                "untouched" to closedAt,
            ),
            worktreesByBranch = mapOf("checked-out" to listOf(worktree), "master" to listOf(otherWorktree)),
        )

        assertEquals(
            listOf("checked-out" to false, "newer" to false, "untouched" to true),
            removableBranches.map { it.branch.branchName to it.isSelectedByDefault },
        )
        assertEquals(
            listOf(listOf(worktree), emptyList(), emptyList()),
            removableBranches.map { it.worktrees },
        )
    }

    @Test
    fun finishedBranchesAreListedByTheNamesOfTheLocalBranches() {
        val finishedBranches = finishedLocalBranches(
            listOf(finishedBranch("KT-1"), finishedBranch("same")),
            remoteNamesByLocalBranch = mapOf("first" to "KT-1", "second" to "KT-1", "same" to "same", "open" to "KT-2"),
        )

        assertEquals(listOf("first", "second", "same").map(::finishedBranch), finishedBranches)
    }

    @Test
    fun aBranchWithAMissingWorktreeCannotBeRemoved() {
        assertTrue(removableBranch().isRemovable)
        assertTrue(removableBranch(worktree).isRemovable)
        assertFalse(removableBranch(worktree, otherWorktree.copy(isMissing = true)).isRemovable)
    }

    @Test
    fun onlyAnnouncedWorktreesThatStillHaveTheBranchAreDetached() {
        val branch = removableBranch(worktree, otherWorktree)

        assertEquals(listOf(worktree, otherWorktree), worktreesToDetach(branch, listOf(worktree, otherWorktree)))
        assertEquals(listOf(worktree), worktreesToDetach(branch, listOf(worktree)))
        assertEquals(emptyList(), worktreesToDetach(branch, emptyList()))
        assertEquals(emptyList(), worktreesToDetach(removableBranch(worktree), listOf(worktree, otherWorktree)))
    }

    @Test
    fun onlyABranchWithoutACommitAfterTheEndOfItsPullRequestIsKnownToBeUntouched() {
        val removableBranches = removableBranches(
            listOf(
                finishedBranch("untouched"),
                finishedBranch("same-time"),
                finishedBranch("newer"),
                finishedBranch("commit-unknown"),
                finishedBranch("close-unknown", closedAt = null),
            ),
            lastCommitTimes = mapOf(
                "untouched" to closedAt.minusSeconds(1),
                "same-time" to closedAt,
                "newer" to closedAt.plusSeconds(1),
                "close-unknown" to closedAt,
            ),
            worktreesByBranch = emptyMap(),
        )

        assertEquals(
            listOf(
                "close-unknown" to true,
                "commit-unknown" to true,
                "newer" to true,
                "same-time" to false,
                "untouched" to false,
            ),
            removableBranches.map { it.branch.branchName to it.mayHaveNewerCommits },
        )
    }

    private fun removableBranch(vararg worktrees: BranchWorktree) =
        RemovableBranch(finishedBranch("feature"), mayHaveNewerCommits = false, worktrees.toList())

    private fun finishedBranch(branchName: String, closedAt: Instant? = this.closedAt) =
        FinishedPullRequestBranch(branchName, pullRequestNumber = 42, "Fix the resolver", isMerged = true, closedAt)
}
