package org.jetbrains.kotlin.test.helper.mcp

import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.mcpFail
import com.intellij.mcpserver.project
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.DumbService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.jetbrains.kotlin.test.helper.gradle.isGradleEnabled

class TestCommandMcpToolset : McpToolset {
    @Suppress("FunctionName", "unused")
    @McpTool
    @McpDescription(
        """
        |Returns the Gradle command that runs the generated tests for test data files of the Kotlin compiler, e.g. compiler/testData/**/*.kt.
        |Call this before running tests for test data, unless the test data manager manages it: the guidelines of the repository say which
        |test data that is, this tool doesn't. Don't guess or search for the names of test classes: they are generated, spread over many
        |modules and nested by directory, and a wrong name in a filter is silently skipped or makes Gradle hang.
        |
        |Pass the returned arguments unchanged to ./gradlew in the repository root. By default, they use one standard runner, preferably for
        |the JVM, and the other runners are counted by module: call this again with `runners` to use them, or with `listRunners` to get their
        |names. This tool doesn't run or change anything.
        """
    )
    suspend fun get_kotlin_test_command(
        @McpDescription(
            "Test data files or directories, absolute or relative to the repository root. A directory includes its subdirectories. " +
                    "Files with expected results, such as .txt dumps, stand for the test they belong to."
        )
        paths: List<String>,
        @McpDescription(
            "Runners to use instead of the default one: class names (JsCodegenBoxTestGenerated), Gradle modules (:js:js.tests), " +
                    "tags (JVM, JS, Native, WASM, AA for the Analysis API), or * for all runners"
        )
        runners: List<String>? = null,
        @McpDescription("Whether to list the names of all other runners that cover the paths, instead of only counting them by module")
        listRunners: Boolean = false,
    ): TestCommandResult {
        if (paths.isEmpty()) mcpFail("No paths were passed. Pass at least one test data file or directory in `paths`.")

        val project = currentCoroutineContext().project
        if (DumbService.isDumb(project)) mcpFail(INDEXING_MESSAGE)
        if (!project.isGradleEnabled()) {
            mcpFail("The Gradle project isn't loaded in the IDE, so the test tasks are unknown. Ask the user to load it, then try again.")
        }

        val inputs = withContext(Dispatchers.IO) { paths.map { resolveTestDataPath(project, it) } }
        return readAction {
            /* Indexing can start at any time outside a read action. */
            if (DumbService.isDumb(project)) null else findTestCommand(project, inputs, runners.orEmpty(), listRunners)
        } ?: mcpFail(INDEXING_MESSAGE)
    }
}

private const val INDEXING_MESSAGE = "The project is still being indexed, so the tests can't be found yet. Try again in a minute."
