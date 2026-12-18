package org.jetbrains.kotlin.test.helper.teamcity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.git.BranchWorktree
import org.jetbrains.kotlin.test.helper.github.BranchPullRequest
import org.jetbrains.kotlin.test.helper.github.MergedKotlinPullRequest
import java.awt.Color
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class RemoteRunBranchTreeTest {
    private val branches = listOf("master", "sellmair/fed/test-2", "rr/sellmair/KT-123", "backup/old")

    @Test
    fun pullRequestBadgeHasSpaceAfterCurrentBranchMarker() = onEdt {
        val pullRequestIcon = ImageIcon()
        val renderer = RemoteRunBranchCellRenderer(pullRequestIcon = pullRequestIcon)

        val markedRow = renderer.render(JLabel("branch"), true, "current", null, null)
        val markedBadge = markedRow.getComponent(2) as JComponent
        val markedBadgeLeftInset = markedBadge.border?.getBorderInsets(markedBadge)?.left ?: 0

        assertEquals(JBUI.scale(4), markedBadgeLeftInset)
        assertEquals(3, markedRow.componentCount)
        assertEquals(pullRequestIcon, (markedRow.getComponent(2) as JLabel).icon)

        val unmarkedRow = renderer.render(JLabel("branch"), true, null, null, null)
        val unmarkedBadge = unmarkedRow.getComponent(1) as JComponent
        val unmarkedBadgeLeftInset = unmarkedBadge.border?.getBorderInsets(unmarkedBadge)?.left ?: 0

        assertEquals(0, unmarkedBadgeLeftInset)
        assertEquals(2, unmarkedRow.componentCount)

        val rowWithoutPullRequest = renderer.render(JLabel("branch"), false, null, null, null)
        assertEquals(1, rowWithoutPullRequest.componentCount)
    }

    @Test
    fun reviewBadgeFollowsThePullRequestBadge() = onEdt {
        val reviewIcon = EmptyIcon.create(16)
        val review = RemoteRunReviewBadge(reviewIcon, "Review tooltip")
        val renderer = RemoteRunBranchCellRenderer(pullRequestIcon = ImageIcon())

        val row = renderer.render(JLabel("branch"), true, "current", null, null, review)
        val reviewBadge = row.getComponent(3) as JLabel

        assertEquals(4, row.componentCount)
        assertEquals(reviewIcon, reviewBadge.icon)
        assertEquals(JBUI.scale(2), reviewBadge.border.getBorderInsets(reviewBadge).left)

        assertEquals(1, renderer.render(JLabel("branch"), false, null, null, null, review).componentCount)
        assertEquals(2, renderer.render(JLabel("branch"), true, null, null, null).componentCount)
    }

    @Test
    fun pullRequestTitleEndsTheRowWithItsMatchesHighlighted() = onEdt {
        val review = RemoteRunReviewBadge(EmptyIcon.create(16), "Review tooltip")
        val renderer = RemoteRunBranchCellRenderer(pullRequestIcon = ImageIcon())
        fun render(hasPullRequest: Boolean, title: String?, matches: List<TextRange>? = null) =
            renderer.render(JLabel("branch"), hasPullRequest, null, null, null, review, title, Color.GRAY, matches)

        val row = render(hasPullRequest = true, title = "<html><b>Fix</b> the resolver")
        val titleComponent = row.components.last() as SimpleColoredComponent
        assertEquals(4, row.componentCount)
        assertEquals("<html><b>Fix</b> the resolver", titleComponent.getCharSequence(false).toString())

        /* One renderer renders every row, so the title replaces the one of the previous row. */
        render(hasPullRequest = true, title = "Fix the resolver", matches = listOf(TextRange(4, 7)))
        val fragments = titleComponent.iterator()
        val styledTexts = buildList {
            while (fragments.hasNext()) {
                val text = fragments.next()
                assertEquals(Color.GRAY, fragments.textAttributes.fgColor)
                add(text to fragments.textAttributes.style)
            }
        }
        assertEquals(
            listOf(
                "Fix " to SimpleTextAttributes.STYLE_PLAIN,
                "the" to SimpleTextAttributes.STYLE_BOLD,
                " resolver" to SimpleTextAttributes.STYLE_PLAIN,
            ),
            styledTexts,
        )

        assertEquals(3, render(hasPullRequest = true, title = null).componentCount)
        assertEquals(3, render(hasPullRequest = true, title = " ").componentCount)
        assertEquals(1, render(hasPullRequest = false, title = "Title").componentCount)
    }

    @Test
    fun pullRequestTitleIsIndentedOnlyAfterThePullRequestBadge() = onEdt {
        val review = RemoteRunReviewBadge(EmptyIcon.create(16), "Review tooltip")
        val renderer = RemoteRunBranchCellRenderer(pullRequestIcon = EmptyIcon.create(16))
        fun titleIndent(review: RemoteRunReviewBadge?): Int {
            val row = renderer.render(JLabel("branch"), true, null, null, null, review, "Title")
            return (row.components.last() as SimpleColoredComponent).insets.left
        }

        assertEquals(JBUI.scale(4), titleIndent(review = null))
        assertEquals(0, titleIndent(review))
    }

    @Test
    fun reviewTooltipIsShownOverTheReviewBadgeOnly() = onEdt {
        val renderer = RemoteRunBranchCellRenderer(pullRequestIcon = EmptyIcon.create(16))
        val review = RemoteRunReviewBadge(EmptyIcon.create(16), "Review tooltip")

        val row = renderer.render(JLabel("branch"), true, null, null, HtmlChunk.text("Branch tooltip"), review)
        row.size = row.preferredSize
        row.doLayout()
        val reviewBadge = row.getComponent(2)
        val reviewBadgeCenter = reviewBadge.x + reviewBadge.width / 2

        assertEquals("Review tooltip", row.getToolTipText(mouseMovedTo(row, reviewBadgeCenter)))
        assertEquals("Branch tooltip", row.getToolTipText(mouseMovedTo(row, 1)))

        /* One renderer renders every row, so a row without review must not show the previous row's review. */
        val rowWithoutReview = renderer.render(JLabel("branch"), true, null, null, HtmlChunk.text("Branch tooltip"))
        assertEquals("Branch tooltip", rowWithoutReview.getToolTipText(mouseMovedTo(rowWithoutReview, reviewBadgeCenter)))
    }

    @Test
    fun unresolvedThreadsAreCountedBetweenTheReviewBadgeAndTheTitle() = onEdt {
        val renderer = RemoteRunBranchCellRenderer(pullRequestIcon = EmptyIcon.create(16))
        val review = RemoteRunReviewBadge(EmptyIcon.create(16), "Review tooltip")
        fun render(unresolvedThreadCount: Int, hasPullRequest: Boolean = true) = renderer.render(
            JLabel("branch"), hasPullRequest, null, null, null, review, "Title",
            unresolvedThreadCount = unresolvedThreadCount,
        )

        fun toolTipOfThreads(unresolvedThreadCount: Int): String? {
            val row = render(unresolvedThreadCount)
            row.size = row.preferredSize
            row.doLayout()
            val badge = row.getComponent(3) as JLabel
            assertEquals(unresolvedThreadCount.toString(), badge.text)
            return row.getToolTipText(mouseMovedTo(row, badge.x + badge.width / 2))
        }

        assertEquals("1 unresolved review thread, not counting outdated ones", toolTipOfThreads(1))
        assertEquals("12 unresolved review threads, not counting outdated ones", toolTipOfThreads(12))

        val row = render(unresolvedThreadCount = 12)
        assertEquals(5, row.componentCount)
        assertEquals(JBUI.scale(4), (row.components.last() as SimpleColoredComponent).insets.left)

        /* One renderer renders every row, so a row without threads must not show the previous row's count. */
        assertEquals(4, render(unresolvedThreadCount = 0).componentCount)
        assertEquals(1, render(unresolvedThreadCount = 12, hasPullRequest = false).componentCount)
    }

    @Test
    fun pinFollowsTheRowTextAndHasItsOwnTooltip() = onEdt {
        val pinIcon = EmptyIcon.create(16)
        val renderer = RemoteRunBranchCellRenderer(pinIcon = pinIcon)
        val buildToolTip = HtmlChunk.text("Build tooltip")

        val row = renderer.render(JLabel("build"), false, null, null, buildToolTip, pinToolTipText = "Pin tooltip")
        row.size = row.preferredSize
        row.doLayout()
        val pinBadge = row.getComponent(1) as JLabel
        val pinCenter = pinBadge.x + pinBadge.width / 2

        assertEquals(2, row.componentCount)
        assertEquals(pinIcon, pinBadge.icon)
        assertEquals("Pin tooltip", row.getToolTipText(mouseMovedTo(row, pinCenter)))
        assertEquals("Build tooltip", row.getToolTipText(mouseMovedTo(row, 1)))

        /* One renderer renders every row, so a row without pin must not show the previous row's pin. */
        val rowWithoutPin = renderer.render(JLabel("build"), false, null, null, buildToolTip)
        assertEquals(1, rowWithoutPin.componentCount)
        assertEquals("Build tooltip", rowWithoutPin.getToolTipText(mouseMovedTo(rowWithoutPin, pinCenter)))
    }

    @Test
    fun buildTooltipIsHtmlThatEscapesTheTextsFromTeamCity() = onEdt {
        val toolTip = remoteRunBuildToolTip(
            build().copy(branchName = "<html><img src='https://example.com/a.png'>"),
            status(BuildState.FINISHED, isSuccessful = false).copy(statusText = "Expected <b>Foo</b> & </html>"),
            isScheduling = false,
        )

        /* The row shows the tooltip as it was built: neither escaped again nor unescaped. */
        val row = RemoteRunBranchCellRenderer(pinIcon = EmptyIcon.create(16))
            .render(JLabel("build"), false, null, null, toolTip, pinToolTipText = "Pin tooltip")
        val shownToolTip = row.getToolTipText(mouseMovedTo(row, 1))

        assertEquals(
            "<html>Branch: &lt;html&gt;&lt;img src=&#39;https://example.com/a.png&#39;&gt;<br/>" +
                    "State: ${MyBundle.message("teamcity.build.state.finished")}<br/>" +
                    "Expected &lt;b&gt;Foo&lt;/b&gt; &amp; &lt;/html&gt;</html>",
            shownToolTip,
        )
    }

    @Test
    fun onlyBuildsListedBecauseTheyWereRequestedArePinned() {
        fun build(buildId: String, branchName: String) = build().copy(buildId = buildId, branchName = branchName)
        val launched = build("launched", "requested")
        val fetched = listOf(
            launched,
            build("requested", "requested"),
            build("not-requested", "not-requested"),
            build("current", "current"),
            build("pull-request", "pull-request"),
        )
        val mergedPullRequest = BranchPullRequest.Merged(
            MergedKotlinPullRequest("https://github.com/JetBrains/kotlin/pull/41", 41, "master", "Merged"),
        )

        val pinnedBuildIds = pinnedBuildIds(
            remembered = listOf(launched),
            fetched = fetched,
            requestedBranchNames = setOf("requested", "current", "pull-request"),
            currentBranchName = "current",
            pullRequestsByBranch = mapOf("pull-request" to mergedPullRequest),
        )

        assertEquals(setOf("requested"), pinnedBuildIds)
    }

    @Test
    fun onlyOtherWorktreesAreShownByTheNamesOfTheirFolders() {
        val current = BranchWorktree(Path.of("projects", "kotlin"), isCurrent = true)
        val second = BranchWorktree(Path.of("projects", "kotlin-jps"))
        val missing = BranchWorktree(Path.of("projects", "kotlin-old"), isMissing = true)

        val otherWorktreesByBranch = withoutCurrentWorktree(
            mapOf("current" to listOf(current), "both" to listOf(current, second), "other" to listOf(second, missing)),
        )

        assertEquals(mapOf("both" to listOf(second), "other" to listOf(second, missing)), otherWorktreesByBranch)
        assertNull(checkoutMarker(isCurrent = false, otherWorktrees = emptyList()))
        assertEquals("(current)", checkoutMarker(isCurrent = true, otherWorktrees = emptyList()))
        assertEquals("(worktree: kotlin-jps)", checkoutMarker(isCurrent = false, listOf(second)))
        assertEquals("(current) (worktree: kotlin-jps, kotlin-old)", checkoutMarker(isCurrent = true, listOf(second, missing)))
        assertEquals("Checked out in ${second.path}", checkedOutText(listOf(second)))
        assertNull(checkedOutText(emptyList()))
    }

    @Test
    fun launchActionLabelsIncludeBranchNamesWithoutParsingMnemonics() = onEdt {
        val branchName = "feature/<release>&_draft"
        val suffix = "for '$branchName'"
        val aggregateText = aggregateBranchActionText(branchName)
        val safeMergeText = safeMergeDryRunBranchActionText(branchName)

        assertEquals("Launch: Aggregate (master) $suffix", aggregateText)
        assertEquals("Launch: Safe Merge Dry Run (Rebase) $suffix", safeMergeText)
        assertEquals("Launch: Aggregate (master)", aggregateBranchActionText(null))
        assertEquals("Launch: Safe Merge Dry Run (Rebase)", safeMergeDryRunBranchActionText(null))

        listOf(aggregateText, safeMergeText).forEach { text ->
            val presentation = Presentation()
            presentation.setText(text, false)
            assertEquals(text, presentation.text)
        }
    }

    @Test
    fun blankFilterKeepsAllBranches() {
        assertEquals(branches, filterRemoteRunBranchNames(branches, ""))
        assertEquals(branches, filterRemoteRunBranchNames(branches, "   "))
        assertEquals(branches, filterRemoteRunBranchNames(branches, "/"))
    }

    @Test
    fun filterUsesGitBranchesFuzzyMatchingCaseInsensitively() {
        assertEquals(listOf("sellmair/fed/test-2"), filterRemoteRunBranchNames(branches, "sfed"))
        assertEquals(listOf("rr/sellmair/KT-123"), filterRemoteRunBranchNames(branches, "kt-"))
    }

    @Test
    fun filterAlsoMatchesPullRequestTitles() {
        val titles = mapOf("backup/old" to "Fix the overload resolver", "rr/sellmair/KT-123" to "Update Gradle")

        assertEquals(listOf("backup/old"), filterRemoteRunBranchNames(branches, "resolver", titles))
        assertEquals(listOf("backup/old"), filterRemoteRunBranchNames(branches, "overload res", titles))
        assertEquals(listOf("backup/old"), filterRemoteRunBranchNames(branches, "old", mapOf("backup/old" to "Update")))
        assertEquals(emptyList(), filterRemoteRunBranchNames(branches, "resolver"))
    }

    @Test
    fun bestMatchPrefersBranchNamesOverPullRequestTitles() {
        val titles = mapOf("master" to "Update fed tests", "backup/old" to "Fix the resolver")

        assertEquals("sellmair/fed/test-2", bestMatchingRemoteRunBranchName(branches, "fed", titles))
        assertEquals("backup/old", bestMatchingRemoteRunBranchName(branches, "resolver", titles))
        assertNull(bestMatchingRemoteRunBranchName(branches, "nothing", titles))
    }

    @Test
    fun filterAlsoMatchesRemoteNames() {
        val remoteNames = mapOf("backup/old" to "sellmair/KT-456")

        assertEquals(
            listOf("rr/sellmair/KT-123", "backup/old"),
            filterRemoteRunBranchNames(branches, "kt-", remoteNamesByBranch = remoteNames),
        )
        assertEquals(
            "backup/old",
            bestMatchingRemoteRunBranchName(branches, "kt-456", mapOf("master" to "KT-456"), remoteNames),
        )
    }

    @Test
    fun filterWithoutMatchIsEmpty() {
        assertEquals(emptyList(), filterRemoteRunBranchNames(branches, "nothing"))
    }

    @Test
    fun bestMatchPrefersHighestScoreAndThenEarliestMatch() {
        val candidates = listOf("sellmair/fed/test-2", "rr/fed/test-2")

        assertEquals("rr/fed/test-2", bestMatchingRemoteRunBranchName(candidates, "fed"))
        assertEquals("sellmair/fed/test-2", bestMatchingRemoteRunBranchName(branches, "sfed"))
    }

    @Test
    fun pendingLaunchIsInProgressWhateverTheLatestBuild() {
        val remoteRun = TeamCityLaunchProgress("feature", "Preparing", isSafeMergeDryRun = false)
        val dryRun = remoteRun.copy(isSafeMergeDryRun = true)

        assertEquals(BranchRunIndicator.REMOTE_RUN_IN_PROGRESS, branchRunIndicator(null, null, remoteRun))
        assertEquals(BranchRunIndicator.DRY_RUN_IN_PROGRESS, branchRunIndicator(null, null, dryRun))
        assertEquals(
            BranchRunIndicator.DRY_RUN_IN_PROGRESS,
            branchRunIndicator(build(), status(BuildState.RUNNING, null), dryRun),
        )
    }

    @Test
    fun branchWithoutBuildOrStatusHasNoIndicator() {
        assertEquals(BranchRunIndicator.NONE, branchRunIndicator(null, null, pendingLaunch = null))
        assertEquals(BranchRunIndicator.NONE, branchRunIndicator(build(), null, pendingLaunch = null))
    }

    @Test
    fun buildsInProgressTellWhichKindOfRunTheyAre() {
        val safeMerge = build().copy(isSafeMerge = true)
        val indicatorsByBuild = mapOf(
            build() to BranchRunIndicator.REMOTE_RUN_IN_PROGRESS,
            build().copy(isAggregateTrigger = true) to BranchRunIndicator.REMOTE_RUN_IN_PROGRESS,
            safeMerge.copy(isSafeMergeDryRun = true) to BranchRunIndicator.DRY_RUN_IN_PROGRESS,
            safeMerge to BranchRunIndicator.SAFE_MERGE_IN_PROGRESS,
        )

        for ((build, indicator) in indicatorsByBuild) {
            assertEquals(indicator, branchRunIndicator(build, status(BuildState.QUEUED, null), null))
            assertEquals(indicator, branchRunIndicator(build, status(BuildState.RUNNING, true), null))
        }
    }

    @Test
    fun finishedBuildsAreSuccessOrFailure() {
        for (build in listOf(build(), build().copy(isSafeMerge = true))) {
            assertEquals(BranchRunIndicator.SUCCESS, branchRunIndicator(build, status(BuildState.FINISHED, true), null))
            assertEquals(BranchRunIndicator.FAILURE, branchRunIndicator(build, status(BuildState.FINISHED, false), null))
            assertEquals(BranchRunIndicator.FAILURE, branchRunIndicator(build, status(BuildState.FINISHED, null), null))
        }
    }

    @Test
    fun branchesStartCollapsedAndNewBranchesStayCollapsedAfterRefresh() = onEdt {
        val fixture = branchExpansionFixture()

        fixture.rebuild(listOf("master", "feature"))

        assertFalse(fixture.tree.isExpanded(fixture.branchPath("master")))
        assertFalse(fixture.tree.isExpanded(fixture.branchPath("feature")))

        fixture.tree.expandPath(fixture.branchPath("feature"))
        fixture.rebuild(listOf("master", "feature", "new"))

        assertFalse(fixture.tree.isExpanded(fixture.branchPath("master")))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertFalse(fixture.tree.isExpanded(fixture.branchPath("new")))
    }

    @Test
    fun branchExpansionSurvivesFilteringAndClearingTheFilter() = onEdt {
        val fixture = branchExpansionFixture()
        fixture.rebuild(listOf("master", "feature"))
        fixture.tree.expandPath(fixture.branchPath("feature"))

        fixture.rebuild(listOf("master"))
        assertTrue(fixture.expansionState.isExpanded("feature"))

        fixture.rebuild(listOf("master", "feature"))

        assertTrue(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertFalse(fixture.tree.isExpanded(fixture.branchPath("master")))
    }

    @Test
    fun nestedExpansionDoesNotReopenCollapsedBranchAfterRebuild() = onEdt {
        val fixture = branchExpansionFixture()
        fixture.rebuild(listOf("feature"))
        fixture.tree.expandPath(fixture.branchPath("feature"))
        fixture.tree.expandPath(fixture.buildPath("feature"))
        fixture.tree.collapsePath(fixture.branchPath("feature"))

        fixture.rebuild(listOf("feature"), restoreNestedPathsFor = setOf("feature"))

        assertFalse(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertFalse(fixture.tree.isExpanded(fixture.buildPath("feature")))
    }

    @Test
    fun toolbarOperationsAffectDisplayedBranchesAndSurviveRebuilds() = onEdt {
        val fixture = branchExpansionFixture()
        val allBranchNames = listOf("master", "feature", "hidden")
        fixture.rebuild(allBranchNames)
        fixture.tree.expandPath(fixture.branchPath("hidden"))

        fixture.expansionState.expandBranches(fixture.branchPaths(listOf("master", "feature")))

        assertTrue(fixture.tree.isExpanded(fixture.branchPath("master")))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertFalse(fixture.tree.isExpanded(fixture.buildPath("master")))
        assertFalse(fixture.tree.isExpanded(fixture.buildPath("feature")))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("hidden")))

        fixture.rebuild(listOf("master", "feature"))
        fixture.expansionState.collapseBranches(fixture.branchPaths(listOf("master", "feature")))

        assertFalse(fixture.tree.isExpanded(fixture.branchPath("master")))
        assertFalse(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertTrue(fixture.expansionState.isExpanded("hidden"))

        fixture.rebuild(allBranchNames)

        assertFalse(fixture.tree.isExpanded(fixture.branchPath("master")))
        assertFalse(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("hidden")))

        fixture.expansionState.expandBranches(fixture.branchPaths(listOf("master", "feature")))
        fixture.rebuild(allBranchNames)

        assertTrue(fixture.tree.isExpanded(fixture.branchPath("master")))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("feature")))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("hidden")))
        assertFalse(fixture.tree.isExpanded(fixture.buildPath("master")))
        assertFalse(fixture.tree.isExpanded(fixture.buildPath("feature")))
    }

    @Test
    fun toolbarOperationsAreSafeWhenNoBranchesAreDisplayed() = onEdt {
        val fixture = branchExpansionFixture()
        fixture.rebuild(listOf("hidden"))
        fixture.tree.expandPath(fixture.branchPath("hidden"))
        fixture.rebuild(emptyList())

        fixture.expansionState.expandBranches(fixture.branchPaths(emptyList()))
        fixture.expansionState.collapseBranches(fixture.branchPaths(emptyList()))

        assertTrue(fixture.expansionState.isExpanded("hidden"))
        fixture.rebuild(listOf("hidden"))
        assertTrue(fixture.tree.isExpanded(fixture.branchPath("hidden")))
    }

    @Test
    fun groupsStartExpandedAndCollapsedGroupsStayCollapsedAfterRebuild() = onEdt {
        val fixture = groupExpansionFixture()
        fixture.rebuild()

        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.READY_TO_MERGE))
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.MERGED))
        assertFalse(fixture.isExpanded("merged"))

        fixture.tree.expandPath(fixture.path("merged"))
        fixture.tree.collapsePath(fixture.path(RemoteRunBranchGroup.MERGED))
        fixture.rebuild()

        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.READY_TO_MERGE))
        assertFalse(fixture.isExpanded(RemoteRunBranchGroup.MERGED))

        fixture.tree.expandPath(fixture.path(RemoteRunBranchGroup.MERGED))

        assertTrue(fixture.isExpanded("merged"))
        fixture.rebuild()
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.MERGED))
    }

    @Test
    fun collapsedGroupsAreShownOnlyTemporarilyWhileFiltering() = onEdt {
        val fixture = groupExpansionFixture()
        fixture.rebuild()
        fixture.tree.collapsePath(fixture.path(RemoteRunBranchGroup.MERGED))

        fixture.rebuild(showAllGroups = true)
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.READY_TO_MERGE))
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.MERGED))

        /* Collapsing a group while all of them are shown is not remembered. */
        fixture.tree.collapsePath(fixture.path(RemoteRunBranchGroup.READY_TO_MERGE))
        fixture.rebuild()
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.READY_TO_MERGE))
        assertFalse(fixture.isExpanded(RemoteRunBranchGroup.MERGED))
    }

    @Test
    fun toolbarOperationsExpandGroupsButDoNotCollapseOrReopenThem() = onEdt {
        val fixture = groupExpansionFixture()
        fixture.rebuild()
        fixture.tree.collapsePath(fixture.path(RemoteRunBranchGroup.MERGED))

        fixture.expansionState.expandBranches(fixture.branchPaths())
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.MERGED))
        assertTrue(fixture.isExpanded("merged"))
        fixture.rebuild()
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.MERGED))

        fixture.tree.collapsePath(fixture.path(RemoteRunBranchGroup.MERGED))
        fixture.expansionState.collapseBranches(fixture.branchPaths())
        assertTrue(fixture.isExpanded(RemoteRunBranchGroup.READY_TO_MERGE))
        assertFalse(fixture.isExpanded("approved"))
        assertFalse(fixture.isExpanded(RemoteRunBranchGroup.MERGED))

        fixture.rebuild()
        assertFalse(fixture.isExpanded(RemoteRunBranchGroup.MERGED))
        fixture.tree.expandPath(fixture.path(RemoteRunBranchGroup.MERGED))
        assertFalse(fixture.isExpanded("merged"))
    }

    @Test
    fun mergePrefersRememberedBuildsOverFetchedDuplicates() {
        val remembered = listOf(build())
        val fetched = listOf(
            build().copy(launchTimestamp = 99),
            build().copy(buildId = "2", branchName = "feature", launchTimestamp = 5),
        )

        assertEquals(
            listOf(build(), build().copy(buildId = "2", branchName = "feature", launchTimestamp = 5)),
            mergeRememberedAndFetchedBuilds(remembered, fetched),
        )
    }

    @Test
    fun mergeWithoutRememberedBuildsShowsEveryFetchedBuild() {
        val fetched = listOf(build(), build().copy(buildId = "2"))

        assertEquals(fetched, mergeRememberedAndFetchedBuilds(remembered = emptyList(), fetched = fetched))
    }

    @Test
    fun contextMenuPathCoversTheEntireRow() {
        val (tree, branchPath, _, _) = treeWithNestedRows()
        val rowBounds = requireNotNull(tree.getPathBounds(branchPath))
        val rowY = rowBounds.y + rowBounds.height / 2

        assertEquals(branchPath, treePathForContextMenuAt(tree, rowBounds.x + rowBounds.width / 2, rowY))
        assertEquals(branchPath, treePathForContextMenuAt(tree, 0, rowY))
        assertEquals(branchPath, treePathForContextMenuAt(tree, tree.width - 1, rowY))
    }

    @Test
    fun contextMenuPathUsesTheNestedRowUnderThePointer() {
        val (tree, _, buildPath, _) = treeWithNestedRows()
        val rowBounds = requireNotNull(tree.getPathBounds(buildPath))
        val rowY = rowBounds.y + rowBounds.height / 2

        assertEquals(buildPath, treePathForContextMenuAt(tree, tree.width - 1, rowY))
    }

    @Test
    fun contextMenuPathRejectsPointsOutsideTheTreeRows() {
        val (tree, branchPath, _, lastBranchPath) = treeWithNestedRows()
        val rowBounds = requireNotNull(tree.getPathBounds(branchPath))
        val rowY = rowBounds.y + rowBounds.height / 2
        val lastRowBounds = requireNotNull(tree.getPathBounds(lastBranchPath))

        assertNull(treePathForContextMenuAt(tree, -1, rowY))
        assertNull(treePathForContextMenuAt(tree, tree.width, rowY))
        assertNull(treePathForContextMenuAt(tree, tree.width - 1, lastRowBounds.y + lastRowBounds.height))
    }

    private fun treeWithNestedRows(): TreeFixture {
        val root = DefaultMutableTreeNode("root")
        val branch = DefaultMutableTreeNode("branch")
        val build = DefaultMutableTreeNode("build")
        val lastBranch = DefaultMutableTreeNode("last branch")
        root.add(branch)
        branch.add(build)
        root.add(lastBranch)

        val tree = JTree(root)
        val rootPath = TreePath(root.path)
        val branchPath = TreePath(branch.path)
        val buildPath = TreePath(build.path)
        val lastBranchPath = TreePath(lastBranch.path)
        tree.isRootVisible = false
        tree.rowHeight = 24
        tree.expandPath(rootPath)
        tree.expandPath(branchPath)
        tree.setSize(300, 120)

        return TreeFixture(tree, branchPath, buildPath, lastBranchPath)
    }

    private fun branchExpansionFixture(): BranchExpansionFixture = BranchExpansionFixture()

    private class BranchExpansionFixture {
        val tree: JTree
        val expansionState: RemoteRunBranchExpansionState
        private val model: DefaultTreeModel

        init {
            val root = DefaultMutableTreeNode("root")
            model = DefaultTreeModel(root)
            tree = JTree(model).apply { isRootVisible = false }
            expansionState = RemoteRunBranchExpansionState(tree) { path ->
                (path.lastPathComponent as? TestBranchNode)?.branchName
            }
        }

        fun rebuild(branchNames: List<String>, restoreNestedPathsFor: Set<String> = emptySet()) {
            expansionState.restoreAfterRebuild {
                val root = DefaultMutableTreeNode("root")
                val branches = branchNames.map { branchName ->
                    val branch = TestBranchNode(branchName)
                    val build = DefaultMutableTreeNode("build")
                    build.add(DefaultMutableTreeNode("test class"))
                    branch.add(build)
                    root.add(branch)
                    branch to build
                }
                model.setRoot(root)
                tree.expandPath(TreePath(root.path))

                branches.map { (branch, build) ->
                    RemoteRunBranchTreePaths(
                        branchName = branch.branchName,
                        branchPath = TreePath(branch.path),
                        nestedPaths = if (branch.branchName in restoreNestedPathsFor) {
                            listOf(TreePath(build.path))
                        } else {
                            emptyList()
                        },
                    )
                }
            }
        }

        fun branchPath(branchName: String): TreePath {
            val root = model.root as DefaultMutableTreeNode
            val branch = root.children().toList().filterIsInstance<TestBranchNode>()
                .first { node -> node.branchName == branchName }
            return TreePath(branch.path)
        }

        fun branchPaths(branchNames: List<String>): List<RemoteRunBranchTreePaths> =
            branchNames.map { branchName ->
                RemoteRunBranchTreePaths(
                    branchName = branchName,
                    branchPath = branchPath(branchName),
                )
            }

        fun buildPath(branchName: String): TreePath {
            val branch = branchPath(branchName).lastPathComponent as TestBranchNode
            val build = branch.children().toList().first() as DefaultMutableTreeNode
            return TreePath(build.path)
        }
    }

    private class TestBranchNode(val branchName: String) : DefaultMutableTreeNode(branchName) {
        override fun isLeaf(): Boolean = false
    }

    private fun groupExpansionFixture(): GroupExpansionFixture = GroupExpansionFixture()

    /**
     * A tree with two groups of one branch each; the user objects of the nodes are the groups and the branch names.
     */
    private class GroupExpansionFixture {
        private val branchNamesByGroup = mapOf(
            RemoteRunBranchGroup.READY_TO_MERGE to "approved",
            RemoteRunBranchGroup.MERGED to "merged",
        )
        private val model = DefaultTreeModel(DefaultMutableTreeNode())
        val tree: JTree = JTree(model).apply { isRootVisible = false }
        val expansionState = RemoteRunBranchExpansionState(
            tree,
            groupForPath = { path -> userObject(path) as? RemoteRunBranchGroup },
            branchNameForPath = { path -> userObject(path) as? String },
        )

        fun rebuild(showAllGroups: Boolean = false) {
            expansionState.restoreAfterRebuild(showAllGroups) {
                val root = DefaultMutableTreeNode()
                branchNamesByGroup.forEach { (group, branchName) ->
                    val branch = DefaultMutableTreeNode(branchName).apply { add(DefaultMutableTreeNode(1)) }
                    root.add(DefaultMutableTreeNode(group).apply { add(branch) })
                }
                model.setRoot(root)
                tree.expandPath(TreePath(root.path))
                branchPaths()
            }
        }

        fun branchPaths(): List<RemoteRunBranchTreePaths> =
            branchNamesByGroup.values.map { branchName -> RemoteRunBranchTreePaths(branchName, path(branchName)) }

        fun path(userObject: Any): TreePath {
            val root = model.root as DefaultMutableTreeNode
            val node = root.depthFirstEnumeration().toList().filterIsInstance<DefaultMutableTreeNode>()
                .first { node -> node.userObject == userObject }
            return TreePath(node.path)
        }

        fun isExpanded(userObject: Any): Boolean = tree.isExpanded(path(userObject))

        private fun userObject(path: TreePath): Any? = (path.lastPathComponent as DefaultMutableTreeNode).userObject
    }

    private fun onEdt(action: () -> Unit) {
        SwingUtilities.invokeAndWait { action() }
    }

    private fun mouseMovedTo(component: JComponent, x: Int): MouseEvent =
        MouseEvent(component, MouseEvent.MOUSE_MOVED, 0, 0, x, 1, 0, false)

    private data class TreeFixture(
        val tree: JTree,
        val branchPath: TreePath,
        val buildPath: TreePath,
        val lastBranchPath: TreePath,
    )

    private fun build() =
        RememberedTeamCityBuild(
            buildId = "1",
            webUrl = "https://buildserver.example/build/1",
            branchName = "master",
            launchTimestamp = 1,
        )

    private fun status(state: BuildState, isSuccessful: Boolean?) =
        TeamCityBuildStatus(
            state = state,
            isSuccessful = isSuccessful,
            statusText = null,
            webUrl = "https://buildserver.example/build/1",
            branchName = null,
            buildTypeId = null,
            buildTypeName = null,
        )
}
