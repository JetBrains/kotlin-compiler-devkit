package org.jetbrains.kotlin.test.helper.github

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * Icons for the review status of a branch's pull request — its code owners review, or its merge —
 * shown next to its pull request badge in the Remote Run tool window. The `_dark` variants next to
 * each path are picked up by [IconLoader] automatically.
 */
internal object CodeOwnersReviewIcons {
    private const val MISSING_REVIEWER_PATH = "/icons/codeOwnersMissingReviewer.svg"
    private const val AWAITING_REVIEW_PATH = "/icons/codeOwnersAwaitingReview.svg"
    private const val CHANGES_REQUESTED_PATH = "/icons/codeOwnersChangesRequested.svg"
    private const val APPROVED_PATH = "/icons/codeOwnersApproved.svg"
    private const val MISSING_COMMENT_PATH = "/icons/codeOwnersMissingComment.svg"
    private const val MERGED_PATH = "/icons/pullRequestMerged.svg"

    /**
     * A white circle: a code owners rule has no reviewer.
     */
    @JvmField
    val MissingReviewer: Icon = IconLoader.getIcon(MISSING_REVIEWER_PATH, CodeOwnersReviewIcons::class.java)

    /**
     * A yellow circle: a review is requested, or a code owner only commented.
     */
    @JvmField
    val AwaitingReview: Icon = IconLoader.getIcon(AWAITING_REVIEW_PATH, CodeOwnersReviewIcons::class.java)

    /**
     * A red circle: a code owner requested changes.
     */
    @JvmField
    val ChangesRequested: Icon = IconLoader.getIcon(CHANGES_REQUESTED_PATH, CodeOwnersReviewIcons::class.java)

    /**
     * A green circle: every code owners rule is approved.
     */
    @JvmField
    val Approved: Icon = IconLoader.getIcon(APPROVED_PATH, CodeOwnersReviewIcons::class.java)

    /**
     * A red cross: the code owners comment of the `kotlin-safemerge` bot is missing or unreadable.
     */
    @JvmField
    val MissingComment: Icon = IconLoader.getIcon(MISSING_COMMENT_PATH, CodeOwnersReviewIcons::class.java)

    /**
     * A purple circle: the pull request is merged, so its review is over.
     */
    @JvmField
    val Merged: Icon = IconLoader.getIcon(MERGED_PATH, CodeOwnersReviewIcons::class.java)
}
