package org.jetbrains.kotlin.test.helper.github

import org.jetbrains.kotlin.test.helper.MyBundle
import java.net.URLEncoder
import java.time.Instant

internal const val GITHUB_URL: String = "github.com"
internal const val GITHUB_KOTLIN_REPOSITORY_OWNER: String = "JetBrains"
internal const val GITHUB_KOTLIN_REPOSITORY_NAME: String = "kotlin"
internal const val GITHUB_KOTLIN_REPOSITORY: String = "$GITHUB_KOTLIN_REPOSITORY_OWNER/$GITHUB_KOTLIN_REPOSITORY_NAME"

/**
 * The web URL of a `JetBrains/kotlin` pull request; a pull request with any other URL is a malformed answer.
 */
internal fun kotlinPullRequestUrl(number: Long): String = "https://$GITHUB_URL/$GITHUB_KOTLIN_REPOSITORY/pull/$number"

/**
 * The web URL of a `JetBrains/kotlin` pull request in Delta, the pull request review tool.
 */
internal fun kotlinPullRequestDeltaUrl(number: Long): String =
    "https://delta.labs.jb.gg/#/$GITHUB_KOTLIN_REPOSITORY/pull/$number"

/**
 * The web URL of the GitHub compare page that creates a `JetBrains/kotlin` pull request for
 * [branchName]; `master` is the repository's default branch. Slashes stay literal, like in the
 * compare URLs of branches with a slash in their name, everything else is percent-encoded.
 */
internal fun kotlinPullRequestCompareUrl(branchName: String): String {
    val encodedBranchName = URLEncoder.encode(branchName, Charsets.UTF_8)
        .replace("+", "%20")
        .replace("%2F", "/")
    return "https://$GITHUB_URL/$GITHUB_KOTLIN_REPOSITORY/compare/master...$encodedBranchName"
}

/**
 * An open pull request of a branch.
 *
 * @property unresolvedThreadCount how many of the latest 100 review threads are neither resolved nor
 * outdated, as the GitHub plugin counts them.
 */
internal data class OpenKotlinPullRequest(
    val url: String,
    val headSha: String,
    val number: Long,
    val title: String,
    val unresolvedThreadCount: Int = 0,
)

internal sealed interface OpenKotlinPullRequestResult {
    data class Found(val pullRequest: OpenKotlinPullRequest) : OpenKotlinPullRequestResult
    data object NotFound : OpenKotlinPullRequestResult
    data object Ambiguous : OpenKotlinPullRequestResult
    data object InvalidResponse : OpenKotlinPullRequestResult
    data class Failed(val message: String) : OpenKotlinPullRequestResult
}

/**
 * A merged pull request of a branch.
 *
 * @property baseBranchName the branch the pull request was merged into.
 * @property closedAt when the pull request was merged, or null when that is unknown.
 */
internal data class MergedKotlinPullRequest(
    val url: String,
    val number: Long,
    val baseBranchName: String,
    val title: String,
    val closedAt: Instant? = null,
)

/**
 * A pull request of a branch that was closed without merging it.
 *
 * @property closedAt when the pull request was closed, or null when that is unknown.
 */
internal data class ClosedKotlinPullRequest(val number: Long, val title: String, val closedAt: Instant?)

/**
 * The pull request that decides about a branch: its open pull request or, when it has none, its
 * latest one, which is either merged or closed. As for [OpenKotlinPullRequestResult], ambiguous,
 * unreadable or failed lookups must never be treated as a pull request.
 */
internal sealed interface BranchPullRequestResult {
    data class Open(val pullRequest: OpenKotlinPullRequest) : BranchPullRequestResult
    data class Merged(val pullRequest: MergedKotlinPullRequest) : BranchPullRequestResult
    data class Closed(val pullRequest: ClosedKotlinPullRequest) : BranchPullRequestResult
    data object NotFound : BranchPullRequestResult
    data object Ambiguous : BranchPullRequestResult
    data object InvalidResponse : BranchPullRequestResult
    data class Failed(val message: String) : BranchPullRequestResult
}

internal fun OpenKotlinPullRequestResult.toBranchPullRequestResult(): BranchPullRequestResult = when (this) {
    is OpenKotlinPullRequestResult.Found -> BranchPullRequestResult.Open(pullRequest)
    OpenKotlinPullRequestResult.NotFound -> BranchPullRequestResult.NotFound
    OpenKotlinPullRequestResult.Ambiguous -> BranchPullRequestResult.Ambiguous
    OpenKotlinPullRequestResult.InvalidResponse -> BranchPullRequestResult.InvalidResponse
    is OpenKotlinPullRequestResult.Failed -> BranchPullRequestResult.Failed(message)
}

/**
 * The head branches of the user's own open pull requests; a failed lookup must never be treated as
 * having none.
 */
internal sealed interface OwnPullRequestBranchesResult {
    data class Found(val branchNames: Set<String>) : OwnPullRequestBranchesResult
    data class Failed(val message: String) : OwnPullRequestBranchesResult
}

/**
 * The pull request a listed branch is shown with.
 */
internal sealed interface BranchPullRequest {
    val url: String

    val number: Long

    val title: String

    /**
     * Tells in the tooltip of the branch which kind of pull request it has.
     */
    val toolTipText: String

    /**
     * The open pull request of the branch with its code owners review, which is null until it could
     * be read once.
     */
    data class Open(
        val pullRequest: OpenKotlinPullRequest,
        val codeOwnersReview: CodeOwnersReview?,
    ) : BranchPullRequest {
        override val url: String get() = pullRequest.url

        override val number: Long get() = pullRequest.number

        override val title: String get() = pullRequest.title

        override val toolTipText: String get() = MyBundle.message("teamcity.window.branch.pull.request.tooltip")
    }

    /**
     * The merged pull request of a branch without an open one; it has no review left to read.
     */
    data class Merged(val pullRequest: MergedKotlinPullRequest) : BranchPullRequest {
        override val url: String get() = pullRequest.url

        override val number: Long get() = pullRequest.number

        override val title: String get() = pullRequest.title

        override val toolTipText: String get() = MyBundle.message("teamcity.window.branch.merged.pull.request.tooltip")
    }
}

/**
 * A branch without an open pull request whose latest one is merged or closed.
 *
 * @property closedAt when the pull request was merged or closed, or null when that is unknown.
 */
internal data class FinishedPullRequestBranch(
    val branchName: String,
    val pullRequestNumber: Long,
    val pullRequestTitle: String,
    val isMerged: Boolean,
    val closedAt: Instant?,
)

/**
 * @property uncheckedBranchCount how many of the requested branches could not be looked up.
 */
internal data class FinishedPullRequestBranches(
    val branches: List<FinishedPullRequestBranch>,
    val uncheckedBranchCount: Int,
)

/**
 * The outcome of opening a branch's pull request in the GitHub plugin's "Pull requests" tool window.
 */
internal sealed interface OpenPullRequestInToolWindowResult {
    /**
     * The pull request was resolved and its opening in the tool window was scheduled; connecting the
     * tool window may still ask for a repository and an account first.
     */
    data object Opened : OpenPullRequestInToolWindowResult

    data class Failed(val message: String) : OpenPullRequestInToolWindowResult
}

internal sealed interface CodeOwnersReviewResult {
    data class Found(val review: CodeOwnersReview) : CodeOwnersReviewResult
    data class Failed(val message: String) : CodeOwnersReviewResult
}
