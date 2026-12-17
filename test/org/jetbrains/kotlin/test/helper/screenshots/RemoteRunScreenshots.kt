@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import org.jetbrains.kotlin.test.helper.github.*
import org.jetbrains.kotlin.test.helper.teamcity.*
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class RemoteRunScreenshots : ScreenshotTestCase() {
    private val now = System.currentTimeMillis()
    private val repository = KotlinRepositoryFixture()

    override fun tearDown() {
        try {
            repository.delete(project)
        } finally {
            super.tearDown()
        }
    }

    fun testPullRequestsAndBuilds() {
        val branches = pullRequests.keys + "fir/explicit-backing-fields"
        repository.create(project, testRootDisposable, branches, currentBranch = "fir/smartcast-stability")
        installPullRequests()
        installBuilds()

        val renderer = createRenderer()
        val toolWindow = ToolWindowHeadlessManagerImpl.MockToolWindow(project)
        RemoteRunToolWindowFactory().createToolWindowContent(project, toolWindow)
        val panel = toolWindow.contentManager.contents.single().component
        TreeUtil.expandAll(UIUtil.findComponentOfType(panel, Tree::class.java)!!)
        renderer.render(panel, 760, 520, "pull_requests_and_builds")
    }

    private val pullRequests: Map<String, BranchPullRequestResult> = mapOf(
        "fir/smartcast-stability" to open(5812, "[FIR] Keep smart casts stable after reassignment in a loop", unresolvedThreadCount = 3),
        "ir/inline-lowering" to open(5797, "[IR] Simplify lowering of inline functions with default arguments"),
        "gradle/configuration-cache" to open(5774, "[Gradle] Make the test tasks compatible with the configuration cache"),
        "docs/contributing-guide" to BranchPullRequestResult.Merged(
            MergedKotlinPullRequest(
                url = "https://github.com/JetBrains/kotlin/pull/5760",
                number = 5760,
                baseBranchName = "master",
                title = "Describe how to update test data",
                closedAt = Instant.ofEpochMilli(now - 30.hours.inWholeMilliseconds),
            )
        ),
    )

    private val approvals = mapOf(
        5812L to CodeOwnersApproval.REVIEW_REQUESTED,
        5797L to CodeOwnersApproval.APPROVED,
        5774L to CodeOwnersApproval.CHANGES_REQUESTED,
    )

    private fun open(number: Long, title: String, unresolvedThreadCount: Int = 0) = BranchPullRequestResult.Open(
        OpenKotlinPullRequest(
            url = "https://github.com/JetBrains/kotlin/pull/$number",
            headSha = "0123456789abcdef0123456789abcdef01234567",
            number = number,
            title = title,
            unresolvedThreadCount = unresolvedThreadCount,
        )
    )

    private fun installPullRequests() {
        val service = GitHubPullRequestService.getInstance(project)
        service.minimumRefreshInterval = Duration.ZERO
        service.findBranchPullRequest = { branch -> pullRequests[branch] ?: BranchPullRequestResult.NotFound }
        service.findOwnPullRequestBranches = { OwnPullRequestBranchesResult.Found(emptySet()) }
        service.findCodeOwnersReview = { pullRequest ->
            val rule = CodeOwnersRule(listOf("/compiler/"), listOf("kotlin-compiler"), approvals.getValue(pullRequest.number), listOf("reviewer"))
            CodeOwnersReviewResult.Found(CodeOwnersReview.Rules(listOf(rule)))
        }
        service.requestRefresh(pullRequests.keys)
        PlatformTestUtil.waitWithEventsDispatching("No pull requests", { service.pullRequests().size == pullRequests.size }, 10)
    }

    private fun installBuilds() {
        val service = TeamCityBuildStatusService.getInstance(project)
        val builds = listOf(
            build("1001", "fir/smartcast-stability", 25.minutes, BuildState.RUNNING, null, TestCounts(48210, 0, 1904, 0)),
            build("1000", "fir/smartcast-stability", 5.hours, BuildState.FINISHED, false, TestCounts(397431, 3, 48145, 11)),
            build("1002", "ir/inline-lowering", 3.hours, BuildState.FINISHED, true, TestCounts(397439, 0, 48145, 11)),
            build("1003", "gradle/configuration-cache", 1.minutes, BuildState.QUEUED, null, null),
        )
        service.associatedBranchNames = { pullRequests.keys.toList() }
        service.fetchStatuses = { emptyMap() }
        service.fetchBuildStatus = { null }
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(builds, isFailed = false, failedBranchNames = emptySet()) }
        service.fetchFailedTests = { buildId -> FailedTestsResult(failedTests, failedTests.size).takeIf { buildId == "1000" } }
        service.requestRefresh()
        PlatformTestUtil.waitWithEventsDispatching("No builds", { service.failedTests("1000") != null }, 10)
    }

    private fun build(
        id: String, branch: String, age: Duration, state: BuildState, isSuccessful: Boolean?, testCounts: TestCounts?,
    ): FetchedTeamCityBuild {
        val url = "https://buildserver.labs.intellij.net/buildConfiguration/$AGGREGATE_BUILD_TYPE_ID/$id"
        val timestamp = now - age.inWholeMilliseconds
        return FetchedTeamCityBuild(
            RememberedTeamCityBuild(id, url, branch, timestamp),
            TeamCityBuildStatus(
                state, isSuccessful, statusText = null, url, branch, AGGREGATE_BUILD_TYPE_ID, "Aggregate", testCounts,
                timestamp.takeIf { state != BuildState.QUEUED },
            ),
        )
    }

    private val failedTests = listOf("testLoopReassignment", "testNestedLoops", "testCapturedInLambda").mapIndexed { index, method ->
        val className = if (index < 2) "PhasedJvmDiagnosticLightTreeTestGenerated" else "FirPsiBlackBoxCodegenTestGenerated"
        FailedTest(
            name = "org.jetbrains.kotlin.test.runners.$className.$method",
            packageName = "org.jetbrains.kotlin.test.runners",
            className = className,
            methodName = method,
            displayName = "$className.$method",
            isMuted = false,
            buildTypeName = "Compiler Tests",
        )
    }
}
