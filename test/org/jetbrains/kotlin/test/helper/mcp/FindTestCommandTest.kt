package org.jetbrains.kotlin.test.helper.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.impl.util.asTools
import com.intellij.openapi.module.Module
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.runBlocking
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration
import org.jetbrains.plugins.gradle.execution.test.runner.GradleTestTasksProvider
import java.io.File
import kotlin.test.assertFailsWith

private const val BOX = "compiler/testData/codegen/box"

class FindTestCommandTest : BasePlatformTestCase() {
    private val testDataRoot: File get() = File(project.basePath!!, "compiler")
    private lateinit var previousConfiguration: Pair<Array<String>, Map<String, Array<String>>>

    override fun setUp() {
        super.setUp()
        val configuration = TestDataPathsConfiguration.getInstance(project)
        previousConfiguration = configuration.testDataFiles to configuration.testTags
        configuration.testDataFiles = arrayOf("${project.basePath}/compiler/testData")
        configuration.testTags = mapOf("Fir.*" to arrayOf("JVM"), "Js.*" to arrayOf("JS", "ES5"))

        for (file in listOf("enum/first.kt", "enum/first.txt", "enum/second.kt", "enum/second.latestLV.kt", "when/third.kt", "new/fourth.kt")) {
            FileUtil.writeToFile(File(project.basePath, "$BOX/$file"), "")
        }
        FileUtil.writeToFile(File(project.basePath, "compiler/src/Main.kt"), "")

        GradleTestTasksProvider.EP_NAME.point.registerExtension(TasksByPackage, testRootDisposable)
        addAnnotation("com.intellij.testFramework", "TestDataPath")
        addAnnotation("org.jetbrains.kotlin.test", "TestMetadata")
        addRunner("jvm", "FirLightTreeBoxTestGenerated")
        addRunner("jvm", "FirLightTreeBoxWithVariantTestGenerated")
        addRunner("jvm", "FirPsiBoxTestGenerated")
        addRunner("js", "JsBoxTestGenerated")
    }

    override fun tearDown() {
        try {
            val configuration = TestDataPathsConfiguration.getInstance(project)
            configuration.testDataFiles = previousConfiguration.first
            configuration.testTags = previousConfiguration.second
            FileUtil.delete(testDataRoot)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testSingleFileUsesStandardJvmRunner() {
        val result = find("$BOX/enum/first.kt")

        assertEquals($$":jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$Enum.testFirst'", argumentsOf(result))
        val runner = result.runners.single()
        assertEquals("FirLightTreeBoxTestGenerated", runner.name)
        assertEquals(":jvm", runner.module)
        assertEquals(listOf("JVM"), runner.tags)
        assertEquals(listOf("$BOX/enum/first.kt"), runner.paths)
        assertEquals("The standard JVM runner", runner.reason)
        assertEquals(mapOf(":jvm" to 2, ":js" to 1), result.otherRunners.associate { it.module to it.count })
        assertEmpty(result.otherRunners.flatMap { it.names })
        assertEmpty(result.notes)
        assertEmpty(result.problems)
    }

    fun testOtherRunnersAreNamedOnRequest() {
        assertEquals(
            mapOf(
                ":jvm" to listOf("FirLightTreeBoxWithVariantTestGenerated", "FirPsiBoxTestGenerated"),
                ":js" to listOf("JsBoxTestGenerated"),
            ),
            find("$BOX/enum/first.kt", listRunners = true).otherRunners.associate { it.module to it.names },
        )
    }

    fun testEmptyPathsAreAnError() {
        val error = assertFailsWith<McpExpectedError> {
            runBlocking { TestCommandMcpToolset().get_kotlin_test_command(emptyList()) }
        }
        assertContains(error.mcpErrorText, "No paths were passed.")
    }

    fun testRequestedTagModuleAndName() {
        val jsCommand = $$":js:test --tests 'js.JsBoxTestGenerated$Box$Enum.testFirst'"
        for (runner in listOf("JS", "js", ":js", "JsBoxTestGenerated", "JsBoxTest")) {
            assertEquals(jsCommand, argumentsOf(find("$BOX/enum/first.kt", runners = listOf(runner))))
        }
    }

    fun testAllRunners() {
        val result = find("$BOX/enum/first.kt", runners = listOf("*"))

        for (name in listOf("jvm.FirLightTreeBoxTest", "jvm.FirLightTreeBoxWithVariantTest", "jvm.FirPsiBoxTest", "js.JsBoxTest")) {
            assertContains(argumentsOf(result), $$"--tests '$${name}Generated$Box$Enum.testFirst'")
        }
        assertContains(argumentsOf(result), "--continue")
        assertEmpty(result.otherRunners)
    }

    fun testUnavailableRunnerNamesAvailableOnes() {
        val result = find("$BOX/enum/first.kt", runners = listOf("Native"))

        assertNull(result.gradleArguments)
        assertProblem(result, "$BOX/enum/first.kt", "No runner matching 'Native' covers it, only runners in :js, :jvm.")
        assertEquals(mapOf(":jvm" to 3, ":js" to 1), result.otherRunners.associate { it.module to it.count })
    }

    fun testDirectorySelectsClass() {
        assertEquals($$":jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$Enum'", argumentsOf(find("$BOX/enum")))
    }

    fun testDirectoryWithoutClassIsNotReplacedByPartOfIt() {
        val result = find("compiler/testData/codegen")

        assertNull(result.gradleArguments)
        assertProblem(result, "compiler/testData/codegen", "No test class covers this directory as a whole.")
    }

    fun testFilesOfDifferentDirectoriesShareCommand() {
        assertEquals(
            $$":jvm:cleanTest :jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$Enum.testFirst' " +
                    $$"--tests 'jvm.FirLightTreeBoxTestGenerated$Box$When.testThird' --continue",
            argumentsOf(find("$BOX/enum/first.kt", "$BOX/when/third.kt")),
        )
    }

    fun testNewFileAndNewDirectory() {
        FileUtil.writeToFile(File(project.basePath, "$BOX/enum/added.kt"), "")

        val newFile = find("$BOX/enum/added.kt")
        assertEquals($$":jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$Enum.testAdded'", argumentsOf(newFile))
        assertContains(newFile.notes.single(), "There is no generated test for $BOX/enum/added.kt yet")

        assertEquals(
            $$":jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$New.testFourth'",
            argumentsOf(find("$BOX/new/fourth.kt")),
        )
    }

    fun testRunnerThatExcludesFileIsIgnored() {
        addRunner("js", "JsOtherBoxTestGenerated", first = "")

        val result = find("$BOX/enum/first.kt", runners = listOf("*"))
        assertFalse("JsOtherBoxTestGenerated" in result.runners.map { it.name })
        assertEmpty(result.notes)
    }

    fun testExpectedOutputFilesStandForTheirTest() {
        for ((path, testFile) in listOf("enum/first.txt" to "first", "enum/second.latestLV.kt" to "second")) {
            val result = find("$BOX/$path", "$BOX/enum/$testFile.kt")
            assertEquals(
                $$":jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$Enum.test$${testFile.replaceFirstChar(Char::uppercase)}'",
                argumentsOf(result),
            )
            assertEquals(listOf("$BOX/$path belongs to the test $BOX/enum/$testFile.kt."), result.notes)
        }
    }

    fun testProblemsDoNotPreventCommand() {
        val result = find("$BOX/enum/first.kt", "$BOX/enum/frist.kt", "compiler/src/Main.kt", "../elsewhere.kt")

        assertEquals($$":jvm:test --tests 'jvm.FirLightTreeBoxTestGenerated$Box$Enum.testFirst'", argumentsOf(result))
        assertProblem(result, "$BOX/enum/frist.kt", "It doesn't exist.")
        assertProblem(result, "compiler/src/Main.kt", "It isn't test data")
        assertProblem(result, "../elsewhere.kt", "It is outside the project this tool works on")
    }

    fun testTestDataWithoutRunner() {
        FileUtil.writeToFile(File(project.basePath, "compiler/testData/unused/file.kt"), "")

        val result = find("compiler/testData/unused/file.kt")
        assertProblem(result, "compiler/testData/unused/file.kt", "It is test data, but no test covers it")
    }

    fun testOutdatedClassesAreNotUsed() {
        addRunner("outdated", "FirLightTreeBoxTestGenerated")
        addRunner("outdated", "FirRemovedBoxTestGenerated")
        val result = find("$BOX/enum/first.kt", runners = listOf("JVM"))

        assertContains(argumentsOf(result), $$"'jvm.FirLightTreeBoxTestGenerated$Box$Enum.testFirst'")
        assertFalse("outdated" in argumentsOf(result))
        assertContains(result.notes.single(), "no Gradle task is known for [JVM] FirRemovedBoxTestGenerated, which cover")
    }

    fun testFlexiblePaths() {
        val expected = argumentsOf(find("$BOX/enum/first.kt"))

        assertEquals(expected, argumentsOf(find("$BOX/enum/first.kt".replace('/', '\\'))))
        assertEquals(expected, argumentsOf(find("${project.basePath}/$BOX/enum/first.kt")))
    }

    fun testToolIsAvailableToMcpClients() {
        val tool = TestCommandMcpToolset().asTools().single()

        assertEquals("get_kotlin_test_command", tool.descriptor.name)
        assertContains(tool.descriptor.description, "Call this before running tests for test data, unless the test data manager manages it")
    }

    fun testEmptyValuesAreOptionalInSchema() {
        val schema = TestCommandMcpToolset().asTools().single().descriptor.outputSchema!!

        assertEmpty(schema.requiredProperties)
        assertContains(schema.propertiesSchema.toString(), "gradleArguments")
    }

    private fun find(vararg paths: String, runners: List<String> = emptyList(), listRunners: Boolean = false): TestCommandResult =
        findTestCommand(project, paths.map { resolveTestDataPath(project, it) }, runners, listRunners)

    private fun argumentsOf(result: TestCommandResult): String =
        result.gradleArguments ?: throw AssertionError("No arguments, but problems: ${result.problems.map { it.message }}")

    private fun assertProblem(result: TestCommandResult, path: String, message: String) {
        assertContains(result.problems.single { it.path == path }.message, message)
    }

    private fun assertContains(text: String, part: String) {
        assertTrue("Expected '$part' in:\n$text", part in text)
    }

    private fun addAnnotation(packageName: String, name: String) {
        myFixture.addFileToProject(
            "${packageName.replace('.', '/')}/$name.java",
            "package $packageName; public @interface $name { String value(); }",
        )
    }

    private fun addRunner(
        packageName: String,
        name: String,
        first: String = "@TestMetadata(\"first.kt\") public void testFirst() {}",
    ) {
        myFixture.addFileToProject(
            "$packageName/$name.java",
            $$"""
            package $$packageName;

            import com.intellij.testFramework.TestDataPath;
            import org.jetbrains.kotlin.test.TestMetadata;

            public class $$name {
                @TestMetadata("$$BOX")
                @TestDataPath("$PROJECT_ROOT")
                public class Box {
                    @TestMetadata("$$BOX/enum")
                    @TestDataPath("$PROJECT_ROOT")
                    public class Enum {
                        $$first

                        @TestMetadata("second.kt")
                        public void testSecond() {}
                    }

                    @TestMetadata("$$BOX/when")
                    @TestDataPath("$PROJECT_ROOT")
                    public class When {
                        @TestMetadata("third.kt")
                        public void testThird() {}
                    }
                }
            }
            """.trimIndent(),
        )
    }

    /**
     * The package of a generated class stands for its Gradle module. No task runs the outdated classes.
     */
    private object TasksByPackage : GradleTestTasksProvider {
        override fun getTasks(module: Module): List<String> = emptyList()

        override fun getTasks(module: Module, source: VirtualFile): List<String> {
            val gradleModule = source.parent.name
            return if (gradleModule == "outdated") emptyList() else listOf(":$gradleModule:cleanTest", ":$gradleModule:test")
        }
    }
}
