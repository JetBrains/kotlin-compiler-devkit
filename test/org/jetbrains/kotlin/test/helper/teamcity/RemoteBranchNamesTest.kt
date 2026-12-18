package org.jetbrains.kotlin.test.helper.teamcity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteBranchNamesTest {
    private val names = RemoteBranchNames(mapOf("feature" to "KT-1", "copy" to "KT-1", "same" to "same"))

    @Test
    fun localBranchesHaveTheValuesOfTheirRemoteBranches() {
        val values = mapOf("KT-1" to 1, "same" to 2, "remote-only" to 3)

        assertEquals(mapOf("feature" to 1, "copy" to 1, "same" to 2, "remote-only" to 3), names.byListedName(values))
    }

    @Test
    fun aLocalBranchDoesNotHaveTheValueOfAnotherRemoteBranchOfItsName() {
        assertEquals(emptyMap(), names.byListedName(mapOf("feature" to 1)))
    }

    @Test
    fun buildsAreListedUnderEveryLocalBranchOfTheirRemoteBranch() {
        val listedBranchNames = names.withListedNames(listOf(build("KT-1"), build("remote-only"), build("same")))
            .map { build -> build.branchName }

        assertEquals(listOf("feature", "copy", "remote-only", "same"), listedBranchNames)
    }

    @Test
    fun buildsLaunchedUnderTheLocalNameStayListed() {
        assertEquals(listOf(build("feature")), names.withListedNames(listOf(build("feature"))))
    }

    @Test
    fun onlyRemoteBranchesOfLocalOnesAreNotListedThemselves() {
        assertTrue(names.hasLocalBranch("KT-1"))
        assertTrue(names.hasLocalBranch("same"))
        assertFalse(names.hasLocalBranch("remote-only"))
    }

    @Test
    fun onlyDifferingRemoteNamesAreShown() {
        assertEquals("KT-1", names.remoteName("feature"))
        assertEquals("remote-only", names.remoteName("remote-only"))
        assertEquals(mapOf("feature" to "KT-1", "copy" to "KT-1"), names.differingRemoteNames)
    }

    private fun build(branchName: String) = RememberedTeamCityBuild(
        buildId = "1",
        webUrl = "https://buildserver.example/build/1",
        branchName = branchName,
        launchTimestamp = 1,
    )
}
