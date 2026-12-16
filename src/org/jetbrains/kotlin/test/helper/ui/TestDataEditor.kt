package org.jetbrains.kotlin.test.helper.ui

import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.VisibleAreaEvent
import com.intellij.openapi.fileEditor.*
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.Pair
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.*
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.pom.Navigatable
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.util.SingleAlarm
import com.intellij.util.messages.Topic
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.jetbrains.kotlin.test.helper.actions.ChooseAdditionalFileAction
import org.jetbrains.kotlin.test.helper.actions.GeneratedTestComboBoxAction
import org.jetbrains.kotlin.test.helper.allExtensions
import org.jetbrains.kotlin.test.helper.state.PreviewEditorState
import org.jetbrains.kotlin.test.helper.ui.TestDataEditor.Companion.WRAPPED_COMPONENT_KEY
import java.awt.BorderLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.beans.PropertyChangeEvent
import java.beans.PropertyChangeListener
import javax.swing.JComponent

class TestDataEditor(
    val baseEditor: TextEditor,
    private val name: String = "Test Data"
) : UserDataHolderBase(), TextEditor {

    init {
        baseEditor.file?.fileSystem?.let { registerListener(it) }
        Disposer.register(this, baseEditor)
    }

    // ------------------------------------- components -------------------------------------

    private val previewEditorState: PreviewEditorState = PreviewEditorState(
        baseEditor,
        PropertiesComponent.getInstance().getValue(lastUsedPreviewPropertyName),
        this,
    )

    private val editorViewMode: EditorViewMode
        get() = if (previewEditorState.currentPreview == null) {
            EditorViewMode.OnlyBaseEditor
        } else {
            EditorViewMode.BaseAndAdditionalEditor
        }

    private val chooseAdditionalFileAction = ChooseAdditionalFileAction(this, previewEditorState)
    private var isVerticalSplit = PropertiesComponent.getInstance().getBoolean(name + "SplitVertical", false)

    private var scrollSyncDisposable: Disposable? = null
    private var isSyncingScroll = false

    private val baseFileLabel = JBLabel().apply { border = JBUI.Borders.empty(0, 8) }

    private val relatedPane: EditorPane by lazy {
        EditorPane().apply {
            val fileToolbar = createToolbar("TestDataHelperToolbar_relatedFile", chooseAdditionalFileAction)
            val actionsToolbar = createToolbar(
                "TestDataHelperToolbar_relatedFileActions",
                chooseAdditionalFileAction.diffAction,
                ToggleSplitOrientationAction(),
                chooseAdditionalFileAction.closeAction,
            )
            for (toolbar in listOf(fileToolbar, actionsToolbar)) {
                toolbar.targetComponent = this
                toolbar.isReservePlaceAutoPopupIcon = false
            }
            header.add(fileToolbar.component, BorderLayout.CENTER)
            header.add(actionsToolbar.component, BorderLayout.EAST)
        }
    }

    private val basePane: EditorPane by lazy {
        EditorPane().apply {
            header.add(baseFileLabel, BorderLayout.CENTER)
            header.alignedWith = relatedPane.header
            content = baseEditor.component
            // The toolbars of the other header get their final height only after their first update.
            relatedPane.header.addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) {
                    if (header.height != header.preferredSize.height) header.revalidate()
                }
            })
        }
    }

    private val splitter: JBSplitter by lazy {
        JBSplitter(isVerticalSplit, 0.5f, 0.15f, 0.85f).apply {
            splitterProportionKey = splitterProportionKey
            firstComponent = basePane
            secondComponent = relatedPane
            dividerWidth = 3
        }
    }

    private val myComponent: JComponent by lazy {
        JBUI.Panels.simplePanel(splitter).addToTop(myToolbarWrapper).also {
            updatePreviewEditor()
        }
    }

    private val myToolbarWrapper: SplitToolbarPanel by lazy {
        fun ActionToolbar.updateConfig() {
            targetComponent = splitter
            isReservePlaceAutoPopupIcon = false
        }

        val leftToolbar = createToolbar("TestDataHelperToolbar_left", chooseAdditionalFileAction.openAction)
            .apply { updateConfig() }
        val rightToolbar = createTestRunToolbar().apply { updateConfig() }
        SplitToolbarPanel(leftToolbar, rightToolbar)
    }

    private val steppingTestDataHighlighter = SteppingTestDataHighlighter(baseEditor)

    init {
        steppingTestDataHighlighter.register()
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(SPLIT_ORIENTATION_TOPIC, SplitOrientationListener { editorName, isVertical, source ->
                if (source === this@TestDataEditor) return@SplitOrientationListener
                if (editorName != name) return@SplitOrientationListener
                if (isVerticalSplit == isVertical) return@SplitOrientationListener
                applyOrientation(isVertical)
            })
    }

    enum class EditorViewMode {
        OnlyBaseEditor,
        BaseAndAdditionalEditor;
    }

    private fun createToolbar(place: String, vararg actions: AnAction): ActionToolbar =
        ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup(*actions), true)

    /**
     * Shows [file] in the split and remembers its kind for the test data files opened later.
     */
    fun openRelatedFile(file: VirtualFile) {
        previewEditorState.choosePreview(file)
        PropertiesComponent.getInstance().setValue(lastUsedPreviewPropertyName, file.allExtensions)
        chooseAdditionalFileAction.selection = file
        updatePreviewEditor()
    }

    /**
     * Closes the split. Test data files opened later start without a split, too.
     */
    fun closeRelatedFile() {
        val wasFocused = UIUtil.isFocusAncestor(relatedPane)
        previewEditorState.closePreview()
        PropertiesComponent.getInstance().unsetValue(lastUsedPreviewPropertyName)
        updatePreviewEditor()
        if (wasFocused) requestFocus()
    }

    /**
     * Updates the UI to [previewEditorState].
     *
     * This doesn't touch the remembered kind of the related file:
     * opening a test without such a file must not affect the tests opened later.
     */
    private fun updatePreviewEditor() {
        val isSplit = editorViewMode == EditorViewMode.BaseAndAdditionalEditor
        relatedPane.content = previewEditorState.currentPreview?.componentWithOwnFileEditorData()
        relatedPane.isVisible = isSplit
        basePane.header.isVisible = isSplit
        baseFileLabel.text = baseEditor.file?.let(chooseAdditionalFileAction::getVariantName)
        splitter.revalidate()
        splitter.repaint()
        myToolbarWrapper.refresh()
        updateScrollSync()
    }

    /**
     * This additional handling is needed for the proper work of the split view feature.
     *
     * [componentWithOwnFileEditorData] should be called on the [FileEditor] of the second file
     * that is being opened on each [updatePreviewEditor].
     * Otherwise, various anomalies would be produced when trying to interact with the second file.
     * Namely, various context actions called with the second file in focus are applied to the main file instead.
     * E.g., `Show File Structure` action would fire on the main file.
     * Additionally, editing the second file and then calling `CMD+Z` would result in a confirmation popup.
     *
     * An action retrieves the editor to use through the [PlatformCoreDataKeys.FILE_EDITOR] key,
     * and the platform composes it by walking the Swing components from the editor tab
     * down to the focused component and asking each [UiDataProvider] on the path for the data.
     * Every next component may override what the previous ones provided, so the deepest one wins.
     *
     * Both files of the split have their own [FileEditor], but only the tab implements [UiDataProvider] and provides
     * that key. It answers with the [FileEditor] of the whole tab, which is this [TestDataEditor].
     * [TestDataEditor] owns both parts of the split and reports [baseEditor] for the main file as its editor.
     *
     * The fix is to add a lightweight wrapper for the second file's editor that overrides [PlatformCoreDataKeys.FILE_EDITOR].
     *
     * └── splitter
     *     ├── [basePane]
     *     │   └── main editor's component
     *     └── [relatedPane]
     *         └── wrapper panel ← [componentWithOwnFileEditorData] wrapper, answers "FILE_EDITOR = second editor"
     *             └── second editor's component
     *
     * The wrapper is cached using [WRAPPED_COMPONENT_KEY] user data key on [this].
     */
    private fun FileEditor.componentWithOwnFileEditorData(): JComponent {
        getUserData(WRAPPED_COMPONENT_KEY)?.let { return it }
        return UiDataProvider.wrapComponent(component) { sink ->
            val ownFile = file
            if (isValid && ownFile?.isValid == true) {
                sink[PlatformCoreDataKeys.FILE_EDITOR] = this
                sink[CommonDataKeys.VIRTUAL_FILE] = ownFile
                sink[CommonDataKeys.VIRTUAL_FILE_ARRAY] = arrayOf(ownFile)
            }
        }.also { putUserData(WRAPPED_COMPONENT_KEY, it) }
    }

    private fun updateScrollSync() {
        scrollSyncDisposable?.let { Disposer.dispose(it) }
        scrollSyncDisposable = null

        val previewEditor = previewEditorState.currentPreview as? TextEditor ?: return
        if (previewEditor.file?.extension != "kt") return
        if (baseEditor.file?.extension != "kt") return

        val disposable = Disposer.newDisposable("ScrollSync")
        Disposer.register(this, disposable)
        scrollSyncDisposable = disposable

        val baseRawEditor = baseEditor.editor
        val previewRawEditor = previewEditor.editor

        fun syncScrollPosition(from: Editor, to: Editor) {
            if (isSyncingScroll) return
            isSyncingScroll = true
            try {
                val rect = from.scrollingModel.visibleArea
                to.scrollingModel.disableAnimation()
                to.scrollingModel.scroll(rect.x, rect.y)
                to.scrollingModel.enableAnimation()
            } finally {
                isSyncingScroll = false
            }
        }

        baseRawEditor.scrollingModel.addVisibleAreaListener(
            { _: VisibleAreaEvent -> syncScrollPosition(baseRawEditor, previewRawEditor) },
            disposable
        )
        previewRawEditor.scrollingModel.addVisibleAreaListener(
            { _: VisibleAreaEvent -> syncScrollPosition(previewRawEditor, baseRawEditor) },
            disposable
        )
    }

    private fun applyOrientation(isVertical: Boolean) {
        isVerticalSplit = isVertical
        splitter.orientation = isVertical
        myComponent.revalidate()
        myComponent.repaint()
    }

    private fun updateSplitOrientation(isVertical: Boolean) {
        if (isVerticalSplit == isVertical) return
        applyOrientation(isVertical)
        PropertiesComponent.getInstance().setValue(splitterOrientationPropertyName, isVertical, false)
        ApplicationManager.getApplication().messageBus
            .syncPublisher(SPLIT_ORIENTATION_TOPIC)
            .onOrientationChanged(name, isVertical, this)
    }

    private inner class ToggleSplitOrientationAction : ToggleAction(
        "Horizontal Split",
        "Split editors horizontally",
        AllIcons.Actions.SplitHorizontally
    ) {
        override fun isSelected(e: AnActionEvent): Boolean = isVerticalSplit

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            updateSplitOrientation(state)
        }

        override fun getActionUpdateThread(): ActionUpdateThread {
            return ActionUpdateThread.BGT
        }
    }


    private fun createTestRunToolbar(): ActionToolbar {
        val generatedTestComboBoxAction = GeneratedTestComboBoxAction(baseEditor)

        val connection = baseEditor.editor.project?.messageBus?.connect(this)

        connection?.subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
            override fun processTerminated(
                executorId: String,
                env: ExecutionEnvironment,
                handler: ProcessHandler,
                exitCode: Int
            ) = generatedTestComboBoxAction.state.updateTestsList()
        })

        val actionManager = ActionManager.getInstance()
        return actionManager
            .createActionToolbar(
                "TestDataHelperToolbar_right",
                DefaultActionGroup(
                    generatedTestComboBoxAction,
                    generatedTestComboBoxAction.runAction,
                    generatedTestComboBoxAction.debugAction,
                    generatedTestComboBoxAction.runAndApply,
                    object: AnActionWrapper(actionManager.getAction("TestDataRunAllTests")) {
                        override fun update(e: AnActionEvent) {
                            super.update(e)
                            e.presentation.icon = AllIcons.RunConfigurations.Junit
                        }
                    },
                    object: ActionGroupWrapper(actionManager.getAction("TestDataManagerGroup") as ActionGroup) {
                        override fun update(e: AnActionEvent) {
                            super.update(e)
                            e.presentation.isVisible = true
                        }
                    },
                    generatedTestComboBoxAction.goToAction,
                    generatedTestComboBoxAction.moreActionsGroup
                ),
                true
            )
    }

    // ------------------------------------- actions -------------------------------------

    override fun setState(state: FileEditorState) {
        if (state !is MyFileEditorState) return
        if (state.firstState != null) {
            baseEditor.setState(state.firstState)
        }
        if (state.secondState != null) {
            this@TestDataEditor.previewEditorState.currentPreview?.setState(state.secondState)
        }
        if (state.isVerticalSplit != null) {
            updateSplitOrientation(state.isVerticalSplit)
        }
        if (state.splitLayout != null) {
            invalidateLayout()
        }
    }

    private fun invalidateLayout() {
        updatePreviewEditor()
        myComponent.repaint()
        requestFocus()
    }

    private fun requestFocus() {
        val focusComponent = preferredFocusedComponent
        if (focusComponent != null) {
            IdeFocusManager.findInstanceByComponent(focusComponent).requestFocus(focusComponent, true)
        }
    }

    private val listenersGenerator: ListenersMultimap = ListenersMultimap()

    private inner class DoublingEventListenerDelegate(private val myDelegate: PropertyChangeListener) : PropertyChangeListener {
        override fun propertyChange(evt: PropertyChangeEvent) {
            myDelegate.propertyChange(
                PropertyChangeEvent(this@TestDataEditor, evt.propertyName, evt.oldValue, evt.newValue)
            )
        }
    }

    private inner class ListenersMultimap {
        private val myMap: MutableMap<PropertyChangeListener, Pair<Int, DoublingEventListenerDelegate>> = HashMap()

        fun addListenerAndGetDelegate(listener: PropertyChangeListener): DoublingEventListenerDelegate {
            if (!myMap.containsKey(listener)) {
                myMap[listener] =
                    Pair.create(
                        1,
                        DoublingEventListenerDelegate(listener)
                    )
            } else {
                val oldPair = myMap[listener]!!
                myMap[listener] =
                    Pair.create(
                        oldPair.getFirst() + 1,
                        oldPair.getSecond()
                    )
            }
            return myMap[listener]!!.getSecond()
        }

        fun removeListenerAndGetDelegate(listener: PropertyChangeListener): DoublingEventListenerDelegate? {
            val oldPair = myMap[listener] ?: return null
            if (oldPair.getFirst() == 1) {
                myMap.remove(listener)
            } else {
                myMap[listener] =
                    Pair.create(
                        oldPair.getFirst() - 1,
                        oldPair.getSecond()
                    )
            }
            return oldPair.getSecond()
        }
    }

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        baseEditor.addPropertyChangeListener(listener)
        val previewEditor = previewEditorState.currentPreview
        previewEditor?.addPropertyChangeListener(listener)
        val delegate = listenersGenerator.addListenerAndGetDelegate(listener)
        baseEditor.addPropertyChangeListener(delegate)
        previewEditor?.addPropertyChangeListener(delegate)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        baseEditor.removePropertyChangeListener(listener)
        val previewEditor = previewEditorState.currentPreview
        previewEditor?.removePropertyChangeListener(listener)
        val delegate = listenersGenerator.removeListenerAndGetDelegate(listener)
        if (delegate != null) {
            baseEditor.removePropertyChangeListener(delegate)
            previewEditor?.removePropertyChangeListener(delegate)
        }
    }

    class MyFileEditorState(
        val splitLayout: EditorViewMode?,
        val firstState: FileEditorState?,
        val secondState: FileEditorState?,
        val isVerticalSplit: Boolean? = null
    ) : FileEditorState {
        override fun canBeMergedWith(otherState: FileEditorState, level: FileEditorStateLevel): Boolean {
            return (otherState is MyFileEditorState
                    && otherState.isVerticalSplit == isVerticalSplit
                    && canBeMerged(firstState, otherState.firstState, level)
                    && canBeMerged(secondState, otherState.secondState, level))
        }

        private fun canBeMerged(state: FileEditorState?, otherState: FileEditorState?, level: FileEditorStateLevel): Boolean =
            state == null || otherState != null && state.canBeMergedWith(otherState, level)
    }

    private fun registerListener(fileSystem: VirtualFileSystem) {
        val listener = TestDataFileUpdateListener()
        val disposable = Disposable { fileSystem.removeVirtualFileListener(listener) }
        Disposer.register(this, disposable)
        fileSystem.addVirtualFileListener(listener, disposable)
    }

    private inner class TestDataFileUpdateListener : VirtualFileListener {
        private val updateAlarm = SingleAlarm(this::updatePreviewList, 500, this@TestDataEditor)

        override fun fileCreated(event: VirtualFileEvent) {
            updateAlarm.cancelAndRequest()
        }

        override fun fileDeleted(event: VirtualFileEvent) {
            updateAlarm.cancelAndRequest()
        }

        override fun fileMoved(event: VirtualFileMoveEvent) {
            updateAlarm.cancelAndRequest()
        }

        private fun updatePreviewList() {
            if (baseEditor.editor.project?.isDisposed == true) {
                updateAlarm.cancel()
                return
            }
            previewEditorState.updatePreviewEditors()
            chooseAdditionalFileAction.updateBoxList()
            updatePreviewEditor()
        }
    }

    // ------------------------------------- default methods -------------------------------------

    override fun getComponent(): JComponent {
        return myComponent
    }

    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? {
        return baseEditor.backgroundHighlighter
    }

    override fun getCurrentLocation(): FileEditorLocation? {
        return baseEditor.currentLocation
    }

    override fun getStructureViewBuilder(): StructureViewBuilder? {
        return baseEditor.structureViewBuilder
    }

    override fun dispose() {
    }

    override fun selectNotify() {
        baseEditor.selectNotify()
        previewEditorState.previewEditors.forEach { it.selectNotify() }
    }

    override fun deselectNotify() {
        baseEditor.deselectNotify()
        previewEditorState.previewEditors.forEach { it.deselectNotify() }
    }

    override fun getPreferredFocusedComponent(): JComponent? {
        return baseEditor.preferredFocusedComponent
    }

    override fun getName(): String {
        return name
    }

    override fun getState(level: FileEditorStateLevel): FileEditorState {
        return MyFileEditorState(
            editorViewMode,
            baseEditor.getState(level),
            previewEditorState.currentPreview?.getState(level),
            isVerticalSplit
        )
    }

    override fun isModified(): Boolean {
        return baseEditor.isModified || previewEditorState.previewEditors.any { it.isModified }
    }

    override fun isValid(): Boolean {
        return baseEditor.isValid && previewEditorState.previewEditors.all { it.isValid }
    }

    private val lastUsedPreviewPropertyName: String
        get() = name + "LastUsedPreview"

    private val splitterOrientationPropertyName: String
        get() = name + "SplitVertical"

    override fun getFile(): VirtualFile? {
        return baseEditor.file
    }

    override fun getEditor(): Editor {
        return baseEditor.editor
    }

    override fun canNavigateTo(navigatable: Navigatable): Boolean {
        return baseEditor.canNavigateTo(navigatable)
    }

    override fun navigateTo(navigatable: Navigatable) {
        baseEditor.navigateTo(navigatable)
    }

    fun interface SplitOrientationListener {
        fun onOrientationChanged(editorName: String, isVertical: Boolean, source: TestDataEditor)
    }

    companion object {
        private val WRAPPED_COMPONENT_KEY = Key.create<JComponent>("TestDataEditor.wrappedPreviewComponent")

        @JvmStatic
        val SPLIT_ORIENTATION_TOPIC: Topic<SplitOrientationListener> = Topic.create(
            "TestDataEditor split orientation",
            SplitOrientationListener::class.java,
        )
    }
}
