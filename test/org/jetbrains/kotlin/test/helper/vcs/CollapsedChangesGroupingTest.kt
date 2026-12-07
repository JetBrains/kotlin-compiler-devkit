package org.jetbrains.kotlin.test.helper.vcs

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CollapsedChangesGroupingTest {
    @Test
    fun recognizesGeneratedTestsByTestsGenDirectory() {
        assertTrue(isGeneratedTestPath("/repo/analysis/analysis-api-fir/tests-gen/org/jetbrains/FooTestGenerated.java"))
        assertFalse(isGeneratedTestPath("/repo/analysis/analysis-api-fir/tests/org/jetbrains/FooTest.kt"))
        assertFalse(isGeneratedTestPath("/repo/compiler/my-tests-gen-utils/Foo.kt"))
    }

    @Test
    fun recognizesTestDataByTestDataDirectory() {
        assertTrue(isTestDataPath("/repo/compiler/testData/codegen/box/foo.kt", configuredRoots = emptyList()))
        assertTrue(isTestDataPath("/repo/plugins/parcelize/parcelize-compiler/testData/box/foo.txt", configuredRoots = emptyList()))
        assertFalse(isTestDataPath("/repo/compiler/tests/org/jetbrains/FooTest.kt", configuredRoots = emptyList()))
        // Not test data: license files and a test-source package in the Kotlin repo.
        assertFalse(isTestDataPath("/repo/license/third_party/testdata/foo.txt", configuredRoots = emptyList()))
    }

    @Test
    fun recognizesTestDataByConfiguredRoots() {
        val configuredRoots = listOf("/repo/plugins/my-plugin/cases")

        assertTrue(isTestDataPath("/repo/plugins/my-plugin/cases/foo.kt", configuredRoots))
        assertTrue(isTestDataPath("/repo/plugins/my-plugin/cases", configuredRoots))
        assertFalse(isTestDataPath("/repo/plugins/my-plugin/cases-old/foo.kt", configuredRoots))
        assertFalse(isTestDataPath("/repo/plugins/my-plugin/src/foo.kt", configuredRoots))
    }
}
