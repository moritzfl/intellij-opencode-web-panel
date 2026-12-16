package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import de.moritzf.opencodewebpanel.configuration.OpenCodePortMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerLogBuffer
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.settings.OpenCodeProjectSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsTab
import de.moritzf.opencodewebpanel.ui.openCodeWrappingText
import java.awt.Font
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JComponent

/**
 * Native, theme-aware replacement for the previous HTML startup error page. Shows what failed,
 * offers direct recovery actions, and surfaces the tail of the server log so the user can see why
 * the server did not come up without digging through settings.
 */
internal class OpenCodeStartupErrorPanel(
    private val project: Project,
    private val onRetry: () -> Unit,
) {
    private val titleLabel = statusTitle("Could not start OpenCode")
    private val messageLabel = openCodeWrappingText()
    private val retryButton =
        JButton("Retry", AllIcons.Actions.Restart).apply {
            toolTipText = "Retry starting the OpenCode server"
            addActionListener { onRetry() }
        }
    private val openSettingsButton =
        ActionLink("OpenCode Settings").apply {
            toolTipText = "Executables, password, proxy, and Docker Sandbox setup"
            addActionListener {
                ShowSettingsUtil.getInstance().showSettingsDialog(
                    project,
                    OpenCodeSettingsConfigurable::class.java,
                ) {
                    it.selectTab(applicationTab)
                }
            }
        }
    private val openProjectSettingsButton =
        ActionLink("Project Settings").apply {
            toolTipText = "This project's directory, runtime, sandbox, and port"
            addActionListener {
                ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, OpenCodeProjectSettingsConfigurable::class.java)
            }
        }
    private val viewLogButton =
        ActionLink("View Log").apply {
            toolTipText = "Open the OpenCode server log in the editor"
            isVisible = false
            addActionListener { logFile?.let { openOpenCodeServerLogInEditor(project) { it } } }
        }
    private val useAutoPortButton =
        JButton("Use Automatic Port").apply {
            toolTipText = "Switch the server to automatic port selection and restart"
            isVisible = false
            addActionListener {
                val settings = OpenCodeProjectSettingsState.getInstance(project)
                settings.portMode = OpenCodePortMode.AUTO.name
                settings.portImportedFromApplication = true
                val directory = settings.effectiveProjectDirectory(project.basePath)
                val spec = SbxLaunchSpec.load(directory)
                if (spec != null) SbxLaunchSpec.persist(spec.copy(hostPort = null))
                OpenCodeProjectRuntime.getInstance(project).restart()
            }
        }
    private val replaceSandboxButton =
        JButton("Delete and Replace…").apply {
            toolTipText = "Delete the existing sandbox and create a new one for this project"
            isVisible = false
        }
    private val recoveryButton = JButton().apply { isVisible = false }
    private val logArea =
        JBTextArea(8, 1).apply {
            isEditable = false
            lineWrap = true
            font = Font(Font.MONOSPACED, Font.PLAIN, JBFont.small().size)
        }
    private val logTitleLabel =
        JBLabel("Recent server output").apply {
            font = JBFont.label().asBold()
            labelFor = logArea
            isVisible = false
        }
    private val logScrollPane = JBScrollPane(logArea).apply { isVisible = false }
    private var logFile: Path? = null
    private var revision = 0L
    /** The application settings tab that can fix the current failure. */
    private var applicationTab = OpenCodeSettingsTab.SERVER

    private val recoveryActions =
        statusActions(
            recoveryButton,
            useAutoPortButton,
            retryButton,
            replaceSandboxButton,
        )
    private val actionsPanel =
        statusActions(openProjectSettingsButton, openSettingsButton, viewLogButton)
    val component =
        openCodeStatusCard(
            titleLabel,
            messageLabel,
            recoveryActions,
            actionsPanel,
            logTitleLabel,
            logScrollPane,
        )
    val preferredFocus: JComponent
        get() =
            when {
                recoveryButton.isVisible -> recoveryButton
                useAutoPortButton.isVisible -> useAutoPortButton
                else -> retryButton
            }

    private fun arrangeActions(applicationSettingsFirst: Boolean) {
        actionsPanel.setComponentZOrder(openSettingsButton, if (applicationSettingsFirst) 0 else 1)
        actionsPanel.revalidate()
    }

    fun cancelPendingDiagnostics() {
        revision++
    }

    /**
     * Populates the panel for a failed start. Executable detection and log reading happen off the
     * EDT; the resulting text distinguishes a missing executable from a server that started but
     * never became available.
     */
    fun showFailure(
        executable: String,
        serverLogFile: () -> Path? = { null },
        offerAutomaticPort: Boolean = true,
        failureMessage: String? = null,
        failureDetail: String? = null,
        recentOutput: List<String> = emptyList(),
        onReplaceSandbox: (() -> Unit)? = null,
        recoveryAction: OpenCodeStartupRecoveryAction? = null,
        applicationSettingsTab: OpenCodeSettingsTab? = null,
        shared: Boolean = false,
        cancelled: Boolean = false,
    ) {
        val request = ++revision
        component.verticalScrollBar.value = 0
        logFile = null
        logArea.text = ""
        listOf(viewLogButton, useAutoPortButton, logTitleLabel, logScrollPane).forEach {
            it.isVisible = false
        }
        applicationTab = applicationSettingsTab ?: OpenCodeSettingsTab.SERVER
        arrangeActions(applicationSettingsFirst = applicationSettingsTab != null)
        titleLabel.text =
            if (shared) "Could not connect to OpenCode"
            else if (cancelled) "Start cancelled" else "Could not start OpenCode"
        retryButton.text = if (shared) "Reconnect" else "Retry"
        retryButton.toolTipText =
            if (shared) "Check the local service again" else "Retry starting the OpenCode server"
        val fallback =
            when {
                shared -> "Check that the OpenCode service is running, then reconnect."
                cancelled -> "Retry when you are ready to start OpenCode."
                else ->
                    "OpenCode was started as “$executable” but the server did not become available."
            }
        messageLabel.text =
            if (cancelled) fallback
            else failureMessage?.takeIf { it.isNotBlank() } ?: failureDetail ?: fallback
        messageLabel.caretPosition = 0
        replaceSandboxButton.isVisible = onReplaceSandbox != null
        replaceSandboxButton.actionListeners.forEach {
            replaceSandboxButton.removeActionListener(it)
        }
        recoveryButton.actionListeners.forEach { recoveryButton.removeActionListener(it) }
        if (onReplaceSandbox != null) {
            replaceSandboxButton.addActionListener { onReplaceSandbox() }
        }
        recoveryButton.isVisible = recoveryAction != null
        if (recoveryAction != null) {
            recoveryButton.text = recoveryAction.label
            recoveryButton.toolTipText = recoveryAction.tooltip
            recoveryButton.addActionListener { recoveryAction.run() }
        }
        if (shared) return
        val settings = OpenCodeProjectSettingsState.getInstance(project)
        val directory = settings.effectiveProjectDirectory(project.basePath)
        val savedPort = settings.hostPortOrNull()
        val logsEnabled = OpenCodeSettingsState.getInstance().enableServerLogs
        ApplicationManager.getApplication().executeOnPooledThread {
            val executableFound =
                !failureMessage.isNullOrBlank() ||
                    runCatching { OpenCodeServerProtocol.detectExecutablePath(executable) != null }
                        .getOrDefault(true)
            val file = if (logsEnabled) serverLogFile() else null
            val logTail = OpenCodeServerLogBuffer.tailLines(file).ifEmpty { recentOutput }
            val spec = SbxLaunchSpec.load(directory)
            val fixedPort = if (spec == null) savedPort else spec.hostPort
            val portConflict =
                !cancelled &&
                    offerAutomaticPort &&
                    executableFound &&
                    fixedPort != null &&
                    OpenCodeServerProtocol.logIndicatesPortConflict(logTail)
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed || request != revision) return@invokeLater
                if (!executableFound) {
                    messageLabel.text =
                        "The OpenCode executable “$executable” was not found. " +
                            "Choose its path in OpenCode Settings or install OpenCode."
                    messageLabel.caretPosition = 0
                    applicationTab = OpenCodeSettingsTab.SERVER
                    arrangeActions(applicationSettingsFirst = true)
                } else if (portConflict && failureMessage.isNullOrBlank()) {
                    messageLabel.text =
                        "Port $fixedPort is already in use. Choose another port in Project Settings or let OpenCode pick a free port."
                    messageLabel.caretPosition = 0
                }
                useAutoPortButton.isVisible = portConflict
                logFile = file
                viewLogButton.isVisible = file != null
                val hasLog = logTail.isNotEmpty()
                logTitleLabel.isVisible = hasLog
                logScrollPane.isVisible = hasLog
                logArea.text = logTail.joinToString("\n")
                logArea.caretPosition = logArea.document.length
                component.revalidate()
                component.repaint()
            }
        }
    }
}

internal data class OpenCodeStartupRecoveryAction(
    val label: String,
    val tooltip: String,
    val run: () -> Unit,
)
