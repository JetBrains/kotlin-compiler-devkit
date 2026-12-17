package org.jetbrains.kotlin.test.helper.codeowners

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.concurrency.annotations.RequiresReadLock
import org.jetbrains.kotlin.test.helper.domain.RepositoryPath
import org.jetbrains.kotlin.test.helper.domain.RepositoryRoot

internal const val CODE_OWNERS_PATH = ".space/CODEOWNERS"

/**
 * A page on GitHub that shows who a [CodeOwner] is.
 */
internal data class GitHubPage(val title: String, val url: String)

/**
 * @property displayName the name to show for this owner.
 * @property gitHubPages the pages of this owner; empty if the GitHub login of a user is not known.
 */
internal sealed interface CodeOwner {
    val displayName: String
    val gitHubPages: List<GitHubPage>

    /**
     * A team which exists under the same name in the JetBrains organization on GitHub.
     */
    data class Team(val name: String) : CodeOwner {
        override val displayName: String get() = name

        override val gitHubPages: List<GitHubPage>
            get() = listOf(GitHubPage(name, "https://github.com/orgs/JetBrains/teams/${name.lowercase().replace(' ', '-')}"))
    }

    /**
     * A team of external collaborators. It does not exist on GitHub, so `SPACE_TO_GITHUB_OWNER` lists its [members].
     */
    data class VirtualTeam(val name: String, val members: List<String>) : CodeOwner {
        override val displayName: String get() = name

        override val gitHubPages: List<GitHubPage>
            get() = members.map { login -> GitHubPage("$login ($name)", userUrl(login)) }
    }

    data class User(val email: String, val gitHubLogin: String?) : CodeOwner {
        override val displayName: String get() = email.substringBefore('@')

        override val gitHubPages: List<GitHubPage>
            get() = listOfNotNull(gitHubLogin?.let { login -> GitHubPage("$displayName ($login)", userUrl(login)) })
    }
}

private fun userUrl(login: String): String = "https://github.com/$login"

/**
 * @property owners empty if files matching the [pattern] don't need a review.
 * @property line the zero-based line of the rule in the file.
 */
internal class CodeOwnershipRule(val pattern: String, val owners: List<CodeOwner>, val line: Int) {
    private val regex = compilePattern(pattern)

    fun matches(path: RepositoryPath): Boolean = regex.matches(path.relativePathString)
}

internal class CodeOwners(val rules: List<CodeOwnershipRule>) {
    /**
     * As in `.gitignore`, the last matching rule wins.
     */
    fun ruleFor(path: RepositoryPath): CodeOwnershipRule? = rules.lastOrNull { it.matches(path) }
}

/**
 * Reads the format described at the top of `.space/CODEOWNERS` in the Kotlin repository.
 *
 * Directives are comments. Those that don't change who reviews a file are ignored: `UNKNOWN` paths belong to the
 * owner of the enclosing rule, and `NO_OWNER` is always followed by a rule without owners.
 */
internal fun parseCodeOwners(text: String): CodeOwners {
    val loginsByEmail = mutableMapOf<String, String>()
    val membersByTeam = mutableMapOf<String, List<String>>()
    val rules = mutableListOf<RawRule>()

    for ((lineNumber, rawLine) in text.lineSequence().withIndex()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue

        if (!line.startsWith('#')) {
            /* A space always ends the pattern, also in the Kotlin repository. */
            val pattern = line.substringBefore(' ')
            rules += RawRule(pattern, parseNames(line.removePrefix(pattern)), lineNumber)
            continue
        }

        directiveValue(line, "USER_OWNER")?.let { value ->
            val names = parseNames(value)
            if (names.size == 2) loginsByEmail[names[0]] = names[1]
        }
        directiveValue(line, "SPACE_TO_GITHUB_OWNER")?.let { value ->
            val names = parseNames(value)
            if (names.size > 1) membersByTeam[names.first()] = names.drop(1)
        }
    }

    fun resolve(name: String): CodeOwner {
        val members = membersByTeam[name]
        return when {
            members != null -> CodeOwner.VirtualTeam(name, members)
            '@' in name -> CodeOwner.User(name, loginsByEmail[name])
            else -> CodeOwner.Team(name)
        }
    }

    return CodeOwners(rules.map { rule -> CodeOwnershipRule(rule.pattern, rule.owners.map(::resolve), rule.line) })
}

private class RawRule(val pattern: String, val owners: List<String>, val line: Int)

private val namePattern = Regex(""""([^"]+)"|(\S+)""")

/**
 * Names with spaces are in quotes, which are not a part of the name.
 */
private fun parseNames(text: String): List<String> =
    namePattern.findAll(text).map { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }.toList()

private fun directiveValue(line: String, directive: String): String? {
    val prefix = "# $directive:"
    return if (line.startsWith(prefix)) line.removePrefix(prefix) else null
}

/**
 * Compiles a `.gitignore` pattern to an expression for paths of files. A pattern that matches a directory also matches
 * all files in it.
 */
private fun compilePattern(pattern: String): Regex {
    val path = pattern.removePrefix("/").removeSuffix("/")
    val isAnchored = pattern.startsWith('/') || '/' in path
    val segments = path.split('/')

    val expression = buildString {
        if (!isAnchored) append(ANY_DIRECTORIES)
        segments.forEachIndexed { index, segment ->
            val isLast = index == segments.lastIndex
            when {
                segment != "**" -> {
                    append(compileSegment(segment))
                    if (!isLast) append('/')
                }

                isLast -> append(".+")
                else -> append(ANY_DIRECTORIES)
            }
        }
        /* With a slash at the end, the pattern only matches directories. */
        append(if (pattern.endsWith('/')) "/.+" else "(?:/.+)?")
    }
    return Regex(expression)
}

private const val ANY_DIRECTORIES = "(?:[^/]+/)*"

/**
 * Inside a segment, `**` is the same as `*`.
 */
private fun compileSegment(segment: String): String = buildString {
    for (char in segment) {
        when (char) {
            '*' -> append("[^/]*")
            '?' -> append("[^/]")
            else -> append(Regex.escape(char.toString()))
        }
    }
}

/**
 * The rule for a file, and the file containing that rule.
 */
internal class CodeOwnership(val rule: CodeOwnershipRule, val codeOwnersFile: VirtualFile)

/**
 * The ownership of [file], or null if it is not in the project directory or the project has no `.space/CODEOWNERS`.
 * Unsaved changes of `.space/CODEOWNERS` are taken into account.
 */
@RequiresReadLock
internal fun findCodeOwnership(project: Project, file: VirtualFile): CodeOwnership? {
    val root = project.basePath?.let(LocalFileSystem.getInstance()::findFileByPath)?.let(RepositoryRoot::of) ?: return null
    val path = root.relativePathOf(file) ?: return null
    val codeOwnersFile = root.resolve(RepositoryPath.of(CODE_OWNERS_PATH))?.takeUnless { it.isDirectory } ?: return null
    val document = FileDocumentManager.getInstance().getDocument(codeOwnersFile) ?: return null

    val codeOwners = CachedValuesManager.getManager(project).getCachedValue(document) {
        CachedValueProvider.Result.create(parseCodeOwners(document.text), document)
    }
    return codeOwners.ruleFor(path)?.let { rule -> CodeOwnership(rule, codeOwnersFile) }
}
