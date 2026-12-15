package org.jetbrains.kotlin.test.helper.github

import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * The fixtures follow GitHub's REST listing of a branch's pull requests, of which only a few fields
 * are read; merged pull requests are closed ones with a merge date.
 */
class GitHubPullRequestListingTest {
    @Test
    fun readsThePullRequestsOfTheListing() {
        val listing = listing(
            pullRequest(10007, state = "closed", mergedAt = "2026-11-20T11:13:21Z"),
            pullRequest(9982, state = "closed", closedAt = "yesterday", headRepository = null),
        )

        assertEquals(
            listOf(
                ListedPullRequest(
                    number = 10007,
                    url = "https://github.com/JetBrains/kotlin/pull/10007",
                    title = "Title of #10007",
                    isOpen = false,
                    isMerged = true,
                    closedAt = Instant.parse("2026-11-20T11:13:21Z"),
                    headRefName = BRANCH_NAME,
                    headRepository = "JetBrains/kotlin",
                    baseRefName = "master",
                    baseRepository = "JetBrains/kotlin",
                ),
                ListedPullRequest(
                    number = 9982,
                    url = "https://github.com/JetBrains/kotlin/pull/9982",
                    title = "Title of #9982",
                    isOpen = false,
                    isMerged = false,
                    closedAt = null,
                    headRefName = BRANCH_NAME,
                    headRepository = null,
                    baseRefName = "master",
                    baseRepository = "JetBrains/kotlin",
                ),
            ),
            parsePullRequestListing(listing),
        )
    }

    @Test
    fun aListingWithoutANumberAndAStateForEveryPullRequestIsUnreadable() {
        assertNull(parsePullRequestListing("not json"))
        assertNull(parsePullRequestListing("""{"message": "Not Found"}"""))
        assertNull(parsePullRequestListing("""[1]"""))
        assertNull(parsePullRequestListing(listing(pullRequest(42), """{"state": "open"}""")))
        assertNull(parsePullRequestListing("""[{"number": "42", "state": "open"}]"""))
        assertNull(parsePullRequestListing("""[{"number": 42, "state": "draft"}]"""))
        assertEquals(emptyList(), parsePullRequestListing("[]"))
    }

    @Test
    fun readsASinglePullRequestLikeAListedOne() {
        assertEquals(listedPullRequests(pullRequest(42)).single(), parseListedPullRequest(pullRequest(42)))
        assertNull(parseListedPullRequest("not json"))
        assertNull(parseListedPullRequest("""{"message": "Not Found"}"""))
    }

    @Test
    fun readsTheNumbersOfACompleteSearchResult() {
        assertEquals(
            listOf(42L, 41L),
            parsePullRequestSearch(
                """{"total_count": 2, "incomplete_results": false, "items": [{"number": 42}, {"number": 41}]}"""
            ),
        )
        assertEquals(
            emptyList(),
            parsePullRequestSearch("""{"total_count": 0, "incomplete_results": false, "items": []}"""),
        )
    }

    @Test
    fun anIncompleteOrMalformedSearchResultIsUnreadable() {
        assertNull(parsePullRequestSearch("not json"))
        assertNull(parsePullRequestSearch("""{"message": "Validation Failed"}"""))
        assertNull(parsePullRequestSearch("""{"incomplete_results": true, "items": [{"number": 42}]}"""))
        assertNull(parsePullRequestSearch("""{"incomplete_results": false}"""))
        assertNull(parsePullRequestSearch("""{"incomplete_results": false, "items": [{"title": "No number"}]}"""))
    }

    @Test
    fun onlyOpenPullRequestsWithinTheKotlinRepositoryHaveAnOwnBranch() {
        val pullRequests = listedPullRequests(
            pullRequest(1, headRefName = "open"),
            pullRequest(2, headRefName = "closed", state = "closed"),
            pullRequest(3, headRefName = "fork", headRepository = "someone/kotlin"),
            pullRequest(4, headRefName = "deleted-fork", headRepository = null),
            pullRequest(5, headRefName = "into-fork", baseRepository = "someone/kotlin"),
        )

        assertEquals(setOf("open"), openPullRequestBranchNames(pullRequests))
    }

    @Test
    fun theOnlyOpenPullRequestIsResolvedByReadingIt() = runBlocking {
        val openPullRequest = OpenKotlinPullRequest(kotlinPullRequestUrl(42), HEAD_SHA, number = 42, title = "Title of #42")
        val readNumbers = mutableListOf<Long>()
        val pullRequests = listedPullRequests(
            pullRequest(42),
            pullRequest(41, state = "closed", mergedAt = "2026-11-20T11:13:21Z"),
        )

        val result = branchPullRequestResult(pullRequests, BRANCH_NAME) { number ->
            readNumbers += number
            OpenKotlinPullRequestResult.Found(openPullRequest)
        }

        assertEquals(BranchPullRequestResult.Open(openPullRequest), result)
        assertEquals(listOf(42L), readNumbers)
    }

    @Test
    fun anOpenPullRequestThatCannotBeReadIsNoPullRequest() = runBlocking {
        val pullRequests = listedPullRequests(pullRequest(42))

        assertEquals(
            BranchPullRequestResult.InvalidResponse,
            branchPullRequestResult(pullRequests, BRANCH_NAME) { OpenKotlinPullRequestResult.InvalidResponse },
        )
        assertEquals(
            BranchPullRequestResult.Failed("offline"),
            branchPullRequestResult(pullRequests, BRANCH_NAME) { OpenKotlinPullRequestResult.Failed("offline") },
        )
    }

    @Test
    fun severalOpenPullRequestsAreAmbiguous() = runBlocking {
        val pullRequests = listedPullRequests(pullRequest(42), pullRequest(43))

        assertEquals(BranchPullRequestResult.Ambiguous, branchPullRequestResult(pullRequests, BRANCH_NAME, ::noRead))
    }

    @Test
    fun withoutAnOpenPullRequestTheLatestOneCounts() = runBlocking {
        val pullRequests = listedPullRequests(
            pullRequest(9982, state = "closed"),
            pullRequest(10007, state = "closed", mergedAt = "2026-11-20T11:13:21Z", baseRefName = "2.3.20"),
        )

        assertEquals(
            BranchPullRequestResult.Merged(
                MergedKotlinPullRequest(
                    url = kotlinPullRequestUrl(10007),
                    number = 10007,
                    baseBranchName = "2.3.20",
                    title = "Title of #10007",
                    closedAt = Instant.parse("2026-11-20T11:13:21Z"),
                )
            ),
            branchPullRequestResult(pullRequests, BRANCH_NAME, ::noRead),
        )
    }

    @Test
    fun aLaterPullRequestClosedWithoutMergingMeansTheBranchMovedOn() = runBlocking {
        val pullRequests = listedPullRequests(
            pullRequest(9982, state = "closed", mergedAt = "2026-11-19T15:49:00Z"),
            pullRequest(10007, state = "closed", closedAt = "2026-11-21T08:00:00Z"),
        )

        assertEquals(
            BranchPullRequestResult.Closed(
                ClosedKotlinPullRequest(
                    number = 10007,
                    title = "Title of #10007",
                    closedAt = Instant.parse("2026-11-21T08:00:00Z"),
                )
            ),
            branchPullRequestResult(pullRequests, BRANCH_NAME, ::noRead),
        )
    }

    @Test
    fun pullRequestsFromOtherRepositoriesOrBranchesDoNotCount() = runBlocking {
        val mergedAt = "2026-11-20T11:13:21Z"
        val pullRequests = listedPullRequests(
            pullRequest(9982, state = "closed", mergedAt = mergedAt),
            pullRequest(10001, state = "closed", headRepository = "someone/kotlin"),
            pullRequest(10002, state = "closed", headRepository = null),
            pullRequest(10003, state = "closed", headRefName = "other-branch"),
            pullRequest(10004, state = "closed", baseRepository = "someone/kotlin"),
        )

        assertEquals(
            BranchPullRequestResult.Merged(
                MergedKotlinPullRequest(
                    url = kotlinPullRequestUrl(9982),
                    number = 9982,
                    baseBranchName = "master",
                    title = "Title of #9982",
                    closedAt = Instant.parse(mergedAt),
                )
            ),
            branchPullRequestResult(pullRequests, BRANCH_NAME, ::noRead),
        )
        assertEquals(BranchPullRequestResult.NotFound, branchPullRequestResult(emptyList(), BRANCH_NAME, ::noRead))
    }

    @Test
    fun aMergedPullRequestWithAnUnexpectedUrlOrWithoutABaseBranchIsAnInvalidResponse() = runBlocking {
        val mergedAt = "2026-11-20T11:13:21Z"

        assertEquals(
            BranchPullRequestResult.InvalidResponse,
            branchPullRequestResult(
                listedPullRequests(
                    pullRequest(42, state = "closed", mergedAt = mergedAt, url = kotlinPullRequestUrl(43))
                ),
                BRANCH_NAME,
                ::noRead,
            ),
        )
        assertEquals(
            BranchPullRequestResult.InvalidResponse,
            branchPullRequestResult(
                listedPullRequests(pullRequest(42, state = "closed", mergedAt = mergedAt, baseRefName = null)),
                BRANCH_NAME,
                ::noRead,
            ),
        )
    }

    @Test
    fun readsTheCompareUrlOfABranchWithoutAPullRequest() {
        assertEquals(
            "https://github.com/JetBrains/kotlin/compare/master...rr/alice/KT-12345",
            kotlinPullRequestCompareUrl("rr/alice/KT-12345"),
        )
    }

    @Test
    fun readsTheDeltaUrlOfAPullRequest() {
        assertEquals(
            "https://delta.labs.jb.gg/#/JetBrains/kotlin/pull/10625",
            kotlinPullRequestDeltaUrl(10625),
        )
    }

    @Test
    fun percentEncodesSpecialCharactersOfTheCompareUrlBranch() {
        assertEquals(
            "https://github.com/JetBrains/kotlin/compare/master...fix%23123",
            kotlinPullRequestCompareUrl("fix#123"),
        )
    }

    private fun noRead(number: Long): OpenKotlinPullRequestResult = fail("Pull request #$number must not be read")

    private fun listedPullRequests(vararg pullRequests: String): List<ListedPullRequest> =
        parsePullRequestListing(listing(*pullRequests)) ?: fail("The listing must be readable")

    private fun listing(vararg pullRequests: String): String = pullRequests.joinToString(prefix = "[", postfix = "]")

    private fun pullRequest(
        number: Long,
        state: String = "open",
        mergedAt: String? = null,
        closedAt: String? = mergedAt,
        url: String = kotlinPullRequestUrl(number),
        headRefName: String = BRANCH_NAME,
        headRepository: String? = "JetBrains/kotlin",
        baseRefName: String? = "master",
        baseRepository: String = "JetBrains/kotlin",
    ): String = """
        {
          "number": $number,
          "state": "$state",
          "html_url": "$url",
          "title": "Title of #$number",
          "merged_at": ${mergedAt?.let { "\"$it\"" } ?: "null"},
          "closed_at": ${closedAt?.let { "\"$it\"" } ?: "null"},
          "head": {"ref": "$headRefName", "sha": "$HEAD_SHA", "repo": ${repository(headRepository)}},
          "base": {"ref": ${baseRefName?.let { "\"$it\"" } ?: "null"}, "repo": ${repository(baseRepository)}}
        }
    """.trimIndent()

    private fun repository(nameWithOwner: String?): String =
        nameWithOwner?.let { """{"full_name": "$it"}""" } ?: "null"

    private companion object {
        const val BRANCH_NAME = "rr/alice/KT-12345"
        const val HEAD_SHA = "0123456789abcdef0123456789abcdef01234567"
    }
}
