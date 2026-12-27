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
import de.moritzf.opencodewebpanel.server.OpenCodeHostPortConflict
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerLogBuffer
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecInspection
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecSnapshot
import de.moritzf.opencodewebpanel.settings.OpenCodeProjectSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.OpenCodeProjectSettingsValues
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
    private val currentConflict: (String) -> OpenCodeHostPortConflict? = { directory ->
        val backend =
            OpenCodeServerBackendRegistry.getInstance().backendForCanonicalDirectory(directory)
        if (
            backend.ownsProcess &&
                backend.offersHostPortControls &&
                backend.getLifecycleState() == OpenCodeServerLifecycleState.FAILED
        )
            backend.getStartupProgress()?.portConflict
        else null
    },
    private val onRetry: () -> Unit,
) {
    private val titleLabel = statusTitle("Could not start OpenCode")
    private val messageLabel = openCodeWrappingText()
    private val retryButton =
        JButton("Retry", AllIcons.Actions.Restart).apply {
            toolTipText = "Retry starting the OpenCode server"
            addActionListener {
                cancelPendingDiagnostics()
                onRetry()
            }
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
            addActionListener { portRecovery?.let(::useAutomaticPort) }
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
    @Volatile private var revision = 0L
    private var portRecovery: PortRecovery? = null

    private data class PortRecovery(
        val conflict: OpenCodeHostPortConflict,
        val saved: OpenCodeProjectSettingsValues,
        val destination: SbxLaunchSpecSnapshot,
    )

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
        portRecovery = null
        useAutoPortButton.isVisible = false
    }

    /**
     * A log may be stale or show a guest bind. Only an owned, failed host bind can be fixed here.
     */
    private fun portRecovery(
        conflict: OpenCodeHostPortConflict,
        saved: OpenCodeProjectSettingsValues,
    ): PortRecovery? {
        val destination = SbxLaunchSpecSnapshot.read(saved.effectiveDirectory) ?: return null
        if (
            destination.inspection is SbxLaunchSpecInspection.Invalid ||
                saved.baseline(destination).hostPort != conflict.port ||
                currentConflict(destination.directory) !== conflict
        )
            return null
        return PortRecovery(conflict, saved, destination)
    }

    private fun useAutomaticPort(recovery: PortRecovery) {
        val request = revision
        portRecovery = null
        useAutoPortButton.isEnabled = false
        retryButton.isEnabled = false
        val app = ApplicationManager.getApplication()
        fun current() =
            request == revision &&
                !project.isDisposed &&
                OpenCodeProjectSettingsValues.saved(project) == recovery.saved
        app.executeOnPooledThread {
            val destination = recovery.destination
            val updated = destination.spec?.copy(hostPort = null)
            fun unchanged() =
                request == revision &&
                    portRecovery(recovery.conflict, recovery.saved) == recovery &&
                    current()
            val problem =
                when {
                    !unchanged() -> SETTINGS_CHANGED
                    updated == null -> null // XML-only projects stay XML-only.
                    SbxLaunchSpec.persist(updated, destination.inspection, ::unchanged) == null ->
                        if (unchanged())
                            "Could not save the automatic port in ${SbxLaunchSpec.PROJECT_SPEC_NAME}. Check the project directory permissions and retry."
                        else SETTINGS_CHANGED
                    SbxLaunchSpecSnapshot.read(recovery.saved.effectiveDirectory)?.spec !=
                        updated || currentConflict(destination.directory) !== recovery.conflict ->
                        SETTINGS_CHANGED
                    else -> null
                }
            app.invokeLater {
                if (project.isDisposed || request != revision) return@invokeLater
                useAutoPortButton.isVisible = false
                retryButton.isEnabled = true
                if (problem != null || !current()) {
                    messageLabel.text = problem ?: SETTINGS_CHANGED
                    messageLabel.caretPosition = 0
                    retryButton.requestFocusInWindow()
                    return@invokeLater
                }
                OpenCodeProjectSettingsState.getInstance(project).apply {
                    portMode = OpenCodePortMode.AUTO.name
                    portImportedFromApplication = true
                }
                onRetry()
            }
        }
    }

    /**
     * Populates the panel for a failed start. Executable detection and log reading happen off the
     * EDT; the resulting text distinguishes a missing executable from a server that started but
     * never became available.
     */
    fun showFailure(
        executable: String,
        serverLogFile: () -> Path? = { null },
        portConflict: OpenCodeHostPortConflict? = null,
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
        portRecovery = null
        useAutoPortButton.isEnabled = true
        retryButton.isEnabled = true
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
        val saved = OpenCodeProjectSettingsValues.saved(project)
        val logsEnabled = OpenCodeSettingsState.getInstance().enableServerLogs
        ApplicationManager.getApplication().executeOnPooledThread {
            val executableFound =
                cancelled ||
                    !failureMessage.isNullOrBlank() ||
                    runCatching { OpenCodeServerProtocol.detectExecutablePath(executable) != null }
                        .getOrDefault(true)
            val file = if (logsEnabled) serverLogFile() else null
            val logTail = OpenCodeServerLogBuffer.tailLines(file).ifEmpty { recentOutput }
            val recovery =
                if (
                    !cancelled &&
                        executableFound &&
                        recoveryAction == null &&
                        onReplaceSandbox == null &&
                        portConflict != null &&
                        request == revision &&
                        !project.isDisposed
                )
                    portRecovery(portConflict, saved)
                else null
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed || request != revision) return@invokeLater
                portRecovery = recovery?.takeIf {
                    saved == OpenCodeProjectSettingsValues.saved(project)
                }
                if (!executableFound) {
                    messageLabel.text =
                        "The OpenCode executable “$executable” was not found. " +
                            "Choose its path in OpenCode Settings or install OpenCode."
                    messageLabel.caretPosition = 0
                    applicationTab = OpenCodeSettingsTab.SERVER
                    arrangeActions(applicationSettingsFirst = true)
                } else if (portRecovery != null) {
                    messageLabel.text =
                        "OpenCode could not use port ${portConflict?.port}. Use an automatic port for this project or choose another port in Project Settings."
                    messageLabel.caretPosition = 0
                }
                useAutoPortButton.isVisible = portRecovery != null
                logFile = file
                viewLogButton.isVisible = file != null
                val output =
                    if (
                        portRecovery != null &&
                            !failureMessage.isNullOrBlank() &&
                            failureMessage.substringAfterLast('\n') !in logTail
                    )
                        logTail + failureMessage
                    else logTail
                val hasLog = output.isNotEmpty()
                logTitleLabel.isVisible = hasLog
                logScrollPane.isVisible = hasLog
                logArea.text = output.joinToString("\n")
                logArea.caretPosition = logArea.document.length
                component.revalidate()
                component.repaint()
            }
        }
    }

    private companion object {
        const val SETTINGS_CHANGED =
            "The project or its server settings changed. Retry with the current settings."
    }
}

internal data class OpenCodeStartupRecoveryAction(
    val label: String,
    val tooltip: String,
    val run: () -> Unit,
)
