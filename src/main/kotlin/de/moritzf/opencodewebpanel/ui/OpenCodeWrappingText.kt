package de.moritzf.opencodewebpanel.ui

import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil

/** Plain, selectable status text. Paths and CLI messages can contain markup or very long words. */
internal fun openCodeWrappingText(text: String = "") =
    JBTextArea(text).apply {
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        lineWrap = true
        wrapStyleWord = true
        font = JBFont.label()
        foreground = UIUtil.getLabelForeground()
    }
