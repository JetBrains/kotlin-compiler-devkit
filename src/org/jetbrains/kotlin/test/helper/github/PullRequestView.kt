package org.jetbrains.kotlin.test.helper.github

import org.jetbrains.kotlin.test.helper.MyBundle

/**
 * What the GitHub plugin can show of a pull request in the IDE.
 *
 * @property actionText the text of the action that opens the view.
 * @property actionDescription the description of the action that opens the view.
 */
internal enum class PullRequestView(val actionText: String, val actionDescription: String) {
    /**
     * The details in the "Pull requests" tool window.
     */
    DETAILS(
        MyBundle.message("teamcity.toolwindow.open.pull.request.in.ide.text"),
        MyBundle.message("teamcity.toolwindow.open.pull.request.in.ide.description"),
    ),

    /**
     * The conversation with its review threads, in an editor tab.
     */
    TIMELINE(
        MyBundle.message("teamcity.toolwindow.open.pull.request.timeline.text"),
        MyBundle.message("teamcity.toolwindow.open.pull.request.timeline.description"),
    ),
}
