package org.jetbrains.kotlin.test.helper.actions

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.ui.ChangesBrowserBase
import com.intellij.openapi.vcs.changes.ui.VcsTreeModelData
import org.jetbrains.kotlin.test.helper.services.TestDataRunnerService

/**
 * Runs the tests for all changed files, regardless of which of them are selected: the ones shown in the changes browser
 * the action is invoked in (e.g. the changes of the selected commits in the Git log), or the local changes otherwise.
 */
class RunAllChangedTestsAction : GradleOnlyAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val changesBrowser = e.getData(ChangesBrowserBase.DATA_KEY)
        val changedFiles = if (changesBrowser != null) {
            VcsTreeModelData.all(changesBrowser.viewer)
                .iterateUserObjects(Change::class.java)
                .mapNotNull { it.afterRevision?.file?.virtualFile }
                .distinct()
        } else {
            ChangeListManager.getInstance(project).affectedFiles
        }

        project.service<TestDataRunnerService>().collectAndRunAllTests(e, changedFiles, debug = false)
    }
}