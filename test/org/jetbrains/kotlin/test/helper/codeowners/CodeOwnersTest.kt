package org.jetbrains.kotlin.test.helper.codeowners

import org.jetbrains.kotlin.test.helper.domain.RepositoryPath
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The rules are copied from `.space/CODEOWNERS` in the Kotlin repository. */
class CodeOwnersTest {
    @Test
    fun lastMatchingRuleWins() {
        assertOwners("compiler/fir/resolve/Resolver.kt", "Kotlin Frontend")
        assertOwners("compiler/fir/analysis-tests/testData/builtIns/all.txt", "vsevolod.tolstopyatov", "ilya.gorbunov")
        assertOwners("compiler/fir/build.gradle.kts", "Kotlin Build Infrastructure")
    }

    @Test
    fun fallbackRuleOwnsEverythingElse() {
        assertOwners("ReadMe.md", "Kotlin")
        assertOwners("unknown/directory/file.txt", "Kotlin")
    }

    @Test
    fun teamsAndUsersCanBeMixed() {
        assertOwners("compiler/ir/ir.tree/tree-generator/src/Main.kt", "Kotlin Common Backend", "sergej.jaskiewicz")
    }

    @Test
    fun rulesWithoutOwners() {
        assertOwners("compiler/fir/analysis-tests/tests-gen/FirTestGenerated.java")
    }

    @Test
    fun unknownDirectiveIsIgnored() {
        assertOwners("compiler/tests-integration/testData/launcher/hello.kt", "Kotlin Compiler")
    }

    @Test
    fun ruleKnowsItsPatternAndLine() {
        val rule = assertNotNull(CODE_OWNERS.ruleFor(RepositoryPath.of("compiler/fir/Fir.kt")))
        assertEquals("/compiler/fir/", rule.pattern)
        assertEquals("/compiler/fir/ \"Kotlin Frontend\"", TEXT.lines()[rule.line])
    }

    @Test
    fun windowsLineEndings() {
        val rule = assertNotNull(parseCodeOwners("* \"Kotlin\"\r\n/js/ \"Kotlin JS\"\r\n").ruleFor(RepositoryPath.of("js/a.kt")))
        assertEquals(listOf("Kotlin JS"), rule.owners.map { it.displayName })
    }

    @Test
    fun directoryPatterns() {
        assertMatches("/compiler/fir/", "compiler/fir/Fir.kt", "compiler/fir/tree/src/Fir.kt")
        assertDoesNotMatch("/compiler/fir/", "compiler/fir", "compiler/fir2ir/Fir.kt", "plugins/compiler/fir/Fir.kt")
    }

    @Test
    fun patternsWithoutTrailingSlashMatchFilesAndDirectories() {
        assertMatches("/kotlin-native/runtime/test", "kotlin-native/runtime/test", "kotlin-native/runtime/test/a/b.kt")
        assertDoesNotMatch("/kotlin-native/runtime/test", "kotlin-native/runtime/test2/b.kt")
    }

    @Test
    fun wildcardsStayInTheirDirectory() {
        val helpPattern = "/compiler/testData/cli/js/js*Help.out"
        assertMatches(helpPattern, "compiler/testData/cli/js/jsHelp.out", "compiler/testData/cli/js/jsExtraHelp.out")
        assertDoesNotMatch(helpPattern, "compiler/testData/cli/js/js/Help.out")

        assertMatches("/testProject/new-mpp-wasm-*/", "testProject/new-mpp-wasm-js/build.gradle.kts")
        assertDoesNotMatch("/testProject/new-mpp-wasm-*/", "testProject/new-mpp-js/build.gradle.kts")

        assertMatches("/native/native.tests/*.gradle.kts", "native/native.tests/build.gradle.kts")
        assertDoesNotMatch("/native/native.tests/*.gradle.kts", "native/native.tests/cli/build.gradle.kts")
    }

    @Test
    fun patternsWithoutSlashMatchInAnyDirectory() {
        assertMatches("gradlew", "gradlew", "libraries/examples/gradlew")
        assertDoesNotMatch("gradlew", "gradlew.bat")
        assertMatches("**.gradle.kts", "build.gradle.kts", "compiler/fir/build.gradle.kts")
        assertDoesNotMatch("**.gradle.kts", "build.gradle", "buildXgradle.kts")
    }

    @Test
    fun doubleAsterisks() {
        val pattern = "/kotlin-native/tools/**/*.gradle.kts"
        assertMatches(pattern, "kotlin-native/tools/build.gradle.kts", "kotlin-native/tools/a/b/build.gradle.kts")
        assertDoesNotMatch(pattern, "kotlin-native/build.gradle.kts")
        assertMatches("/docs/**", "docs/a.md", "docs/a/b.md")
        assertMatches("**/testData/", "testData/a.kt", "compiler/testData/a/b.kt")
    }

    @Test
    fun gitHubPages() {
        assertEquals(
            listOf(GitHubPage("Build Tools API", "https://github.com/orgs/JetBrains/teams/build-tools-api")),
            gitHubPages("libraries/tools/build-tools-api/a.kt"),
        )
        assertEquals(
            listOf(
                GitHubPage("Kotlin Common Backend", "https://github.com/orgs/JetBrains/teams/kotlin-common-backend"),
                GitHubPage("sergej.jaskiewicz (broadwaylamb)", "https://github.com/broadwaylamb"),
            ),
            gitHubPages("compiler/ir/ir.tree/tree-generator/a.kt"),
        )
        assertEquals(
            listOf(
                GitHubPage("jDramaix (JKlib)", "https://github.com/jDramaix"),
                GitHubPage("gkdn (JKlib)", "https://github.com/gkdn"),
            ),
            gitHubPages("compiler/cli/cli-jklib/a.kt"),
        )
    }

    @Test
    fun usersWithoutLoginHaveNoPage() {
        val rule = parseCodeOwners("* some.one@jetbrains.com").rules.single()
        assertEquals(listOf("some.one"), rule.owners.map { it.displayName })
        assertTrue(rule.owners.single().gitHubPages.isEmpty())
    }

    private fun gitHubPages(path: String): List<GitHubPage> =
        assertNotNull(CODE_OWNERS.ruleFor(RepositoryPath.of(path))).owners.flatMap { it.gitHubPages }

    private fun assertOwners(path: String, vararg owners: String) {
        val rule = assertNotNull(CODE_OWNERS.ruleFor(RepositoryPath.of(path)))
        assertEquals(owners.toList(), rule.owners.map { it.displayName })
    }

    private fun assertMatches(pattern: String, vararg paths: String) {
        for (path in paths) assertTrue(CodeOwnershipRule(pattern, emptyList(), 0).matches(RepositoryPath.of(path)), path)
    }

    private fun assertDoesNotMatch(pattern: String, vararg paths: String) {
        for (path in paths) assertFalse(CodeOwnershipRule(pattern, emptyList(), 0).matches(RepositoryPath.of(path)), path)
    }

    private companion object {
        val TEXT = """
            # Team names have to be in quotations

            # SPACE_OWNER: "Kotlin"
            # USER_OWNER: sergej.jaskiewicz@jetbrains.com broadwaylamb
            # SPACE_TO_GITHUB_OWNER: "JKlib" jDramaix gkdn
            # GITHUB_BRANCH_RULE: [0-9]*.[0-9]*.[0-9]* * "Kotlin Release"

            # Fallback rule, must always be top
            * "Kotlin"

            /compiler/cli/ "Kotlin Frontend"
            /compiler/cli/cli-jklib/ "JKlib"
            /compiler/fir/ "Kotlin Frontend"
            /compiler/fir/analysis-tests/testData/builtIns/ vsevolod.tolstopyatov@jetbrains.com ilya.gorbunov@jetbrains.com
            /compiler/ir/ir.tree/ "Kotlin Common Backend"
            /compiler/ir/ir.tree/tree-generator "Kotlin Common Backend" sergej.jaskiewicz@jetbrains.com
            /compiler/tests-integration/ "Kotlin Compiler"
            # UNKNOWN: /compiler/tests-integration/testData/launcher/
            /libraries/tools/build-tools-api/ "Build Tools API"

            # NO_OWNER: *Generated.java
            *Generated.java

            **.gradle.kts "Kotlin Build Infrastructure"
        """.trimIndent()

        val CODE_OWNERS = parseCodeOwners(TEXT)
    }
}
