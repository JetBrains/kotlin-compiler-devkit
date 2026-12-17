@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.codeInsight.completion.CodeCompletionHandlerBase
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.documentation.DocumentationHintEditorPane
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.impl.LookupImpl
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.structureView.newStructureView.StructureViewComponent
import com.intellij.lang.LanguageStructureViewBuilder
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.projectRoots.JavaSdk
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiManager
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import org.jetbrains.kotlin.analysis.api.permissions.KaAllowAnalysisOnEdt
import org.jetbrains.kotlin.analysis.api.permissions.allowAnalysisOnEdt
import org.jetbrains.kotlin.test.helper.DiagnosticsApiStubs
import org.jetbrains.kotlin.test.helper.codeinsight.addTestFederationAnnotations
import org.jetbrains.kotlin.test.helper.documentation.DiagnosticDocumentationTarget
import org.jetbrains.kotlin.test.helper.inspections.ParameterShouldBeContextParameterInspection
import org.jetbrains.kotlin.test.helper.inspections.SuspiciousWhenOverConeKotlinTypeInspection
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.test.helper.ui.SteppingTestDataHighlighter
import java.awt.Dimension
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.SwingUtilities

@OptIn(KaAllowAnalysisOnEdt::class)
class EditorScreenshots : ScreenshotTestCase() {
    /** Of its own, since [testDirectiveCompletion] changes the source roots. The gutter icons need the JDK. */
    private val projectDescriptor = object : LightProjectDescriptor() {
        override fun getSdk(): Sdk = JavaSdk.getInstance().createJdk("Screenshots JDK", System.getProperty("java.home"), false)
    }

    override fun getProjectDescriptor(): LightProjectDescriptor = projectDescriptor

    override fun setUp() {
        super.setUp()
        configureTestData()
    }

    fun testMultifileTestData() {
        val file = addFile("testData/javaInterop.kt", MULTIFILE)
        val renderer = createRenderer()
        val editor = createHighlightedEditor(file)
        val psiFile = PsiManager.getInstance(project).findFile(file)!!
        val builder = LanguageStructureViewBuilder.getInstance().getStructureViewBuilder(psiFile) as TreeBasedStructureViewBuilder
        val structureView = StructureViewComponent(editor, builder.createStructureViewModel(editor.editor), project, true)
        Disposer.register(testRootDisposable, structureView)
        PlatformTestUtil.expandAll(structureView.tree)
        val splitter = JBSplitter(false, 0.3f).apply {
            firstComponent = structureView
            secondComponent = editor.component
            dividerWidth = 1
        }
        renderer.render(splitter, 900, 420, "multifile_test_data")
    }

    fun testDirectiveCompletion() {
        addFile("stubs/LanguageFeature.kt", LANGUAGE_FEATURES)
        val file = addFile("testData/contextParameters.kt", DIRECTIVES)
        /* There is no completion under source roots. */
        val root = myFixture.tempDirFixture.getFile("")!!
        PsiTestUtil.removeSourceRoot(module, root)
        PsiTestUtil.addSourceRoot(module, root.findChild("stubs")!!)

        val renderer = createRenderer()
        myFixture.openFileInEditor(file)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("+") + 1)
        CodeCompletionHandlerBase(CompletionType.BASIC).invokeCompletion(project, editor)
        val lookup = LookupManager.getActiveLookup(editor) as LookupImpl
        renderer.render(editor.component, 620, 260, "directive_completion") {
            check(lookup.items.isNotEmpty()) { "No completion variants" }
            listOf(ScreenshotPopup(createVariantList(lookup), popupLocation(editor)))
        }
    }

    /** The renderer of the lookup needs a visible window, so this only shows its variants in a similar list. */
    private fun createVariantList(lookup: LookupImpl): JComponent = JBList(lookup.items.map { it.lookupString }).apply {
        border = JBUI.Borders.empty(4)
        font = EditorColorsManager.getInstance().globalScheme.getFont(EditorFontType.PLAIN)
        cellRenderer = object : ColoredListCellRenderer<String>() {
            override fun customizeCellRenderer(list: JList<out String>, value: String, index: Int, selected: Boolean, hasFocus: Boolean) {
                append(value)
                border = JBUI.Borders.empty(3, 8)
            }
        }
        selectedIndex = 0
    }

    fun testDiagnosticDocumentation() {
        addFile("stubs/LanguageFeature.kt", DiagnosticsApiStubs.LANGUAGE_FEATURE_STUB.replace("ForbidSomething", "ProhibitMissedMustUseReturnValue"))
        addFile("stubs/Diagnostics.kt", DiagnosticsApiStubs.DIAGNOSTICS_STUB)
        val errors = PsiManager.getInstance(project).findFile(addFile("stubs/FirErrors.kt", FIR_ERRORS)) as KtFile
        val file = addFile("testData/visibility.kt", DIAGNOSTIC_USAGE)
        val property = errors.declarations.filterIsInstance<KtObjectDeclaration>().single().declarations.filterIsInstance<KtProperty>().first()

        val renderer = createRenderer()
        val editor = createHighlightedEditor(file)
        val html = allowAnalysisOnEdt { DiagnosticDocumentationTarget.of(property)!!.html()!! }
        val documentation = DocumentationHintEditorPane(project, emptyMap()) { null }
        documentation.text = html
        val offset = editor.editor.document.text.indexOf("DEPRECATED_EXPOSED")
        editor.editor.caretModel.moveToOffset(offset)
        renderer.render(editor.component, 900, 320, "diagnostic_documentation") {
            documentation.size = Dimension(680, 400)
            listOf(ScreenshotPopup(documentation, popupLocation(editor.editor), Dimension(680, documentation.preferredSize.height)))
        }
    }

    fun testTestFederationGutterIcons() {
        myFixture.addTestFederationAnnotations()
        val file = addFile("tests/InlineTest.kt", FEDERATION_TEST)
        val renderer = createRenderer()
        renderer.render(createHighlightedEditor(file).component, 620, 420, "test_federation_gutter_icons")
    }

    fun testCopyWithoutMetadata() {
        val file = addFile("testData/nullability.kt", METADATA)
        val renderer = createRenderer()
        val editor = createHighlightedEditor(file)
        editor.editor.selectionModel.setSelection(0, editor.editor.document.textLength)
        val actionManager = ActionManager.getInstance()
        val group = DefaultActionGroup(listOf($$"$Cut", $$"$Copy", $$"$Paste", "Copy.Paste.Special").map { actionManager.getAction(it) })
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, editor.editor)
            .add(CommonDataKeys.VIRTUAL_FILE, file)
            .build()
        renderer.render(editor.component, 760, 300, "copy_without_metadata") {
            createPopupMenus(group, context, Point(230, 60), "Copy / Paste Special", "Copy Without Metadata")
        }
    }

    fun testSteppingTestData() {
        val file = addFile("testData/stepping/inlineCall.kt", STEPPING)
        val renderer = createRenderer()
        val editor = createHighlightedEditor(file)
        SteppingTestDataHighlighter(editor).register()
        val document = editor.editor.document
        editor.editor.caretModel.moveToOffset(document.text.indexOf("// inlineCall.kt:3 square"))
        val collapsed = editor.editor.foldingModel.allFoldRegions.last()
        editor.editor.foldingModel.runBatchFoldingOperation { collapsed.isExpanded = false }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        highlight(editor)
        renderer.render(editor.component, 620, 400, "stepping_test_data")
    }

    fun testInspections() {
        addFile("stubs/ConeTypes.kt", CONE_TYPES)
        val contextInspection = ParameterShouldBeContextParameterInspection()
        contextInspection.relevantTypes.add("org.jetbrains.kotlin.fir.FirSession")
        myFixture.enableInspections(contextInspection, SuspiciousWhenOverConeKotlinTypeInspection())
        val file = addFile("compiler/coneTypeUtils.kt", CONE_TYPE_USAGE)
        val renderer = createRenderer()
        val editor = createHighlightedEditor(file)
        val document = editor.editor.document
        renderer.render(editor.component, 900, 340, "inspections") {
            val warnings = DaemonCodeAnalyzerImpl.getHighlights(document, HighlightSeverity.WEAK_WARNING, project).sortedBy { it.startOffset }
            warnings.mapIndexed { index, warning ->
                editor.editor.caretModel.moveToOffset(warning.startOffset)
                val label = JBLabel(warning.description).apply { border = JBUI.Borders.empty(6, 10) }
                val location = popupLocation(editor.editor)
                /* The warnings are in adjacent lines, so the first one is shown above its line. */
                if (index == 0) location.y -= editor.editor.lineHeight + label.preferredSize.height + 4
                ScreenshotPopup(label, location)
            }
        }
    }

    private fun popupLocation(editor: Editor): Point {
        val caret = editor.logicalPositionToXY(LogicalPosition(editor.caretModel.logicalPosition.line + 1, editor.caretModel.logicalPosition.column))
        val content = editor.contentComponent
        return SwingUtilities.convertPoint(content, caret, editor.component)
    }

    private companion object {
        val MULTIFILE = $$"""
            // RUN_PIPELINE_TILL: BACKEND
            // MODULE: lib
            // FILE: Repository.java
            public interface Repository<T> {
                T find(String id);
            }

            // FILE: User.kt
            data class User(val id: String, val name: String)

            // MODULE: main(lib)
            // FILE: main.kt
            class UserRepository : Repository<User> {
                override fun find(id: String): User = User(id, "Name of $id")
            }

            fun box(): String = UserRepository().find("OK").id
        """.trimIndent() + "\n"

        val DIRECTIVES = $$"""
            // RUN_PIPELINE_TILL: FRONTEND
            // LANGUAGE: +
            // WITH_STDLIB

            context(name: String)
            fun greet() = println("Hello, $name")
        """.trimIndent() + "\n"

        val LANGUAGE_FEATURES = """
            package org.jetbrains.kotlin.config

            enum class LanguageFeature {
                ContextParameters,
                ContextReceivers,
                ContextSensitiveResolutionUsingExpectedType,
                ExplicitBackingFields,
                MultiDollarInterpolation,
                NestedTypeAliases,
                UnnamedLocalVariables,
            }
        """.trimIndent()

        val FIR_ERRORS = """
            package org.jetbrains.kotlin.fir.analysis.diagnostics

            import org.jetbrains.kotlin.config.LanguageFeature
            import org.jetbrains.kotlin.diagnostics.*

            object FirErrors : KtDiagnosticsContainer() {
                /** Reported on a declaration that exposes a type with a lower visibility. */
                val DEPRECATED_EXPOSED_TYPE by deprecationError1<String>(LanguageFeature.ProhibitMissedMustUseReturnValue, SourceElementPositioningStrategies.DECLARATION_NAME)
            }
        """.trimIndent()

        val DIAGNOSTIC_USAGE = """
            // RUN_PIPELINE_TILL: BACKEND
            private class Secret

            class Holder {
                internal val <!DEPRECATED_EXPOSED_TYPE_WARNING!>secret<!> = Secret()
            }
        """.trimIndent() + "\n"

        val FEDERATION_TEST = """
            package sample

            import org.jetbrains.kotlin.testFederation.MustRunAlways
            import org.jetbrains.kotlin.testFederation.MustRunOnChangesInJs
            import org.jetbrains.kotlin.testFederation.NightlyTest
            import org.junit.jupiter.api.Test

            class InlineTest {
                @Test
                @MustRunAlways
                fun smoke() {}

                @Test
                @MustRunOnChangesInJs
                fun contract() {}

                @Test
                @NightlyTest
                fun nightly() {}

                @Test
                fun regular() {}
            }
        """.trimIndent() + "\n"

        val METADATA = """
            // RUN_PIPELINE_TILL: FRONTEND
            fun length(text: String?): Int {
                return text<!UNSAFE_CALL!>.<!>length
            }

            fun test() {
                <expr>length("OK")</expr>
                <!UNRESOLVED_REFERENCE!>missing<!>()
            }
        """.trimIndent() + "\n"

        val STEPPING = """
            // FILE: inlineCall.kt
            inline fun square(x: Int): Int {
                return x * x
            }

            fun box() {
                val result = square(3)
                println(result)
            }

            // EXPECTATIONS JVM_IR
            // inlineCall.kt:7 box
            // inlineCall.kt:3 square
            // inlineCall.kt:7 box
            // inlineCall.kt:8 box

            // EXPECTATIONS JS_IR
            // inlineCall.kt:7 box
            // inlineCall.kt:8 box
        """.trimIndent() + "\n"

        val CONE_TYPES = """
            package org.jetbrains.kotlin.fir.types

            sealed class ConeKotlinType
            class ConeFlexibleType : ConeKotlinType()
            sealed class ConeRigidType : ConeKotlinType()
            class ConeDefinitelyNotNullType : ConeRigidType()
            class ConeCapturedType : ConeRigidType()
            class ConeIntersectionType : ConeRigidType()
            class ConeClassLikeType : ConeRigidType()
            class ConeTypeParameterType : ConeRigidType()
        """.trimIndent()

        val CONE_TYPE_USAGE = """
            package org.jetbrains.kotlin.fir

            import org.jetbrains.kotlin.fir.types.*

            interface FirSession

            fun ConeKotlinType.render(session: FirSession): String {
                return when (this) {
                    is ConeClassLikeType -> "class"
                    is ConeTypeParameterType -> "type parameter"
                    is ConeDefinitelyNotNullType -> "definitely not-null type"
                    else -> "unknown"
                }
            }
        """.trimIndent() + "\n"
    }
}
