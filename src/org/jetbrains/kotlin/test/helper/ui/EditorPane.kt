package org.jetbrains.kotlin.test.helper.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * One side of the split in [TestDataEditor]: an editor below a [header] that tells which file it is.
 */
class EditorPane : JPanel(BorderLayout()) {
    val header: Header = Header()

    var content: JComponent? = null
        set(value) {
            if (field === value) return
            field?.let(::remove)
            field = value
            value?.let { add(it, BorderLayout.CENTER) }
            revalidate()
            repaint()
        }

    init {
        add(header, BorderLayout.NORTH)
    }

    class Header : JPanel(BorderLayout()) {
        /** Another header to take the height of, so that the lines of both editors stay aligned. */
        var alignedWith: JComponent? = null

        init {
            border = JBUI.Borders.customLineBottom(JBColor.border())
        }

        override fun getPreferredSize(): Dimension {
            val size = super.getPreferredSize()
            alignedWith?.let { size.height = it.preferredSize.height }
            return size
        }
    }
}
