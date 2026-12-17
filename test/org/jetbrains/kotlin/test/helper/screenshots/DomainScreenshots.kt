package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.ide.projectView.impl.GroupByTypeComparator
import com.intellij.ide.projectView.impl.ProjectViewTree
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.tree.AsyncTreeModel
import com.intellij.ui.tree.StructureTreeModel
import com.intellij.util.ui.tree.TreeUtil
import org.jetbrains.kotlin.test.helper.domain.Domain
import org.jetbrains.kotlin.test.helper.domain.DomainBuildStatus
import org.jetbrains.kotlin.test.helper.domain.DomainBuildStatusService
import org.jetbrains.kotlin.test.helper.domain.DomainProjectService
import org.jetbrains.kotlin.test.helper.domain.DomainProjectViewPane
import org.jetbrains.kotlin.test.helper.domain.DomainTreeStructure
import org.jetbrains.kotlin.test.helper.domain.domainDeclarationOrderComparator
import java.io.File

class DomainScreenshots : ScreenshotTestCase() {
    /** Of its own, since the files are in the directory of the project. */
    private val projectDescriptor = LightProjectDescriptor()

    override fun getProjectDescriptor(): LightProjectDescriptor = projectDescriptor

    override fun tearDown() {
        val directories = DIRECTORIES.map { File(project.basePath!!, it) }
        try {
            DomainBuildStatusService.getInstance(project).updateStatuses(emptyMap())
            super.tearDown()
        } finally {
            directories.forEach(FileUtil::delete)
        }
    }

    fun testDomainView() {
        WriteAction.runAndWait<RuntimeException> {
            val root = LocalFileSystem.getInstance().findFileByPath(project.basePath!!)!!
            for (path in FILES) {
                val directory = VfsUtil.createDirectoryIfMissing(root, path.substringBeforeLast('/'))
                directory.createChildData(this, path.substringAfterLast('/'))
            }
            for (name in DIRECTORIES) ModuleRootModificationUtil.addContentRoot(module, VfsUtil.createDirectoryIfMissing(root, name))
            root.findFileByRelativePath("repo/domains.yaml")!!.setBinaryContent("ignore:\n  - compiler/fir/README.md\n".toByteArray())
            root.findChild("repo")!!.createChildData(this, "domains.dump.txt").setBinaryContent(DUMP.toByteArray())
        }
        val service = DomainProjectService.getInstance(project)
        PlatformTestUtil.waitWithEventsDispatching("No domains", { service.dump.entries.isNotEmpty() }, 10)
        DomainBuildStatusService.getInstance(project).updateStatuses(
            mapOf(
                Domain.of("Compiler") to DomainBuildStatus(isSuccess = true, statusText = "Tests passed: 94190", webUrl = ""),
                Domain.of("Js") to DomainBuildStatus(isSuccess = false, statusText = "Tests failed: 3", webUrl = ""),
                Domain.of("Gradle") to DomainBuildStatus(isSuccess = true, statusText = "Tests passed: 5210", webUrl = ""),
            )
        )

        val renderer = createRenderer()
        val structure = DomainTreeStructure(project, DomainProjectViewPane.VIEW_ID)
        val comparator = domainDeclarationOrderComparator(GroupByTypeComparator(project, DomainProjectViewPane.VIEW_ID))
        val tree = ProjectViewTree(AsyncTreeModel(StructureTreeModel(structure, comparator, testRootDisposable), testRootDisposable))
        tree.isRootVisible = false
        PlatformTestUtil.waitWhileBusy(tree)
        PlatformTestUtil.waitForPromise(TreeUtil.promiseExpand(tree, 5))
        renderer.render(ScrollPaneFactory.createScrollPane(tree, true), 420, 400, "domain_view")
    }

    private companion object {
        val DIRECTORIES = listOf("compiler", "js", "libraries", "repo")

        val FILES = listOf(
            "compiler/fir/README.md",
            "compiler/fir/FirSession.kt",
            "compiler/ir/IrElement.kt",
            "js/js.translator/Translation.kt",
            "libraries/tools/kotlin-gradle-plugin/KotlinPlugin.kt",
            "repo/domains.yaml",
        )

        val DUMP = """
            Compiler:
            - compiler/fir
            - compiler/ir
            Js:
            - js
            Gradle:
            - libraries/tools/kotlin-gradle-plugin
        """.trimIndent()
    }
}
