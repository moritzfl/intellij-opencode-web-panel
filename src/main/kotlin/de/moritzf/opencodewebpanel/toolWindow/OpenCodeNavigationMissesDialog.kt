package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.ide.BrowserUtil
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.CollectionListModel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationMiss
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationMissLog
import java.awt.Component
import java.awt.event.ActionEvent
import java.io.IOException
import javax.swing.Action
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListSelectionModel

internal class OpenCodeNavigationMissesAction :
    DumbAwareAction(
        "Navigation Misses…",
        "Review and optionally analyze local navigation misses",
        null,
    ) {
    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible =
            project != null &&
                (OpenCodeSettingsState.getInstance().logNavigationMisses ||
                    OpenCodeNavigationMissLog.getInstance(project).hasLogFile())
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val log = OpenCodeNavigationMissLog.getInstance(project)
        val entries =
            withLogProgress(project, "Reading Navigation Log", log::snapshot)?.getOrElse {
                Messages.showErrorDialog(
                    project,
                    "Could not read the navigation log.\n${log.file}",
                    "Navigation Misses",
                )
                return
            } ?: return
        val content = project.getServiceIfCreated(OpenCodePanelController::class.java)?.content()
        OpenCodeNavigationMissesDialog(project, log, entries, content).show()
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

private class OpenCodeNavigationMissesDialog(
    private val project: Project,
    private val log: OpenCodeNavigationMissLog,
    entries: List<OpenCodeNavigationMiss>,
    private val content: OpenCodeWebToolWindowContent?,
) : DialogWrapper(project) {
    private val model = CollectionListModel(entries.toMutableList())
    private val analysisHint = JBLabel()
    private val misses =
        JBList(model).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            visibleRowCount = 5
            emptyText.text = "No navigation misses recorded"
            accessibleContext.accessibleName = "Saved navigation misses"
            cellRenderer =
                object : DefaultListCellRenderer() {
                    override fun getListCellRendererComponent(
                        list: JList<*>,
                        value: Any?,
                        index: Int,
                        selected: Boolean,
                        focused: Boolean,
                    ): Component {
                        val miss = value as? OpenCodeNavigationMiss
                        val text = miss?.let {
                            val reference = it.reference
                            "${it.kind.label}: ${if (reference.length > 100) reference.take(99) + "…" else reference}"
                        }
                        return super.getListCellRendererComponent(
                            list,
                            text,
                            index,
                            selected,
                            focused,
                        )
                    }
                }
        }
    private val details =
        JBTextArea(8, 55).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            border = JBUI.Borders.empty(4)
            accessibleContext.accessibleName = "Selected navigation miss details"
        }
    private val clearAction =
        object : DialogWrapperAction("Clear Log") {
            override fun doAction(e: ActionEvent?) {
                withLogProgress(project, "Clearing Navigation Log", log::clear)?.getOrElse {
                    repositoryStatus.text = "Could not delete the navigation log file."
                    return
                } ?: return
                model.removeAll()
                updateSelection()
            }
        }
    private val contactAction =
        object : DialogWrapperAction("Private Email Contact") {
            override fun doAction(e: ActionEvent?) {
                BrowserUtil.browse("https://www.moritzf.de/contact")
            }
        }
    private val publicIssueAction =
        object : DialogWrapperAction("Open Public GitHub Issue") {
            override fun doAction(e: ActionEvent?) {
                BrowserUtil.browse(
                    "https://github.com/moritzfl/intellij-opencode-web-panel/issues/new",
                )
            }
        }
    private val repositoryStatus = JBLabel()
    private val repositoryAction =
        object : DialogWrapperAction("Add Public Project Repository") {
            override fun doAction(e: ActionEvent?) {
                val miss = selectedMiss ?: return
                if (!TrustedProjects.isProjectTrusted(project)) {
                    repositoryStatus.text =
                        "Checking the Git repository requires a trusted project."
                    return
                }
                val checked =
                    withLogProgress(project, "Checking Project Repository") {
                        miss.verifyPublicRepository()?.let { log.attachPublicRepository(miss, it) }
                    } ?: return
                val updated = checked.getOrElse {
                    repositoryStatus.text = "Could not update the navigation log file."
                    return
                }
                if (updated == null) {
                    repositoryStatus.text = "No public repository could be verified for this miss."
                    return
                }
                val row = model.items.indexOf(miss)
                if (row >= 0) {
                    model.setElementAt(updated, row)
                    updateSelection()
                }
            }
        }
    private val addRepositoryButton = JButton(repositoryAction)
    private val selectedMiss: OpenCodeNavigationMiss?
        get() = misses.selectedValue

    init {
        title = "OpenCode Navigation Misses"
        isModal = true
        setOKButtonText("Run Analysis")
        setCancelButtonText("Close")
        init()
        misses.addListSelectionListener { updateSelection() }
        if (!model.isEmpty) misses.selectedIndex = 0
        updateSelection()
    }

    override fun getPreferredFocusedComponent(): JComponent = misses

    override fun doOKAction() {
        val miss = selectedMiss ?: return
        // The panel may have disconnected or been replaced while the log was open.
        updateSelection()
        if (!okAction.isEnabled || content == null) return
        super.doOKAction()
        if (isOK) content.analyzeNavigationMiss(miss)
    }

    override fun createActions(): Array<Action> = arrayOf(clearAction, okAction, cancelAction)

    override fun createLeftSideActions(): Array<Action> = arrayOf(contactAction, publicIssueAction)

    override fun createCenterPanel(): JComponent = panel {
        row { cell(analysisHint) }
        row { cell(JBScrollPane(misses)).align(AlignX.FILL) }
        row { cell(JBScrollPane(details)).align(AlignX.FILL) }
        row {
            cell(addRepositoryButton)
                .comment(
                    "Optional: include the project’s public Git repository so the maintainer can check it out " +
                        "and try to reproduce the miss. This checks the project’s Git origin on GitHub.com or GitLab.com " +
                        "and adds the link only if it is public.",
                )
        }
        row { cell(repositoryStatus) }
        row {
            comment(
                "Run Analysis sends this entry to your configured model, including the project repository " +
                    "if added. It shortens your home directory to ~ in the two project paths. OpenCode saves " +
                    "the conversation, and search results may include matching source lines.",
            )
        }
        row {
            comment(
                "Review the report before emailing it privately or pasting it into a public GitHub issue.",
            )
        }
    }

    private fun updateSelection() {
        val miss = selectedMiss
        val trusted = TrustedProjects.isProjectTrusted(project)
        details.text = miss?.details().orEmpty()
        details.caretPosition = 0
        val reason =
            when {
                model.isEmpty && !OpenCodeSettingsState.getInstance().logNavigationMisses ->
                    "To record new entries, enable Log navigation misses locally under Server → Logs."
                model.isEmpty ->
                    "File links and code references that fail to open will appear here."
                miss == null -> "Select a saved entry to see its details."
                !trusted -> "Analysis and repository checks require a trusted project."
                miss.openCodeDirectory == null -> "This entry has no OpenCode working directory."
                content == null -> "Open the OpenCode panel before running an analysis."
                else -> content.navigationAnalysisUnavailableReason(miss.openCodeDirectory)
            }
        analysisHint.text =
            reason ?: "Run Analysis opens the selected entry in a new OpenCode conversation."
        misses.accessibleContext.accessibleDescription = analysisHint.text
        repositoryStatus.text =
            if (miss?.publicRepositoryUrl != null) "Public project repository added to this entry."
            else ""
        repositoryAction.isEnabled =
            trusted && miss?.openCodeDirectory != null && miss.publicRepositoryUrl == null
        setOKActionEnabled(reason == null)
        clearAction.isEnabled = !model.isEmpty
    }
}

private fun <T> withLogProgress(project: Project, title: String, work: () -> T): Result<T>? {
    var result: Result<T>? = null
    val completed =
        try {
            ProgressManager.getInstance()
                .runProcessWithProgressSynchronously(
                    {
                        result =
                            try {
                                Result.success(work())
                            } catch (error: IOException) {
                                Result.failure(error)
                            }
                    },
                    title,
                    true,
                    project,
                )
        } catch (_: ProcessCanceledException) {
            false
        }
    return if (completed) result else null
}
