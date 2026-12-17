package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.kotlin.test.helper.codeowners.CodeOwnersStatusBarWidget
import java.awt.BorderLayout
import java.awt.Point
import java.io.File
import javax.swing.JPanel

class CodeOwnersScreenshots : ScreenshotTestCase() {
    /** Of its own, since the files are in the directory of the project. */
    private val projectDescriptor = LightProjectDescriptor()

    private val scope = CoroutineScope(SupervisorJob())

    override fun getProjectDescriptor(): LightProjectDescriptor = projectDescriptor

    override fun tearDown() {
        val directories = listOf("compiler", ".space").map { File(project.basePath!!, it) }
        try {
            scope.cancel()
            FileEditorManager.getInstance(project).openFiles.forEach(FileEditorManager.getInstance(project)::closeFile)
            super.tearDown()
        } finally {
            directories.forEach(FileUtil::delete)
        }
    }

    fun testCodeOwnersWidget() {
        addProjectFile(".space/CODEOWNERS", CODE_OWNERS)
        val file = addProjectFile("compiler/ir/ir.tree/tree-generator/Main.kt", "fun main() {}\n")
        val renderer = createRenderer()
        FileEditorManager.getInstance(project).openFile(file, true)
        val widget = CodeOwnersStatusBarWidget(project, scope)
        Disposer.register(testRootDisposable, widget)
        widget.updateInTests(true)

        val statusBar = JPanel(BorderLayout()).apply {
            background = JBUI.CurrentTheme.StatusBar.BACKGROUND
            add(widget.component, BorderLayout.EAST)
        }
        val panel = JPanel(BorderLayout()).apply {
            background = JBUI.CurrentTheme.StatusBar.BACKGROUND
            border = JBUI.Borders.empty(0, 8, 4, 16)
            add(statusBar, BorderLayout.SOUTH)
        }
        renderer.render(panel, WIDTH, HEIGHT, "code_owners_widget") {
            val popup = widget.createPopup(SimpleDataContext.getProjectContext(project))!!
            Disposer.register(testRootDisposable, popup)
            /* The items of a list are only laid out, and thus painted, if the list has a peer. */
            popup.content.addNotify()
            val size = popup.content.preferredSize
            val y = HEIGHT - statusBar.height - size.height - 12
            listOf(ScreenshotPopup(popup.content, Point(WIDTH - size.width - 16, y)))
        }
    }

    private fun addProjectFile(path: String, text: String): VirtualFile = WriteAction.computeAndWait<VirtualFile, RuntimeException> {
        val directory = VfsUtil.createDirectoryIfMissing("${project.basePath}/${path.substringBeforeLast('/')}")!!
        directory.createChildData(this, path.substringAfterLast('/')).apply { setBinaryContent(text.toByteArray()) }
    }

    private companion object {
        const val WIDTH = 460
        const val HEIGHT = 190

        val CODE_OWNERS = """
            # USER_OWNER: jane.doe@example.com janedoe
            * "Kotlin"
            /compiler/ir/ir.tree/tree-generator "Kotlin Common Backend" jane.doe@example.com
        """.trimIndent()
    }
}
