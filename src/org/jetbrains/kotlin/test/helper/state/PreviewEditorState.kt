package org.jetbrains.kotlin.test.helper.state

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.test.helper.allExtensions
import org.jetbrains.kotlin.test.helper.getRelatedTestFiles

class PreviewEditorState(
    private val baseEditor: TextEditor,
    currentPreviewExtension: String?,
    private val parent: Disposable,
) {
    /** The editors of the files related to the file of [baseEditor], without that file itself. */
    var previewEditors: List<FileEditor> = findPreviewEditors()
        private set

    /** The editor of the related file shown in the split, or `null` if the split is closed. */
    var currentPreview: FileEditor? =
        previewEditors
            .firstOrNull { it.file?.allExtensions == currentPreviewExtension }
            // `foo.1.kt` is related to `foo.kt` and has the same extensions, but it's not what the user chose.
            .takeIf { currentPreviewExtension != baseEditor.file?.allExtensions }
        private set

    fun choosePreview(file: VirtualFile) {
        currentPreview = previewEditors.firstOrNull { it.file == file } ?: return
    }

    fun closePreview() {
        currentPreview = null
    }

    fun updatePreviewEditors() {
        val chosenFile = currentPreview?.file
        previewEditors = findPreviewEditors()
        currentPreview = previewEditors.firstOrNull { it.file == chosenFile }
    }

    private fun findPreviewEditors(): List<FileEditor> {
        val baseFile = baseEditor.file ?: return emptyList()
        if (!baseFile.isValid) return emptyList()
        val project = baseEditor.editor.project ?: return emptyList()
        val relatedFiles = baseFile.getRelatedTestFiles(project).filter { it != baseFile }

        @Suppress("UselessCallOnNotNull")
        val currentByFile = previewEditors.orEmpty().associateBy { it.file }

        return relatedFiles.map { file ->
            currentByFile[file] ?: TextEditorProvider.getInstance().createEditor(project, file)
                .also {
                    Disposer.register(parent, it)
                }
        }
    }
}
