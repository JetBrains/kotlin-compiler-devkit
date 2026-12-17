package org.jetbrains.kotlin.test.helper.codeinsight

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.editor.markup.SeparatorPlacement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration

/**
 * The markers are collected by the highlighting, which fails in tests if a marker is not registered for a leaf element.
 */
class MultifileTestDataLineMarkerProviderTest : BasePlatformTestCase() {
    private lateinit var originalTestDataFiles: Array<String>
    private var originalPartsSeparator = false

    override fun setUp() {
        super.setUp()
        val configuration = TestDataPathsConfiguration.getInstance(project)
        originalTestDataFiles = configuration.testDataFiles
        originalPartsSeparator = configuration.multifilePartsSeparator
        // The multifile file type is only applied to files under the configured paths
        configuration.testDataFiles = arrayOf(myFixture.tempDirFixture.getFile("")!!.path)
        configuration.multifilePartsSeparator = true
    }

    override fun tearDown() {
        try {
            val configuration = TestDataPathsConfiguration.getInstance(project)
            configuration.testDataFiles = originalTestDataFiles
            configuration.multifilePartsSeparator = originalPartsSeparator
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testSeparatorAboveEveryFile() {
        assertEquals(
            listOf("// FILE: a.kt", "// FILE: b.kt"),
            separatedLines("// WITH_STDLIB\n\n// FILE: a.kt\nclass A\n\n// FILE: b.kt\nclass B\n"),
        )
    }

    fun testOneSeparatorForAModuleAndItsFirstFile() {
        assertEquals(
            listOf("// MODULE: lib", "// FILE: b.kt", "// MODULE: main(lib)"),
            separatedLines(
                "// MODULE: lib\n// FILE: a.kt\nclass A\n\n// FILE: b.kt\nclass B\n\n// MODULE: main(lib)\n// FILE: c.kt\nclass C\n"
            ),
        )
    }

    fun testNoSeparatorsIfTurnedOff() {
        TestDataPathsConfiguration.getInstance(project).multifilePartsSeparator = false

        assertEquals(emptyList<String>(), separatedLines("// FILE: a.kt\nclass A\n\n// FILE: b.kt\nclass B\n"))
    }

    @Suppress("JetBrainsInternalApiUsage")
    private fun separatedLines(text: String): List<String> {
        val fileAtCaret = myFixture.configureByText("sample.kt", text)
        myFixture.doHighlighting()

        // The fixture returns the fragment injected at the caret instead of the host file
        val file = InjectedLanguageManager.getInstance(project).getTopLevelFile(fileAtCaret)
        return DaemonCodeAnalyzerImpl.getLineMarkers(file.viewProvider.document, project)
            .filter { it.separatorPlacement == SeparatorPlacement.TOP && it.separatorColor != null }
            .sortedBy { it.startOffset }
            .map { text.substring(it.startOffset, it.endOffset).trimEnd() }
    }
}
