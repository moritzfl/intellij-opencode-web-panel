package de.moritzf.opencodewebpanel.features

import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandOrigin
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.preview
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import javax.swing.JComponent

internal data class ApprovedCustomCommand(
    val approval: OpenCodeCustomCommandApproval,
    val context: String,
    val origin: OpenCodeCommandOrigin,
)

private fun Project.commandTarget(): OpenCodePromptTargetSnapshot? {
    if (isDisposed || !TrustedProjects.isProjectTrusted(this)) return null
    return OpenCodeDirectPromptService.getInstance(this).captureTarget()?.takeIf {
        it.connection.wireProtocol == OpenCodeWireProtocol.V2_CLI &&
            it.connection.projectID != "global" &&
            !it.connection.locationDirectory.isNullOrBlank() &&
            OpenCodeServerProtocol.isSessionId(it.sessionID)
    }
}

/** Snapshot JCEF on the EDT. Directory resolution and command file reads stay on the worker. */
internal fun AnActionEvent.commandMenuTarget(): OpenCodePromptTargetSnapshot? {
    val project = project ?: return null
    if (!OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals()) return null
    return updateSession.compute(project, "OpenCode command target", ActionUpdateThread.EDT) {
        project.commandTarget()
    }
}

internal fun OpenCodePromptTargetSnapshot.commandDirectory(project: Project): String? =
    resolveOpenCodePromptTarget(backendId, connection, sessionID, openCodeProjectDirectory(project))
        ?.hostIdentity
        ?.toString()

internal fun OpenCodePromptTargetSnapshot.approvedCommands(
    project: Project,
    directory: String,
    contexts: Set<String>,
    refresh: Boolean = false,
): List<ApprovedCustomCommand> {
    val key = OpenCodeCustomCommandSource.locationKey(directory) ?: return emptyList()
    val store = OpenCodeCustomCommandApprovalStore.getInstance()
    val approved = store.approvedAt(key)
    if (approved.isEmpty()) return emptyList()
    val catalog = OpenCodeProjectRuntime.getInstance(project).commands
    val previews =
        if (refresh) {
            val sources =
                catalog.current()?.takeIf {
                    it.backendId == backendId &&
                        it.connection == connection &&
                        it.directory.toString() == directory
                } ?: return emptyList()
            catalog.refresh(sources, approved.mapTo(mutableSetOf()) { it.name })
                ?: return emptyList()
        } else catalog.forMenu(backendId, connection)
    return approved.mapNotNull { approval ->
        val listed = previews[approval.name] ?: return@mapNotNull null
        if (listed.fingerprint != approval.fingerprint) return@mapNotNull null
        // Changes to an IDE-only placement sidecar do not cause OpenCode registry events.
        val source =
            if (!refresh && listed.origin.markdown)
                OpenCodeCustomCommandSource.readMarkdown(approval.name, listed.origin)?.preview()
                    ?: return@mapNotNull null
            else listed
        if (!store.isApproved(approval)) return@mapNotNull null
        if (source.fingerprint != approval.fingerprint) return@mapNotNull null
        val context = contexts.firstOrNull(source.presentation::visibleIn) ?: return@mapNotNull null
        ApprovedCustomCommand(approval, context, source.origin)
    }
}

/** Tools offers a chooser. A popup action confirms just the revision selected from that menu. */
internal class OpenCodeRunCustomCommandAction(
    private val preferred: ApprovedCustomCommand? = null,
    private val menuTarget: OpenCodePromptTargetSnapshot? = null,
    private val initialArguments: String = "",
    private val file: OpenCodeProjectFile? = null,
) :
    DumbAwareAction(
        preferred?.let { "/${it.approval.name}…" } ?: "Run OpenCode Custom Command…",
        "Run a command approved for this project in the current OpenCode conversation",
        AllIcons.Actions.Execute,
    ) {
    override fun update(e: AnActionEvent) {
        val target = e.commandMenuTarget()
        e.presentation.isEnabledAndVisible =
            target != null &&
                if (preferred != null) {
                    target == menuTarget &&
                        OpenCodeCustomCommandApprovalStore.getInstance()
                            .isApproved(preferred.approval)
                } else {
                    val directory = target.commandDirectory(e.project!!)
                    directory != null &&
                        target
                            .approvedCommands(
                                e.project!!,
                                directory,
                                setOf(OpenCodeCustomCommandContext.TOOLS),
                            )
                            .isNotEmpty()
                }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (project.isDisposed) return
        fun unavailable() =
            notifyOpenCodeCustomCommand(
                project,
                "Open this project’s conversation in OpenCode 2.x and try again. Nothing was sent.",
            )
        val target = project.commandTarget()
        if (target == null || (menuTarget != null && menuTarget != target)) {
            unavailable()
            return
        }
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val directory = target.commandDirectory(project)
            val context = preferred?.context ?: OpenCodeCustomCommandContext.TOOLS
            val commands =
                directory
                    ?.let { target.approvedCommands(project, it, setOf(context), refresh = true) }
                    .orEmpty()
                    .filter { preferred == null || it == preferred }
            app.invokeLater {
                if (project.isDisposed) return@invokeLater
                if (target != project.commandTarget()) {
                    unavailable()
                    return@invokeLater
                }
                if (commands.isEmpty()) {
                    notifyOpenCodeCustomCommand(
                        project,
                        "No approved commands are available here. Review commands in Settings > Tools > OpenCode Web Panel > This Project.",
                    )
                    return@invokeLater
                }
                val dialog = OpenCodeRunCustomCommandDialog(project, commands, initialArguments)
                if (!dialog.showAndGet() || project.isDisposed) return@invokeLater
                val selected = dialog.selected() ?: return@invokeLater
                val service = OpenCodeDirectPromptService.getInstance(project)
                if (
                    target != project.commandTarget() ||
                        !service.sendCustomCommand(
                            OpenCodeCustomCommandRequest(
                                selected,
                                dialog.arguments(),
                                target,
                                file,
                            ),
                        )
                ) {
                    unavailable()
                    return@invokeLater
                }
                activateOpenCodePanel(project)
            }
        }
    }
}

internal class OpenCodeRunCustomCommandDialog(
    project: Project,
    private val commands: List<ApprovedCustomCommand>,
    initialArguments: String = "",
) : DialogWrapper(project, true) {
    private val commandCombo =
        ComboBox(commands.map { "/${it.approval.name}" }.toTypedArray()).apply {
            accessibleContext.accessibleName = "OpenCode command"
            prototypeDisplayValue = "/review-current-changes"
            ComboboxSpeedSearch.installOn(this)
        }
    private val argumentsField =
        // Leave room for multiline arguments even when a newly selected name wraps to five lines.
        JBTextArea(8, 48).apply {
            accessibleContext.accessibleName = "Arguments"
            lineWrap = true
            wrapStyleWord = true
            text = initialArguments
            caretPosition = 0
        }

    init {
        title = "Run OpenCode Custom Command"
        setOKButtonText("Run")
        init()
        setModal(true)
        initValidation()
    }

    // The test platform's HeadlessDialog ignores setModal. showAndGet checks before interception.
    override fun isModal(): Boolean = true

    fun selected(): ApprovedCustomCommand? = commands.getOrNull(commandCombo.selectedIndex)

    fun arguments(): String = argumentsField.text

    override fun createCenterPanel(): JComponent = panel {
        if (commands.size > 1) {
            row("Command:") { cell(commandCombo).resizableColumn().align(AlignX.FILL) }
        }
        // The chooser can clip the end of a nested name. Show the complete selection before Run.
        fun revision() =
            selected()
                ?.let {
                    "/${it.approval.name} · ${it.origin} · ${it.approval.fingerprint.take(12)}…"
                }
                .orEmpty()
        val summary =
            JBTextArea(revision()).apply {
                accessibleContext.accessibleName = "Approved command"
                isEditable = false
                isOpaque = false
                border = JBUI.Borders.empty()
                font = JBFont.label()
                lineWrap = true
                wrapStyleWord = true
            }
        commandCombo.addActionListener { summary.text = revision() }
        row(if (commands.size > 1) "Revision:" else "Command:") {
            cell(summary).resizableColumn().align(AlignX.FILL)
        }
        row {
                label("Arguments:").align(AlignY.TOP).component.labelFor = argumentsField
                cell(JBScrollPane(argumentsField)).resizableColumn().align(Align.FILL)
            }
            .layout(RowLayout.LABEL_ALIGNED)
            .resizableRow()
        row {
            comment(
                "OpenCode runs the registered command in the current conversation. Shell blocks can use these arguments and run without a separate permission prompt.",
                MAX_LINE_LENGTH_WORD_WRAP,
            )
        }
    }

    override fun getPreferredFocusedComponent(): JComponent =
        if (commands.size > 1) commandCombo else argumentsField

    override fun doValidate(): ValidationInfo? =
        when {
            selected() == null -> ValidationInfo("Choose a command", commandCombo)
            argumentsField.document.length > OpenCodeSessionCommand.MAX_ARGUMENT_CHARS ->
                ValidationInfo(
                    "Shorten the arguments to ${OpenCodeSessionCommand.MAX_ARGUMENT_CHARS} characters or fewer",
                    argumentsField,
                )
            else -> null
        }
}
