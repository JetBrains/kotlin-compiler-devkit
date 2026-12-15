package org.jetbrains.kotlin.test.helper.git

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class BranchCommitTimesTest {
    @Test
    fun readsTheCommitTimeOfEveryLocalBranch() {
        assertEquals(
            mapOf(
                "master" to Instant.ofEpochSecond(1797333576),
                "rr/alice/KT-12345" to Instant.ofEpochSecond(1793787933),
            ),
            parseBranchCommitTimes(
                listOf("1797333576 refs/heads/master", "1793787933 refs/heads/rr/alice/KT-12345")
            ),
        )
    }

    @Test
    fun skipsOtherLines() {
        assertEquals(
            emptyMap(),
            parseBranchCommitTimes(
                listOf("", "1797333576", "1797333576 refs/heads/", "1797333576 refs/tags/v1", "now refs/heads/master")
            ),
        )
    }
}
