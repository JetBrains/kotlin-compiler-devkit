package org.jetbrains.kotlin.test.helper.gradle

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.util.parentOfType
import org.jetbrains.kotlin.test.helper.actions.TestDescription
import org.jetbrains.plugins.gradle.execution.test.runner.GradleTestRunConfigurationProducer
import org.jetbrains.plugins.gradle.util.createTestFilterFrom

fun computeGradleCommandLine(testDeclarations: List<TestDescription>): String = buildString {
    val singleTest = testDeclarations.size == 1

    testDeclarations
        .flatMap { description ->
            val psi = description.psi
            val parentClass = psi as? PsiClass ?: psi.parentOfType<PsiClass>() ?: return@flatMap emptyList()
            val taskArguments = toTaskArguments(parentClass, psi, description)

            description.findGradleTestTasks().map { (group, name) -> Triple(group, name, taskArguments) }
        }
        .groupBy({ (group, name) -> group to name }) { it.third }
        .forEach { (group, name), taskArguments ->
            if (!singleTest) append("$group:cleanTest ")
            append("$group:$name ")
            for (taskArgument in taskArguments) {
                append(taskArgument)
                append(' ')
            }
        }

    if (!singleTest) append("--continue")
}

/**
 * The path of the Gradle project and the name of the task that run this test; empty if no task does, e.g. because the class is not a part of
 * the imported Gradle project.
 */
fun TestDescription.findGradleTestTasks(): List<Pair<String, String>> {
    val virtualFile = psi.containingFile?.virtualFile ?: return emptyList()
    return GradleTestRunConfigurationProducer.findAllTestsTaskToRun(virtualFile, psi.project)
        .flatMap { it.tasks }
        .groupBy(keySelector = { it.substringBeforeLast(":") }, valueTransform = { it.substringAfterLast(":") })
        .map { (group, names) -> group to names.minBy { it.length } }
}

private fun toTaskArguments(
    parentClass: PsiClass,
    psi: PsiNameIdentifierOwner,
    description: TestDescription
): String {
    // format is  "--tests \"$escaped\""
    val taskArguments = createTestFilterFrom(parentClass, (psi as? PsiMethod)?.name)

    if (description.isOnTheFly()) {
        return description.completeTaskArguments(taskArguments)
    }

    return taskArguments
}
