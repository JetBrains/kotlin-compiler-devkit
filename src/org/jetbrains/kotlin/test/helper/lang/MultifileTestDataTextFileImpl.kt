package org.jetbrains.kotlin.test.helper.lang

import com.intellij.openapi.fileTypes.FileType
import com.intellij.psi.FileViewProvider
import com.intellij.psi.HintedReferenceHost
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiPlainTextFile
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceService.Hints
import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.impl.source.resolve.reference.ReferenceProvidersRegistry
import com.intellij.psi.util.PsiTreeUtil

/**
 * Root PSI file for Kotlin multifile test data.
 *
 * Structure:
 * - optional [MultifileTestDataPreamble] containing top-level comments and blank lines
 * - zero or more [MultifileTestDataEntry] blocks
 * - optional trailing `GENERATED_FIR_TAGS` comment, which belongs to the whole test data file rather than to the last entry
 *
 * Each [MultifileTestDataEntry] contains:
 * - optional [MultifileTestDataModuleHeader]
 * - optional [MultifileTestDataFileHeader] (required for explicit multifile entries)
 * - optional [MultifileTestDataFileContent]
 *
 * When no `// FILE:` or structural `// MODULE:` directives are present, the parser creates
 * one implicit [MultifileTestDataEntry] from the non-comment body after the preamble.
 */
class MultifileTestDataTextFileImpl(viewProvider: FileViewProvider) :
    PsiFileImpl(MULTIFILE_TEXT_FILE, MULTIFILE_TEXT_FILE, viewProvider),
    PsiPlainTextFile,
    HintedReferenceHost {
    override fun accept(visitor: PsiElementVisitor) {
        visitor.visitFile(this)
    }

    override fun toString(): String =
        "PsiFile(multifile test data): $name"

    override fun getFileType(): FileType =
        MultifileTestDataFileType

    override fun getReferences(): Array<PsiReference?> =
        ReferenceProvidersRegistry.getReferencesFromProviders(this)

    override fun getReferences(hints: Hints): Array<PsiReference?> =
        ReferenceProvidersRegistry.getReferencesFromProviders(this, hints)

    override fun shouldAskParentForReferences(hints: Hints): Boolean =
        false

    internal val entries: List<MultifileTestDataEntry>
        get() = PsiTreeUtil.getChildrenOfTypeAsList(this, MultifileTestDataEntry::class.java)
}
