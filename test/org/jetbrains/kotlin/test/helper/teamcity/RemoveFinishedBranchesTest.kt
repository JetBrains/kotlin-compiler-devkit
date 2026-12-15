package org.jetbrains.kotlin.test.helper.teamcity

import org.jetbrains.kotlin.test.helper.github.FinishedPullRequestBranch
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class RemoveFinishedBranchesTest {
    private val closedAt = Instant.parse("2026-11-20T11:13:21Z")

    @Test
    fun neitherMasterNorTheCheckedOutBranchCanBeRemoved() {
        assertEquals(
            listOf("feature", "fix"),
            removalCandidates(listOf("feature", "master", "current", "fix"), currentBranchName = "current"),
        )
        assertEquals(listOf("feature"), removalCandidates(listOf("feature", "master"), currentBranchName = null))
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

    private fun finishedBranch(branchName: String, closedAt: Instant? = this.closedAt) =
        FinishedPullRequestBranch(branchName, pullRequestNumber = 42, "Fix the resolver", isMerged = true, closedAt)
}
