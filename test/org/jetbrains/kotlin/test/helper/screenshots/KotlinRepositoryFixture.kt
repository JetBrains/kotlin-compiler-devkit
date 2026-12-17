@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.NioFiles
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import git4idea.repo.GitRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.future
import org.jetbrains.kotlin.test.helper.git.kotlinMonorepoRepository
import java.nio.file.Files
import java.nio.file.Path

/** An empty Git repository which the plugin takes for a checkout of the Kotlin repository, because of its remote. */
internal class KotlinRepositoryFixture {
    private val root: Path = Files.createTempDirectory("screenshots-kotlin").toRealPath()

    fun create(project: Project, parentDisposable: Disposable, branches: Collection<String>, currentBranch: String): GitRepository {
        VfsRootAccess.allowRootAccess(parentDisposable, root.toString())
        git("init", "-b", "master")
        git("-c", "user.name=Example", "-c", "user.email=example@example.com", "commit", "--allow-empty", "-m", "Initial commit")
        git("remote", "add", "origin", "https://github.com/JetBrains/kotlin.git")
        for (branch in branches) git("branch", branch)
        git("checkout", currentBranch)

        ProjectLevelVcsManager.getInstance(project).setDirectoryMappings(listOf(VcsDirectoryMapping(root.toString(), "Git")))
        PlatformTestUtil.waitForFuture(
            CoroutineScope(Dispatchers.Default).future { VcsRepositoryManager.getInstance(project).ensureUpToDate(force = true) }
        )
        return checkNotNull(project.kotlinMonorepoRepository())
    }

    fun delete(project: Project) {
        ProjectLevelVcsManager.getInstance(project).setDirectoryMappings(emptyList())
        NioFiles.deleteRecursively(root)
    }

    private fun git(vararg arguments: String) {
        val process = ProcessBuilder("git", *arguments).directory(root.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}: $output" }
    }
}
