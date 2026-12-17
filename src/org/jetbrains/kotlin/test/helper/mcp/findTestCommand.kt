package org.jetbrains.kotlin.test.helper.mcp

import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import com.intellij.psi.util.parentsOfType
import kotlinx.serialization.Serializable
import org.jetbrains.kotlin.test.helper.SUPPORTED_EXTENSIONS
import org.jetbrains.kotlin.test.helper.TestDataType
import org.jetbrains.kotlin.test.helper.actions.TestDescription
import org.jetbrains.kotlin.test.helper.actions.collectTestDescriptions
import org.jetbrains.kotlin.test.helper.actions.findTestDataDirectory
import org.jetbrains.kotlin.test.helper.actions.groupTests
import org.jetbrains.kotlin.test.helper.getTestDataType
import org.jetbrains.kotlin.test.helper.gradle.computeGradleCommandLine
import org.jetbrains.kotlin.test.helper.gradle.findGradleTestTasks
import org.jetbrains.kotlin.test.helper.isHeavyTest
import org.jetbrains.kotlin.test.helper.mainTestFileOrNull
import org.jetbrains.kotlin.test.helper.nameWithoutAllExtensions
import java.nio.file.InvalidPathException
import kotlin.io.path.Path
import kotlin.io.path.exists

/**
 * The MCP server omits null and default values, so everything that can be missing needs a default value to be optional in the schema.
 */
@Serializable
class TestCommandResult(
    @property:McpDescription("Arguments for ./gradlew, quoted for Bash and PowerShell. Missing if there is nothing to run: see the problems.")
    val gradleArguments: String? = null,
    @property:McpDescription("The runners in the command and what they cover")
    val runners: List<SelectedRunner> = emptyList(),
    @property:McpDescription("How many other runners cover the paths, by module. Pass modules, names or tags as `runners` to use them.")
    val otherRunners: List<RunnersOfModule> = emptyList(),
    @property:McpDescription("What to consider when running the command")
    val notes: List<String> = emptyList(),
    val problems: List<PathProblem> = emptyList(),
)

@Serializable
class SelectedRunner(
    val name: String,
    val module: String,
    val tags: List<String> = emptyList(),
    @property:McpDescription("The test data files and directories this runner covers")
    val paths: List<String>,
    @property:McpDescription("Why this runner was chosen. Missing for requested runners.")
    val reason: String? = null,
)

@Serializable
class RunnersOfModule(
    val module: String,
    val count: Int,
    @property:McpDescription("Only with `listRunners`")
    val names: List<String> = emptyList(),
)

@Serializable
class PathProblem(val path: String, val message: String)

/**
 * A path passed to the tool: either the [file] it stands for, or the [problem] with it.
 */
internal class TestDataInput(val path: String, val file: VirtualFile?, val problem: String?)

/**
 * Must not be called in a read action, as it refreshes the file: agents often pass files they have just created.
 */
internal fun resolveTestDataPath(project: Project, path: String): TestDataInput {
    fun problem(message: String) = TestDataInput(path, file = null, message)

    val root = Path(project.basePath ?: return problem("The project has no directory."))
    val nioPath = try {
        root.resolve(path.trim().replace('\\', '/')).normalize()
    } catch (_: InvalidPathException) {
        return problem("This isn't a valid path.")
    }
    if (!nioPath.startsWith(root)) {
        return problem("It is outside the project this tool works on, $root. Call the tool for the project that contains it.")
    }
    val file = if (nioPath.exists()) LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nioPath) else null
    if (file == null) return problem("It doesn't exist. Check the spelling; paths are relative to $root.")
    return TestDataInput(path, file, problem = null)
}

/**
 * A generated test class, together with its [tests] for one test data file or directory.
 */
private class Runner(val label: String, val module: String, val tests: List<TestDescription>) {
    val name: String = tests.first().psi.parentsOfType<PsiClass>().last().name!!
    val tags: List<String> = label.substringAfter('[', "").substringBefore(']').split(", ").filter(String::isNotEmpty)
    val isHeavy: Boolean = tests.first().psi.isHeavyTest()

    /** The same for the runners of different files if they have the same class. */
    val id: Pair<String, String> get() = module to label

    fun matches(request: String): Boolean =
        request == "*" || listOf(module, name, name.removeSuffix("Generated"), *tags.toTypedArray())
            .any { it.equals(request.trim(), ignoreCase = true) }
}

/**
 * The standard JVM runner comes first: the variants of a runner have longer names, and the compiler uses light trees by default.
 */
private val DEFAULT_RUNNER_ORDER: Comparator<Runner> = compareBy(
    { it.isHeavy },
    { "JVM" !in it.tags },
    { "LightTree" !in it.name },
    { it.name.length },
    { it.name },
)

/**
 * Finds the Gradle command that runs the tests for the [inputs] with the [requestedRunners], or with a default one if there are none.
 * The other runners are only counted, unless [listRunners] asks for their names: there can be dozens of them.
 */
internal fun findTestCommand(
    project: Project,
    inputs: List<TestDataInput>,
    requestedRunners: List<String>,
    listRunners: Boolean,
): TestCommandResult {
    val problems = mutableListOf<PathProblem>()
    val notes = mutableListOf<String>()
    val allRunners = mutableListOf<Runner>()
    val selectedRunners = mutableListOf<Pair<Runner, String>>()

    val inputsByTestFile = inputs.groupBy { input ->
        val testFile = input.file?.findTestFile(project)
        if (testFile == null) {
            val message = input.problem
                ?: "It isn't test data, or it has expected results but the test file next to it is missing. There is no command for it."
            problems += PathProblem(input.path, message)
        }
        testFile
    }

    for ((testFile, fileInputs) in inputsByTestFile) {
        if (testFile == null) continue
        val path = testFile.path.removePrefix("${project.basePath}/")
        for (input in fileInputs) {
            if (input.file != testFile) notes += "${input.path} belongs to the test $path."
        }

        val (runners, runnersWithoutTask) = findRunners(testFile, project)
        if (runnersWithoutTask.isNotEmpty()) {
            notes += "The result may be incomplete: no Gradle task is known for ${runnersWithoutTask.joinToString()}, which cover $path. " +
                    "They are outdated, or the Gradle project has to be reloaded in the IDE."
        }
        if (runners.isEmpty()) {
            val message = when {
                runnersWithoutTask.isNotEmpty() -> "No test with a known Gradle task covers it."
                testFile.isDirectory -> "No test class covers this directory as a whole. Pass its subdirectories or files instead."
                else -> "It is test data, but no test covers it: there is no generated test class for its directory."
            }
            problems += PathProblem(path, message)
            continue
        }
        allRunners += runners

        val selected = if (requestedRunners.isEmpty()) {
            listOf(runners.minWith(DEFAULT_RUNNER_ORDER))
        } else {
            for (request in requestedRunners) {
                if (runners.none { it.matches(request) }) {
                    val modules = runners.map { it.module }.distinct().sorted().joinToString()
                    problems += PathProblem(path, "No runner matching '$request' covers it, only runners in $modules.")
                }
            }
            runners.filter { runner -> requestedRunners.any(runner::matches) }
        }
        selected.mapTo(selectedRunners) { it to path }

        if (selected.any { runner -> runner.tests.any { it.isOnTheFly() } }) {
            notes += "There is no generated test for $path yet, so its filter is derived from its directory. Check that the test really ran: " +
                    "if not, the tests have to be generated first, or the runner excludes this file."
        }
    }

    val selectedIds = selectedRunners.mapTo(mutableSetOf()) { it.first.id }
    val otherRunners = allRunners.filter { it.id !in selectedIds }.distinctBy { it.id }

    return TestCommandResult(
        /* Both Bash and PowerShell replace `$Nested` in double quotes, but not in single quotes. */
        gradleArguments = selectedRunners.flatMap { it.first.tests }.ifEmpty { null }
            ?.let { computeGradleCommandLine(it).replace('"', '\'').trim() },
        runners = selectedRunners.groupBy { it.first.id }.values.map { runnerWithPaths ->
            val runner = runnerWithPaths.first().first
            SelectedRunner(
                name = runner.name,
                module = runner.module,
                tags = runner.tags,
                paths = runnerWithPaths.map { it.second },
                reason = when {
                    requestedRunners.isNotEmpty() -> null
                    "JVM" in runner.tags -> "The standard JVM runner"
                    else -> "The default, as no runner is tagged JVM"
                },
            )
        },
        otherRunners = otherRunners.sortedWith(DEFAULT_RUNNER_ORDER).groupBy { it.module }
            .map { (module, runners) ->
                RunnersOfModule(module, runners.size, names = if (listRunners) runners.map { it.name } else emptyList())
            },
        notes = notes,
        problems = problems,
    )
}

/**
 * The file or directory with the test this file belongs to; null if it isn't test data.
 */
private fun VirtualFile.findTestFile(project: Project): VirtualFile? {
    val mainFile = mainTestFileOrNull(project) ?: return null
    if (mainFile.isDirectory || getTestDataType(project) == TestDataType.Directory) return mainFile

    /* Variants such as `.latestLV.kt` have the extension of a test, so they are their own main file. */
    return SUPPORTED_EXTENSIONS.firstNotNullOfOrNull { mainFile.parent.findChild("${mainFile.nameWithoutAllExtensions}.$it") } ?: mainFile
}

/**
 * The runners of the file, and the labels of those that are not run by any Gradle task.
 */
private fun findRunners(testFile: VirtualFile, project: Project): Pair<List<Runner>, List<String>> {
    val tests = testFile.collectTestDescriptions(project).filter { test ->
        /* For a directory without a class, the lookup falls back to the class around one of its children, which may not cover the rest. */
        when (test) {
            is TestDescription.ExistingTest -> (test.psi as? PsiClass)?.let { it.findTestDataDirectory(project) == testFile } ?: true
            is TestDescription.GeneratedOnTheFly.ByPsi -> test.psi.findTestDataDirectory(project) == test.fileOfParentPsi
            is TestDescription.GeneratedOnTheFly.ByMethodName -> true
        }
    }

    /* If there are generated tests for the file, runners that only cover its directory exclude it. Gradle would ignore their filters. */
    val currentTests = tests.filterNot { it.isOnTheFly() }.ifEmpty { tests }

    /* An outdated class can have the same name as the current one in another module, so the modules are separated before the classes. */
    val testsByModule = currentTests.groupBy { it.findGradleTestTasks().firstOrNull()?.first }
    val runners = testsByModule.flatMap { (module, moduleTests) ->
        if (module == null) return@flatMap emptyList()
        groupTests(moduleTests, project).map { (label, runnerTests) -> Runner(label, module, runnerTests) }
    }
    val labelsWithoutTask = groupTests(testsByModule[null].orEmpty(), project).keys
    return runners to (labelsWithoutTask - runners.mapTo(mutableSetOf()) { it.label }).toList()
}
