package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import de.moritzf.opencodewebpanel.ui.openCodeWrappingText
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane

internal fun statusTitle(text: String) =
    openCodeWrappingText(text).apply {
        font = JBFont.label().asBold().biggerOn(3f)
        isFocusable = false
    }

internal fun statusActions(vararg actions: JComponent) =
    JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(6), JBUI.scale(4))).apply {
        isOpaque = false
        actions.forEach(::add)
    }

/**
 * Center short cards; let long messages and wrapped action rows scroll in a shallow tool window.
 */
internal fun openCodeStatusCard(vararg rows: JComponent): JBScrollPane {
    val column =
        object : JPanel(VerticalLayout(JBUI.scale(10))) {
            init {
                isOpaque = false
                rows.forEach { add(it, VerticalLayout.CENTER) }
            }

            override fun getInsets(): java.awt.Insets {
                val gap = JBUI.scale(16)
                val side = maxOf(gap, (width - JBUI.scale(640)) / 2)
                return java.awt.Insets(gap, side, gap, side)
            }

            override fun getPreferredSize(): Dimension {
                // Both text and WrapLayout need the actual row width to measure their height.
                val viewportWidth = parent?.width?.takeIf { it > 0 } ?: JBUI.scale(672)
                val available = (viewportWidth - JBUI.scale(32)).coerceIn(1, JBUI.scale(640))
                for (row in rows) {
                    if (row.isVisible && row.width != available) row.setSize(available, row.height)
                }
                return Dimension(0, super.getPreferredSize().height)
            }
        }
    return JBScrollPane(column).apply {
        border = JBUI.Borders.empty()
        viewport.isOpaque = false
        isOpaque = false
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBar.unitIncrement = JBUI.scale(16)
    }
}
