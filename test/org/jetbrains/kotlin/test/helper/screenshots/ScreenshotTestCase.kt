package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.openapi.externalSystem.model.project.ExternalProjectPojo
import com.intellij.openapi.externalSystem.util.ExternalSystemApiUtil
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import com.intellij.ui.IconManager
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration
import org.jetbrains.plugins.gradle.settings.GradleLocalSettings
import org.jetbrains.plugins.gradle.util.GradleConstants
import java.nio.file.Path

/**
 * Generates images for the documentation instead of testing anything. Run it with `./gradlew generateScreenshots`: that task has its own JVM,
 * since the icons have to be activated before the first test of the JVM starts the application.
 */
abstract class ScreenshotTestCase : BasePlatformTestCase() {
    internal fun createRenderer(): ScreenshotRenderer {
        val outputDirectory = checkNotNull(System.getProperty(OUTPUT_DIRECTORY_PROPERTY)) { "Run the Gradle task 'generateScreenshots'" }
        return ScreenshotRenderer(Path.of(outputDirectory), testRootDisposable)
    }

    protected val rootPath: String get() = myFixture.tempDirFixture.getFile("")!!.path

    protected fun addFile(path: String, text: String): VirtualFile = myFixture.addFileToProject(path, text).virtualFile

    protected fun configureTestData(directory: String = "testData") {
        val configuration = TestDataPathsConfiguration.getInstance(project)
        configuration.testDataFiles = arrayOf("$rootPath/$directory")
    }

    /** An editor with all highlighting, gutter icons and folding regions of [file]. */
    protected fun createHighlightedEditor(file: VirtualFile): TextEditor {
        val editor = TextEditorProvider.getInstance().createEditor(project, file) as TextEditor
        Disposer.register(testRootDisposable, editor)
        highlight(editor)
        return editor
    }

    protected fun highlight(editor: TextEditor) {
        val psiFile = PsiManager.getInstance(project).findFile(editor.file!!)!!
        CodeInsightTestFixtureImpl.instantiateAndRun(psiFile, editor.editor, IntArray(0), false)
    }

    /** The actions that run tests are only available in Gradle projects. */
    protected fun configureGradle() {
        val settings = ExternalSystemApiUtil.getLocalSettings<GradleLocalSettings>(project, GradleConstants.SYSTEM_ID)
        val gradleProject = ExternalProjectPojo("kotlin", project.basePath!!)
        settings.availableProjects = mapOf(gradleProject to listOf(gradleProject))
    }

    private companion object {
        const val OUTPUT_DIRECTORY_PROPERTY = "screenshots.output"

        init {
            /* `AllIcons` keeps the icons of the manager that is active when the class is initialized. */
            IconManager.activate(null)
        }
    }
}
