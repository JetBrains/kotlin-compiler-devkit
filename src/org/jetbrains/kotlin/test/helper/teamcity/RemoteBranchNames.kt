package org.jetbrains.kotlin.test.helper.teamcity

/**
 * Translates between the names of the branches listed in the tool window and the names GitHub and
 * TeamCity know them by: a local branch is listed by its own name, but its upstream can have another
 * one. Branches that do not exist locally are listed by their remote name.
 *
 * @property remoteNamesByLocalBranch the remote name of every local branch.
 */
internal data class RemoteBranchNames(private val remoteNamesByLocalBranch: Map<String, String>) {
    private val localNamesByRemoteBranch: Map<String, List<String>> =
        remoteNamesByLocalBranch.entries.groupBy({ (_, remoteName) -> remoteName }, { (localName, _) -> localName })

    fun remoteName(listedName: String): String = remoteNamesByLocalBranch[listedName] ?: listedName

    /**
     * The remote names of the local branches for which it differs from their own.
     */
    val differingRemoteNames: Map<String, String>
        get() = remoteNamesByLocalBranch.filter { (localName, remoteName) -> localName != remoteName }

    fun hasLocalBranch(remoteName: String): Boolean = remoteName in localNamesByRemoteBranch

    /**
     * The branches that list the builds of the branch [remoteName]: the local branches it belongs to
     * or, without any, the branch itself. That is also the local branch of that name if its builds
     * were launched before it got its current upstream.
     */
    fun listedNames(remoteName: String): List<String> = localNamesByRemoteBranch[remoteName] ?: listOf(remoteName)

    /**
     * Unlike for builds, only the current upstream of a local branch counts.
     */
    fun <T : Any> byListedName(valuesByRemoteName: Map<String, T>): Map<String, T> {
        val valuesOfRemoteBranches = valuesByRemoteName.filterKeys { name ->
            !hasLocalBranch(name) && name !in remoteNamesByLocalBranch
        }
        val valuesOfLocalBranches = remoteNamesByLocalBranch.mapNotNull { (localName, remoteName) ->
            valuesByRemoteName[remoteName]?.let { value -> localName to value }
        }
        return valuesOfRemoteBranches + valuesOfLocalBranches
    }

    /**
     * The [builds] with the names of the branches that list them; a build is repeated for every one.
     */
    fun withListedNames(builds: List<RememberedTeamCityBuild>): List<RememberedTeamCityBuild> =
        builds.flatMap { build -> listedNames(build.branchName).map { name -> build.copy(branchName = name) } }
}
