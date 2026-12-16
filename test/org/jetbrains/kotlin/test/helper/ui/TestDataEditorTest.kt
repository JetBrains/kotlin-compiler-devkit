package org.jetbrains.kotlin.test.helper.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.JBSplitter
import com.intellij.util.ui.UIUtil
import org.jetbrains.kotlin.test.helper.state.PreviewEditorState

private const val EDITOR_NAME = "Test Data Editor Test"
private const val LAST_USED_PREVIEW_KEY = EDITOR_NAME + "LastUsedPreview"

class TestDataEditorTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            PropertiesComponent.getInstance().unsetValue(LAST_USED_PREVIEW_KEY)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testLastUsedKindSurvivesOpeningTestWithoutIt() {
        val foo = addFile("foo.kt")
        val fooLl = addFile("foo.ll.kt")
        val bar = addFile("bar.kt")
        addFile("bar.fir.txt")
        val baz = addFile("baz.kt")
        addFile("baz.ll.kt")

        val fooEditor = openEditor(foo)
        assertFalse(fooEditor.isSplit())
        fooEditor.openRelatedFile(fooLl)
        assertTrue(fooEditor.isSplit())

        assertFalse(openEditor(bar).isSplit())
        assertTrue(openEditor(baz).isSplit())
    }

    fun testClosingSplitIsRemembered() {
        val foo = addFile("foo.kt")
        val fooLl = addFile("foo.ll.kt")

        val editor = openEditor(foo)
        editor.openRelatedFile(fooLl)
        editor.closeRelatedFile()

        assertFalse(editor.isSplit())
        assertFalse(openEditor(foo).isSplit())
    }

    fun testHeadersHaveTheSameHeight() {
        val foo = addFile("foo.kt")
        val fooLl = addFile("foo.ll.kt")
        val editor = openEditor(foo)
        editor.openRelatedFile(fooLl)

        val basePane = editor.splitter().firstComponent as EditorPane
        val relatedPane = editor.splitter().secondComponent as EditorPane
        assertTrue(basePane.header.isVisible)
        assertEquals(relatedPane.header.preferredSize.height, basePane.header.preferredSize.height)
    }

    fun testDeletingShownFileClosesPreview() {
        val foo = addFile("foo.kt")
        addFile("foo.fir.txt")
        val fooLl = addFile("foo.ll.kt")
        val state = createState(foo, ".ll.kt")
        assertEquals(fooLl, state.currentPreview?.file)

        runWriteAction { fooLl.delete(this) }
        state.updatePreviewEditors()

        assertNull(state.currentPreview)
        assertEquals(listOf("foo.fir.txt"), state.previewEditors.map { it.file.name })
    }

    fun testOpenedFileIsNotItsOwnPreview() {
        val foo = addFile("foo.kt")
        val fooLl = addFile("foo.ll.kt")
        addFile("foo.1.kt")

        assertNull(createState(foo, ".kt").currentPreview)
        assertNull(createState(fooLl, ".ll.kt").currentPreview)
    }

    private fun addFile(name: String): VirtualFile = myFixture.addFileToProject("testData/$name", "").virtualFile

    private fun createTextEditor(file: VirtualFile): TextEditor =
        TextEditorProvider.getInstance().createEditor(project, file) as TextEditor

    private fun createState(file: VirtualFile, extension: String): PreviewEditorState {
        val baseEditor = createTextEditor(file)
        Disposer.register(testRootDisposable, baseEditor)
        return PreviewEditorState(baseEditor, extension, testRootDisposable)
    }

    private fun openEditor(file: VirtualFile): TestDataEditor {
        val editor = TestDataEditor(createTextEditor(file), EDITOR_NAME)
        Disposer.register(testRootDisposable, editor)
        editor.component
        return editor
    }

    private fun TestDataEditor.splitter(): JBSplitter = UIUtil.findComponentOfType(component, JBSplitter::class.java)!!

    private fun TestDataEditor.isSplit(): Boolean = splitter().secondComponent.isVisible
}
