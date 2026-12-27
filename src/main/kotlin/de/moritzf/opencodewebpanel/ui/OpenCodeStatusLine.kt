package de.moritzf.opencodewebpanel.ui

import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import javax.swing.JPanel

/** Same colors as the server lifecycle dot. The text next to it always carries the meaning. */
internal enum class OpenCodeStatusDot(val color: Color) {
    OK(Color(0x4CAF50)),
    ATTENTION(Color(0xFFC107)),
    ERROR(Color(0xF44336)),
    INACTIVE(Color(0x9E9E9E)),
}

/** A status dot in front of wrapping, selectable text, with optional secondary detail below. */
internal class OpenCodeStatusLine : JPanel(BorderLayout(JBUI.scale(6), 0)) {
    private val dot = JBLabel("●").apply { isVisible = false }
    val summary = openCodeWrappingText()
    val detail =
        openCodeWrappingText().apply {
            foreground = UIUtil.getContextHelpForeground()
            isVisible = false
        }

    init {
        isOpaque = false
        add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(dot, BorderLayout.NORTH)
            },
            BorderLayout.WEST,
        )
        add(
            JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                isOpaque = false
                add(summary, BorderLayout.NORTH)
                add(detail, BorderLayout.CENTER)
            },
            BorderLayout.CENTER,
        )
    }

    /** A null [state] hides the dot, for empty text. */
    fun show(state: OpenCodeStatusDot?, text: String, detailText: String? = null) {
        dot.isVisible = state != null
        state?.let { dot.foreground = it.color }
        summary.text = text
        summary.caretPosition = 0
        detail.text = detailText.orEmpty()
        detail.isVisible = !detailText.isNullOrEmpty()
        revalidate()
        repaint()
    }

    // The parent supplies the width, as for the wrapping text inside.
    override fun getMinimumSize() = Dimension(0, super.getMinimumSize().height)

    override fun getPreferredSize() = Dimension(0, super.getPreferredSize().height)
}
