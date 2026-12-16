package de.moritzf.opencodewebpanel.ui

import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension

/** Plain, selectable status text. Paths and CLI messages can contain markup or very long words. */
internal fun openCodeWrappingText(text: String = ""): JBTextArea =
    object : JBTextArea(text) {
            // The parent supplies the width. Reporting the last layout width as a minimum
            // makes the settings grid grow on every pass; long paths must wrap as well.
            override fun getMinimumSize() = Dimension(0, super.getMinimumSize().height)

            override fun getPreferredSize() = Dimension(0, super.getPreferredSize().height)
        }
        .apply {
            isEditable = false
            isOpaque = false
            border = JBUI.Borders.empty()
            lineWrap = true
            wrapStyleWord = true
            font = JBFont.label()
            foreground = UIUtil.getLabelForeground()
        }
