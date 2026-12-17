package org.jetbrains.kotlin.test.helper.actions

import andel.intervals.toReversedList
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.isFile
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.util.parentsOfType
import org.jetbrains.kotlin.idea.base.util.parentsWithSelf
import org.jetbrains.kotlin.test.helper.TestDataPathsConfiguration
import org.jetbrains.kotlin.test.helper.TestDataType
import org.jetbrains.kotlin.test.helper.asPathWithoutAllExtensions
import org.jetbrains.kotlin.test.helper.buildRunnerLabel
import org.jetbrains.kotlin.test.helper.getTestDataType
import org.jetbrains.kotlin.test.helper.isTestDataFile
import org.jetbrains.kotlin.test.helper.nameWithoutAllExtensions
import java.io.File
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

private val testNameReplacementRegex = "[.-]".toRegex()

sealed class TestDescription {
    abstract val psi: PsiNameIdentifierOwner

    @OptIn(ExperimentalContracts::class)
    fun isOnTheFly(): Boolean {
        contract { returns(true) implies (this@TestDescription is GeneratedOnTheFly) }
        return this is GeneratedOnTheFly
    }

    class ExistingTest(
        override val psi: PsiNameIdentifierOwner
    ) : TestDescription()

    sealed class GeneratedOnTheFly : TestDescription() {
        abstract fun completeTaskArguments(prefix: String): String

        class ByPsi(
            override val psi: PsiClass,
            val file: VirtualFile,
            val fileOfParentPsi: VirtualFile,
        ) : GeneratedOnTheFly() {
            override fun completeTaskArguments(prefix: String): String {
                var current = file
                val parent = fileOfParentPsi

                return buildString {
                    append(prefix)

                    val missingPart = sequence {
                        if (!file.isDirectory) {
                            yield(".test" + current.normalizedName())
                            current = current.parent
                        }

                        while (current != parent) {
                            yield("$" + current.normalizedName())
                            current = current.parent
                        }
                    }.toReversedList().joinToString("")

                    insert(length - 1, missingPart)
                }
            }
        }

        class ByMethodName(
            override val psi: PsiClass,
            val methodName: String
        ) : GeneratedOnTheFly() {
            override fun completeTaskArguments(prefix: String): String {
                return buildString {
                    append(prefix)
                    append(".")
                    append(methodName)
                }
            }
        }
    }
}

fun collectAndGroupTestDescriptions(files: List<VirtualFile>, project: Project): Map<String, List<TestDescription>> {
    val testDeclarations = filterAndCollectTestDescriptions(files, project)
    return groupTests(testDeclarations, project)
}

fun groupTests(testDeclarations: List<TestDescription>, project: Project): Map<String, List<TestDescription>> {
    val testTags = TestDataPathsConfiguration.getInstance(project).testTags
    return testDeclarations
        .groupBy { it.psi.parentsOfType<PsiClass>().last() }
        .mapKeys { it.key.buildRunnerLabel(testTags) }
}


fun filterAndCollectTestDescriptions(files: List<VirtualFile>?, project: Project): List<TestDescription> {
    if (files == null) return emptyList()
    return files.flatMap { it.collectTestDescriptions(project) }
}

fun VirtualFile.collectTestDescriptions(
    project: Project,
): List<TestDescription> {
    val existing = collectTestMethodsIfTestData(project)
        .mapTo(mutableListOf<TestDescription>()) { TestDescription.ExistingTest(it) }

    if (existing.none { (it.psi as? PsiClass)?.parent is PsiFile }) {
        parentsWithSelf
            .drop(1)
            .takeWhile { it.isTestDataFile(project) }
            .firstNotNullOfOrNull { parent ->
                parent.collectTestMethodsIfTestData(project)
                    .mapNotNull {
                        when (it) {
                            is PsiClass -> TestDescription.GeneratedOnTheFly.ByPsi(it, this, parent)
                            is PsiMethod -> TestDescription.ExistingTest(it)
                            else -> null
                        }
                    }
                    .ifEmpty { null }
            }
            ?.let { existing.addAll(it) }
    }

    return existing.distinctBy { it.psi.containingFile }
}

private fun VirtualFile.collectTestMethodsIfTestData(project: Project, fallbackToFirstChild: Boolean = true): List<PsiNameIdentifierOwner> {
    val testDataType = getTestDataType(project) ?: return emptyList()

    val normalizedFile = if (isFile && testDataType == TestDataType.Directory) parent else this
    val normalizedName = normalizedFile.normalizedName()
    val truePathWithoutAllExtensions = File(normalizedFile.path).absolutePath.asPathWithoutAllExtensions

    val cache = PsiShortNamesCache.getInstance(project)

    return if (testDataType == TestDataType.DirectoryOfFiles) {
        val classes = cache.getClassesByName(normalizedName, GlobalSearchScope.allScope(project)).toList()
        classes.filter {
            val (testMetaData, testDataPath) = it.extractClassTestMetadata(project)
            buildPath(null, testMetaData, testDataPath, project) == truePathWithoutAllExtensions
        }.ifEmpty {
            if (fallbackToFirstChild && normalizedFile.isDirectory) {
                @Suppress("UnsafeVfsRecursion")
                normalizedFile.children
                    .take(10)
                    .firstNotNullOfOrNull { it.collectTestMethodsIfTestData(project, fallbackToFirstChild = false).ifEmpty { null } }
                    ?.mapNotNull { it.parent as? PsiClass }
                    .orEmpty()
            } else {
                emptyList()
            }
        }
    } else {
        val methods = cache.getMethodsByName("test$normalizedName", GlobalSearchScope.allScope(project))
            .filter { it.hasAnnotation("org.jetbrains.kotlin.test.TestMetadata") }
        val truePathWithoutAllExtensions = File(normalizedFile.path).absolutePath.asPathWithoutAllExtensions

        methods.filter {
            val psiClass = it.containingClass
            val (testMetaData, testDataPath) = psiClass.extractClassTestMetadata(project)
            val methodPathPart = it.extractTestMetadataValue() ?: return@filter false
            buildPath(methodPathPart, testMetaData, testDataPath, project) == truePathWithoutAllExtensions
        }
    }
}

fun VirtualFile.normalizedName(): String {
    return nameWithoutAllExtensions.replaceFirstChar { it.uppercaseChar() }
        .replace(testNameReplacementRegex, "_")
}

private fun buildPath(
    methodPathPart: String?,
    testMetaData: String?,
    testDataPath: String?,
    project: Project
): String {
    return testDataFile(methodPathPart, testMetaData, testDataPath, project)
        .canonicalFile.absolutePath.asPathWithoutAllExtensions
}

private fun testDataFile(
    methodPathPart: String?,
    testMetaData: String?,
    testDataPath: String?,
    project: Project
): File {
    val methodPathComponents = buildList {
        methodPathPart?.let(::add)
        testMetaData?.takeIf(String::isNotEmpty)?.let(::add)
        testDataPath?.takeIf(String::isNotEmpty)?.let(::add)
        if (testDataPath == null) add(project.basePath!!)
    }
    return File(methodPathComponents.reversed().joinToString("/"))
}

/**
 * The test data file or directory this generated test method runs on, according to its `@TestMetadata`; null when the
 * method has none or the file does not exist.
 */
fun PsiMethod.findTestDataFile(project: Project): VirtualFile? {
    val methodPathPart = extractTestMetadataValue() ?: return null
    val (testMetaData, testDataPath) = containingClass.extractClassTestMetadata(project)
    return findFile(testDataFile(methodPathPart, testMetaData, testDataPath, project))
}

/**
 * The test data directory this generated test class runs on, according to its `@TestMetadata`; null when the class has none or the directory
 * does not exist.
 */
fun PsiClass.findTestDataDirectory(project: Project): VirtualFile? {
    val (testMetaData, testDataPath) = extractClassTestMetadata(project)
    if (testMetaData == null) return null
    return findFile(testDataFile(null, testMetaData, testDataPath, project))
}

private fun findFile(file: File): VirtualFile? {
    /* Unlike the canonical path, the normalized one keeps symbolic links, just like the paths of the project files. */
    return LocalFileSystem.getInstance().findFileByIoFile(file.normalize())
}

private fun PsiClass?.extractClassTestMetadata(project: Project): Pair<String?, String?> {
    var currentPsiClass = this
    var testMetaData: String? = null
    var testDataPath: String? = null
    while (currentPsiClass != null) {
        testMetaData = testMetaData
            ?: if (currentPsiClass == this) currentPsiClass.extractTestMetadataValue()
            else null
        val localTestDataPath: String? = currentPsiClass.extractTestDataPath(project)
        testDataPath = localTestDataPath ?: testDataPath
        val containingClass = currentPsiClass.containingClass
        currentPsiClass = containingClass
    }
    return Pair(testMetaData, testDataPath)
}

fun PsiModifierListOwner?.extractTestMetadataValue(): String? {
    return annotationValue("org.jetbrains.kotlin.test.TestMetadata")
}

private fun PsiModifierListOwner?.extractTestDataPath(project: Project): String? {
    var path = annotationValue("com.intellij.testFramework.TestDataPath") ?: return null
    if (path.contains("\$CONTENT_ROOT")) {
        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val file = this?.containingFile?.virtualFile ?: return null
        val contentRoot = fileIndex.getContentRootForFile(file) ?: return null
        path = path.replace("\$CONTENT_ROOT", contentRoot.path)
    }
    if (path.contains("\$PROJECT_ROOT")) {
        val baseDir = project.basePath ?: return null
        path = path.replace("\$PROJECT_ROOT", baseDir)
    }
    return path
}

private fun PsiModifierListOwner?.annotationValue(name: String): String? {
    return this?.getAnnotation(name)
        ?.parameterList
        ?.attributes
        ?.firstOrNull()
        ?.literalValue
}
