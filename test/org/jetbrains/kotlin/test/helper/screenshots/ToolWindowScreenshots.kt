@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.testframework.AbstractTestProxy
import com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties
import com.intellij.execution.testframework.sm.runner.SMTRunnerTreeStructure
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerTestTreeView
import com.intellij.execution.testframework.sm.runner.ui.TestTreeRenderer
import com.intellij.ide.actions.runAnything.RunAnythingCache
import com.intellij.ide.actions.runAnything.RunAnythingPopupUI
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.NioFiles
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import org.jetbrains.kotlin.test.helper.TestDataPathsConfigurable
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration
import org.jetbrains.plugins.gradle.service.execution.GradleExternalTaskConfigurationType
import kotlin.io.path.createDirectories
import kotlin.io.path.invariantSeparatorsPathString
import java.awt.Component
import java.awt.Point
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JTable
import javax.swing.table.TableCellRenderer

class ToolWindowScreenshots : ScreenshotTestCase() {
    fun testApplyDiffs() {
        val root = SMTestProxy.SMRootTestProxy()
        root.presentation = "Test Results"
        root.setTestsReporterAttached()
        root.setStarted()
        val suite = SMTestProxy("PhasedJvmDiagnosticLightTreeTestGenerated", true, null)
        root.addChild(suite)
        suite.setStarted()
        for ((name, isFailed) in listOf("testLoopReassignment" to true, "testNestedLoops" to true, "testSafeCall" to false, "testWhen" to false)) {
            val test = SMTestProxy("$name()", false, null)
            suite.addChild(test)
            test.setStarted()
            if (isFailed) {
                val path = "$rootPath/testData/${name.removePrefix("test").replaceFirstChar(Char::lowercase)}.fir.txt"
                test.setTestComparisonFailed("Actual data differs from file content", "", "actual", "// FIR_IDENTICAL", path, null, true)
            }
            test.setFinished()
        }
        suite.setFinished()
        root.setFinished()

        val renderer = createRenderer()
        val tree = SMTRunnerTestTreeView()
        tree.model = AsyncTreeModel(StructureTreeModel(SMTRunnerTreeStructure(project, root), testRootDisposable), testRootDisposable)
        PlatformTestUtil.expandAll(tree)
        TreeUtil.selectPath(tree, tree.getPathForRow(1))

        val configuration = GradleExternalTaskConfigurationType.getInstance().factory.createTemplateConfiguration(project)
        tree.cellRenderer = TestTreeRenderer(SMTRunnerConsoleProperties(configuration, "Gradle", DefaultRunExecutor.getRunExecutorInstance()))

        val actionManager = ActionManager.getInstance()
        val actions = listOf(
            "ApplyFileDiff",
            "org.jetbrains.kotlin.test.helper.actions.RemoveFirIdenticalAction",
            "org.jetbrains.kotlin.test.helper.actions.AddLatestLvDifference",
            "org.jetbrains.kotlin.test.helper.actions.RemoveLatestLvDifference",
        )
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(AbstractTestProxy.DATA_KEYS, arrayOf(suite))
            .build()
        renderer.render(ScrollPaneFactory.createScrollPane(tree, true), 620, 190, "apply_diffs") {
            val row = tree.getPathBounds(tree.selectionPath)!!
            createPopupMenus(DefaultActionGroup(actions.map(actionManager::getAction)), context, Point(260, row.y + row.height / 2), "Apply Diffs")
        }
    }

    fun testRunAnything() {
        val renderer = createRenderer()
        RunAnythingCache.getInstance(project).state.commands.add("testGlobally --tests org.jetbrains.kotlin.fir.SmartCastTest")
        val context = SimpleDataContext.getProjectContext(project)
        val popup = RunAnythingPopupUI(TestActionEvent.createTestEvent(context))
        UIUtil.findComponentOfType(popup, JBTextField::class.java)!!.text = "testGlobally"
        RunAnythingPopupUI::class.java.getDeclaredMethod("rebuildList").apply { isAccessible = true }.invoke(popup)
        val list = UIUtil.findComponentOfType(popup, JBList::class.java)!!
        PlatformTestUtil.waitWithEventsDispatching("No results", { list.model.size > 0 }, 10)
        renderer.render(popup, 670, 240, "test_globally")
    }

    fun testSettings() {
        val root = Files.createTempDirectory("screenshots-settings").toRealPath()
        Disposer.register(testRootDisposable) { NioFiles.deleteRecursively(root) }
        val configuration = TestDataPathsConfiguration.getInstance(project)
        configuration.testDataFiles = directories(root, "compiler/testData", "plugins/parcelize/parcelize-compiler/testData", "js/js.translator/testData")
        configuration.testDataDirectories = directories(root, "compiler/testData/cli")
        configuration.relatedFilesSearchPaths = mapOf(
            directories(root, "js/js.translator/testData/box").single() to arrayOf($$"js/js.tests/build/out/$TEST_DATA_FILE$*.js")
        )
        configuration.testTags = mapOf("FirPsi.*" to arrayOf("PSI"), "FirLightTree.*" to arrayOf("LT"))

        val renderer = createRenderer()
        val configurable = TestDataPathsConfigurable(project)
        val panel = configurable.createComponent()
        for (table in UIUtil.findComponentsOfType(panel, JBTable::class.java)) {
            table.visibleRowCount = 3
            for (column in table.columnModel.columns) {
                val renderer = column.cellRenderer ?: table.getDefaultRenderer(String::class.java)
                column.cellRenderer = PathRenderer(renderer, root)
            }
        }
        panel.border = JBUI.Borders.empty(10)
        renderer.render(panel, 900, 940, "settings")
        configurable.disposeUIResources()
    }

    private fun directories(root: Path, vararg paths: String): Array<String> =
        paths.map { root.resolve(it).createDirectories().invariantSeparatorsPathString }.toTypedArray()
}

/** Shows the paths as if [root] was a checkout of the Kotlin repository. */
private class PathRenderer(private val delegate: TableCellRenderer, private val root: Path) : TableCellRenderer {
    override fun getTableCellRendererComponent(table: JTable, value: Any?, selected: Boolean, focused: Boolean, row: Int, column: Int): Component {
        val text = value?.toString()?.replace(root.toString(), "/kotlin")?.replace('\\', '/')
        return delegate.getTableCellRendererComponent(table, text, selected, focused, row, column)
    }
}
