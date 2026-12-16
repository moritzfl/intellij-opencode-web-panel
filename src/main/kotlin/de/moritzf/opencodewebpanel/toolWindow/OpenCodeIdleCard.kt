package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeStartupProgress
import de.moritzf.opencodewebpanel.server.formatElapsedMillis
import de.moritzf.opencodewebpanel.server.formatStartupActivity
import de.moritzf.opencodewebpanel.ui.openCodeWrappingText
import java.awt.Font
import javax.swing.JButton
import javax.swing.JProgressBar

/** Native startup view: explain the current work first, with a bounded live activity tail. */
internal class OpenCodeIdleCard(onStart: () -> Unit) {
    private val titleLabel = statusTitle("OpenCode is stopped")
    private val explanation = openCodeWrappingText()
    private val progressBar = JProgressBar()
    private val activityLabel =
        openCodeWrappingText().apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }
    private val logArea =
        JBTextArea(7, 1).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = false
            font = Font(Font.MONOSPACED, Font.PLAIN, JBFont.small().size)
        }
    private val logPane = JBScrollPane(logArea)
    private val logTitle =
        JBLabel("Recent activity").apply {
            font = JBFont.label().asBold()
            labelFor = logArea
        }
    private val elapsedLabel =
        openCodeWrappingText().apply { foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND }
    val startButton =
        JButton("Start", AllIcons.Actions.Execute).apply { addActionListener { onStart() } }
    private val actions = statusActions(startButton)
    // Cancel and View Log stay pinned in the status strip, even when this card scrolls.
    val component =
        openCodeStatusCard(
            titleLabel,
            explanation,
            progressBar,
            activityLabel,
            logTitle,
            logPane,
            elapsedLabel,
            actions,
        )

    fun show(
        state: OpenCodeServerLifecycleState,
        stage: String? = null,
        progress: OpenCodeStartupProgress? = null,
        shared: Boolean = false,
        logAvailable: Boolean = false,
    ) {
        val stopped = state == OpenCodeServerLifecycleState.STOPPED
        val title =
            when {
                stopped && shared -> "Disconnected from OpenCode"
                stopped -> "OpenCode is stopped"
                shared -> "Shared Service"
                else -> progress?.stage ?: stage ?: "Preparing OpenCode…"
            }
        val description =
            when {
                stopped && shared -> "Connect this project to the local OpenCode service."
                stopped -> "Start the server to open this project."
                shared -> "Checking the service and this project’s working directory."
                else ->
                    progress?.explanation
                        ?: "The page will open automatically when the server is ready."
            }
        if (titleLabel.text != title) titleLabel.text = title
        if (explanation.text != description) explanation.text = description
        startButton.text = if (shared) "Connect" else "Start"
        startButton.isEnabled = stopped
        startButton.isVisible = stopped
        actions.isVisible = stopped
        progressBar.isVisible = !stopped
        progressBar.isIndeterminate = !stopped
        val showProgress = !stopped && !shared
        activityLabel.isVisible = showProgress
        elapsedLabel.isVisible = showProgress && progress != null
        val output = progress?.recentOutput.orEmpty()
        logTitle.isVisible = showProgress && output.isNotEmpty()
        logPane.isVisible = logTitle.isVisible
        if (!showProgress) return
        activityLabel.text =
            progress?.let { formatStartupActivity(it, logAvailable) }
                ?: "Waiting for the first update…"
        elapsedLabel.text =
            progress
                ?.let {
                    "Elapsed ${formatElapsedMillis(it.elapsedMillis)} · This step ${formatElapsedMillis(it.stageElapsedMillis)}"
                }
                .orEmpty()
        val lines = output.joinToString("\n")
        if (logArea.text != lines) {
            val bar = logPane.verticalScrollBar
            val follow = bar.value + bar.visibleAmount >= bar.maximum - 4
            val oldCaret = logArea.caretPosition
            logArea.text = lines
            logArea.caretPosition =
                if (follow) logArea.document.length
                else oldCaret.coerceAtMost(logArea.document.length)
        }
    }

    fun stopProgressAnimation() {
        progressBar.isIndeterminate = false
    }
}
