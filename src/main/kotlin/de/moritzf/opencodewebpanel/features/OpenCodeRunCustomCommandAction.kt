package de.moritzf.opencodewebpanel.features

import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import java.io.File
import javax.swing.JComboBox
import javax.swing.JComponent

internal data class ApprovedCustomCommand(
    val name: String,
    val fingerprint: String,
    val approval: OpenCodeCustomCommandApproval,
)

/** Runs only a command revision explicitly approved in this project's settings. */
internal class OpenCodeRunCustomCommandAction(
    private val commandContext: String = OpenCodeCustomCommandContext.TOOLS,
    private val preferredCommand: String? = null,
    private val initialArguments: String = "",
) :
    DumbAwareAction(
        preferredCommand?.let { "OpenCode: /$it" } ?: "Run OpenCode Custom Command…",
        "Run an approved project command in the current OpenCode conversation",
        AllIcons.Actions.Execute,
    ) {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (!TrustedProjects.isProjectTrusted(project)) {
            notifyOpenCodeCustomCommand(
                project,
                "Custom commands require a trusted IDE project. Nothing was sent.",
            )
            return
        }
        val directory = openCodeProjectDirectory(project)
        if (directory.isNullOrBlank()) {
            notifyOpenCodeCustomCommand(
                project,
                "Configure this project's OpenCode directory before running a custom command. Nothing was sent.",
            )
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            val store = OpenCodeCustomCommandApprovalStore.getInstance()
            val commands =
                OpenCodeCustomCommandSource.discover(directory).mapNotNull { command ->
                    if (!command.presentation.visibleIn(commandContext)) return@mapNotNull null
                    command.approval(directory)?.takeIf(store::isApproved)?.let { approval ->
                        ApprovedCustomCommand(command.name, command.fingerprint, approval)
                    }
                }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (preferredCommand != null && commands.none { it.name == preferredCommand }) {
                    notifyOpenCodeCustomCommand(
                        project,
                        "/$preferredCommand is no longer approved or available in this IDE context. Nothing was sent.",
                    )
                    return@invokeLater
                }
                if (commands.isEmpty()) {
                    notifyOpenCodeCustomCommand(
                        project,
                        "No approved project commands are available. Review and approve commands in Settings > Tools > OpenCode Web Panel > This Project.",
                    )
                    return@invokeLater
                }
                val dialog =
                    OpenCodeRunCustomCommandDialog(
                        project,
                        commands,
                        preferredCommand,
                        initialArguments,
                    )
                if (!dialog.showAndGet()) return@invokeLater
                val selected = dialog.selected() ?: return@invokeLater
                val service = OpenCodeDirectPromptService.getInstance(project)
                val target = service.captureTarget()
                if (target == null) {
                    notifyOpenCodeCustomCommand(
                        project,
                        "The current conversation is unavailable or changed. Open this project's conversation and try again. Nothing was sent.",
                    )
                    return@invokeLater
                }
                val accepted =
                    service.sendCustomCommand(
                        OpenCodeCustomCommandRequest(
                            selected.name,
                            dialog.arguments(),
                            selected.approval,
                            target,
                        ),
                    )
                activateOpenCodePanel(project)
                if (!accepted) {
                    notifyOpenCodeCustomCommand(
                        project,
                        "The OpenCode panel is unavailable or was replaced. No command was sent.",
                    )
                }
            }
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            e.project?.let(TrustedProjects::isProjectTrusted) == true &&
                OpenCodeDirectPromptService.getInstance(e.project!!).captureTarget() != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}

internal class OpenCodeContextCustomCommandActionGroup :
    ActionGroup("OpenCode Custom Commands", true) {
    override fun getChildren(e: AnActionEvent?): Array<AnAction> {
        val project = e?.project ?: return emptyArray()
        if (!TrustedProjects.isProjectTrusted(project)) return emptyArray()
        val directory = openCodeProjectDirectory(project) ?: return emptyArray()
        val invocation = invocation(e, directory) ?: return emptyArray()
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        val commands =
            OpenCodeCustomCommandSource.discover(directory).filter { command ->
                invocation.contexts.any(command.presentation::visibleIn) &&
                    command.approval(directory)?.let(store::isApproved) == true
            }
        return commands
            .map { command ->
                val matchedContext = invocation.contexts.first(command.presentation::visibleIn)
                OpenCodeRunCustomCommandAction(
                    matchedContext,
                    command.name,
                    invocation.arguments,
                )
            }
            .toTypedArray()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private data class ContextInvocation(val contexts: Set<String>, val arguments: String)

    private fun invocation(e: AnActionEvent, directory: String): ContextInvocation? {
        vcsCommitArguments(e)?.let {
            return ContextInvocation(setOf(OpenCodeCustomCommandContext.VCS_HISTORY), it)
        }
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return null
        val contexts =
            linkedSetOf(OpenCodeCustomCommandContext.EDITOR).apply {
                if (
                    file.extension.equals("md", ignoreCase = true) ||
                        file.extension.equals("markdown", ignoreCase = true)
                ) {
                    add(OpenCodeCustomCommandContext.EDITOR_MARKDOWN)
                }
            }
        val selectedText = e.getData(CommonDataKeys.EDITOR)?.selectionModel?.selectedText
        val fileReference =
            file
                .takeIf { it.isInLocalFileSystem }
                ?.let { File(it.path) }
                ?.let { OpenCodeServerProtocol.localFileDropText(it, directory) }
                .orEmpty()
        return ContextInvocation(
            contexts,
            selectedText?.takeIf(String::isNotBlank) ?: fileReference,
        )
    }

    /** VCS log APIs are module-fragile across IDE release trains; use only structural data. */
    @Suppress("UNCHECKED_CAST")
    private fun vcsCommitArguments(e: AnActionEvent): String? = runCatching {
        val keys = Class.forName("com.intellij.vcs.log.VcsLogDataKeys")
        val key = keys.getField("VCS_LOG_COMMIT_SELECTION").get(null) as DataKey<Any>
        val selection = e.dataContext.getData(key) ?: return@runCatching null
        vcsCustomCommandArguments(selection)
    }
        .getOrNull()
}

internal fun vcsCustomCommandArguments(selection: Any): String? = runCatching {
    val commits =
        selection.javaClass.getMethod("getCommits").invoke(selection) as? Iterable<*>
            ?: return@runCatching null
    commits
        .mapNotNull { commit ->
            val hash =
                commit?.javaClass?.getMethod("getHash")?.invoke(commit) ?: return@mapNotNull null
            hash.javaClass.getMethod("asString").invoke(hash) as? String
        }
        .takeIf { it.isNotEmpty() }
        ?.joinToString(" ")
}
    .getOrNull()

internal class OpenCodeRunCustomCommandDialog(
    project: Project,
    commands: List<ApprovedCustomCommand>,
    preferredCommand: String? = null,
    initialArguments: String = "",
) : DialogWrapper(project, true) {
    private val commandCombo =
        JComboBox(
            commands.map { "${it.name} · ${it.fingerprint.take(12)}…" }.toTypedArray(),
        )
    private val argumentsField = JBTextField()
    private val commands = commands.toList()

    init {
        title = "Run OpenCode Custom Command"
        setOKButtonText("Run")
        commandCombo.selectedIndex =
            preferredCommand
                ?.let { name -> commands.indexOfFirst { it.name == name } }
                ?.takeIf { it >= 0 } ?: 0
        argumentsField.text = initialArguments
        init()
        setModal(true)
    }

    override fun isModal(): Boolean = true

    fun selected(): ApprovedCustomCommand? = commands.getOrNull(commandCombo.selectedIndex)

    fun arguments(): String = argumentsField.text

    internal fun selectCommand(index: Int) {
        commandCombo.selectedIndex = index
    }

    internal fun setArguments(text: String) {
        argumentsField.text = text
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Command:") { cell(commandCombo).align(Align.FILL) }
        row("Arguments:") { cell(argumentsField).align(Align.FILL) }
        row {
            comment(
                "The selected command runs in the current OpenCode conversation. OpenCode resolves the registered command for this exact Location.",
            )
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = argumentsField

    override fun doValidate(): ValidationInfo? =
        when {
            selected() == null -> ValidationInfo("Choose a command", commandCombo)
            argumentsField.text.length > OpenCodeSessionCommand.MAX_ARGUMENT_CHARS ->
                ValidationInfo(
                    "Arguments exceed ${OpenCodeSessionCommand.MAX_ARGUMENT_CHARS} characters",
                    argumentsField,
                )
            else -> null
        }
}
