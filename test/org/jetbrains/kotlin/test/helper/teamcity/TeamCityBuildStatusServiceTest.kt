package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.kotlin.test.helper.github.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Polling tests replace the fetcher, so no network access happens.
 * The light project is shared between tests, so the remembered-build store is cleaned in tearDown.
 */
class TeamCityBuildStatusServiceTest : BasePlatformTestCase() {
    private val firstBuildId = "1111002160"
    private val secondBuildId = "1111032123"
    private val firstBuild = rememberedBuild(firstBuildId)

    fun testMergeStatuses() {
        val runningFirst = runningStatus(firstBuildId)

        /* Forgotten builds lose their cached status. */
        assertEquals(
            mapOf(firstBuildId to runningFirst),
            mergeStatuses(
                previous = mapOf(firstBuildId to runningFirst, secondBuildId to runningStatus(secondBuildId)),
                shownBuildIds = setOf(firstBuildId),
                fetched = emptyMap(),
            ),
        )

        /* Last known statuses survive failed fetch rounds. */
        assertEquals(
            mapOf(firstBuildId to runningFirst),
            mergeStatuses(
                previous = mapOf(firstBuildId to runningFirst),
                shownBuildIds = setOf(firstBuildId),
                fetched = emptyMap(),
            ),
        )

        /* Fetched statuses win over previous ones. */
        val finishedFirst = finishedSuccessfulStatus()
        assertEquals(
            mapOf(firstBuildId to finishedFirst),
            mergeStatuses(
                previous = mapOf(firstBuildId to runningFirst),
                shownBuildIds = setOf(firstBuildId),
                fetched = mapOf(firstBuildId to finishedFirst),
            ),
        )
    }

    fun testMergeKeepsFinishedStatusesAndIgnoresForgottenBuilds() {
        val finishedFirst = finishedSuccessfulStatus()

        /* A slower, overlapping fetch round must not turn a finished build back into a running one. */
        assertEquals(
            mapOf(firstBuildId to finishedFirst),
            mergeStatuses(
                previous = mapOf(firstBuildId to finishedFirst),
                shownBuildIds = setOf(firstBuildId),
                fetched = mapOf(firstBuildId to runningStatus(firstBuildId)),
            ),
        )

        /* Statuses of builds forgotten while their fetch was in flight are dropped. */
        assertEquals(
            emptyMap<String, TeamCityBuildStatus>(),
            mergeStatuses(
                previous = emptyMap(),
                shownBuildIds = emptySet(),
                fetched = mapOf(firstBuildId to runningStatus(firstBuildId)),
            ),
        )
    }

    fun testResolvesFinishedAggregateTriggerToScheduledBuild() {
        val triggerBuild = firstBuild.copy(isAggregateTrigger = true)
        val triggerStatus = finishedTriggerStatus()

        assertEquals(
            listOf(
                "1111002160" to triggerBuild.copy(
                    buildId = "1111003000",
                    webUrl = "https://buildserver.labs.intellij.net/build/1111003000",
                    isAggregateTrigger = false,
                ),
            ),
            resolveScheduledBuilds(
                builds = listOf(triggerBuild),
                fetched = mapOf("1111002160" to triggerStatus),
            ),
        )
    }

    fun testStoreReplacementPreservesLaunchMetadata() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val triggerBuild = firstBuild.copy(isAggregateTrigger = true)
        val aggregateBuild = triggerBuild.copy(
            buildId = "1111003000",
            webUrl = "https://buildserver.labs.intellij.net/build/1111003000",
            isAggregateTrigger = false,
        )
        store.add(triggerBuild)

        store.replace(triggerBuild.buildId, aggregateBuild)

        assertEquals(listOf(aggregateBuild), store.builds())
    }

    fun testStoreReplacementDoesNotDuplicateAlreadyRememberedAggregate() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val triggerBuild = firstBuild.copy(isAggregateTrigger = true)
        val aggregateBuild = rememberedBuild("1111003000", launchTimestamp = 1)
        store.add(triggerBuild)
        store.add(aggregateBuild)

        store.replace(triggerBuild.buildId, triggerBuild.copy(buildId = aggregateBuild.buildId))

        assertEquals(listOf(aggregateBuild), store.builds())
    }

    fun testRefreshImmediatelyFetchesResolvedAggregateBuild() = runBlocking {
        val triggerBuild = firstBuild.copy(isAggregateTrigger = true)
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        val aggregateFetched = Channel<Unit>(Channel.UNLIMITED)
        var fetchCount = 0
        store.add(triggerBuild)
        service.fetchStatuses = {
            if (fetchCount++ == 0) {
                mapOf(firstBuildId to finishedTriggerStatus())
            } else {
                aggregateFetched.send(Unit)
                mapOf("1111003000" to runningStatus("1111003000"))
            }
        }

        service.requestRefresh()

        withTimeout(5.seconds) { aggregateFetched.receive() }
        assertEquals("1111003000", store.builds().single().buildId)
        assertEquals(runningStatus("1111003000"), service.status("1111003000"))
    }

    fun testFinishedBuildsAreNotFetchedAgain() = runBlocking {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        store.add(firstBuild)
        service.updateStatuses(mapOf(firstBuildId to finishedSuccessfulStatus()))

        /* No unfinished builds: returns without any network access. */
        assertEquals(emptyMap<String, TeamCityBuildStatus>(), service.fetchAllStatusesOrEmpty())
    }

    fun testFetchesFailedTestsOnlyWhenFailuresExistAndPrunesForgottenResults() = runBlocking {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        val statusFetches = Channel<Unit>(Channel.UNLIMITED)
        val failedTestFetches = Channel<String>(Channel.UNLIMITED)
        var currentStatus = runningStatus(firstBuildId).copy(
            testCounts = TestCounts(passed = 3, failed = 0, ignored = 0, muted = 0),
        )
        val failedTests = FailedTestsResult(
            tests = listOf(
                FailedTest(
                    name = "testFails",
                    packageName = "org.example",
                    className = "ExampleTest",
                    methodName = "testFails",
                    displayName = "testFails",
                    isMuted = false,
                    buildTypeName = "Compiler Tests",
                ),
            ),
            totalCount = 1,
        )

        store.add(firstBuild)
        service.fetchStatuses = {
            statusFetches.send(Unit)
            mapOf(firstBuildId to currentStatus)
        }
        service.fetchFailedTests = { buildId ->
            failedTestFetches.send(buildId)
            failedTests
        }

        service.requestRefresh()
        withTimeout(5.seconds) { statusFetches.receive() }
        assertNoFurtherFetches(failedTestFetches)

        currentStatus = currentStatus.copy(testCounts = TestCounts(passed = 3, failed = 1, ignored = 0, muted = 0))
        service.requestRefresh()
        withTimeout(5.seconds) { statusFetches.receive() }
        assertEquals(firstBuildId, withTimeout(5.seconds) { failedTestFetches.receive() })
        withTimeout(5.seconds) {
            while (service.failedTests(firstBuildId) != failedTests) delay(10.milliseconds)
        }

        service.requestRefresh()
        withTimeout(5.seconds) { statusFetches.receive() }
        assertNoFurtherFetches(failedTestFetches)

        store.remove(firstBuildId)
        service.updateStatuses(emptyMap())
        assertEquals(null, service.failedTests(firstBuildId))
    }

    fun testStoreKeepsOnlyTheNewestBuilds() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val buildCount = RememberedTeamCityBuildStore.MAX_REMEMBERED_BUILDS + 5

        for (index in 1..buildCount) {
            store.add(rememberedBuild(buildId = index.toString(), launchTimestamp = index.toLong()))
        }

        val rememberedBuildIds = store.builds().map { build -> build.buildId }.toSet()
        assertEquals(RememberedTeamCityBuildStore.MAX_REMEMBERED_BUILDS, rememberedBuildIds.size)
        assertFalse("1" in rememberedBuildIds)
        assertTrue(buildCount.toString() in rememberedBuildIds)
    }

    fun testStoreStateIsDetachedFromLaterChanges() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        store.add(firstBuild)

        val savedState = store.state
        store.add(rememberedBuild(secondBuildId))
        store.remove(firstBuildId)

        assertEquals(listOf(firstBuildId), savedState.builds.map { bean -> bean.buildId })
    }

    fun testStatusListenersRunOutsideTheServiceLock() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        store.add(firstBuild)

        val lockHeldInListener = mutableListOf<Boolean>()
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(
            TeamCityBuildStatusService.STATUSES_CHANGED_TOPIC,
            BuildStatusesListener { lockHeldInListener += Thread.holdsLock(service) },
        )

        try {
            service.updateStatuses(mapOf(firstBuildId to runningStatus(firstBuildId)))
        } finally {
            connection.disconnect()
        }

        assertEquals(listOf(false), lockHeldInListener)
    }

    fun testUpdatePublishesOnlyOnChangedStatuses() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        store.add(firstBuild)

        assertEquals(1, countPublishedEvents { service.updateStatuses(mapOf(firstBuildId to runningStatus(firstBuildId))) })
        assertEquals(0, countPublishedEvents { service.updateStatuses(mapOf(firstBuildId to runningStatus(firstBuildId))) })

        assertEquals(runningStatus(firstBuildId), service.status(firstBuildId))
    }

    fun testUpdateDropsStatusesOfRemovedBuilds() {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        store.add(firstBuild)
        service.updateStatuses(mapOf(firstBuildId to runningStatus(firstBuildId)))

        store.remove(firstBuildId)

        assertEquals(1, countPublishedEvents { service.updateStatuses(emptyMap()) })
        assertNull(service.status(firstBuildId))
    }

    fun testRequestRefreshFetchesOnceWhileInactive() = runBlocking {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        val fetches = Channel<Unit>(Channel.UNLIMITED)
        service.fetchStatuses = {
            fetches.send(Unit)
            mapOf(firstBuildId to runningStatus(firstBuildId))
        }
        store.add(firstBuild)

        assertFalse(service.isPolling)
        service.requestRefresh()

        withTimeout(5.seconds) { fetches.receive() }
        assertNoFurtherFetches(fetches)
        assertEquals(runningStatus(firstBuildId), service.status(firstBuildId))
    }

    fun testPollingFetchesPromptlyOnActivationAndCancelsInFlightFetchesOnDeactivation() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        val fetches = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
        service.fetchStatuses = {
            val cancelled = CompletableDeferred<Unit>()
            fetches.send(cancelled)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }

        service.setPollingActive(true)
        val firstFetch = withTimeout(5.seconds) { fetches.receive() }
        assertTrue(service.isPolling)

        service.setPollingActive(false)
        withTimeout(5.seconds) { firstFetch.await() }
        assertFalse(service.isPolling)

        /* Switching back fetches right away instead of waiting for the next interval. */
        service.setPollingActive(true)
        withTimeout(5.seconds) { fetches.receive() }

        service.setPollingActive(false)
        assertNoFurtherFetches(fetches)
    }

    fun testRepeatedActivationStartsOnlyOneLoop() = runBlocking {
        val store = RememberedTeamCityBuildStore.getInstance(project)
        val service = TeamCityBuildStatusService.getInstance(project)
        val fetches = Channel<Unit>(Channel.UNLIMITED)
        service.fetchStatuses = {
            fetches.send(Unit)
            mapOf(firstBuildId to runningStatus(firstBuildId))
        }
        store.add(firstBuild)

        service.setPollingActive(true)
        service.setPollingActive(true)
        service.setPollingActive(true)

        withTimeout(5.seconds) { fetches.receive() }
        assertNoFurtherFetches(fetches)
        assertEquals(runningStatus(firstBuildId), service.status(firstBuildId))

        service.setPollingActive(false)
        service.setPollingActive(false)
        assertFalse(service.isPolling)
    }

    fun testUnexpectedlyEndedLoopIsRestartedOnActivation() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        val loops = Channel<Job>(Channel.UNLIMITED)
        var fetchCount = 0

        service.fetchStatuses = {
            fetchCount++
            loops.send(currentCoroutineContext().job)
            if (fetchCount == 1) throw CancellationException("Loop ends unexpectedly")
            awaitCancellation()
        }

        service.setPollingActive(true)
        val endedLoop = withTimeout(5.seconds) { loops.receive() }
        withTimeout(5.seconds) { endedLoop.join() }
        assertFalse(service.isPolling)

        service.setPollingActive(true)
        val restartedLoop = withTimeout(5.seconds) { loops.receive() }

        assertNotSame(endedLoop, restartedLoop)
        assertTrue(service.isPolling)

        service.setPollingActive(false)
    }

    fun testRefreshFetchesBuildsForAssociatedBranches() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master", "feature") }

        val fetchedBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111003000", launchTimestamp = 42).copy(branchName = "feature"),
            status = runningStatus("1111003000"),
        )
        val fetches = Channel<Pair<List<String>, TeamCityFetchState>>(Channel.UNLIMITED)
        service.fetchBranchBuilds = { branchNames ->
            fetches.send(branchNames to service.fetchState)
            FetchedBranchBuildsResult(listOf(fetchedBuild), isFailed = false)
        }

        service.requestRefresh()

        val (branchNames, stateWhileFetching) = withTimeout(5.seconds) { fetches.receive() }
        assertEquals(listOf("master", "feature"), branchNames)
        assertEquals(TeamCityFetchState.IN_PROGRESS, stateWhileFetching)

        withTimeout(5.seconds) {
            while (service.fetchedBranchBuilds().isEmpty() || service.fetchState != TeamCityFetchState.COMPLETED) {
                delay(10.milliseconds)
            }
        }
        assertEquals(listOf(fetchedBuild.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111003000"), service.status("1111003000"))
    }

    fun testRoundsFetchMergedPullRequestsOnceAndAfterARefreshAgain() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        val pullRequestService = GitHubPullRequestService.getInstance(project)
        val pullRequestsResolved = CompletableDeferred<Unit>()
        pullRequestService.minimumRefreshInterval = Duration.ZERO
        pullRequestService.findOwnPullRequestBranches = { OwnPullRequestBranchesResult.Found(emptySet()) }
        pullRequestService.findCodeOwnersReview = { CodeOwnersReviewResult.Failed("No review in this test") }
        pullRequestService.findBranchPullRequest = { branchName ->
            pullRequestsResolved.await()
            when (branchName) {
                "open" -> BranchPullRequestResult.Open(openPullRequest.pullRequest)
                "merged", "unreachable" -> BranchPullRequestResult.Merged(mergedPullRequest.pullRequest)
                else -> BranchPullRequestResult.NotFound
            }
        }
        val fetches = Channel<Set<String>>(Channel.UNLIMITED)
        service.fetchStatuses = { emptyMap() }
        service.fetchBranchBuilds = { branchNames ->
            fetches.send(branchNames.toSet())
            FetchedBranchBuildsResult(emptyList(), isFailed = false, failedBranchNames = setOf("unreachable"))
        }

        pullRequestService.requestRefresh(listOf("open", "merged", "unreachable", "none"))
        service.setPollingActive(true)
        assertNoFurtherFetches(fetches)

        pullRequestsResolved.complete(Unit)
        assertEquals(setOf("open", "merged", "unreachable"), withTimeout(5.seconds) { fetches.receive() })
        withTimeout(5.seconds) { while (service.fetchState == TeamCityFetchState.IN_PROGRESS) delay(10.milliseconds) }

        /* Restarting the loop runs its next round right away; only incomplete merged branches are fetched again. */
        service.setPollingActive(false)
        service.setPollingActive(true)
        assertEquals(setOf("open", "unreachable"), withTimeout(5.seconds) { fetches.receive() })
        withTimeout(5.seconds) { while (service.fetchState == TeamCityFetchState.IN_PROGRESS) delay(10.milliseconds) }

        service.requestRefresh()
        assertEquals(setOf("open", "merged", "unreachable"), withTimeout(5.seconds) { fetches.receive() })
    }

    fun testBuildsAreFetchedForOpenAndNotYetFetchedMergedPullRequestsButNeverForMaster() {
        val pullRequestsByBranch = mapOf(
            "open" to openPullRequest,
            "open-fetched" to openPullRequest,
            "merged" to mergedPullRequest,
            "merged-fetched" to mergedPullRequest,
            MASTER_BRANCH_NAME to openPullRequest,
        )

        assertEquals(
            listOf("open", "open-fetched", "merged"),
            branchNamesToFetchBuildsFor(
                currentBranchName = MASTER_BRANCH_NAME,
                pullRequestsByBranch,
                alreadyFetchedBranchNames = setOf("open-fetched", "merged-fetched"),
            ),
        )
    }

    fun testBuildsAreAlwaysFetchedForTheCheckedOutBranch() {
        val pullRequestsByBranch = mapOf("open" to openPullRequest, "merged" to mergedPullRequest)
        val alreadyFetchedBranchNames = setOf("plain", "open", "merged")
        fun branchNames(currentBranchName: String?) =
            branchNamesToFetchBuildsFor(currentBranchName, pullRequestsByBranch, alreadyFetchedBranchNames)

        assertEquals(listOf("plain", "open"), branchNames("plain"))
        assertEquals(listOf("open"), branchNames("open"))
        assertEquals(listOf("merged", "open"), branchNames("merged"))
        assertEquals(listOf("open"), branchNames(null))
    }

    fun testFailedBranchFetchKeepsBuildsAndSignalsFailure() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master") }

        val fetchedBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111003000", launchTimestamp = 42),
            status = runningStatus("1111003000"),
        )
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(listOf(fetchedBuild), isFailed = false) }

        service.requestRefresh()
        awaitFetchedBuild(service, "1111003000")

        service.fetchBranchBuilds = { FetchedBranchBuildsResult(emptyList(), isFailed = true) }
        service.requestRefresh()
        withTimeout(5.seconds) { while (service.fetchState != TeamCityFetchState.FAILED) delay(10.milliseconds) }

        /* The last known fetched builds and statuses survive the failed round. */
        assertEquals(listOf(fetchedBuild.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111003000"), service.status("1111003000"))
    }

    fun testFetchWithoutBuildsSignalsNoBuildsFoundUnlessSomethingIsRemembered() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        val store = RememberedTeamCityBuildStore.getInstance(project)
        service.associatedBranchNames = { listOf("master") }
        service.fetchStatuses = { emptyMap() }
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(emptyList(), isFailed = false) }

        service.requestRefresh()
        withTimeout(5.seconds) { while (service.fetchState != TeamCityFetchState.NO_BUILDS_FOUND) delay(10.milliseconds) }

        store.add(firstBuild)
        service.requestRefresh()
        withTimeout(5.seconds) { while (service.fetchState != TeamCityFetchState.COMPLETED) delay(10.milliseconds) }
    }

    fun testFailedTestsAreFetchedForFetchedBranchBuilds() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master") }
        val failedTests = FailedTestsResult(
            tests = listOf(
                FailedTest(
                    name = "testFails",
                    packageName = "org.example",
                    className = "ExampleTest",
                    methodName = "testFails",
                    displayName = "testFails",
                    isMuted = false,
                    buildTypeName = "Aggregate (master)",
                ),
            ),
            totalCount = 1,
        )
        val failedTestFetches = Channel<String>(Channel.UNLIMITED)
        service.fetchBranchBuilds = {
            FetchedBranchBuildsResult(
                listOf(
                    FetchedTeamCityBuild(
                        build = rememberedBuild("1111003000", launchTimestamp = 42),
                        status = runningStatus("1111003000").copy(
                            testCounts = TestCounts(passed = 3, failed = 1, ignored = 0, muted = 0),
                        ),
                    ),
                ),
                isFailed = false,
            )
        }
        service.fetchFailedTests = { buildId ->
            failedTestFetches.send(buildId)
            failedTests
        }

        service.requestRefresh()

        assertEquals("1111003000", withTimeout(5.seconds) { failedTestFetches.receive() })
        withTimeout(5.seconds) { while (service.failedTests("1111003000") != failedTests) delay(10.milliseconds) }
    }

    fun testBranchRefreshMergesBuildsThatSurviveLaterRounds() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master") }
        val masterBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111003000", launchTimestamp = 42),
            status = runningStatus("1111003000"),
        )
        val newerMasterBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111005000", launchTimestamp = 44),
            status = runningStatus("1111005000"),
        )
        val featureBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111004000", launchTimestamp = 43).copy(branchName = "feature"),
            status = runningStatus("1111004000"),
        )
        val branchFetchStates = Channel<TeamCityFetchState>(Channel.UNLIMITED)
        service.fetchBranchBuilds = { branchNames ->
            if (branchNames == listOf("master")) {
                FetchedBranchBuildsResult(listOf(masterBuild), isFailed = false)
            } else {
                branchFetchStates.send(service.fetchState)
                FetchedBranchBuildsResult(listOf(featureBuild), isFailed = false)
            }
        }
        service.fetchBuildStatus = { build -> runningStatus(build.buildId) }

        service.requestRefresh()
        awaitFetchedBuild(service, "1111003000")
        assertEquals(emptySet<String>(), service.requestedBranchNames())

        service.requestBranchRefresh("feature")
        assertEquals(TeamCityFetchState.IN_PROGRESS, withTimeout(5.seconds) { branchFetchStates.receive() })
        awaitFetchedBuild(service, "1111004000")

        /* The next round replaces the builds of the branches it fetches and keeps the on-demand ones. */
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(listOf(newerMasterBuild), isFailed = false) }
        service.requestRefresh()
        awaitFetchedBuild(service, "1111005000")

        assertEquals(listOf(featureBuild.build, newerMasterBuild.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111004000"), service.status("1111004000"))
        assertEquals(setOf("feature"), service.requestedBranchNames())
    }

    fun testFailedBranchRefreshKeepsBuildsAndSignalsFailure() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        val featureBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111004000", launchTimestamp = 43).copy(branchName = "feature"),
            status = runningStatus("1111004000"),
        )
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(listOf(featureBuild), isFailed = false) }

        service.requestBranchRefresh("feature")
        awaitFetchedBuild(service, "1111004000")

        service.fetchBranchBuilds = { FetchedBranchBuildsResult(emptyList(), isFailed = true) }
        service.requestBranchRefresh("unreachable")
        withTimeout(5.seconds) { while (service.fetchState != TeamCityFetchState.FAILED) delay(10.milliseconds) }

        /* The last known fetched builds and statuses survive the failed on-demand refresh. */
        assertEquals(listOf(featureBuild.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111004000"), service.status("1111004000"))
        assertEquals(setOf("feature"), service.requestedBranchNames())
    }

    fun testStatusesOfOnDemandFetchedBuildsArePolled() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master") }
        val featureBuild = FetchedTeamCityBuild(
            build = rememberedBuild("1111004000", launchTimestamp = 43).copy(branchName = "feature"),
            status = runningStatus("1111004000"),
        )
        service.fetchBranchBuilds = { branchNames ->
            if (branchNames == listOf("master")) {
                FetchedBranchBuildsResult(emptyList(), isFailed = false)
            } else {
                FetchedBranchBuildsResult(listOf(featureBuild), isFailed = false)
            }
        }

        service.requestBranchRefresh("feature")
        awaitFetchedBuild(service, "1111004000")
        assertEquals(runningStatus("1111004000"), service.status("1111004000"))

        /* Nothing but the rounds update the on-demand branch, so its unfinished builds keep being polled. */
        val statusFetches = Channel<String>(Channel.UNLIMITED)
        service.fetchBuildStatus = { build ->
            statusFetches.send(build.buildId)
            finishedSuccessfulStatus().copy(webUrl = "https://buildserver.labs.intellij.net/build/${build.buildId}")
        }

        service.requestRefresh()
        assertEquals("1111004000", withTimeout(5.seconds) { statusFetches.receive() })
        withTimeout(5.seconds) {
            while (service.status("1111004000")?.state != BuildState.FINISHED) delay(10.milliseconds)
        }
        assertNoFurtherFetches(statusFetches)
    }

    fun testRefreshFetchesAndReplacesSafeMergeRows() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master", "feature") }

        val safeMergeRow = FetchedTeamCityBuild(
            build = rememberedBuild("1111003000", launchTimestamp = 42).copy(
                branchName = "feature",
                isSafeMerge = true,
                isSafeMergeDryRun = true,
            ),
            status = runningStatus("1111003000"),
        )
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(listOf(safeMergeRow), isFailed = false) }

        service.requestRefresh()
        awaitFetchedBuild(service, "1111003000")
        assertEquals(runningStatus("1111003000"), service.status("1111003000"))

        /* The safe-merge flags ride through to the shown rows. */
        val fetchedSafeMerge = service.fetchedBranchBuilds().single()
        assertTrue(fetchedSafeMerge.isSafeMerge)
        assertTrue(fetchedSafeMerge.isSafeMergeDryRun)

        /* The next round replaces the branch's safe merges with the newer ones. */
        val newerSafeMergeRow = FetchedTeamCityBuild(
            build = rememberedBuild("1111005000", launchTimestamp = 44).copy(
                branchName = "feature",
                isSafeMerge = true,
            ),
            status = runningStatus("1111005000"),
        )
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(listOf(newerSafeMergeRow), isFailed = false) }
        service.requestRefresh()
        withTimeout(5.seconds) {
            while (service.fetchedBranchBuilds().none { build -> build.buildId == "1111005000" } ||
                service.fetchState != TeamCityFetchState.COMPLETED
            ) {
                delay(10.milliseconds)
            }
        }

        assertEquals(listOf(newerSafeMergeRow.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111005000"), service.status("1111005000"))
    }

    fun testSafeMergeRowsSurviveRoundsOfOtherBranchesAndFailedRounds() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("master") }
        service.fetchStatuses = { emptyMap() }

        val safeMergeRow = FetchedTeamCityBuild(
            build = rememberedBuild("1111004000", launchTimestamp = 43).copy(
                branchName = "feature",
                isSafeMerge = true,
            ),
            status = runningStatus("1111004000"),
        )
        val masterFetches = Channel<Unit>(Channel.UNLIMITED)
        service.fetchBranchBuilds = { branchNames ->
            if (branchNames == listOf("master")) {
                masterFetches.send(Unit)
                FetchedBranchBuildsResult(emptyList(), isFailed = false)
            } else {
                FetchedBranchBuildsResult(listOf(safeMergeRow), isFailed = false)
            }
        }

        /* The on-demand branch refresh produces the branch's safe merges like a round does. */
        service.requestBranchRefresh("feature")
        awaitFetchedBuild(service, "1111004000")
        assertEquals(runningStatus("1111004000"), service.status("1111004000"))

        /* Rounds of other branches keep the on-demand safe merges, like any fetched build. */
        service.requestRefresh()
        withTimeout(5.seconds) { masterFetches.receive() }
        withTimeout(5.seconds) { while (service.fetchState != TeamCityFetchState.COMPLETED) delay(10.milliseconds) }
        assertEquals(listOf(safeMergeRow.build), service.fetchedBranchBuilds())

        /* A failed round keeps the last known safe merges and statuses. */
        val failedFetches = Channel<Unit>(Channel.UNLIMITED)
        service.fetchBranchBuilds = {
            failedFetches.send(Unit)
            FetchedBranchBuildsResult(emptyList(), isFailed = true)
        }
        service.requestRefresh()
        withTimeout(5.seconds) { failedFetches.receive() }
        withTimeout(5.seconds) { while (service.fetchState != TeamCityFetchState.FAILED) delay(10.milliseconds) }

        assertEquals(listOf(safeMergeRow.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111004000"), service.status("1111004000"))
    }

    fun testSafeMergeRowsWhoseGateStatusIsUnknownKeepTheLastKnownStatus() = runBlocking {
        val service = TeamCityBuildStatusService.getInstance(project)
        service.associatedBranchNames = { listOf("feature") }
        service.fetchStatuses = { emptyMap() }

        val safeMergeRow = FetchedTeamCityBuild(
            build = rememberedBuild("1111003000", launchTimestamp = 42).copy(
                branchName = "feature",
                isSafeMerge = true,
            ),
            status = runningStatus("1111003000"),
        )
        service.fetchBranchBuilds = { FetchedBranchBuildsResult(listOf(safeMergeRow), isFailed = false) }

        service.requestRefresh()
        awaitFetchedBuild(service, "1111003000")
        assertEquals(runningStatus("1111003000"), service.status("1111003000"))

        /* A gate whose status fetch failed keeps the row with its last known status, and a first-seen
           gate without a status stays unknown instead of getting one. */
        val unknownGateRow = FetchedTeamCityBuild(
            build = rememberedBuild("1111006000", launchTimestamp = 45).copy(
                branchName = "feature",
                isSafeMerge = true,
            ),
            status = null,
        )
        service.fetchBranchBuilds = {
            FetchedBranchBuildsResult(listOf(safeMergeRow.copy(status = null), unknownGateRow), isFailed = false)
        }
        service.requestRefresh()
        withTimeout(5.seconds) {
            while (service.fetchedBranchBuilds().none { build -> build.buildId == "1111006000" } ||
                service.fetchState != TeamCityFetchState.COMPLETED
            ) {
                delay(10.milliseconds)
            }
        }

        assertEquals(listOf(safeMergeRow.build, unknownGateRow.build), service.fetchedBranchBuilds())
        assertEquals(runningStatus("1111003000"), service.status("1111003000"))
        assertNull(service.status("1111006000"))
    }

    /**
     * The light project is shared between tests, so statuses, polling and the store must not leak.
     */
    override fun tearDown() {
        try {
            project.getServiceIfCreated(RememberedTeamCityBuildStore::class.java)?.let { store ->
                store.builds().forEach { store.remove(it.buildId) }
            }
            project.getServiceIfCreated(TeamCityBuildStatusService::class.java)?.let { service ->
                service.setPollingActive(false)
                service.fetchStatuses = service::fetchAllStatusesOrEmpty
                service.fetchFailedTests = service::fetchFailedTestsFromTeamCity
                service.fetchBuildStatus = service::fetchBuildStatusFromTeamCity
                service.fetchBranchBuilds = service::fetchBranchBuildsFromTeamCity
                service.associatedBranchNames = service::currentAndPullRequestBranchNames
                service.clearFetchedBranchBuilds()
                service.updateStatuses(emptyMap())
            }
            project.getServiceIfCreated(GitHubPullRequestService::class.java)?.let { service ->
                /* A refresh without branches drops the cached pull requests. */
                service.findOwnPullRequestBranches = { OwnPullRequestBranchesResult.Found(emptySet()) }
                service.minimumRefreshInterval = Duration.ZERO
                service.requestRefresh(emptyList())
                runBlocking { withTimeout(5.seconds) { service.awaitRefresh() } }
                service.findBranchPullRequest = ::findKotlinBranchPullRequest
                service.findCodeOwnersReview = ::findKotlinCodeOwnersReview
                service.findOwnPullRequestBranches = ::findOwnKotlinPullRequestBranches
                service.minimumRefreshInterval = 1.minutes
            }
        } finally {
            super.tearDown()
        }
    }

    /**
     * A listed build alone does not mean that its status is stored already, so this also waits for
     * the end of the fetch.
     */
    private suspend fun awaitFetchedBuild(service: TeamCityBuildStatusService, buildId: String) {
        withTimeout(5.seconds) {
            while (service.fetchedBranchBuilds().none { build -> build.buildId == buildId } ||
                service.fetchState == TeamCityFetchState.IN_PROGRESS
            ) {
                delay(10.milliseconds)
            }
        }
    }

    private suspend fun <T> assertNoFurtherFetches(fetches: Channel<T>) {
        delay(200.milliseconds)
        assertTrue("Unexpected fetch", fetches.tryReceive().isFailure)
    }

    private fun countPublishedEvents(action: () -> Unit): Int {
        var publishedEvents = 0
        val connection = project.messageBus.connect(testRootDisposable)
        connection.subscribe(
            TeamCityBuildStatusService.STATUSES_CHANGED_TOPIC,
            BuildStatusesListener { publishedEvents++ },
        )

        try {
            action()
        } finally {
            connection.disconnect()
        }

        return publishedEvents
    }
}

private val openPullRequest = BranchPullRequest.Open(
    OpenKotlinPullRequest("https://github.com/JetBrains/kotlin/pull/42", "0".repeat(40), number = 42, title = "Open"),
    codeOwnersReview = null,
)

private val mergedPullRequest = BranchPullRequest.Merged(
    MergedKotlinPullRequest("https://github.com/JetBrains/kotlin/pull/41", number = 41, baseBranchName = "master", title = "Merged")
)

private fun rememberedBuild(buildId: String, launchTimestamp: Long = 0L) =
    RememberedTeamCityBuild(
        buildId = buildId,
        webUrl = "https://buildserver.labs.intellij.net/build/$buildId",
        branchName = "master",
        launchTimestamp = launchTimestamp,
    )

private fun runningStatus(buildId: String) =
    TeamCityBuildStatus(
        state = BuildState.RUNNING,
        isSuccessful = null,
        statusText = "Running",
        webUrl = "https://buildserver.labs.intellij.net/build/$buildId",
        branchName = null,
        buildTypeId = null,
        buildTypeName = null,
    )

private fun finishedSuccessfulStatus() =
    TeamCityBuildStatus(
        state = BuildState.FINISHED,
        isSuccessful = true,
        statusText = "Success",
        webUrl = "https://buildserver.labs.intellij.net/build/1111002160",
        branchName = null,
        buildTypeId = null,
        buildTypeName = null,
    )

private fun finishedTriggerStatus() =
    TeamCityBuildStatus(
        state = BuildState.FINISHED,
        isSuccessful = false,
        statusText = "https://buildserver.labs.intellij.net/build/1111003000",
        webUrl = "https://buildserver.labs.intellij.net/build/1111002160",
        branchName = "master",
        buildTypeId = AGGREGATE_TRIGGER_BUILD_TYPE_ID,
        buildTypeName = "Aggregate Trigger",
    )
