package org.jetbrains.kotlin.test.helper.test.data.manager

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.kotlin.test.helper.actions.test.data.manager.TestDataFilesLookup
import org.jetbrains.kotlin.test.helper.actions.test.data.manager.TestDataManagerUpdateAction

class TestDataManagerActionTest : BasePlatformTestCase() {
    fun testUpdateDoesNotLookUpFiles() {
        val lookup = TestDataFilesLookup { throw AssertionError("The lookup would delay the menu") }

        assertTrue(isVisible(lookup))
    }

    fun testHiddenWithoutFilesAndLookup() {
        assertFalse(isVisible(lookup = null))
    }

    private fun isVisible(lookup: TestDataFilesLookup?): Boolean {
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(TestDataFilesLookup.DATA_KEY, lookup)
            .build()
        val action = TestDataManagerUpdateAction()
        val event = TestActionEvent.createTestEvent(action, context)
        action.update(event)
        return event.presentation.isEnabledAndVisible
    }
}
