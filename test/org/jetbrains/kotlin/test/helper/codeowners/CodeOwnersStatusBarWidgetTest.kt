package org.jetbrains.kotlin.test.helper.codeowners

import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.impl.status.TextPanel
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class CodeOwnersStatusBarWidgetTest : BasePlatformTestCase() {
    private val scope = CoroutineScope(SupervisorJob())
    private val createdFiles = mutableListOf<VirtualFile>()

    override fun tearDown() {
        try {
            scope.cancel()
            FileEditorManager.getInstance(project).openFiles.forEach(FileEditorManager.getInstance(project)::closeFile)
            WriteAction.runAndWait<RuntimeException> {
                createdFiles.filter { it.isValid }.forEach { it.delete(this) }
            }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testSingleOwner() {
        addCodeOwners()
        assertWidget("compiler/fir/Fir.kt", "Owner: Kotlin Frontend", "Owner: Kotlin Frontend. Click to show more")
    }

    fun testSeveralOwners() {
        addCodeOwners()
        assertWidget(
            "compiler/ir/Ir.kt",
            "Owners: Kotlin Common Backend +1",
            "Owners: Kotlin Common Backend, sergej.jaskiewicz. Click to show more",
        )
    }

    fun testNoOwner() {
        addCodeOwners()
        assertWidget(
            "compiler/fir/FirTestGenerated.java",
            "Owner: none",
            "This file has no owner, so no review is required. Click to show more",
        )
    }

    fun testHiddenWithoutCodeOwners() {
        val widget = createWidget(addFile("compiler/fir/Fir.kt", ""))
        assertFalse(widget.component.isVisible)
        assertFalse(findFactory().isAvailable(project))
    }

    fun testHiddenOutsideOfTheProjectDirectory() {
        addCodeOwners()
        assertTrue(findFactory().isAvailable(project))
        val widget = createWidget(myFixture.addFileToProject("Other.kt", "").virtualFile)
        assertFalse(widget.component.isVisible)
    }

    fun testUnsavedChangesOfCodeOwners() {
        val codeOwners = addCodeOwners()
        val widget = createWidget(addFile("compiler/fir/Fir.kt", ""))
        assertEquals("Owner: Kotlin Frontend", widget.text)

        val document = FileDocumentManager.getInstance().getDocument(codeOwners)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(document.textLength, "\n/compiler/ \"Kotlin Compiler\"")
        }
        widget.updateInTests(true)
        assertEquals("Owner: Kotlin Compiler", widget.text)
        FileDocumentManager.getInstance().saveDocument(document)
    }

    fun testActions() {
        val codeOwners = addCodeOwners()
        val ownership = findCodeOwnership(project, addFile("compiler/ir/Ir.kt", ""))!!
        val actions = (createCodeOwnersActions(project, ownership) as DefaultActionGroup).childActionsOrStubs
        assertEquals(
            listOf("Kotlin Common Backend", "sergej.jaskiewicz (broadwaylamb)", "Rule", "/compiler/ir/"),
            actions.map { if (it is Separator) it.text else it.templatePresentation.text },
        )

        val goToRule = actions.last()
        ActionUtil.performAction(goToRule, TestActionEvent.createTestEvent(goToRule))
        val editor = FileEditorManager.getInstance(project).selectedTextEditor!!
        assertEquals(codeOwners, editor.virtualFile)
        val line = editor.caretModel.logicalPosition.line
        assertEquals(CODE_OWNERS.lines().indexOfFirst { it.startsWith("/compiler/ir/") }, line)
    }

    private fun assertWidget(path: String, text: String, tooltip: String) {
        val widget = createWidget(addFile(path, ""))
        assertTrue(widget.component.isVisible)
        assertEquals(text, widget.text)
        assertEquals(tooltip, widget.component.toolTipText)
    }

    private val CodeOwnersStatusBarWidget.text: String? get() = (component as TextPanel).text

    private fun createWidget(openedFile: VirtualFile): CodeOwnersStatusBarWidget {
        FileEditorManager.getInstance(project).openFile(openedFile, true)
        val widget = CodeOwnersStatusBarWidget(project, scope)
        Disposer.register(testRootDisposable, widget)
        widget.updateInTests(true)
        return widget
    }

    private fun findFactory(): StatusBarWidgetFactory =
        StatusBarWidgetFactory.EP_NAME.findExtensionOrFail(CodeOwnersStatusBarWidgetFactory::class.java)

    private fun addCodeOwners(): VirtualFile = addFile(CODE_OWNERS_PATH, CODE_OWNERS)

    private fun addFile(path: String, contents: String): VirtualFile = WriteAction.computeAndWait<VirtualFile, RuntimeException> {
        /* The directory of the project may have been deleted after the previous test. */
        val directory = VfsUtil.createDirectoryIfMissing("${project.basePath}/${path.substringBeforeLast('/')}")!!
        val file = directory.createChildData(this, path.substringAfterLast('/'))
        file.setBinaryContent(contents.toByteArray())
        createdFiles += file
        file
    }

    private companion object {
        val CODE_OWNERS = """
            # USER_OWNER: sergej.jaskiewicz@jetbrains.com broadwaylamb
            * "Kotlin"
            /compiler/fir/ "Kotlin Frontend"
            /compiler/ir/ "Kotlin Common Backend" sergej.jaskiewicz@jetbrains.com
            # NO_OWNER: *Generated.java
            *Generated.java
        """.trimIndent()
    }
}
