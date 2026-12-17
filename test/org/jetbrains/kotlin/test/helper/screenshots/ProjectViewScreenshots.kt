package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.ide.projectView.ViewSettings
import com.intellij.ide.projectView.impl.ProjectViewTree
import com.intellij.ide.projectView.impl.nodes.PsiDirectoryNode
import com.intellij.ide.util.treeView.AbstractTreeNode
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionGroupWrapper
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.registry.Registry
import com.intellij.projectView.TestProjectTreeStructure
import com.intellij.psi.PsiManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import com.intellij.util.ui.tree.TreeUtil
import org.jetbrains.kotlin.test.helper.projectView.TEST_DATA_NESTING_REGISTRY_KEY
import java.awt.Point

class ProjectViewScreenshots : ScreenshotTestCase() {
    override fun setUp() {
        super.setUp()
        configureTestData()
        configureGradle()
        for (name in listOf("loops", "safeCall", "when")) {
            for (extension in listOf("kt", "fir.ir.txt", "fir.txt")) addFile("testData/smartcasts/$name.$extension", "")
        }
    }

    fun testRunTests() = renderMenu("context_menu", "Run Specific Tests")
    fun testCreateReproducer() = renderMenu("create-reproducer", "Run All Tests", "Create Reproducer Commit")
    fun testManageTestData() = renderMenu("manage_test_data", "Manage Test Data")

    fun testNestedVariants() {
        Registry.get(TEST_DATA_NESTING_REGISTRY_KEY).setValue(true, testRootDisposable)
        val renderer = createRenderer()
        val tree = createTree()
        renderer.render(ScrollPaneFactory.createScrollPane(tree, true), 420, 280, "nested_test_data")
    }

    private fun renderMenu(name: String, vararg selectedPath: String) {
        val renderer = createRenderer()
        val tree = createTree()
        val file = myFixture.tempDirFixture.getFile("testData/smartcasts/loops.kt")!!
        select(tree, file.name)
        val actionManager = ActionManager.getInstance()
        val group = DefaultActionGroup(
            actionManager.getAction("TestDataRunAllTestsSpecificGroup"),
            actionManager.getAction("TestDataRunAllTestsGroup"),
            VisibleActionGroup(actionManager.getAction("TestDataManagerGroup") as ActionGroup),
            actionManager.getAction("DeleteTestDataAction"),
        )
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.VIRTUAL_FILE, file)
            .add(CommonDataKeys.VIRTUAL_FILE_ARRAY, arrayOf(file))
            .build()
        renderer.render(ScrollPaneFactory.createScrollPane(tree, true), 760, 320, name) {
            val row = tree.getPathBounds(tree.selectionPath)!!
            createPopupMenus(group, context, Point(150, row.y + row.height / 2), *selectedPath)
        }
    }

    private fun createTree(): ProjectViewTree {
        val structure = TestDataTreeStructure()
        val model = StructureTreeModel(structure, compareBy { it.toString() }, testRootDisposable)
        val tree = ProjectViewTree(AsyncTreeModel(model, testRootDisposable))
        PlatformTestUtil.expandAll(tree)
        return tree
    }

    private fun select(tree: ProjectViewTree, name: String) {
        tree.selectionPath = TreeUtil.treePathTraverser(tree).first { (TreeUtil.getLastUserObject(it) as? AbstractTreeNode<*>)?.name == name }
    }

    private inner class TestDataTreeStructure : TestProjectTreeStructure(project, testRootDisposable) {
        override fun createRoot(project: Project, settings: ViewSettings): AbstractTreeNode<*> {
            val directory = PsiManager.getInstance(project).findDirectory(myFixture.tempDirFixture.getFile("testData")!!)!!
            return PsiDirectoryNode(project, directory, settings)
        }
    }
}

/** The group is only visible in projects with the Gradle tasks of the Kotlin repository. */
private class VisibleActionGroup(group: ActionGroup) : ActionGroupWrapper(group) {
    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = true
    }
}
