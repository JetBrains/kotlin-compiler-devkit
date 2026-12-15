package org.jetbrains.kotlin.test.helper.github

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * A pull request as GitHub's REST listing of a repository's pull requests returns it; only used to
 * resolve the pull request a branch is shown with.
 *
 * @property headRepository the `owner/name` of the head repository, which GitHub omits once it is deleted.
 */
internal data class ListedPullRequest(
    val number: Long,
    val url: String?,
    val title: String?,
    val isOpen: Boolean,
    val isMerged: Boolean,
    val closedAt: Instant?,
    val headRefName: String?,
    val headRepository: String?,
    val baseRefName: String?,
    val baseRepository: String?,
)

/**
 * Reads one page of `GET /repos/{owner}/{repo}/pulls`. Null unless it is a JSON array of pull
 * requests that each have a number and a state: skipping one could skip the open pull request.
 */
internal fun parsePullRequestListing(json: String): List<ListedPullRequest>? {
    val elements = try {
        Json.parseToJsonElement(json) as? JsonArray
    } catch (_: SerializationException) {
        null
    } ?: return null

    return elements.map { element -> listedPullRequestOf(element as? JsonObject ?: return null) ?: return null }
}

/**
 * Reads the single pull request of `GET /repos/{owner}/{repo}/pulls/{number}`, as strictly as
 * [parsePullRequestListing].
 */
internal fun parseListedPullRequest(json: String): ListedPullRequest? =
    parseJsonObjectOrNull(json)?.let(::listedPullRequestOf)

/**
 * Reads the numbers of the pull requests that `GET /search/issues` found; the search tells neither
 * their head branch nor their head repository. Null unless the result is readable and complete:
 * GitHub returns only a part of the matches when the search times out.
 */
internal fun parsePullRequestSearch(json: String): List<Long>? {
    val root = parseJsonObjectOrNull(json) ?: return null
    if ((root["incomplete_results"] as? JsonPrimitive)?.content != "false") return null
    val items = root["items"] as? JsonArray ?: return null

    return items.map { item -> (item as? JsonObject)?.longOrNull("number") ?: return null }
}

/**
 * The head branches of the open ones among [pullRequests]. Only pull requests whose head and base
 * repository are both `JetBrains/kotlin` count: TeamCity does not build the branches of forks.
 */
internal fun openPullRequestBranchNames(pullRequests: List<ListedPullRequest>): Set<String> =
    pullRequests
        .filter { pullRequest ->
            pullRequest.isOpen &&
                pullRequest.headRepository == GITHUB_KOTLIN_REPOSITORY &&
                pullRequest.baseRepository == GITHUB_KOTLIN_REPOSITORY
        }
        .mapNotNullTo(mutableSetOf()) { pullRequest -> pullRequest.headRefName }

private fun listedPullRequestOf(pullRequest: JsonObject): ListedPullRequest? {
    val head = pullRequest["head"] as? JsonObject
    val base = pullRequest["base"] as? JsonObject

    return ListedPullRequest(
        number = pullRequest.longOrNull("number") ?: return null,
        url = pullRequest.stringOrNull("html_url"),
        title = pullRequest.stringOrNull("title"),
        isOpen = when (pullRequest.stringOrNull("state")) {
            "open" -> true
            "closed" -> false
            else -> return null
        },
        isMerged = pullRequest.stringOrNull("merged_at") != null,
        closedAt = pullRequest.stringOrNull("closed_at")?.let(::parseInstantOrNull),
        headRefName = head?.stringOrNull("ref"),
        headRepository = head?.repositoryName(),
        baseRefName = base?.stringOrNull("ref"),
        baseRepository = base?.repositoryName(),
    )
}

private fun parseJsonObjectOrNull(json: String): JsonObject? =
    try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

/**
 * Resolves a branch from the listing of the pull requests with the branch as head. Its only open
 * pull request is read by [readOpenPullRequest], so it is resolved as strictly as by
 * [GitHubPullRequestSource.findOpenPullRequest]; without one, the latest pull request counts.
 */
internal suspend fun branchPullRequestResult(
    pullRequests: List<ListedPullRequest>,
    branchName: String,
    readOpenPullRequest: suspend (number: Long) -> OpenKotlinPullRequestResult,
): BranchPullRequestResult {
    val openPullRequests = pullRequests.filter { pullRequest -> pullRequest.isOpen }

    return when (openPullRequests.size) {
        0 -> finishedPullRequestResult(pullRequests, branchName)
        1 -> readOpenPullRequest(openPullRequests.single().number).toBranchPullRequestResult()
        else -> BranchPullRequestResult.Ambiguous
    }
}

/**
 * Only the latest pull request of the branch decides — GitHub numbers pull requests in the order
 * they are opened: when it was closed without merging, the branch moved on from any earlier merged
 * one. Only pull requests whose head and base repository are both `JetBrains/kotlin` count.
 */
private fun finishedPullRequestResult(
    pullRequests: List<ListedPullRequest>,
    branchName: String,
): BranchPullRequestResult {
    val latest = pullRequests
        .filter { pullRequest ->
            pullRequest.headRefName == branchName &&
                pullRequest.headRepository == GITHUB_KOTLIN_REPOSITORY &&
                pullRequest.baseRepository == GITHUB_KOTLIN_REPOSITORY
        }
        .maxByOrNull { pullRequest -> pullRequest.number } ?: return BranchPullRequestResult.NotFound

    if (!latest.isMerged) {
        return BranchPullRequestResult.Closed(
            ClosedKotlinPullRequest(latest.number, latest.title.orEmpty(), latest.closedAt)
        )
    }

    val url = latest.url?.takeIf { url -> url == kotlinPullRequestUrl(latest.number) }
        ?: return BranchPullRequestResult.InvalidResponse
    val baseBranchName = latest.baseRefName?.takeIf(String::isNotEmpty)
        ?: return BranchPullRequestResult.InvalidResponse

    return BranchPullRequestResult.Merged(
        MergedKotlinPullRequest(url, latest.number, baseBranchName, latest.title.orEmpty(), latest.closedAt)
    )
}

private fun parseInstantOrNull(text: String): Instant? =
    try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }

private fun JsonObject.repositoryName(): String? = (get("repo") as? JsonObject)?.stringOrNull("full_name")

private fun JsonObject.stringOrNull(key: String): String? {
    val value = get(key) as? JsonPrimitive ?: return null
    return if (value.isString) value.content else null
}

private fun JsonObject.longOrNull(key: String): Long? {
    val value = get(key) as? JsonPrimitive ?: return null
    return if (value.isString) null else value.content.toLongOrNull()
}
