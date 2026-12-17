package org.jetbrains.kotlin.test.helper.actions.test.data.manager

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.actions.RunSelectedFilesActionBase
import org.jetbrains.kotlin.test.helper.actions.hasSelectedTestDataFiles
import org.jetbrains.kotlin.test.helper.gradle.GradleRunConfig
import org.jetbrains.kotlin.test.helper.gradle.hasGradleTask
import org.jetbrains.kotlin.test.helper.gradle.runGradleCommandLine
import org.jetbrains.kotlin.test.helper.mainTestFileOrNull
import org.jetbrains.kotlin.test.helper.services.TestDataRunnerService
import org.jetbrains.kotlin.test.helper.toast

/**
 * A [TestDataFilesLookup] can find hundreds of files, e.g. for all failed tests of a TeamCity build.
 */
private const val MAX_LOOKED_UP_FILE_NAMES_IN_TITLE = 5

class TestDataManagerGroup : DefaultActionGroup() {
    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible =
            e.hasTestDataToManage && project?.hasTestDataManagerTasks == true
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}

/**
 * The base class for actions that manage test data.
 *
 * No need to check [hasTestDataManagerTasks] explicitly since [TestDataManagerGroup] does it for us.
 */
abstract class TestDataManagerActionBase : RunSelectedFilesActionBase() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.hasTestDataToManage
    }

    protected fun runTestDataManager(project: Project, configure: TestDataManagerCommandBuilder.() -> Unit = {}) {
        val builder = TestDataManagerCommandBuilder().apply(configure)

        runGradleCommandLine(
            project = project,
            config = GradleRunConfig(
                commandLine = builder.build(),
                title = builder.asTitle(),
                debug = isDebug,
                useProjectBasePath = true,
                runAsTest = true,
            )
        )
    }
}

/**
 * Whether the linked Gradle project ships the test data manager tasks (`checkTestData` and
 * `updateTestData`, registered together by the `test-data-manager` convention plugin).
 *
 * We probe `updateTestData` because it has existed for longer than the newer `checkTestData`.
 */
val Project.hasTestDataManagerTasks: Boolean
    get() = hasGradleTask("updateTestData")

/**
 * Whether there may be test data for the actions. This does not run a [TestDataFilesLookup], as that would delay the menu.
 */
private val AnActionEvent.hasTestDataToManage: Boolean
    get() = getData(TestDataFilesLookup.DATA_KEY) != null || hasSelectedTestDataFiles

/**
 * The list of selected test data paths for the action.
 *
 * Paths are relative to the project base path.
 */
val AnActionEvent.testDataPaths: List<String>
    get() {
        val project = project ?: return emptyList()
        val files = getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.asList() ?: return emptyList()

        return testDataPaths(project, files)
    }

private fun testDataPaths(project: Project, files: List<VirtualFile>): List<String> {
    val basePath = project.basePath ?: return emptyList()

    return files
        .mapNotNull { it.mainTestFileOrNull(project) }
        .map { it.path.removePrefix(basePath).removePrefix("/") }
        .distinct()
}

/**
 * An action that expects a test data input.
 */
abstract class TestDataManagerActionWithTestDataBase : TestDataManagerActionBase() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val lookup = e.getData(TestDataFilesLookup.DATA_KEY)
        if (lookup != null) {
            findFilesAndRun(project, lookup)
            return
        }

        val testDataPaths = e.testDataPaths
        if (testDataPaths.isEmpty()) return

        runTestDataManager(project) {
            this.testDataPaths = testDataPaths
            configureTestDataManagerBuilder(this)
        }
    }

    private fun findFilesAndRun(project: Project, lookup: TestDataFilesLookup) {
        project.service<TestDataRunnerService>().scope.launch(Dispatchers.Default) {
            val testDataPaths = withBackgroundProgress(project, MyBundle.message("test.data.manager.finding.files")) {
                smartReadAction(project) { testDataPaths(project, lookup.findFiles()) }
            }

            withContext(Dispatchers.EDT) {
                if (testDataPaths.isEmpty()) {
                    project.toast(MyBundle.message("test.data.manager.no.files"), MessageType.WARNING)
                } else {
                    runTestDataManager(project) {
                        this.testDataPaths = testDataPaths
                        maxFileNamesInTitle = MAX_LOOKED_UP_FILE_NAMES_IN_TITLE
                        configureTestDataManagerBuilder(this)
                    }
                }
            }
        }
    }

    /**
     * The [TestDataManagerCommandBuilder] to configure.
     *
     * Only [TestDataManagerCommandBuilder.testDataPaths] is configured by default.
     */
    protected abstract fun configureTestDataManagerBuilder(builder: TestDataManagerCommandBuilder)
}

class TestDataManagerUpdateAction : TestDataManagerActionWithTestDataBase() {
    override val isDebug: Boolean get() = false

    override fun configureTestDataManagerBuilder(builder: TestDataManagerCommandBuilder) {
        with(builder) {
            mode = TestDataManagerMode.UPDATE
        }
    }
}

class TestDataManagerUpdateGoldenAction : TestDataManagerActionWithTestDataBase() {
    override val isDebug: Boolean get() = false

    override fun configureTestDataManagerBuilder(builder: TestDataManagerCommandBuilder) {
        with(builder) {
            mode = TestDataManagerMode.UPDATE
            goldenOnly = true
        }
    }
}

class TestDataManagerUpdateIncrementalAction : TestDataManagerActionWithTestDataBase() {
    override val isDebug: Boolean get() = false

    override fun configureTestDataManagerBuilder(builder: TestDataManagerCommandBuilder) {
        with(builder) {
            mode = TestDataManagerMode.UPDATE
            incremental = true
        }
    }
}

class TestDataManagerCheckAction : TestDataManagerActionWithTestDataBase() {
    override val isDebug: Boolean get() = false

    override fun configureTestDataManagerBuilder(builder: TestDataManagerCommandBuilder) {
        with(builder) {
            mode = TestDataManagerMode.CHECK
        }
    }
}

class TestDataManagerCheckGoldenAction : TestDataManagerActionWithTestDataBase() {
    override val isDebug: Boolean get() = false

    override fun configureTestDataManagerBuilder(builder: TestDataManagerCommandBuilder) {
        with(builder) {
            mode = TestDataManagerMode.CHECK
            goldenOnly = true
        }
    }
}
