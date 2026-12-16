package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.icons.AllIcons
import de.moritzf.opencodewebpanel.ui.openCodeWrappingText
import javax.swing.JButton

/**
 * Shown instead of the embedded browser when JCEF could not create the panel at all — on Windows
 * the out-of-process CEF server occasionally refuses a fresh browser or message router. Without
 * this card the tool window would stay completely empty until the IDE is restarted, because
 * `createToolWindowContent` runs only once.
 */
internal class OpenCodePanelFailureCard(onRetry: () -> Unit) {
    val retryButton =
        JButton("Retry", AllIcons.Actions.Refresh).apply {
            toolTipText = "Reopen the embedded browser"
            addActionListener { onRetry() }
        }

    val component =
        openCodeStatusCard(
            statusTitle("Could not open OpenCode"),
            openCodeWrappingText(
                "The embedded browser stopped responding or failed to start. Retry to reopen the panel.",
            ),
            statusActions(retryButton),
        )
}
