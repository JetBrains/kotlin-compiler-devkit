@file:Suppress("JetBrainsInternalApiUsage") // Only runs in the Gradle task `generateScreenshots`, so it is not a part of the plugin

package org.jetbrains.kotlin.test.helper.screenshots

import com.intellij.ide.ui.laf.LafManagerImpl
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.impl.EditorColorsManagerImpl
import com.intellij.openapi.editor.colors.impl.createLoadBundledSchemeRequests
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ExperimentalUI
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.future
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JComponent
import kotlin.io.path.createDirectories
import kotlin.io.path.div

/**
 * Renders components of the plugin off-screen, with the theme, the icons and the editor colors of a real IDE instead of those of a test.
 */
internal class ScreenshotRenderer(private val outputDirectory: Path, parentDisposable: Disposable) {
    private val lafManager = LafManagerImpl.getTestInstance()!!
    private val colorsManager = EditorColorsManager.getInstance() as EditorColorsManagerImpl
    private val originalScheme = colorsManager.globalScheme

    init {
        IconLoader.activate()
        PlatformTestUtil.waitForFuture(
            CoroutineScope(Dispatchers.Default).future { ExperimentalUI.getInstance().installIconPatcher() }
        )
        val schemeManager = colorsManager.schemeManager
        schemeManager.loadBundledSchemes(createLoadBundledSchemeRequests(mutableMapOf(), false, schemeManager::findSchemeByName))

        Disposer.register(parentDisposable) {
            colorsManager.setGlobalScheme(originalScheme)
            IconLoader.deactivate()
        }

        val lookAndFeel = lafManager.findLaf("Islands Light")
        lafManager.setCurrentLookAndFeel(lookAndFeel, true)
        lafManager.updateUI()
        colorsManager.setGlobalScheme(colorsManager.getScheme(lookAndFeel.editorSchemeId!!)!!)
    }

    /** Paints [component] with the [popups], which are only created after the layout of [component]. */
    fun render(component: JComponent, width: Int, height: Int, name: String, popups: () -> List<ScreenshotPopup> = { emptyList() }) {
        component.setSize(width, height)
        component.addNotify()
        try {
            prepare(component)
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val graphics = image.createGraphics()
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            component.paint(graphics)
            for (popup in popups()) paintPopup(graphics, popup)
            graphics.dispose()

            outputDirectory.createDirectories()
            ImageIO.write(image, "png", (outputDirectory / "$name.png").toFile())
        } finally {
            component.removeNotify()
        }
    }

    private fun prepare(component: JComponent) {
        repeat(3) {
            layout(component)
            for (toolbar in UIUtil.findComponentsOfType(component, JComponent::class.java).filterIsInstance<ActionToolbar>()) {
                PlatformTestUtil.waitForFuture(toolbar.updateActionsAsync())
            }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        }
        layout(component)
    }

    private fun paintPopup(graphics: Graphics2D, popup: ScreenshotPopup) {
        val component = popup.component
        component.size = popup.size ?: component.preferredSize
        prepare(component)
        if (popup.size == null) {
            component.size = component.preferredSize
            layout(component)
        }

        val popupGraphics = graphics.create() as Graphics2D
        popupGraphics.translate(popup.location.x, popup.location.y)
        val shape = RoundRectangle2D.Double(0.0, 0.0, component.width.toDouble(), component.height.toDouble(), POPUP_ARC, POPUP_ARC)
        for (distance in SHADOW_SIZE downTo 1) {
            popupGraphics.color = Color(0, 0, 0, 5)
            popupGraphics.fill(
                RoundRectangle2D.Double(
                    -distance.toDouble(), 2.0 - distance, component.width + 2.0 * distance, component.height + 2.0 * distance,
                    POPUP_ARC + 2 * distance, POPUP_ARC + 2 * distance,
                )
            )
        }
        popupGraphics.color = JBUI.CurrentTheme.Popup.BACKGROUND
        popupGraphics.fill(shape)
        val contentGraphics = popupGraphics.create() as Graphics2D
        contentGraphics.clip(shape)
        component.paint(contentGraphics)
        contentGraphics.dispose()
        popupGraphics.color = JBUI.CurrentTheme.Popup.borderColor(true)
        popupGraphics.draw(shape)
        popupGraphics.dispose()
    }

    private fun layout(component: Component) {
        UIUtil.uiTraverser(component).forEach { it.invalidate() }
        doLayout(component)
    }

    private fun doLayout(component: Component) {
        if (component !is Container) return
        component.doLayout()
        component.components.forEach(::doLayout)
    }
}

internal class ScreenshotPopup(val component: JComponent, val location: Point, val size: Dimension? = null)

private const val POPUP_ARC = 12.0
private const val SHADOW_SIZE = 8
