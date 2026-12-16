package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.ui.JBColor
import com.intellij.util.ui.ImageUtil
import com.intellij.util.ui.UIUtil
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Graphics
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import javax.swing.Icon

/**
 * [base] with a small arrow in its bottom right corner: the action opens something in the browser.
 *
 * A wider outline of the arrow is erased from [base], so the arrow is readable on any icon and any background.
 */
internal class OpenInBrowserIcon(private val base: Icon) : Icon {
    override fun getIconWidth(): Int = base.iconWidth

    override fun getIconHeight(): Int = base.iconHeight

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        /* Erasing needs an image of its own; directly in g it would also erase the background. */
        val image = ImageUtil.createImage(g, iconWidth, iconHeight, BufferedImage.TYPE_INT_ARGB)
        val imageGraphics = image.createGraphics()
        try {
            base.paintIcon(c, imageGraphics, 0, 0)

            imageGraphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            imageGraphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            imageGraphics.scale(iconWidth / GRID_SIZE, iconHeight / GRID_SIZE)

            imageGraphics.composite = AlphaComposite.DstOut
            imageGraphics.stroke = roundStroke(ARROW_WIDTH + 2 * GAP_WIDTH)
            imageGraphics.draw(arrow)

            imageGraphics.composite = AlphaComposite.SrcOver
            imageGraphics.color = arrowColor
            imageGraphics.stroke = roundStroke(ARROW_WIDTH)
            imageGraphics.draw(arrow)
        } finally {
            imageGraphics.dispose()
        }

        UIUtil.drawImage(g, image, x, y, null)
    }

    private companion object {
        /**
         * The width and height of the grid that the arrow is drawn on, whatever the size of the icon.
         */
        const val GRID_SIZE = 16.0

        const val ARROW_WIDTH = 1f

        /**
         * The empty space on each side of the arrow's lines.
         */
        const val GAP_WIDTH = 1.25f

        /* The default stroke color of the icons in the new UI. */
        val arrowColor = JBColor(0x6C707E, 0xCED0D6)

        val arrow = Path2D.Double().apply {
            moveTo(10.5, 15.5)
            lineTo(15.5, 10.5)
            moveTo(11.5, 10.5)
            lineTo(15.5, 10.5)
            lineTo(15.5, 14.5)
        }

        fun roundStroke(width: Float) = BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    }
}
