package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.server.OpenCodeLifecycleStripModel
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.formatElapsedMillis
import de.moritzf.opencodewebpanel.server.formatOpenCodeLifecycleStrip
import de.moritzf.opencodewebpanel.server.isOpenCodeLifecycleStripVisible
import de.moritzf.opencodewebpanel.server.label
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class OpenCodeLifecycleStatusPanel(
    onViewLog: () -> Unit = {},
    onCancel: () -> Unit = {},
) {
    // Keep the text on one line: Swing's HTML renderer wraps behind the buttons in narrow panels.
    private val lifecycleStatusLabel = JBLabel().apply { border = JBUI.Borders.empty(0, 6, 0, 4) }
    private var statusTexts = emptyList<String>()
    private val dot = JBLabel("●")
    private val viewLogButton =
        ActionLink("View Log").apply {
            isVisible = false
            addActionListener { onViewLog() }
        }
    val cancelButton =
        JButton("Cancel").apply {
            isVisible = false
            addActionListener { onCancel() }
        }
    private val buttons =
        JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            add(cancelButton)
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(viewLogButton)
        }

    val component: JPanel =
        object : JPanel(BorderLayout()) {
                override fun doLayout() {
                    super.doLayout()
                    fitStatusText()
                }
            }
            .apply {
                isOpaque = false
                isVisible = false
                border = JBUI.Borders.empty(4, 8)
                add(dot, BorderLayout.WEST)
                add(lifecycleStatusLabel, BorderLayout.CENTER)
                add(buttons, BorderLayout.EAST)
            }

    // The full stage also heads the card. Prefer a complete state or timer to "Restar…".
    private fun fitStatusText() {
        if (statusTexts.isEmpty()) return
        val label = lifecycleStatusLabel
        val available = label.width - label.insets.left - label.insets.right
        val metrics = label.getFontMetrics(label.font)
        label.text =
            statusTexts.firstOrNull { metrics.stringWidth(it) <= available } ?: statusTexts.last()
    }

    fun update(
        state: OpenCodeServerLifecycleState,
        pageOpening: Boolean = false,
        cancelled: Boolean = false,
        stage: String? = null,
        elapsedMillis: Long? = null,
        recoveryReason: String? = null,
        recoveryAtMillis: Long? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val model =
            OpenCodeLifecycleStripModel(
                state = state,
                pageOpening = pageOpening,
                cancelled = cancelled,
                stage = stage,
                elapsedMillis = elapsedMillis,
                recovery =
                    if (recoveryReason.isNullOrBlank() || recoveryAtMillis == null) {
                        null
                    } else {
                        de.moritzf.opencodewebpanel.server.OpenCodeRecoveryNotice(
                            recoveryReason,
                            recoveryAtMillis,
                        )
                    },
            )
        return update(model, nowMillis)
    }

    fun update(
        model: OpenCodeLifecycleStripModel,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        val visibleBefore = component.isVisible
        val logBefore = viewLogButton.isVisible
        val cancelBefore = cancelButton.isVisible
        val colorState =
            when {
                model.cancelled -> OpenCodeServerLifecycleState.STOPPED
                model.retrying || model.pageOpening -> OpenCodeServerLifecycleState.STARTING
                else -> model.state
            }
        dot.foreground = Color.decode(colorState.colorHex)
        val full = formatOpenCodeLifecycleStrip(model, nowMillis)
        val elapsed =
            (model.progress?.elapsedMillis ?: model.elapsedMillis)?.let(::formatElapsedMillis)
        statusTexts =
            if (model.state.starting && !model.cancelled) {
                val state = model.state.label(model.shared)
                val time = elapsed?.let { " · $it" }.orEmpty()
                listOf(full + time, state + time, state, elapsed ?: state)
            } else if (model.retrying) listOf(full, "Reconnecting…") else listOf(full)
        fitStatusText()
        lifecycleStatusLabel.toolTipText = buildString {
            append(full)
            if (model.state.starting) model.progress?.let { append(" ${it.explanation}") }
            elapsed?.let { append(" Elapsed $it.") }
            if (model.state.starting || model.pageOpening) {
                model.recovery?.let { append(" Recovery reason: ${it.reason}") }
            }
        }
        viewLogButton.isVisible =
            !model.shared &&
                (model.state.starting ||
                    (model.cancelled && model.state == OpenCodeServerLifecycleState.STOPPED))
        viewLogButton.isEnabled =
            viewLogButton.isVisible && model.loggingEnabled && model.logAvailable
        viewLogButton.toolTipText =
            when {
                !model.loggingEnabled ->
                    "Server logging is off. Enable it in OpenCode Web Panel settings under Server."
                !model.logAvailable -> "No log file is available for this start yet."
                else -> "Open the full server log in the editor"
            }
        cancelButton.isVisible = model.state.starting && !model.cancelled
        cancelButton.toolTipText = if (model.shared) "Cancel this connection" else "Cancel startup"
        cancelButton.isEnabled = cancelButton.isVisible
        component.isVisible = isOpenCodeLifecycleStripVisible(model)
        return component.isVisible != visibleBefore ||
            viewLogButton.isVisible != logBefore ||
            cancelButton.isVisible != cancelBefore
    }
}
