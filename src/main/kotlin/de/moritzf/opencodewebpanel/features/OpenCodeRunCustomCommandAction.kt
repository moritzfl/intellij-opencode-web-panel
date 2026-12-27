package de.moritzf.opencodewebpanel.features

import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.ComboboxSpeedSearch
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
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
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandShell
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.server.OpenCodeCommandSources
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.awt.KeyboardFocusManager
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

internal data class ApprovedCustomCommand(
    val approval: OpenCodeCustomCommandApproval,
    val context: String,
    val origin: OpenCodeCommandOrigin,
    val shell: OpenCodeCommandShell = OpenCodeCommandShell.NONE,
)

private fun Project.commandTarget(): OpenCodePromptTargetSnapshot? {
    if (isDisposed || !TrustedProjects.isProjectTrusted(this)) return null
    return OpenCodeDirectPromptService.getInstance(this).captureTarget()?.takeIf {
        it.connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
    }
}

/** Snapshot JCEF on the EDT. Directory resolution and command file reads stay on the worker. */
internal fun AnActionEvent.commandMenuTarget(): OpenCodePromptTargetSnapshot? {
    if (!OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals()) return null
    return promptMenuTarget()?.takeIf { it.connection.wireProtocol == OpenCodeWireProtocol.V2_CLI }
}

/** A saved sharing change can revoke a command root without replacing the live connection. */
internal fun OpenCodePromptTargetSnapshot.commandSources(
    project: Project,
    menu: OpenCodeHostPaths.Workspace? = null,
): OpenCodeCommandSources? =
    OpenCodeProjectRuntime.getInstance(project).commands.current(menu)?.takeIf {
        it.backendId == backendId && it.connection == connection
    }

/** Menus stop after the last shortcut. A failed live lookup is distinct from no approvals. */
internal fun OpenCodeCommandSources.approvedCommands(
    project: Project,
    contexts: Set<String>,
    refresh: Boolean = false,
): Sequence<ApprovedCustomCommand>? {
    val location = OpenCodeCustomCommandSource.locationKey(directory.toString()) ?: return null
    val store = OpenCodeCustomCommandApprovalStore.getInstance()
    val approved = store.approvedAt(location)
    if (approved.isEmpty()) return emptySequence()
    val catalog = OpenCodeProjectRuntime.getInstance(project).commands
    val previews =
        if (refresh) {
            catalog.refresh(this, approved.mapTo(mutableSetOf()) { it.name }) ?: return null
        } else catalog.forMenu(key)
    return approved.asSequence().mapNotNull { approval ->
        ProgressManager.checkCanceled()
        val listed = previews[approval.name] ?: return@mapNotNull null
        if (listed.fingerprint != approval.fingerprint) return@mapNotNull null
        // Changes to an IDE-only placement sidecar do not cause OpenCode registry events.
        val presentation =
            if (refresh) listed.presentation
            else menuPresentation(listed, contexts) ?: return@mapNotNull null
        if (!store.isApproved(approval)) return@mapNotNull null
        val context = contexts.firstOrNull(presentation::visibleIn) ?: return@mapNotNull null
        ApprovedCustomCommand(approval, context, listed.origin, listed.shell)
    }
}

/** Individual shortcuts confirm only their selected revision. Choosers retain the menu context. */
internal class OpenCodeRunCustomCommandAction(
    private val invocation: OpenCodeCommandInvocation? = null,
    private val preferred: ApprovedCustomCommand? = null,
) :
    DumbAwareAction(
        if (invocation != null) "All Commands…" else "Run OpenCode Custom Command…",
        "Run a command approved for this project in the current OpenCode conversation",
        AllIcons.Actions.Execute,
    ) {
    private val contexts = invocation?.contexts ?: setOf(OpenCodeCustomCommandContext.TOOLS)

    init {
        // Underscores belong to the registered command name. Never interpret them as mnemonics.
        if (preferred != null) templatePresentation.setText("/${preferred.approval.name}…", false)
    }

    override fun update(e: AnActionEvent) {
        val target = e.commandMenuTarget()
        e.presentation.isEnabledAndVisible =
            target != null &&
                if (invocation != null) {
                    target == invocation.target && invocation.offers(e, preferred)
                } else {
                    val project = e.project!!
                    e.promptMenuWorkspace(target)?.let { workspace ->
                        target
                            .commandSources(project, workspace)
                            ?.approvedCommands(project, contexts)
                            ?.any()
                    } == true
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
        if (target == null || (invocation != null && invocation.target != target)) {
            unavailable()
            return
        }
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val requested = preferred?.let { setOf(it.context) } ?: contexts
            val commands =
                target
                    .commandSources(project)
                    ?.approvedCommands(project, requested, refresh = true)
                    ?.filter { preferred == null || it == preferred }
                    ?.toList()
            app.invokeLater {
                if (project.isDisposed) return@invokeLater
                if (target != project.commandTarget()) {
                    unavailable()
                    return@invokeLater
                }
                if (commands == null) {
                    notifyOpenCodeCustomCommand(
                        project,
                        "Could not load commands for this project. Check the OpenCode connection and try again. Nothing was sent.",
                    )
                    return@invokeLater
                }
                if (commands.isEmpty()) {
                    notifyOpenCodeCustomCommand(
                        project,
                        if (preferred != null)
                            "This command is no longer available here. Check its approval in Settings > Tools > OpenCode Web Panel > This Project."
                        else
                            "No approved commands are available here. Review commands in Settings > Tools > OpenCode Web Panel > This Project.",
                    )
                    return@invokeLater
                }
                val dialog =
                    OpenCodeRunCustomCommandDialog(
                        project,
                        commands,
                        invocation?.arguments.orEmpty(),
                    )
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
                                invocation?.file,
                                shellConfirmed = dialog.shellConfirmed(),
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
    // A long command can wrap to five lines. Reserve room for the confirmation row when a
    // different command or an edit can reveal it after the dialog has been packed.
    private val argumentRows = if (commands.any { it.shell != OpenCodeCommandShell.NONE }) 12 else 8
    private val argumentsField =
        JBTextArea(argumentRows, 48).apply {
            accessibleContext.accessibleName = "Arguments"
            // Inherit the dialog's Tab and Shift+Tab navigation. Pasted tabs stay literal.
            setFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null)
            setFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null)
            lineWrap = true
            wrapStyleWord = true
            text = initialArguments
            caretPosition = 0
        }
    private val allowShell = JBCheckBox("Allow shell execution for this run")

    init {
        title = "Run OpenCode Custom Command"
        setOKButtonText("Run")
        init()
        setModal(true)
    }

    // The test platform's HeadlessDialog ignores setModal. showAndGet checks before interception.
    override fun isModal(): Boolean = true

    fun selected(): ApprovedCustomCommand? = commands.getOrNull(commandCombo.selectedIndex)

    fun arguments(): String = argumentsField.text

    fun shellConfirmed() = allowShell.isSelected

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
        row(if (commands.size > 1) "Revision:" else "Command:") {
            cell(summary).resizableColumn().align(AlignX.FILL)
        }
        row {
                label("Arguments:").align(AlignY.TOP).component.labelFor = argumentsField
                cell(JBScrollPane(argumentsField)).resizableColumn().align(Align.FILL)
            }
            .layout(RowLayout.LABEL_ALIGNED)
            .resizableRow()
        val shellRow = row {
            cell(allowShell)
                .comment(
                    "OpenCode can run shell commands without asking again. Use only arguments you trust.",
                    MAX_LINE_LENGTH_WORD_WRAP,
                )
        }
        fun updateRun() {
            val text = boundedArguments()
            val error = argumentError(text)
            val shell =
                error == null && selected()?.shell?.requiresConfirmation(text.orEmpty()) == true
            shellRow.visible(shell)
            setErrorText(error, argumentsField)
            setOKActionEnabled(selected() != null && error == null && (!shell || shellConfirmed()))
        }
        fun changed() {
            allowShell.isSelected = false
            updateRun()
        }
        commandCombo.addActionListener {
            summary.text = revision()
            changed()
        }
        argumentsField.document.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = changed()
            },
        )
        allowShell.addActionListener { updateRun() }
        updateRun()
    }

    override fun getPreferredFocusedComponent(): JComponent =
        if (commands.size > 1) commandCombo else argumentsField

    private fun boundedArguments() =
        if (argumentsField.document.length > OpenCodeSessionCommand.MAX_ARGUMENT_CHARS) null
        else arguments()

    private fun argumentError(text: String?): String? =
        when {
            text == null ->
                "Shorten the arguments to ${OpenCodeSessionCommand.MAX_ARGUMENT_CHARS} characters or fewer"
            '\u0000' in text -> "Remove null characters from the arguments"
            !OpenCodeSessionCommand.validArguments(text) ->
                "Remove the shell marker (!`) from the arguments. OpenCode can execute it before sending the prompt."
            else -> null
        }

    override fun doValidate(): ValidationInfo? {
        val command = selected() ?: return ValidationInfo("Choose a command", commandCombo)
        val text = boundedArguments()
        argumentError(text)?.let {
            return ValidationInfo(it, argumentsField)
        }
        if (!shellConfirmed() && command.shell.requiresConfirmation(text.orEmpty()))
            return ValidationInfo("Confirm shell execution for these arguments", allowShell)
        return null
    }
}
