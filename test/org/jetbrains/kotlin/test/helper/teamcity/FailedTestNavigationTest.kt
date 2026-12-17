package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiJavaFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

class FailedTestNavigationTest : BasePlatformTestCase() {
    fun testFindsFailedTestClass() {
        val psiClass = addSampleTestClass()

        assertSame(psiClass, findFailedTestClass(project, "org.example.SampleTest"))
    }

    fun testFindsMethodAndFallsBackToClassWhenMethodIsMissing() {
        val psiClass = addSampleTestClass()
        val test = FailedTest(
            name = "testFails",
            packageName = "org.example",
            className = "SampleTest",
            methodName = "testFails",
            displayName = "testFails",
            isMuted = false,
            buildTypeName = null,
        )

        assertSame(psiClass.findMethodsByName("testFails", true).single(), findFailedTestTarget(project, test))
        assertSame(psiClass, findFailedTestTarget(project, test.copy(methodName = "missing")))
        assertEquals("org.example.SampleTest", failedTestClassFqName(test))
    }

    fun testMissingClassHasNoNavigationTarget() {
        val test = FailedTest(
            name = "testFails",
            packageName = "org.example",
            className = "MissingTest",
            methodName = "testFails",
            displayName = "testFails",
            isMuted = false,
            buildTypeName = null,
        )

        assertNull(findFailedTestClass(project, "org.example.MissingTest"))
        assertNull(findFailedTestTarget(project, test))
    }

    fun testMissingParsedClassNameHasNoNavigationTarget() {
        val test = FailedTest(
            name = null,
            packageName = null,
            className = null,
            methodName = null,
            displayName = "testFails",
            isMuted = false,
            buildTypeName = null,
        )

        assertNull(failedTestClassFqName(test))
        assertNull(findFailedTestTarget(project, test))
    }

    fun testFindsTestDataFilesOfFailedTests() {
        val testDataRoot = FileUtil.createTempDirectory("testData", null)
        val testDataFile = File(testDataRoot, "smartcasts/nested/loop.kt")
        FileUtil.writeToFile(testDataFile, "")
        addAnnotation("com.intellij.testFramework", "TestDataPath")
        addAnnotation("org.jetbrains.kotlin.test", "TestMetadata")
        addGeneratedTestClass("FirstTestGenerated", testDataRoot)
        addGeneratedTestClass("SecondTestGenerated", testDataRoot)

        val loopTest = FailedTest(
            name = "testLoop",
            packageName = "org.example",
            className = "FirstTestGenerated\$Nested",
            methodName = "testLoop",
            displayName = "testLoop",
            isMuted = false,
            buildTypeName = null,
        )
        val expectedFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(testDataFile)!!

        assertEquals(
            listOf(expectedFile),
            findFailedTestDataFiles(project, listOf(loopTest, loopTest.copy(className = "SecondTestGenerated\$Nested"))),
        )
        for (testWithoutFile in listOf(
            loopTest.copy(methodName = "testAllFilesPresent"),
            loopTest.copy(methodName = "testDeletedFile"),
            loopTest.copy(methodName = "testMissingMethod"),
            loopTest.copy(className = "MissingTestGenerated"),
            loopTest.copy(methodName = null),
        )) {
            assertEmpty(findFailedTestDataFiles(project, listOf(testWithoutFile)))
        }
    }

    private fun addAnnotation(packageName: String, name: String) {
        myFixture.addFileToProject(
            "${packageName.replace('.', '/')}/$name.java",
            "package $packageName; public @interface $name { String value(); }",
        )
    }

    private fun addGeneratedTestClass(name: String, testDataRoot: File) {
        myFixture.addFileToProject(
            "org/example/$name.java",
            """
            package org.example;

            import com.intellij.testFramework.TestDataPath;
            import org.jetbrains.kotlin.test.TestMetadata;

            @TestMetadata("smartcasts")
            @TestDataPath("${FileUtil.toSystemIndependentName(testDataRoot.path)}")
            public class $name {
                @TestMetadata("smartcasts/nested")
                public class Nested {
                    public void testAllFilesPresent() {}

                    @TestMetadata("loop.kt")
                    public void testLoop() {}

                    @TestMetadata("deleted.kt")
                    public void testDeletedFile() {}
                }
            }
            """.trimIndent(),
        )
    }

    private fun addSampleTestClass() =
        (myFixture.addFileToProject(
            "org/example/SampleTest.java",
            """
            package org.example;

            public class SampleTest {
                public void testFails() {}
            }
            """.trimIndent(),
        ) as PsiJavaFile).classes.single()
}
