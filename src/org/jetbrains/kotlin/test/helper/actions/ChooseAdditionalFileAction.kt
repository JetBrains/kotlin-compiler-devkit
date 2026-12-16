package org.jetbrains.kotlin.test.helper.actions

import com.intellij.designer.actions.AbstractComboBoxAction
import com.intellij.diff.actions.CompareFilesAction
import com.intellij.diff.chains.DiffRequestChain
import com.intellij.filename.UniqueNameBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.util.minimumWidth
import com.intellij.util.ui.JBUI
import org.jetbrains.kotlin.test.helper.simpleNameUntilFirstDot
import org.jetbrains.kotlin.test.helper.state.PreviewEditorState
import org.jetbrains.kotlin.test.helper.ui.TestDataEditor
import java.io.File
import javax.swing.JComponent

/**
 * The combo box in the header of the split that shows which related file is open there and switches to another one.
 */
class ChooseAdditionalFileAction(
    private val testDataEditor: TestDataEditor,
    private val previewEditorState: PreviewEditorState
) : AbstractComboBoxAction<VirtualFile>(), DumbAware {
    /**
     * If two or more files have the same name, we want to display the parts of their full paths that differ.
     * This is the same thing that IDEA does for tab titles when two files with the same names are opened.
     */
    private var uniqueNameBuilder = createUniqueNameBuilder()

    /** Opens the split. It's shown in place of the split's header while the split is closed. */
    val openAction: AnAction = OpenRelatedFileAction()
    val diffAction: AnAction = ShowDiffAction()
    val closeAction: AnAction = CloseRelatedFileAction()

    init {
        updateBoxList()
    }

    override fun createComboBoxButton(presentation: Presentation): ComboBoxButton {
        val comboBoxButton = super.createComboBoxButton(presentation)
        @Suppress("DEPRECATION")
        comboBoxButton.minimumWidth = JBUI.scale(50)
        return comboBoxButton
    }

    override fun update(item: VirtualFile?, presentation: Presentation, popup: Boolean) {
        presentation.text = item?.let(::getVariantName)
    }

    /**
     * The part of the name that tells [file] from the other files of the same test, e.g. `.ll.kt` for `foo.ll.kt`.
     */
    fun getVariantName(file: VirtualFile): String {
        val mainFile = testDataEditor.baseEditor.file ?: return file.name
        if (file.parent == mainFile.parent) {
            return file.name.removePrefix(mainFile.simpleNameUntilFirstDot).ifEmpty { file.name }
        }
        return uniqueNameBuilder?.getShortPath(file) ?: file.name
    }

    override fun selectionChanged(item: VirtualFile): Boolean {
        testDataEditor.openRelatedFile(item)
        return true
    }

    private fun createUniqueNameBuilder(): UniqueNameBuilder<VirtualFile>? {
        val project = testDataEditor.editor.project ?: return null
        val builder = UniqueNameBuilder<VirtualFile>(project.basePath, File.separator)
        for (file in previewEditorState.previewEditors.mapNotNull { it.file }) {
            builder.addPath(file, file.path)
        }
        return builder
    }

    fun updateBoxList() {
        uniqueNameBuilder = createUniqueNameBuilder()
        setItems(previewEditorState.previewEditors.mapNotNull { it.file }, previewEditorState.currentPreview?.file)
    }

    private inner class OpenRelatedFileAction : ComboBoxAction(), DumbAware {
        init {
            templatePresentation.description = "Open a related file in a split"
        }

        override fun update(e: AnActionEvent) {
            val relatedFilesCount = previewEditorState.previewEditors.size
            e.presentation.text = "Related Files ($relatedFilesCount)"
            e.presentation.isEnabledAndVisible = relatedFilesCount > 0 && previewEditorState.currentPreview == null
        }

        override fun createPopupActionGroup(button: JComponent, context: DataContext): DefaultActionGroup {
            val group = DefaultActionGroup()
            for (file in previewEditorState.previewEditors.mapNotNull { it.file }) {
                group.add(object : AnAction(getVariantName(file)), DumbAware {
                    override fun actionPerformed(e: AnActionEvent) {
                        testDataEditor.openRelatedFile(file)
                    }
                })
            }
            return group
        }

        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    }

    private inner class CloseRelatedFileAction : AnAction(
        "Close Split",
        "Close the related file",
        AllIcons.Actions.Close
    ), DumbAware {
        override fun actionPerformed(e: AnActionEvent) {
            testDataEditor.closeRelatedFile()
        }
    }

    private inner class ShowDiffAction : AnAction(
        "Show Diff",
        "Show diff between base and additional files",
        AllIcons.Actions.Diff
    ), DumbAware {
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = previewEditorState.currentPreview?.file != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val delegateAction = object : CompareFilesAction() {
                override fun getDiffRequestChain(e: AnActionEvent): DiffRequestChain? {
                    val originalFile = testDataEditor.file ?: return null
                    val secondFile = previewEditorState.currentPreview?.file ?: return null
                    return createMutableChainFromFiles(
                        e.project,
                        originalFile,
                        secondFile,
                        null
                    )
                }
            }
            delegateAction.actionPerformed(e)
        }

        override fun getActionUpdateThread(): ActionUpdateThread {
            return ActionUpdateThread.BGT
        }
    }
}
