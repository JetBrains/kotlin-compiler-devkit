package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.util.io.HttpRequests
import com.intellij.util.messages.Topic
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.swing.Icon
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.git.currentRemoteBranchName
import org.jetbrains.kotlin.test.helper.github.BranchPullRequest
import org.jetbrains.kotlin.test.helper.github.GitHubPullRequestService

internal fun interface BuildStatusesListener {
    fun buildStatusesChanged()
}

internal fun interface TeamCityFetchListener {
    fun fetchStateChanged()
}

/**
 * The progress of the branch-builds fetch: in flight, finished, finished without anything to show,
 * or failed to reach TeamCity at all.
 *
 * @property text tells the user about the state, or null when there is nothing to tell.
 * @property icon shown next to [text], if any.
 */
internal enum class TeamCityFetchState(val text: String?, val icon: Icon? = null) {
    IN_PROGRESS(MyBundle.message("teamcity.toolwindow.fetch.in.progress"), AnimatedIcon.Default.INSTANCE),
    COMPLETED(text = null),
    NO_BUILDS_FOUND(MyBundle.message("teamcity.toolwindow.fetch.no.builds")),
    FAILED(MyBundle.message("teamcity.toolwindow.fetch.failed")),
}

/**
 * Caches the live status of every TeamCity build the tool window shows; the tool window reads only this cache.
 *
 * That covers the remembered builds launched from the IDE, the latest aggregate builds of the
 * checked out branch and the branches with a pull request (fetched in the same rounds once the pull
 * requests are resolved, together with their safe merges — the aggregate gate builds the Safe-Merge
 * Coordinator launched) and the builds fetched on demand per branch ([requestBranchRefresh]); the
 * fetched builds live in memory only (never persisted).
 * Everything is fetched via guest REST while [setPollingActive] is on (the Remote Run tool window is
 * visible), plus once per [requestRefresh] (the refresh button, or right after launching a build).
 * Finished builds are final, so their statuses are fetched only until their finished status is known.
 * Guest REST needs no authentication, just network access to the server.
 */
@Service(Service.Level.PROJECT)
internal class TeamCityBuildStatusService(private val project: Project, private val scope: CoroutineScope) {
    companion object {
        private val logger = Logger.getInstance(TeamCityBuildStatusService::class.java)

        private val pollingInterval = 1.minutes
        private val schedulingPollingInterval = 15.seconds
        private val connectTimeout = 5.seconds
        private val requestTimeout = 10.seconds

        /**
         * After this time a round goes on with the pull requests resolved so far, so GitHub being
         * slow or unreachable does not keep the launched builds from being updated.
         */
        private val pullRequestsTimeout = 30.seconds

        val STATUSES_CHANGED_TOPIC: Topic<BuildStatusesListener> =
            Topic("TeamCity build statuses changed", BuildStatusesListener::class.java)

        val FETCH_STATE_TOPIC: Topic<TeamCityFetchListener> =
            Topic("TeamCity fetch state changed", TeamCityFetchListener::class.java)

        fun getInstance(project: Project): TeamCityBuildStatusService = project.service()
    }

    @Volatile
    private var statuses: Map<String, TeamCityBuildStatus> = emptyMap()

    @Volatile
    private var failedTestOccurrences: Map<String, FailedTestsResult> = emptyMap()

    private var failedTestFetchCounts: Map<String, FailedTestFetchCounts> = emptyMap()

    /**
     * The builds fetched for branches — aggregates and safe merges; in memory only. A round replaces
     * the builds of the branches it fetches, builds fetched through [requestBranchRefresh] survive
     * later rounds.
     */
    @Volatile
    private var fetchedBuildsCache: List<FetchedTeamCityBuild> = emptyList()

    /**
     * The branches whose builds the rounds fetch automatically; the unfinished builds of every other
     * fetched branch keep being polled, since nothing else updates them.
     */
    @Volatile
    private var automaticallyFetchedBranchNames: Set<String> = emptySet()

    /**
     * The branches whose builds the rounds fetched since the last [requestRefresh].
     */
    @Volatile
    private var alreadyFetchedBranchNames: Set<String> = emptySet()

    /**
     * The branches whose builds were fetched through [requestBranchRefresh], whether the rounds fetch
     * them as well or not.
     */
    @Volatile
    private var requestedBranchNamesCache: Set<String> = emptySet()

    @Volatile
    private var fetchStateValue: TeamCityFetchState = TeamCityFetchState.COMPLETED

    /**
     * Guarded by `this`, like every write to [statuses]; null while polling is inactive.
     */
    private var pollingJob: Job? = null

    /**
     * Replaced in tests to avoid network access.
     */
    internal var fetchStatuses: suspend () -> Map<String, TeamCityBuildStatus> = ::fetchAllStatusesOrEmpty

    /**
     * Replaced in tests to avoid network access.
     */
    internal var fetchFailedTests: suspend (String) -> FailedTestsResult? = ::fetchFailedTestsFromTeamCity

    /**
     * Replaced in tests to avoid network access.
     */
    internal var fetchBuildStatus: suspend (RememberedTeamCityBuild) -> TeamCityBuildStatus? =
        ::fetchBuildStatusFromTeamCity

    /**
     * Replaced in tests to avoid network access.
     */
    internal var fetchBranchBuilds: suspend (List<String>) -> FetchedBranchBuildsResult = ::fetchBranchBuildsFromTeamCity

    /**
     * The branches whose builds a round fetches; replaced in tests to avoid depending on pull requests.
     */
    internal var associatedBranchNames: suspend () -> List<String> = ::currentAndPullRequestBranchNames

    fun status(buildId: String): TeamCityBuildStatus? = statuses[buildId]

    fun failedTests(buildId: String): FailedTestsResult? = failedTestOccurrences[buildId]

    /**
     * The builds fetched for branches — aggregates and safe merges, by the rounds and the per-branch
     * refresh — without their statuses (read those with [status]).
     */
    fun fetchedBranchBuilds(): List<RememberedTeamCityBuild> =
        fetchedBuildsCache.map { fetchedBuild -> fetchedBuild.build }

    /**
     * The branches whose builds were successfully fetched on demand, see [requestBranchRefresh].
     */
    fun requestedBranchNames(): Set<String> = requestedBranchNamesCache

    /**
     * Drops the fetched branch builds and their statuses, so tests of the shared project start from scratch.
     */
    internal fun clearFetchedBranchBuilds() {
        fetchedBuildsCache = emptyList()
        automaticallyFetchedBranchNames = emptySet()
        alreadyFetchedBranchNames = emptySet()
        requestedBranchNamesCache = emptySet()
        updateStatuses(emptyMap())
    }

    val fetchState: TeamCityFetchState
        get() = fetchStateValue

    internal val isPolling: Boolean
        get() = synchronized(this) { pollingJob?.isActive == true }

    /**
     * Activating fetches right away and then every [pollingInterval], or more often while an Aggregate Trigger is scheduling.
     * Deactivating cancels the timer and any in-flight request. Repeated calls with the same value do nothing.
     * A loop that ended unexpectedly counts as inactive, so the next activation starts a new one.
     */
    @Synchronized
    fun setPollingActive(active: Boolean) {
        if (pollingJob?.isActive == active) return

        if (!active) {
            pollingJob?.cancel()
            return
        }

        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive) {
                refreshOnce()
                delay(nextPollingInterval())
            }
        }
    }

    /**
     * Runs one refresh round immediately, regardless of the polling loop. Unlike the rounds of that
     * loop, it fetches the builds of merged pull requests again.
     */
    fun requestRefresh() {
        synchronized(this) { alreadyFetchedBranchNames = emptySet() }
        scope.launch {
            refreshOnce()
        }
    }

    /**
     * Fetches the aggregate builds and safe merges of [branchName] outside the regular rounds — the
     * context-menu action for branches the rounds do not cover — and merges them into the fetched builds.
     */
    fun requestBranchRefresh(branchName: String) {
        scope.launch {
            refreshBranchOnce(branchName)
        }
    }

    private suspend fun refreshOnce() {
        setFetchState(TeamCityFetchState.IN_PROGRESS)

        var branchNames: List<String> = emptyList()
        var branchBuildsResult: FetchedBranchBuildsResult? = null
        try {
            branchBuildsResult = try {
                val associatedBranchNames = associatedBranchNames()
                val rememberedBuilds = RememberedTeamCityBuildStore.getInstance(project).builds()
                val unfinishedSafeMergeBranchNames = branchesWithUnfinishedSafeMerges(rememberedBuilds, statuses)
                branchNames = (associatedBranchNames + unfinishedSafeMergeBranchNames).distinct()
                automaticallyFetchedBranchNames = branchNames.toSet()
                fetchBranchBuilds(branchNames)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.debug("Unable to fetch the aggregate TeamCity builds of the listed branches", exception)
                null
            }

            val fetched = fetchStatuses()
            val store = RememberedTeamCityBuildStore.getInstance(project)
            reconcileLaunchedSafeMergeBuilds(store, branchBuildsResult?.builds.orEmpty())
            val scheduledBuilds = resolveScheduledBuilds(store.builds(), fetched)

            if (scheduledBuilds.isNotEmpty()) {
                scheduledBuilds.forEach { (triggerBuildId, aggregateBuild) ->
                    store.replace(triggerBuildId, aggregateBuild)
                }
            }

            /* A failed round keeps the previously fetched builds, like statuses keep the last known values. */
            if (branchBuildsResult?.isFailed == false) {
                val mergedBuilds = mergeFetchedBranchBuilds(fetchedBuildsCache, branchNames, branchBuildsResult.builds)
                val fetchedBuildsChanged = fetchedBuildsCache != mergedBuilds
                fetchedBuildsCache = mergedBuilds
                val completeBranchNames = branchNames - branchBuildsResult.failedBranchNames
                synchronized(this) { alreadyFetchedBranchNames += completeBranchNames }

                /* Build metadata can change without a status change, e.g. when a branch was renamed locally. */
                if (fetchedBuildsChanged) publishStatusesChanged()
            }

            val fetchedStatuses = if (scheduledBuilds.isEmpty()) fetched else fetchStatuses()

            /* Builds without a status this round — e.g. safe-merge gates whose status fetch failed —
               keep their last known status instead of getting one associated. */
            val branchBuildStatuses = branchBuildsResult?.builds.orEmpty()
                .mapNotNull { fetchedBuild ->
                    fetchedBuild.status?.let { status -> fetchedBuild.build.buildId to status }
                }
            updateStatuses(fetchedStatuses + branchBuildStatuses)
            refreshFailedTestOccurrences()
        } finally {
            setFetchState(fetchEndState(branchBuildsResult))
        }
    }

    private fun fetchEndState(branchBuildsResult: FetchedBranchBuildsResult?): TeamCityFetchState {
        if (branchBuildsResult == null || branchBuildsResult.isFailed) return TeamCityFetchState.FAILED

        val nothingToShow = fetchedBuildsCache.isEmpty() &&
            RememberedTeamCityBuildStore.getInstance(project).builds().isEmpty()
        return if (nothingToShow) TeamCityFetchState.NO_BUILDS_FOUND else TeamCityFetchState.COMPLETED
    }

    /**
     * One on-demand fetch of a single branch, as started by [requestBranchRefresh]: the branch's builds
     * and queued ones replace its previous builds, the builds of other branches survive. A failed
     * fetch keeps the last known builds, like a failed round does.
     */
    private suspend fun refreshBranchOnce(branchName: String) {
        setFetchState(TeamCityFetchState.IN_PROGRESS)

        var branchBuildsResult: FetchedBranchBuildsResult? = null
        try {
            branchBuildsResult = try {
                fetchBranchBuilds(listOf(branchName))
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                logger.debug("Unable to fetch the aggregate TeamCity builds of branch $branchName", exception)
                null
            }

            if (branchBuildsResult?.isFailed == false) {
                reconcileLaunchedSafeMergeBuilds(
                    RememberedTeamCityBuildStore.getInstance(project),
                    branchBuildsResult.builds,
                )
                val mergedBuilds =
                    mergeFetchedBranchBuilds(fetchedBuildsCache, listOf(branchName), branchBuildsResult.builds)
                val fetchedBuildsChanged = fetchedBuildsCache != mergedBuilds
                val isFirstRequest = synchronized(this) {
                    val isFirstRequest = branchName !in requestedBranchNamesCache
                    requestedBranchNamesCache += branchName
                    isFirstRequest
                }
                fetchedBuildsCache = mergedBuilds

                /* The new builds must be part of the shown ones before their statuses can be merged in.
                   Builds without a status this round keep their last known one. */
                updateStatuses(
                    branchBuildsResult.builds.mapNotNull { fetchedBuild ->
                        fetchedBuild.status?.let { status -> fetchedBuild.build.buildId to status }
                    }.toMap(),
                )
                refreshFailedTestOccurrences()

                if (fetchedBuildsChanged || isFirstRequest) publishStatusesChanged()
            }
        } finally {
            setFetchState(branchRefreshEndState(branchBuildsResult))
        }
    }

    private fun branchRefreshEndState(branchBuildsResult: FetchedBranchBuildsResult?): TeamCityFetchState =
        if (branchBuildsResult == null || branchBuildsResult.isFailed) {
            TeamCityFetchState.FAILED
        } else {
            TeamCityFetchState.COMPLETED
        }

    private fun setFetchState(state: TeamCityFetchState) {
        if (fetchStateValue == state) return

        fetchStateValue = state
        if (!project.isDisposed) {
            project.messageBus.syncPublisher(FETCH_STATE_TOPIC).fetchStateChanged()
        }
    }

    private fun nextPollingInterval() =
        if (RememberedTeamCityBuildStore.getInstance(project).builds().any { build ->
                isSchedulingInProgress(build, status(build.buildId))
            }
        ) {
            schedulingPollingInterval
        } else {
            pollingInterval
        }

    /**
     * Listeners run synchronously, so they are notified outside the lock.
     */
    internal fun updateStatuses(newStatuses: Map<String, TeamCityBuildStatus>) {
        val shownBuildIds = shownBuildIds()

        val changed = synchronized(this) {
            val mergedStatuses = mergeStatuses(statuses, shownBuildIds, newStatuses)
            val retainedFailedTests = failedTestOccurrences.filter { (buildId, _) ->
                val counts = mergedStatuses[buildId]?.testCounts
                buildId in shownBuildIds && counts.hasFailedTests()
            }
            val retainedFetchCounts = failedTestFetchCounts.filter { (buildId, _) ->
                val counts = mergedStatuses[buildId]?.testCounts
                buildId in shownBuildIds && counts.hasFailedTests()
            }
            val statusesChanged = statuses != mergedStatuses
            val failedTestsChanged = failedTestOccurrences != retainedFailedTests
            statuses = mergedStatuses
            failedTestOccurrences = retainedFailedTests
            failedTestFetchCounts = retainedFetchCounts
            statusesChanged || failedTestsChanged
        }

        if (changed) publishStatusesChanged()
    }

    private fun publishStatusesChanged() {
        if (project.isDisposed) return
        project.messageBus.syncPublisher(STATUSES_CHANGED_TOPIC).buildStatusesChanged()
    }

    private fun reconcileLaunchedSafeMergeBuilds(
        store: RememberedTeamCityBuildStore,
        fetchedBuilds: List<FetchedTeamCityBuild>,
    ) {
        launchedSafeMergeBuildReplacements(store.builds(), fetchedBuilds).forEach { (coordinatorBuildId, gateBuild) ->
            store.replace(coordinatorBuildId, gateBuild)
        }
    }

    /**
     * The real fetch; internal so tests can restore it after replacing [fetchStatuses].
     *
     * Besides the remembered launches this covers the fetched builds of branches outside the regular
     * rounds — nothing else updates those, while the rounds refresh the branches they fetch.
     */
    internal suspend fun fetchAllStatusesOrEmpty(): Map<String, TeamCityBuildStatus> {
        val rememberedBuilds = RememberedTeamCityBuildStore.getInstance(project).builds()
        val polledFetchedBuilds = fetchedBuildsCache
            .filter { fetchedBuild -> fetchedBuild.build.branchName !in automaticallyFetchedBranchNames }
            .map { fetchedBuild -> fetchedBuild.build }

        val builds = (rememberedBuilds + polledFetchedBuilds)
            .filter { build -> statuses[build.buildId]?.state != BuildState.FINISHED }
            .distinctBy { build -> build.buildId }
        if (builds.isEmpty()) return emptyMap()

        return builds.mapNotNull { build ->
            fetchBuildStatus(build)?.let { status -> build.buildId to status }
        }.toMap()
    }

    /**
     * The real fetch; internal so tests can restore it after replacing [fetchBuildStatus].
     */
    internal suspend fun fetchBuildStatusFromTeamCity(build: RememberedTeamCityBuild): TeamCityBuildStatus? {
        val body = try {
            fetchJson(buildStatusUrl(build.buildId))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Unable to fetch TeamCity build status of build ${build.buildId}", exception)
            return null
        }

        return parseBuildStatus(body, build.webUrl)
    }

    /**
     * The real fetch; internal so tests can restore it after replacing [fetchBranchBuilds].
     *
     * Every branch's aggregate builds and — except for 'master' — its safe merges are queried in
     * parallel, up to [MAX_PARALLEL_BRANCH_BUILD_REQUESTS] at a time, plus the build queue once; a
     * branch whose request fails is skipped, and the round only counts as failed when no request
     * reached TeamCity at all.
     */
    internal suspend fun fetchBranchBuildsFromTeamCity(branchNames: List<String>): FetchedBranchBuildsResult {
        if (branchNames.isEmpty()) return FetchedBranchBuildsResult(emptyList(), isFailed = false)

        return coroutineScope {
            val branchRequests = Semaphore(MAX_PARALLEL_BRANCH_BUILD_REQUESTS)
            val safeMergeBranchNames = branchNames.filterNot { branchName -> branchName == MASTER_BRANCH_NAME }
            val queuedBuildsDeferred = async { fetchQueuedAggregateBuilds(branchNames.toSet()) }
            val branchBuildsDeferreds = branchNames.map { branchName ->
                async { branchRequests.withPermit { fetchBranchBuildsForBranch(branchName) } }
            }
            val safeMergeBuildsDeferreds = safeMergeBranchNames.map { branchName ->
                async { branchRequests.withPermit { fetchSafeMergeBuildsForBranch(branchName) } }
            }

            val queuedBuilds = queuedBuildsDeferred.await()
            val branchBuilds = branchBuildsDeferreds.awaitAll()
            val safeMergeBuilds = safeMergeBuildsDeferreds.awaitAll()

            val builds = (branchBuilds + safeMergeBuilds).filterNotNull().flatten() + queuedBuilds.orEmpty()
            val reachedTeamCity = queuedBuilds != null ||
                branchBuilds.any { it != null } ||
                safeMergeBuilds.any { it != null }
            val failedBranchNames = (branchNames.zip(branchBuilds) + safeMergeBranchNames.zip(safeMergeBuilds))
                .filter { (_, fetchedBuilds) -> fetchedBuilds == null }
                .map { (branchName, _) -> branchName }
                .toSet()

            FetchedBranchBuildsResult(
                builds = builds.distinctBy { fetchedBuild -> fetchedBuild.build.buildId },
                isFailed = !reachedTeamCity,
                failedBranchNames = failedBranchNames,
            )
        }
    }

    private suspend fun fetchBranchBuildsForBranch(branchName: String): List<FetchedTeamCityBuild>? {
        val body = try {
            fetchJson(aggregateBuildsUrl(branchName))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Unable to fetch the aggregate TeamCity builds of branch $branchName", exception)
            return null
        }

        return parseFetchedBranchBuilds(body, branchName)
    }

    /**
     * The safe merges of [branchName]: one row per coordinator build — the gate build its comment
     * names, else the coordinator build itself — with the gate's status, or the coordinator's while
     * no gate is known. Null when the coordinator list cannot be fetched or read.
     */
    private suspend fun fetchSafeMergeBuildsForBranch(branchName: String): List<FetchedTeamCityBuild>? {
        val body = try {
            fetchJson(safeMergeCoordinatorBuildsUrl(branchName))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Unable to fetch the Safe-Merge Coordinator builds of branch $branchName", exception)
            return null
        }

        val safeMerges = parseSafeMergeCoordinatorBuilds(body, branchName) ?: return null

        return safeMerges.map { safeMerge ->
            val status = if (safeMerge.gateBuildId == null) {
                safeMerge.coordinatorStatus
            } else {
                gateStatusOrNull(safeMerge, statuses[safeMerge.build.buildId], ::fetchGateBuildStatusFromTeamCity)
            }

            FetchedTeamCityBuild(safeMerge.build, status, safeMerge.coordinatorBuildId)
        }
    }

    private suspend fun fetchGateBuildStatusFromTeamCity(gateBuildId: String): TeamCityBuildStatus? {
        val body = try {
            fetchJson(buildStatusUrl(gateBuildId))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Unable to fetch the TeamCity status of safe-merge gate build $gateBuildId", exception)
            return null
        }

        return parseBuildStatus(body, "$TEAMCITY_SERVER_URL/build/$gateBuildId")
    }

    private suspend fun fetchQueuedAggregateBuilds(localBranchNames: Set<String>): List<FetchedTeamCityBuild>? {
        val body = try {
            fetchJson(aggregateBuildQueueUrl())
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Unable to fetch the TeamCity aggregate build queue", exception)
            return null
        }

        return parseQueuedBranchBuilds(body, localBranchNames)
    }

    /**
     * The checked out branch and the branches with a pull request whose builds the next round
     * fetches, once the pull requests that are being resolved right now are known; internal so tests
     * can restore it after replacing [associatedBranchNames].
     */
    internal suspend fun currentAndPullRequestBranchNames(): List<String> {
        val pullRequestService = GitHubPullRequestService.getInstance(project)
        withTimeoutOrNull(pullRequestsTimeout) { pullRequestService.awaitRefresh() }

        return branchNamesToFetchBuildsFor(
            currentBranchName = project.currentRemoteBranchName(),
            pullRequestsByBranch = pullRequestService.pullRequests(),
            alreadyFetchedBranchNames = alreadyFetchedBranchNames,
        )
    }

    /**
     * The ids of every build the tool window shows: remembered launches and fetched branch builds.
     */
    private fun shownBuildIds(): Set<String> =
        RememberedTeamCityBuildStore.getInstance(project).builds().map { it.buildId }.toSet() +
            fetchedBuildsCache.map { fetchedBuild -> fetchedBuild.build.buildId }

    private suspend fun refreshFailedTestOccurrences() {
        val buildIds = shownBuildIds()
        val currentStatuses = statuses

        for (buildId in buildIds) {
            val counts = currentStatuses[buildId]?.testCounts ?: continue
            if (!counts.hasFailedTests()) continue

            val fetchCounts = FailedTestFetchCounts(counts.failed, counts.muted)
            if (synchronized(this) { failedTestFetchCounts[buildId] == fetchCounts }) continue

            val result = fetchFailedTests(buildId) ?: continue
            if (buildId !in shownBuildIds()) continue

            val changed = synchronized(this) {
                val currentCounts = statuses[buildId]?.testCounts
                if (FailedTestFetchCounts(currentCounts?.failed ?: 0, currentCounts?.muted ?: 0) != fetchCounts) {
                    return@synchronized false
                }

                val updatedResults = failedTestOccurrences + (buildId to result)
                failedTestFetchCounts = failedTestFetchCounts + (buildId to fetchCounts)
                val resultsChanged = failedTestOccurrences != updatedResults
                failedTestOccurrences = updatedResults
                resultsChanged
            }

            if (changed) publishStatusesChanged()
        }
    }

    internal suspend fun fetchFailedTestsFromTeamCity(buildId: String): FailedTestsResult? {
        val body = try {
            fetchJson(failedTestsUrl(buildId))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            logger.debug("Unable to fetch failed TeamCity tests of build $buildId", exception)
            return null
        }

        return parseFailedTests(body)
    }

    /**
     * Uses the IDE proxy and certificate settings; throws on network errors and non-2xx responses.
     */
    private suspend fun fetchJson(url: String): String = runInterruptible(Dispatchers.IO) {
        HttpRequests.request(url)
            .accept("application/json")
            .connectTimeout(connectTimeout.inWholeMilliseconds.toInt())
            .readTimeout(requestTimeout.inWholeMilliseconds.toInt())
            .readString()
    }
}

private data class FailedTestFetchCounts(val failed: Int, val muted: Int)

private fun TestCounts?.hasFailedTests(): Boolean =
    this != null && (failed > 0 || muted > 0)

internal fun resolveScheduledBuilds(
    builds: List<RememberedTeamCityBuild>,
    fetched: Map<String, TeamCityBuildStatus>,
): List<Pair<String, RememberedTeamCityBuild>> = builds.mapNotNull { build ->
    val status = fetched[build.buildId] ?: return@mapNotNull null
    if (!build.isAggregateTrigger && status.buildTypeId != AGGREGATE_TRIGGER_BUILD_TYPE_ID) return@mapNotNull null

    val aggregateBuild = scheduledBuildFromTrigger(status, build.isAggregateTrigger) ?: return@mapNotNull null
    build.buildId to build.copy(
        buildId = aggregateBuild.buildId,
        webUrl = aggregateBuild.webUrl,
        isAggregateTrigger = false,
    )
}

/**
 * Drops statuses of builds that are no longer shown and keeps the last known status
 * of builds whose fetch failed this round (missing from [fetched]).
 * A finished status is final: a slower, overlapping fetch round can't turn it back into queued or running.
 */
internal fun mergeStatuses(
    previous: Map<String, TeamCityBuildStatus>,
    shownBuildIds: Set<String>,
    fetched: Map<String, TeamCityBuildStatus>,
): Map<String, TeamCityBuildStatus> {
    val shownPrevious = previous.filterKeys { buildId -> buildId in shownBuildIds }
    val shownFetched = fetched.filterKeys { buildId -> buildId in shownBuildIds }

    val newerFetched = shownFetched.filter { (buildId, fetchedStatus) ->
        shownPrevious[buildId]?.state != BuildState.FINISHED || fetchedStatus.state == BuildState.FINISHED
    }

    return shownPrevious + newerFetched
}

/**
 * The fetched builds after a fetch covered [fetchedBranchNames]: the builds of those branches are
 * replaced by [buildsOfFetchedBranches] — the fetch is the newest truth about them — while the builds
 * of other branches, fetched on demand, survive.
 */
internal fun mergeFetchedBranchBuilds(
    fetchedBuilds: List<FetchedTeamCityBuild>,
    fetchedBranchNames: List<String>,
    buildsOfFetchedBranches: List<FetchedTeamCityBuild>,
): List<FetchedTeamCityBuild> {
    val fetchedBranchNameSet = fetchedBranchNames.toSet()

    return fetchedBuilds.filterNot { fetchedBuild -> fetchedBuild.build.branchName in fetchedBranchNameSet } +
        buildsOfFetchedBranches
}

/**
 * The checked out branch, whether it has a pull request or not, the branches of open pull requests,
 * and those of merged ones that are not in [alreadyFetchedBranchNames]: hardly any build is started
 * after the merge, and there can be many merged branches. `master` is never listed, so its builds
 * are not needed.
 */
internal fun branchNamesToFetchBuildsFor(
    currentBranchName: String?,
    pullRequestsByBranch: Map<String, BranchPullRequest>,
    alreadyFetchedBranchNames: Set<String>,
): List<String> {
    val pullRequestBranchNames = pullRequestsByBranch
        .filter { (branchName, pullRequest) ->
            pullRequest is BranchPullRequest.Open || branchName !in alreadyFetchedBranchNames
        }
        .keys

    return buildSet {
        currentBranchName?.let(::add)
        addAll(pullRequestBranchNames)
        remove(MASTER_BRANCH_NAME)
    }.toList()
}

/**
 * Safe-merge branches stay in the regular fetch set until their remembered coordinator or gate build finishes.
 */
internal fun branchesWithUnfinishedSafeMerges(
    rememberedBuilds: List<RememberedTeamCityBuild>,
    statuses: Map<String, TeamCityBuildStatus>,
): List<String> = rememberedBuilds
    .filter { build -> build.isSafeMerge && statuses[build.buildId]?.state != BuildState.FINISHED }
    .map { build -> build.branchName }
    .distinct()

/**
 * Replaces a locally launched Safe-Merge Coordinator row with the gate build it spawned once TeamCity reports it.
 */
internal fun launchedSafeMergeBuildReplacements(
    rememberedBuilds: List<RememberedTeamCityBuild>,
    fetchedBuilds: List<FetchedTeamCityBuild>,
): List<Pair<String, RememberedTeamCityBuild>> {
    val buildsByCoordinatorId = fetchedBuilds.mapNotNull { fetchedBuild ->
        fetchedBuild.coordinatorBuildId?.let { coordinatorBuildId -> coordinatorBuildId to fetchedBuild.build }
    }.toMap()

    return rememberedBuilds.mapNotNull { rememberedBuild ->
        if (!rememberedBuild.isSafeMerge) return@mapNotNull null

        val gateBuild = buildsByCoordinatorId[rememberedBuild.buildId] ?: return@mapNotNull null
        rememberedBuild.buildId to gateBuild.copy(
            launchTimestamp = rememberedBuild.launchTimestamp,
            isSafeMerge = true,
            isSafeMergeDryRun = rememberedBuild.isSafeMergeDryRun || gateBuild.isSafeMergeDryRun,
        )
    }
}
