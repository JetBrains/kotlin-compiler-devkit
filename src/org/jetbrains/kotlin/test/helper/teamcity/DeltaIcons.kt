package org.jetbrains.kotlin.test.helper.teamcity

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * Icons of Delta, the pull request review tool at `delta.labs.jb.gg`.
 */
internal object DeltaIcons {
    private const val DELTA_PATH = "/icons/delta.svg"

    /**
     * The Delta logo: a violet-to-blue triangle with a white code glyph.
     */
    @JvmField
    val Delta: Icon = IconLoader.getIcon(DELTA_PATH, DeltaIcons::class.java)
}
