package org.jetbrains.kotlin.test.helper.teamcity

import org.jetbrains.kotlin.test.helper.github.BranchPullRequest
import org.jetbrains.kotlin.test.helper.github.CodeOwnersApproval
import org.jetbrains.kotlin.test.helper.github.CodeOwnersReview
import org.jetbrains.kotlin.test.helper.github.CodeOwnersRule
import org.jetbrains.kotlin.test.helper.github.MergedKotlinPullRequest
import org.jetbrains.kotlin.test.helper.github.OpenKotlinPullRequest
import kotlin.test.Test
import kotlin.test.assertEquals

class RemoteRunBranchOrderTest {
    @Test
    fun keepsTheCheckedOutBranchFirstRegardlessOfRunTime() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = "current",
            localBranchNames = listOf("current", "recent"),
            builds = listOf(
                rememberedBuild("current", 10),
                rememberedBuild("recent", 20),
            ),
            pendingLaunchBranchName = null,
        )

        assertEquals(listOf("current", "recent"), orderedBranches)
    }

    @Test
    fun sortsPreviouslyLaunchedBranchesByTheirLatestRun() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = null,
            localBranchNames = emptyList(),
            builds = listOf(
                rememberedBuild("feature/older", 20),
                rememberedBuild("feature/latest", 80),
                rememberedBuild("feature/older", 90),
            ),
            pendingLaunchBranchName = null,
        )

        assertEquals(listOf("feature/older", "feature/latest"), orderedBranches)
    }

    @Test
    fun placesThePendingLaunchAfterTheCurrentBranchAndBeforePreviousRuns() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = "current",
            localBranchNames = listOf("current", "pending", "recent"),
            builds = listOf(rememberedBuild("recent", 100)),
            pendingLaunchBranchName = "pending",
        )

        assertEquals(listOf("current", "pending", "recent"), orderedBranches)
    }

    @Test
    fun includesUnlaunchedLocalBranchesAlphabeticallyAndKeepsNonlocalBuildBranches() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = null,
            localBranchNames = listOf("z-local", "a-local"),
            builds = listOf(rememberedBuild("remote-only", 1)),
            pendingLaunchBranchName = null,
        )

        assertEquals(listOf("remote-only", "a-local", "z-local"), orderedBranches)
    }

    @Test
    fun detachedHeadAndDuplicateNamesStillProduceUniqueBranches() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = null,
            localBranchNames = listOf("b", "a", "a"),
            builds = listOf(rememberedBuild("b", 1), rememberedBuild("outside-local", 2)),
            pendingLaunchBranchName = "b",
        )

        assertEquals(listOf("b", "outside-local", "a"), orderedBranches)
    }

    @Test
    fun neverShowsMasterEvenWhenItIsCheckedOut() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = MASTER_BRANCH_NAME,
            localBranchNames = listOf(MASTER_BRANCH_NAME, "feature"),
            builds = listOf(rememberedBuild(MASTER_BRANCH_NAME, 10)),
            pendingLaunchBranchName = MASTER_BRANCH_NAME,
        )

        assertEquals(listOf("feature"), orderedBranches)
    }

    @Test
    fun placesRemotePullRequestBranchesAfterTheLocalOnesUnlessTheyHaveRuns() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = "current",
            localBranchNames = listOf("current", "z-local"),
            builds = listOf(rememberedBuild("remote-with-run", 10)),
            pendingLaunchBranchName = null,
            remotePullRequestBranchNames = listOf("remote-with-run", "b-remote", MASTER_BRANCH_NAME, "a-remote"),
        )

        assertEquals(listOf("current", "remote-with-run", "z-local", "a-remote", "b-remote"), orderedBranches)
    }

    @Test
    fun placesBranchesWithAPullRequestAboveTheOthersIncludingTheCurrentBranch() {
        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = "current",
            localBranchNames = listOf("current", "a-plain", "b-pr", "c-pr", "run-plain", "run-pr-old", "run-pr-new"),
            builds = listOf(
                rememberedBuild("run-pr-old", 10),
                rememberedBuild("run-pr-new", 20),
                rememberedBuild("run-plain", 30),
            ),
            pendingLaunchBranchName = null,
            remotePullRequestBranchNames = listOf("a-remote-pr"),
            pullRequestsByBranch = listOf("a-remote-pr", "c-pr", "b-pr", "run-pr-old", "run-pr-new")
                .associateWith { openPullRequest(review = null) },
        )

        assertEquals(
            listOf("run-pr-new", "run-pr-old", "b-pr", "c-pr", "a-remote-pr", "current", "run-plain", "a-plain"),
            orderedBranches,
        )
    }

    @Test
    fun ordersBranchesByPullRequestStatusWithTheActionableOnesFirst() {
        val pullRequestsByBranch = mapOf(
            "a-merged" to mergedPullRequest(),
            "b-unknown" to openPullRequest(review = null),
            "c-waiting" to openPullRequest(rules(CodeOwnersApproval.APPROVED, CodeOwnersApproval.REVIEW_REQUESTED)),
            "d-commented" to openPullRequest(rules(CodeOwnersApproval.COMMENTED)),
            "e-no-comment" to openPullRequest(CodeOwnersReview.MissingComment),
            "f-no-reviewer" to openPullRequest(rules(CodeOwnersApproval.APPROVED, CodeOwnersApproval.NO_REVIEWER)),
            "g-changes" to openPullRequest(rules(CodeOwnersApproval.APPROVED, CodeOwnersApproval.CHANGES_REQUESTED)),
            "h-approved" to openPullRequest(rules(CodeOwnersApproval.APPROVED)),
            "i-approved-with-run" to openPullRequest(rules(CodeOwnersApproval.APPROVED)),
            "z-current" to mergedPullRequest(),
        )

        val orderedBranches = orderRemoteRunBranchNames(
            currentBranchName = "z-current",
            localBranchNames = pullRequestsByBranch.keys.toList() + "0-plain",
            builds = listOf(
                rememberedBuild("i-approved-with-run", 10),
                rememberedBuild("c-waiting", 20),
                rememberedBuild("a-merged", 30),
                rememberedBuild("0-plain", 40),
            ),
            pendingLaunchBranchName = null,
            pullRequestsByBranch = pullRequestsByBranch,
        )

        assertEquals(
            listOf(
                "i-approved-with-run",
                "h-approved",
                "g-changes",
                "f-no-reviewer",
                "e-no-comment",
                "c-waiting",
                "d-commented",
                "b-unknown",
                "z-current",
                "a-merged",
                "0-plain",
            ),
            orderedBranches,
        )
    }

    @Test
    fun onlyNonlocalBranchesWithAnOpenPullRequestAreRemotePullRequestBranches() {
        val openPullRequest = openPullRequest(review = null)
        val mergedPullRequest = mergedPullRequest()

        val branchNames = remotePullRequestBranchNames(
            ownPullRequestBranchNames = setOf("local", "open", "merged", "unresolved"),
            localBranchNames = listOf("local"),
            pullRequestsByBranch = mapOf(
                "local" to openPullRequest,
                "open" to openPullRequest,
                "merged" to mergedPullRequest,
                "not-own" to openPullRequest,
            ),
        )

        assertEquals(listOf("open"), branchNames)
    }

    @Test
    fun finishedBuildsDoNotKeepBranchesListedThatAreGone() {
        val current = rememberedBuild("current", 10)
        val local = rememberedBuild("local", 20)
        val remotePullRequest = rememberedBuild("remote-pr", 30)
        val gone = rememberedBuild("gone", 40)
        val goneButFinished = rememberedBuild("gone-but-running", 50)
        val goneButRunning = rememberedBuild("gone-but-running", 60)

        val listedBuilds = buildsOfListedBranches(
            builds = listOf(current, local, remotePullRequest, gone, goneButFinished, goneButRunning),
            currentBranchName = "current",
            localBranchNames = listOf("local"),
            remotePullRequestBranchNames = listOf("remote-pr"),
            isUnfinished = { build -> build == goneButRunning },
        )

        assertEquals(listOf(current, local, remotePullRequest, goneButFinished, goneButRunning), listedBuilds)
    }

    private fun openPullRequest(review: CodeOwnersReview?) = BranchPullRequest.Open(
        OpenKotlinPullRequest("https://github.com/JetBrains/kotlin/pull/42", "0".repeat(40), number = 42, title = "Open"),
        codeOwnersReview = review,
    )

    private fun mergedPullRequest() = BranchPullRequest.Merged(
        MergedKotlinPullRequest("https://github.com/JetBrains/kotlin/pull/41", number = 41, baseBranchName = "master", title = "Merged")
    )

    private fun rules(vararg approvals: CodeOwnersApproval) = CodeOwnersReview.Rules(
        approvals.map { approval ->
            CodeOwnersRule(paths = listOf("/compiler/"), ownerTeams = emptyList(), approval, reviewers = emptyList())
        }
    )

    private fun rememberedBuild(branchName: String, launchTimestamp: Long) =
        RememberedTeamCityBuild(
            buildId = "$branchName-$launchTimestamp",
            webUrl = "https://buildserver.example/build/$launchTimestamp",
            branchName = branchName,
            launchTimestamp = launchTimestamp,
        )
}