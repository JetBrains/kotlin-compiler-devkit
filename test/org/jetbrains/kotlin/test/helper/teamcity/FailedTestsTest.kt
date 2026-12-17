package org.jetbrains.kotlin.test.helper.teamcity

import kotlin.test.Test
import kotlin.test.assertEquals

class FailedTestsTest {
    @Test
    fun buildsFailedTestsUrl() {
        assertEquals(
            "https://buildserver.labs.intellij.net/guestAuth/app/rest/testOccurrences" +
                "?locator=build:(id:123),status:FAILURE,count:$MAX_FAILED_TESTS" +
                "&fields=count,testOccurrence(name,muted,test(parsedTestName(testPackage,testClass,testMethodName,testNameWithParameters)),build(buildType(name)))",
            failedTestsUrl("123"),
        )
    }

    @Test
    fun buildsFailedTestFqName() {
        fun buildTest(p: String?, c: String?, m: String?) =
            FailedTest(
                name = null, p, c, m,
                "Unknown test", isMuted = false, buildTypeName = null,
            )

        assertEquals(null, failedTestFqName(buildTest(null, null, null)))
        assertEquals("a", failedTestFqName(buildTest("a", null, null)))
        assertEquals("b", failedTestFqName(buildTest(null, "b", null)))
        assertEquals("a.b", failedTestFqName(buildTest("a", "b", null)))
        assertEquals("c", failedTestFqName(buildTest(null, null, "c")))
        assertEquals("a.c", failedTestFqName(buildTest("a", null, "c")))
        assertEquals("b.c", failedTestFqName(buildTest(null, "b", "c")))
        assertEquals("a.b.c", failedTestFqName(buildTest("a", "b", "c")))
    }

    @Test
    fun parsesFailedTestNamesAndMutedBuildMetadata() {
        val result = parseFailedTests(
            """
            {
              "count": 2,
              "testOccurrence": [
                {
                  "name": "testFails",
                  "muted": false,
                  "test": {"parsedTestName": {
                    "testPackage": "org.example",
                    "testClass": "Outer\u0024Inner",
                    "testMethodName": "testFails",
                    "testNameWithParameters": "testFails(value)"
                  }},
                  "build": {"buildType": {"name": "Compiler Tests"}}
                },
                {"name": "mutedTest", "muted": true}
              ]
            }
            """.trimIndent(),
        )

        assertEquals(2, result.totalCount)
        assertEquals(0, result.remainingCount)
        val test = result.tests.first()
        assertEquals("testFails", test.name)
        assertEquals("org.example", test.packageName)
        assertEquals("testFails", test.methodName)
        assertEquals("testFails(value)", test.displayName)
        assertEquals(false, test.isMuted)
        assertEquals("Compiler Tests", test.buildTypeName)
        assertEquals("org.example.Outer.Inner", failedTestClassFqName(test))
        assertEquals(true, result.tests.last().isMuted)
        assertEquals("mutedTest", result.tests.last().displayName)
    }

    @Test
    fun toleratesMissingFieldsAndInvalidBodies() {
        assertEquals(
            FailedTestsResult(
                tests = listOf(
                    FailedTest(
                        name = null,
                        packageName = null,
                        className = null,
                        methodName = null,
                        displayName = "Unknown test",
                        isMuted = false,
                        buildTypeName = null,
                    ),
                ),
                totalCount = 1,
            ),
            parseFailedTests("""{"testOccurrence":[{}]}"""),
        )
        assertEquals(FailedTestsResult(emptyList(), 0), parseFailedTests("not JSON"))
    }

    @Test
    fun groupsFailedTestsByQualifiedClassAndKeepsUnclassifiedTestsSeparate() {
        val firstTest = failedTest(packageName = "org.first", className = "SampleTest", methodName = "first")
        val sameClassMutedTest = failedTest(
            packageName = "org.first",
            className = "SampleTest",
            methodName = "muted",
            isMuted = true,
        )
        val sameSimpleNameInAnotherPackage = failedTest(
            packageName = "org.second",
            className = "SampleTest",
            methodName = "otherPackage",
        )
        val nestedClassTest = failedTest(
            packageName = "org.first",
            className = "Outer" + '$' + "Inner",
            methodName = "nested",
        )
        val unclassifiedTest = failedTest(packageName = null, className = null, methodName = null)

        assertEquals(
            listOf(
                FailedTestClassGroup("org.first.Outer.Inner", listOf(nestedClassTest)),
                FailedTestClassGroup("org.first.SampleTest", listOf(firstTest, sameClassMutedTest)),
                FailedTestClassGroup("org.second.SampleTest", listOf(sameSimpleNameInAnotherPackage)),
                FailedTestClassGroup(null, listOf(unclassifiedTest)),
            ),
            groupFailedTestsByClass(
                listOf(
                    firstTest,
                    sameSimpleNameInAnotherPackage,
                    nestedClassTest,
                    sameClassMutedTest,
                    unclassifiedTest
                ),
            ),
        )
        assertEquals(2, FailedTestsResult(listOf(firstTest, sameClassMutedTest), totalCount = 4).remainingCount)
    }

    @Test
    fun sortsFailedTestClassesAndTheirTestsAlphabetically() {
        fun test(className: String?, methodName: String, isMuted: Boolean = false) =
            failedTest(packageName = null, className = className, methodName = methodName, isMuted = isMuted)

        val groups = groupFailedTestsByClass(
            listOf(
                test(null, "withoutClass"),
                test("SecondTest", "testB"),
                test("firstTest", "testMuted", isMuted = true),
                test("firstTest", "testc"),
                test("firstTest", "testD"),
                test("firstTest", "testA"),
                test("firstTest", "testAlsoMuted", isMuted = true),
            ),
        )

        assertEquals(
            listOf(
                "firstTest" to listOf("testA", "testc", "testD", "testAlsoMuted", "testMuted"),
                "SecondTest" to listOf("testB"),
                null to listOf("withoutClass"),
            ),
            groups.map { group -> group.classFqName to group.tests.map { test -> test.displayName } },
        )
    }

    private fun failedTest(
        packageName: String?,
        className: String?,
        methodName: String?,
        isMuted: Boolean = false,
    ) = FailedTest(
        name = methodName,
        packageName = packageName,
        className = className,
        methodName = methodName,
        displayName = methodName ?: "Unknown test",
        isMuted = isMuted,
        buildTypeName = null,
    )
}