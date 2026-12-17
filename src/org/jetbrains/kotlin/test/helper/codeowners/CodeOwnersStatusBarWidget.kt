package org.jetbrains.kotlin.test.helper.codeowners

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.impl.status.EditorBasedStatusBarPopup
import com.intellij.openapi.wm.impl.status.widget.StatusBarEditorBasedWidgetFactory
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.kotlin.test.helper.MyBundle
import org.jetbrains.kotlin.test.helper.domain.isRepositoryStructureChange
import java.nio.file.Path
import javax.swing.Icon
import kotlin.io.path.isRegularFile

/**
 * Must match the `id` in `plugin.xml`.
 */
private const val WIDGET_ID = "KotlinCompilerDevKitCodeOwners"

class CodeOwnersStatusBarWidgetFactory : StatusBarEditorBasedWidgetFactory() {
    override fun getId(): String = WIDGET_ID

    override fun getDisplayName(): String = MyBundle.message("codeowners.widget.display.name")

    override fun isAvailable(project: Project): Boolean =
        project.basePath?.let(Path::of)?.resolve(CODE_OWNERS_PATH)?.isRegularFile() == true

    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = CodeOwnersStatusBarWidget(project, scope)
}

/**
 * Shows who owns the opened file according to `.space/CODEOWNERS`.
 */
internal class CodeOwnersStatusBarWidget(project: Project, scope: CoroutineScope) : EditorBasedStatusBarPopup(project, false, scope) {
    init {
        myConnection.subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    /* The opened file, or `.space/CODEOWNERS` itself, may have been moved. */
                    if (events.any { it.isRepositoryStructureChange() || it.path.endsWith("/$CODE_OWNERS_PATH") }) update()
                }
            },
        )
    }

    override fun ID(): String = WIDGET_ID

    override fun createInstance(project: Project): StatusBarWidget = CodeOwnersStatusBarWidget(project, scope)

    override fun getWidgetState(file: VirtualFile?): WidgetState {
        val ownership = file?.let { findCodeOwnership(project, it) } ?: return WidgetState.HIDDEN
        val owners = ownership.rule.owners
        return WidgetState(widgetTooltip(owners), widgetText(owners), true)
    }

    public override fun createPopup(context: DataContext): ListPopup? {
        val ownership = getSelectedFile()?.let { findCodeOwnership(project, it) } ?: return null
        return JBPopupFactory.getInstance().createActionGroupPopup(
            MyBundle.message("codeowners.widget.display.name"),
            createCodeOwnersActions(project, ownership),
            context,
            JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
            false,
        )
    }
}

internal fun widgetText(owners: List<CodeOwner>): String = when (owners.size) {
    0 -> MyBundle.message("codeowners.widget.text.none")
    1 -> MyBundle.message("codeowners.widget.text.single", owners.single().displayName)
    else -> MyBundle.message("codeowners.widget.text.multiple", owners.first().displayName, owners.size - 1)
}

internal fun widgetTooltip(owners: List<CodeOwner>): String =
    if (owners.isEmpty()) {
        MyBundle.message("codeowners.widget.tooltip.none")
    } else {
        MyBundle.message("codeowners.widget.tooltip", owners.size, owners.joinToString { it.displayName })
    }

/**
 * The pages of the owners on GitHub, and the rule that makes them the owners.
 */
internal fun createCodeOwnersActions(project: Project, ownership: CodeOwnership): ActionGroup = DefaultActionGroup().apply {
    for ((title, url) in ownership.rule.owners.flatMap { it.gitHubPages }) {
        add(PopupItemAction(title, AllIcons.General.Web) { BrowserUtil.browse(url) })
    }
    addSeparator(MyBundle.message("codeowners.widget.popup.rule"))
    add(
        PopupItemAction(ownership.rule.pattern, AllIcons.Actions.EditSource) {
            OpenFileDescriptor(project, ownership.codeOwnersFile, ownership.rule.line, 0).navigate(true)
        }
    )
}

private class PopupItemAction(text: String, icon: Icon, private val perform: () -> Unit) : DumbAwareAction() {
    init {
        /* Paths may contain underscores, which are not mnemonics. */
        templatePresentation.setText(text, false)
        templatePresentation.icon = icon
    }

    override fun actionPerformed(event: AnActionEvent) = perform()
}
