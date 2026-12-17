package org.jetbrains.kotlin.test.helper.actions.test.data.manager

import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.vfs.VirtualFile

/**
 * Finds the test data files the test data manager actions apply to. Places where that is too slow for showing a menu
 * provide it instead of the selected files: the files are only looked up once an action is performed.
 */
fun interface TestDataFilesLookup {
    /**
     * Called in a background read action in smart mode, possibly several times.
     */
    fun findFiles(): List<VirtualFile>

    companion object {
        val DATA_KEY: DataKey<TestDataFilesLookup> = DataKey.create("KotlinCompilerDevKit.TestDataFilesLookup")
    }
}
