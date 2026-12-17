@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.ActionMenu
import com.intellij.openapi.actionSystem.impl.Utils
import com.intellij.util.ReflectionUtil
import java.awt.Point
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.event.PopupMenuEvent

/**
 * The context menu of [group] at [location], with the items on the [selectedPath] selected and their submenus open.
 */
internal fun createPopupMenus(group: ActionGroup, context: DataContext, location: Point, vararg selectedPath: String): List<ScreenshotPopup> {
    val menu = ActionManager.getInstance().createActionPopupMenu(ActionPlaces.PROJECT_VIEW_POPUP, group).component
    ReflectionUtil.setField(menu.javaClass, menu, DataContext::class.java, "myContext", Utils.createAsyncDataContext(context))
    /* Adds the items, which happens only when the menu is shown. */
    for (listener in menu.popupMenuListeners) listener.popupMenuWillBecomeVisible(PopupMenuEvent(menu))
    val popup = ScreenshotPopup(menu, location)
    val selectedText = selectedPath.firstOrNull() ?: return listOf(popup)

    val items = menu.components.filterIsInstance<JMenuItem>()
    val item = items.firstOrNull { it.text == selectedText } ?: error("No '$selectedText' in ${items.map { it.text }}")
    if (item !is ActionMenu) {
        item.model.isArmed = true
        return listOf(popup)
    }
    item.model.isSelected = true

    layoutMenu(menu)
    val submenuLocation = Point(location.x + menu.width - 4, location.y + item.y - 6)
    val submenus = createPopupMenus(item.anAction as ActionGroup, context, submenuLocation, *selectedPath.drop(1).toTypedArray())
    return listOf(popup) + submenus
}

private fun layoutMenu(menu: JPopupMenu) {
    menu.size = menu.preferredSize
    menu.doLayout()
}
