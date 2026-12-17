@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.vcs.LocalFilePath
import com.intellij.openapi.vcs.FileStatus
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.SimpleContentRevision
import com.intellij.openapi.vcs.changes.ui.ChangesGroupingSupport
import com.intellij.openapi.vcs.changes.ui.SimpleAsyncChangesBrowser
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.FileColorManager
import com.intellij.util.ui.JBUI
import com.intellij.vcs.git.actions.GitSingleRefActions
import git4idea.actions.branch.GitBranchActionsDataKeys
import org.jetbrains.kotlin.test.helper.vcs.CollapsedChangesGroup
import java.awt.Point

class VcsScreenshots : ScreenshotTestCase() {
    private val repository = KotlinRepositoryFixture()

    override fun tearDown() {
        try {
            repository.delete(project)
        } finally {
            super.tearDown()
        }
    }

    fun testGroupedChanges() {
        val renderer = createRenderer()
        FileColorManager.getInstance(project).isEnabled = false // The files are not in the project
        val browser = SimpleAsyncChangesBrowser(project, false, false)
        val viewer = browser.viewer
        viewer.groupingSupport.setGroupingKeysOrSkip(setOf(ChangesGroupingSupport.DIRECTORY_GROUPING) + CollapsedChangesGroup.entries.map { it.groupingKey })
        browser.setChangesToDisplay(CHANGED_FILES.map(::change))
        PlatformTestUtil.waitWithEventsDispatching("No changes", { viewer.rowCount > 3 }, 10)

        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(ChangesGroupingSupport.KEY, viewer.groupingSupport)
            .build()
        val group = ActionManager.getInstance().getAction("ChangesView.GroupBy") as ActionGroup
        renderer.render(browser, 760, 300, "grouped_changes") {
            createPopupMenus(group, context, Point(520, 36))
        }
        browser.shutdown()
    }

    fun testGreenMaster() {
        val gitRepository = repository.create(project, testRootDisposable, listOf("fir/smartcast-stability"), "fir/smartcast-stability")
        val renderer = createRenderer()
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(GitBranchActionsDataKeys.AFFECTED_REPOSITORIES, listOf(gitRepository))
            .add(GitBranchActionsDataKeys.SELECTED_REPOSITORY, gitRepository)
            .add(GitSingleRefActions.SELECTED_REF_DATA_KEY, gitRepository.branches.findLocalBranch("master")!!)
            .build()
        renderer.render(JBUI.Panels.simplePanel(), 490, 462, "green_master_actions") {
            createPopupMenus(GitSingleRefActions.getSingleRefActionGroup(), context, Point(20, 20))
        }
    }

    private fun change(path: String): Change {
        val filePath = LocalFilePath("/kotlin/$path", false)
        return Change(SimpleContentRevision("", filePath, "1"), SimpleContentRevision("\n", filePath, "2"), FileStatus.MODIFIED)
    }

    private companion object {
        val CHANGED_FILES = listOf(
            "compiler/fir/resolve/src/org/jetbrains/kotlin/fir/resolve/SmartCastStability.kt",
            "compiler/fir/semantics/src/org/jetbrains/kotlin/fir/flow/LoopReassignments.kt",
            "compiler/testData/diagnostics/tests/smartCasts/loopReassignment.fir.txt",
            "compiler/testData/diagnostics/tests/smartCasts/loopReassignment.kt",
            "compiler/testData/diagnostics/tests/smartCasts/nestedLoops.fir.txt",
            "compiler/testData/diagnostics/tests/smartCasts/nestedLoops.kt",
            "compiler/fir/analysis-tests/tests-gen/runners/PhasedJvmDiagnosticLightTreeTestGenerated.java",
            "compiler/fir/analysis-tests/tests-gen/runners/PhasedJvmDiagnosticPsiTestGenerated.java",
        )
    }
}
