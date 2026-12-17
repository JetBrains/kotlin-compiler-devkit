package org.jetbrains.kotlin.test.helper.codeinsight

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.SeparatorPlacement
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.util.elementType
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration
import org.jetbrains.kotlin.test.helper.lang.MULTIFILE_FILE_LINE
import org.jetbrains.kotlin.test.helper.lang.MULTIFILE_MODULE_LINE
import org.jetbrains.kotlin.test.helper.lang.MultifileTestDataEntry

/**
 * Multifile test data file describes several files in a single `.test` data file,
 * where files are separated by `// FILE: filename` directive.
 */
internal class MultifileTestDataLineMarkerProvider: LineMarkerProvider, DumbAware {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        // Line markers have to be registered for leaf elements, so the separator belongs to the token of the header
        if (element.elementType != MULTIFILE_MODULE_LINE && element.elementType != MULTIFILE_FILE_LINE) return null
        val header = element.parent
        val entry = header?.parent as? MultifileTestDataEntry ?: return null
        if (header != (entry.moduleHeader ?: entry.fileHeader)) return null
        if (!TestDataPathsConfiguration.getInstance(entry.project).multifilePartsSeparator) return null

        val globalScheme = EditorColorsManager.getInstance().globalScheme
        return LineMarkerInfo(element, element.textRange).apply {
            separatorPlacement = SeparatorPlacement.TOP
            separatorColor = globalScheme.getColor(CodeInsightColors.METHOD_SEPARATORS_COLOR)
        }
    }
}
