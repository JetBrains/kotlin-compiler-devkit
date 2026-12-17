@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.openapi.application.impl.NonBlockingReadActionImpl
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.test.helper.ui.TestDataEditor

class SplitEditorScreenshots : ScreenshotTestCase() {
    fun testSplitEditor() {
        configureTestData()
        configureGradle()
        addFile("org/jetbrains/kotlin/test/TestMetadata.java", "package org.jetbrains.kotlin.test;\npublic @interface TestMetadata { String value(); }")
        addFile("com/intellij/testFramework/TestDataPath.java", "package com.intellij.testFramework;\npublic @interface TestDataPath { String value(); }")
        addFile("org/junit/jupiter/api/Test.java", "package org.junit.jupiter.api;\n@org.junit.platform.commons.annotation.Testable public @interface Test {}")
        addFile("org/junit/platform/commons/annotation/Testable.java", "package org.junit.platform.commons.annotation;\npublic @interface Testable {}")
        addFile(
            "runners/PhasedJvmDiagnosticLightTreeTestGenerated.java",
            """
            package runners;

            import com.intellij.testFramework.TestDataPath;
            import org.jetbrains.kotlin.test.TestMetadata;
            import org.junit.jupiter.api.Test;

            @TestMetadata("testData")
            @TestDataPath("$rootPath")
            public class PhasedJvmDiagnosticLightTreeTestGenerated {
                @Test
                @TestMetadata("smartCast.kt")
                public void testSmartCast() {}
            }
            """.trimIndent(),
        )
        val base = addFile("testData/smartCast.kt", TEST_DATA)
        val related = addFile("testData/smartCast.fir.ir.txt", IR_DUMP)

        val renderer = createRenderer()
        val editor = TestDataEditor(createTextEditor(base), "Screenshots")
        editor.component
        editor.openRelatedFile(related)
        highlight(editor)
        NonBlockingReadActionImpl.waitForAsyncTaskCompletion()
        highlight(editor)
        renderer.render(editor.component, 1100, 460, "splitEditor")
        Disposer.dispose(editor)
    }

    private fun createTextEditor(file: VirtualFile): TextEditor =
        TextEditorProvider.getInstance().createEditor(project, file) as TextEditor

    private companion object {
        val TEST_DATA = $$"""
            // RUN_PIPELINE_TILL: FRONTEND
            // WITH_STDLIB

            // FILE: Shape.java
            public interface Shape {
                double area();
            }

            // FILE: main.kt
            class Circle(val radius: Double) : Shape {
                override fun area(): Double = 3.14 * radius * radius
            }

            fun describe(shape: Shape): String {
                if (shape is Circle) return "circle: ${shape.radius}"
                return shape.<!UNRESOLVED_REFERENCE!>name<!>
            }

            /* GENERATED_FIR_TAGS: classDeclaration, functionDeclaration, ifExpression, isExpression, override,
            primaryConstructor, propertyDeclaration, smartcast, stringLiteral */
        """.trimIndent() + "\n"

        val IR_DUMP = """
            FILE fqName:<root> fileName:/main.kt
              CLASS CLASS name:Circle modality:FINAL visibility:public superTypes:[<root>.Shape]
                thisReceiver: VALUE_PARAMETER INSTANCE_RECEIVER kind:DispatchReceiver name:<this> type:<root>.Circle
                PROPERTY name:radius visibility:public modality:FINAL [val]
                  FIELD PROPERTY_BACKING_FIELD name:radius type:kotlin.Double visibility:private [final]
                    EXPRESSION_BODY
                      GET_VAR 'radius: kotlin.Double declared in <root>.Circle.<init>' type=kotlin.Double
                FUN name:area visibility:public modality:OPEN returnType:kotlin.Double
                  overridden:
                    public abstract fun area (): kotlin.Double declared in <root>.Shape
                  BLOCK_BODY
                    RETURN type=kotlin.Nothing from='public open fun area (): kotlin.Double declared in <root>.Circle'
                      CALL 'public final fun times (other: kotlin.Double): kotlin.Double declared in kotlin.Double'
                        ARG <this>: CONST Double type=kotlin.Double value=3.14
        """.trimIndent() + "\n"
    }
}
