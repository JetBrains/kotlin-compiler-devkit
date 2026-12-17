package org.jetbrains.kotlin.test.helper.lang

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.elementType
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration

class MultifileTestDataGeneratedTagsTest : BasePlatformTestCase() {
    private lateinit var originalTestDataFiles: Array<String>

    override fun setUp() {
        super.setUp()
        val configuration = TestDataPathsConfiguration.getInstance(project)
        originalTestDataFiles = configuration.testDataFiles
        // The multifile file type is only applied to files under the configured paths
        configuration.testDataFiles = arrayOf(myFixture.tempDirFixture.getFile("")!!.path)
    }

    override fun tearDown() {
        try {
            TestDataPathsConfiguration.getInstance(project).testDataFiles = originalTestDataFiles
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testTagsAfterLastFile() {
        val file = configure("// FILE: a.kt\nclass A\n\n// FILE: B.java\nclass B {}\n\n$TAGS\n")

        assertEquals(listOf("a.kt", "B.java"), file.entries.map { it.fileHeader?.fileName })
        assertEquals("class B {}\n\n", file.entries.last().content?.text)
        assertTagsAreTopLevel(file)
    }

    fun testTagsWithoutFileDirectives() {
        val file = configure("// WITH_STDLIB\n\nclass A\n\n$TAGS\n")

        assertEquals("class A\n\n", file.entries.single().content?.text)
        assertTagsAreTopLevel(file)
    }

    fun testTagsAreInjectedAsKotlinComment() {
        val file = configure("// FILE: B.java\nclass B {}\n\n$TAGS\n")

        val injectionManager = InjectedLanguageManager.getInstance(project)
        val injected = injectionManager.getInjectedPsiFiles(tags(file))!!.single().first

        assertEquals(KotlinLanguage.INSTANCE, injected.language)
        assertEquals(TAGS, injected.text)
        assertNull(PsiTreeUtil.findChildOfType(injected, PsiErrorElement::class.java))
    }

    private fun configure(text: String): MultifileTestDataTextFileImpl {
        // The fixture returns the fragment injected at the caret instead of the host file
        val fileAtCaret = myFixture.configureByText("sample.kt", text)
        return InjectedLanguageManager.getInstance(project).getTopLevelFile(fileAtCaret) as MultifileTestDataTextFileImpl
    }

    private fun tags(file: MultifileTestDataTextFileImpl): PsiElement =
        file.children.single { it.elementType == MULTIFILE_GENERATED_TAGS }

    private fun assertTagsAreTopLevel(file: MultifileTestDataTextFileImpl) {
        assertEquals(TAGS, tags(file).text)
        assertNull(PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java))
    }

    private companion object {
        const val TAGS = "/* GENERATED_FIR_TAGS: classDeclaration, getter,\nstringLiteral */"
    }
}
