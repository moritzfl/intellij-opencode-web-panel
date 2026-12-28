package de.moritzf.opencodewebpanel.settings

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandPresentation
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandPreview
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.preview
import de.moritzf.opencodewebpanel.server.OpenCodeCommandSources
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusDot
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusLine
import de.moritzf.opencodewebpanel.ui.openCodeWrappingText
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Action
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.Timer

/** Snapshot of just the fields that determine where OpenCode looks for project commands. */
internal data class OpenCodeCommandFolder(
    val workspace: OpenCodeSettingsWorkspace?,
    val sandboxCwd: String?,
    val supported: Boolean,
    val shareHostConfig: Boolean = false,
) {
    fun resolve(): String? = runCatching {
        val root = workspace?.takeIf { it.isCurrent() }?.root ?: return null
        OpenCodeHostPaths.workingDirectory(root, sandboxCwd)?.toString()
    }
        .getOrNull()
}

private val placements =
    mapOf(
        OpenCodeCustomCommandContext.TOOLS to "Tools",
        OpenCodeCustomCommandContext.EDITOR to "Editor",
        OpenCodeCustomCommandContext.EDITOR_MARKDOWN to "Markdown editor",
        OpenCodeCustomCommandContext.VCS_HISTORY to "VCS Log",
    )

private fun OpenCodeCustomCommandPresentation.menus(): String =
    placements
        .filterKeys { context ->
            visibleIn(context) &&
                (context != OpenCodeCustomCommandContext.EDITOR_MARKDOWN ||
                    !visibleIn(OpenCodeCustomCommandContext.EDITOR))
        }
        .values
        .joinToString()

/** Only the explicit review dialog receives source text. The settings page keeps hashes. */
internal class OpenCodeCustomCommandSettings(
    private val project: Project,
    private val currentFolder: () -> OpenCodeCommandFolder,
) {
    private val store
        get() = OpenCodeCustomCommandApprovalStore.getInstance()

    private val catalog
        get() = OpenCodeProjectRuntime.getInstance(project).commands

    private fun OpenCodeCommandFolder.connected(directory: String): OpenCodeCommandSources? =
        catalog.current()?.takeIf {
            workspace?.isCurrent() == true &&
                it.directory.toString() == directory &&
                ((sandboxCwd == null && it.sandboxWorkspace == null) ||
                    (sandboxCwd != null &&
                        it.sandboxWorkspace != null &&
                        it.sandboxWorkspace == workspace.root &&
                        (shareHostConfig || it.globalConfig == null)))
        }

    private enum class Discovery {
        OFFLINE,
        OFFLINE_FAILED,
        CONNECTED,
        UNSUPPORTED,
        FAILED,
    }

    @Volatile private var generation = 0L
    private var folder: OpenCodeCommandFolder? = null
    private var locationKey: String? = null
    private var connectedKey: OpenCodeCommandSources.Key? = null
    private var observedKey: OpenCodeCommandSources.Key? = null
    private var discovery = Discovery.OFFLINE
    private var refreshTimer: Timer? = null
    private var refreshPending = false
    private var previews = emptyMap<String, OpenCodeCustomCommandPreview>()
    private var existing = emptyMap<String, OpenCodeCustomCommandApproval>()
    private val changes = mutableMapOf<String, OpenCodeCustomCommandApproval?>()
    val status = OpenCodeStatusLine()

    /** Every discovered or approved command with its approval state; double-click reviews it. */
    val names =
        JBList<String>().apply {
            accessibleContext.accessibleName = "OpenCode command"
            visibleRowCount = 6
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = CommandNameRenderer()
            ListSpeedSearch.installOn(this) { it }
            addListSelectionListener { if (!it.valueIsAdjusting) render() }
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (e.clickCount == 2) reviewSelected()
                    }
                },
            )
        }

    // Disabling Review during a read must not move Revoke under the pointer. Only render()
    // and reload() decide whether there is a command to review.
    val review = JButton("Review…").apply { addActionListener { reviewSelected() } }
    val revoke =
        JButton("Revoke Approval").apply {
            addActionListener {
                val name = selectedName ?: return@addActionListener
                change(name, if (name in changes) existing[name] else null)
            }
        }
    val refresh = ActionLink("Refresh") { reload() }.apply { autoHideOnDisable = false }

    /** One cell for both buttons: a DSL row overflows when a button's minimum beats its cell. */
    val commandActions: JComponent =
        javax.swing.JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply {
            isOpaque = false
            add(review)
            add(revoke)
        }
    private val selectedName
        get() = names.selectedValue?.removePrefix("/")

    private inner class CommandNameRenderer : ColoredListCellRenderer<String>() {
        override fun customizeCellRenderer(
            list: JList<out String>,
            value: String,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            val name = value.removePrefix("/")
            append(value)
            val preview = previews[name]
            val granted = approval(name)
            val state =
                when {
                    name in changes && granted == null -> "Revocation pending"
                    name in changes -> "Approval pending"
                    preview == null -> "Unavailable for IDE menus"
                    granted == null -> "Not approved"
                    granted.fingerprint != preview.fingerprint -> "Changed since approval"
                    else -> "Approved"
                }
            append("  $state", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }

    val isModified
        get() = changes.isNotEmpty()

    fun reset() {
        changes.clear()
        reload()
    }

    fun dispose() {
        generation++
        refreshTimer?.stop()
        refreshTimer = null
        refreshPending = false
        observedKey = null
        connectedKey = null
        folder = null
        changes.clear()
    }

    fun updateFolder() {
        val next = currentFolder()
        val previous = folder
        if (previous == next) return
        // An equivalent spelling still needs its own freshness checks, but the reviews belong
        // to the same physical folder. Refresh revalidates the source and connection as usual.
        if (
            next.workspace != null &&
                previous?.workspace?.root == next.workspace.root &&
                previous.copy(workspace = next.workspace) == next
        )
            return reload()
        val warning =
            if (isModified) "The working directory or runtime changed. Review approvals again."
            else null
        changes.clear()
        reload(warning)
    }

    fun serverChanged(event: OpenCodeGlobalEvent? = null, backendId: String? = event?.backendId) {
        if (event != null && !event.changesCommands) return
        ApplicationManager.getApplication()
            .invokeLater(
                {
                    if (project.isDisposed || folder == null) return@invokeLater
                    if (backendId != null && backendId != observedKey?.backendId) return@invokeLater
                    if (event != null && event.directory != observedKey?.directory)
                        return@invokeLater
                    scheduleRefresh()
                },
                ModalityState.any(),
            )
    }

    private fun deferRefresh(): Boolean {
        if (review.isEnabled && !isModified) return false
        refreshPending = true
        return true
    }

    private fun scheduleRefresh(delay: Int = 250, warning: String? = null, attempt: Int = 0) {
        refreshTimer?.stop()
        refreshTimer =
            Timer(delay) { event ->
                    if (refreshTimer !== event.source || folder == null || project.isDisposed)
                        return@Timer
                    if (!deferRefresh()) reload(warning, attempt, automatic = true)
                }
                .apply {
                    isRepeats = false
                    start()
                }
    }

    private fun resumeRefresh() {
        if (refreshPending && !isModified && review.isEnabled) scheduleRefresh()
    }

    private fun reload(warning: String? = null, attempt: Int = 0, automatic: Boolean = false) {
        refreshTimer?.stop()
        refreshTimer = null
        refreshPending = false
        val target = currentFolder()
        val revision = ++generation
        // Keep keyboard focus, selection and revocation available while an event refreshes the
        // list.
        val keepList =
            automatic &&
                names.isVisible &&
                folder == target &&
                TrustedProjects.isProjectTrusted(project)
        folder = target
        if (!keepList) {
            observedKey = null
            names.isVisible = false
            review.isVisible = false
            revoke.isVisible = false
            review.isEnabled = true
            refresh.isEnabled = false
            status.show(OpenCodeStatusDot.INACTIVE, "Checking OpenCode commands…")
        }
        if (!TrustedProjects.isProjectTrusted(project)) {
            changes.clear()
            refresh.isEnabled = true
            status.show(OpenCodeStatusDot.INACTIVE, "Trust this project to review custom commands.")
            return
        }
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            if (revision != generation || project.isDisposed) return@executeOnPooledThread
            val directory = target.resolve()
            val key = directory?.let(OpenCodeCustomCommandSource::locationKey)
            val approved = key?.let(store::approvedAt).orEmpty().associateBy { it.name }
            val live =
                if (target.supported && directory != null && key != null)
                    target.connected(directory)
                else null
            // Listen while reading too: an update may race the first response.
            val liveKey = live?.key
            app.invokeLater(
                { if (generation == revision) observedKey = liveKey },
                ModalityState.any(),
            )
            val offline = live == null && catalog.isOffline()
            val listed =
                when {
                    !target.supported || directory == null || key == null -> emptyMap()
                    offline ->
                        OpenCodeCustomCommandSource.discover(directory) {
                                revision == generation && !project.isDisposed
                            }
                            ?.associateBy { it.name }
                    live == null -> null
                    live.connection.wireProtocol != OpenCodeWireProtocol.V2_CLI -> emptyMap()
                    else -> catalog.refresh(live) { revision == generation }
                }
            val found = listed.orEmpty().filterValues { it.presentation.menus().isNotEmpty() }
            val mode =
                when {
                    listed == null && offline -> Discovery.OFFLINE_FAILED
                    listed == null -> Discovery.FAILED
                    live == null -> Discovery.OFFLINE
                    live.connection.wireProtocol != OpenCodeWireProtocol.V2_CLI ->
                        Discovery.UNSUPPORTED
                    else -> Discovery.CONNECTED
                }
            app.invokeLater(
                {
                    if (revision != generation || project.isDisposed) return@invokeLater
                    if (target != currentFolder() || !TrustedProjects.isProjectTrusted(project)) {
                        reset()
                        return@invokeLater
                    }
                    // The chooser or modal review can open while the HTTP request is in flight.
                    if (keepList && deferRefresh()) return@invokeLater
                    // Early 2.x can first return no names, then just built-ins. Newer clients
                    // also notify us through command.updated. Never reload the Location.
                    if (
                        mode == Discovery.CONNECTED &&
                            (found.isEmpty() || approved.keys.any { it !in found }) &&
                            attempt < 3 &&
                            !isModified
                    ) {
                        scheduleRefresh(250 shl attempt, warning, attempt + 1)
                        // Keep revocation available even while an approved registration is missing.
                        if (found.isEmpty() && approved.isEmpty()) return@invokeLater
                    }
                    refresh.isEnabled = true
                    val stale =
                        changes.entries.removeIf { (name, approval) ->
                            locationKey != key ||
                                (approval != null &&
                                    (connectedKey != liveKey || found[name] != previews[name]))
                        }
                    discovery = mode
                    connectedKey = liveKey
                    previews = found
                    existing = approved
                    locationKey = key
                    val items = (found.keys + approved.keys).sorted().map { "/$it" }
                    val current = (0 until names.model.size).map { names.model.getElementAt(it) }
                    if (current != items) {
                        val previous = names.selectedValue
                        names.model =
                            DefaultListModel<String>().apply { items.forEach(::addElement) }
                        val index =
                            items.indexOf(previous).takeIf { it >= 0 }
                                ?: if (items.isNotEmpty()) 0 else -1
                        if (index >= 0) names.setSelectedIndex(index)
                    }
                    render(
                        when {
                            warning != null || !stale -> warning
                            listed == null -> "Review pending approvals again."
                            else -> "A command changed. Review it again."
                        },
                    )
                },
                ModalityState.any(),
            )
        }
    }

    private fun approval(name: String) = if (name in changes) changes[name] else existing[name]

    private fun change(name: String, value: OpenCodeCustomCommandApproval?) {
        if (folder != currentFolder()) return reset()
        if (value == existing[name]) changes.remove(name) else changes[name] = value
        render()
        resumeRefresh()
    }

    private fun render(warning: String? = null) {
        val name = selectedName
        val preview = previews[name]
        val granted = name?.let(::approval)
        names.isVisible = names.model.size > 0
        review.isVisible = preview != null
        revoke.isVisible = granted != null || name in changes
        revoke.text =
            when {
                name !in changes -> "Revoke Approval"
                granted == null -> "Undo Revocation"
                else -> "Undo Approval"
            }
        val count = previews.values.count { approval(it.name)?.fingerprint == it.fingerprint }
        val state =
            when {
                name in changes && granted == null -> "Revocation pending"
                name in changes -> "Approval pending"
                preview == null -> "Unavailable for IDE menus"
                granted == null -> "Not approved"
                granted.fingerprint != preview.fingerprint -> "Changed since approval"
                else -> "Approved"
            }
        val details =
            listOfNotNull(
                    name?.let { "/$it · $state" },
                    preview?.let {
                        "${it.origin} · ${it.fingerprint.take(12)}… · ${it.presentation.menus()}"
                    },
                    if (discovery == Discovery.OFFLINE && preview != null)
                        "Offline · Project Markdown only"
                    else null,
                )
                .joinToString(" · ")
        val summary =
            when {
                locationKey == null -> "Choose an existing OpenCode working directory."
                folder?.supported == false ->
                    "Select OpenCode 2.x to use IDE commands in the sandbox."
                discovery == Discovery.UNSUPPORTED -> "IDE commands require OpenCode 2.x."
                discovery == Discovery.FAILED ->
                    "Could not load commands from OpenCode. Check the connection and refresh."
                discovery == Discovery.OFFLINE_FAILED ->
                    "Could not scan project commands. Check the command folders or connect to OpenCode 2.x."
                previews.isEmpty() && discovery == Discovery.OFFLINE ->
                    "No commands available for offline review. Connect to OpenCode 2.x to check project and global commands."
                previews.isEmpty() ->
                    "No reviewable commands. Add a project or global command and refresh."
                else -> "$count of ${previews.size} approved for IDE menus"
            }
        status.show(
            when {
                warning != null ||
                    discovery == Discovery.FAILED ||
                    discovery == Discovery.OFFLINE_FAILED -> OpenCodeStatusDot.ATTENTION
                count == 0 -> OpenCodeStatusDot.INACTIVE
                else -> OpenCodeStatusDot.OK
            },
            if (warning == null) summary else "$warning $summary",
            details,
        )
        // Row states depend on previews, existing approvals and pending changes.
        names.repaint()
    }

    private fun reviewSelected() {
        val name = selectedName ?: return
        val preview = previews[name] ?: return
        val key = locationKey ?: return
        val target = folder ?: return
        val revision = generation
        val expected = connectedKey
        if (target != currentFolder() || !TrustedProjects.isProjectTrusted(project)) return reset()
        review.isEnabled = false
        val app = ApplicationManager.getApplication()
        val modality = ModalityState.stateForComponent(review)
        app.executeOnPooledThread {
            val source =
                target
                    .resolve()
                    ?.takeIf { OpenCodeCustomCommandSource.locationKey(it) == key }
                    ?.let { directory ->
                        val live = target.connected(directory)
                        when {
                            live?.key != expected -> null
                            live == null && !catalog.isOffline() -> null
                            live == null -> OpenCodeCustomCommandSource.read(directory, name)
                            else ->
                                live
                                    .read(name) {
                                        revision == generation &&
                                            target.connected(directory) == live
                                    }
                                    ?.takeIf { target.connected(directory) == live }
                        }
                    }
            app.invokeLater(
                {
                    if (project.isDisposed || revision != generation) return@invokeLater
                    try {
                        if (selectedName != name || currentFolder() != target) return@invokeLater
                        if (!TrustedProjects.isProjectTrusted(project)) return@invokeLater reset()
                        if (source == null) {
                            reload("Could not verify the command. Review it again.")
                            return@invokeLater
                        }
                        if (source.preview() != preview) {
                            reload("The command changed. Review the refreshed revision.")
                            return@invokeLater
                        }
                        val selected = OpenCodeCustomCommandApproval(key, name, source.fingerprint)
                        val approved = approval(name) == selected
                        val dialog = OpenCodeCommandReviewDialog(project, source, approved)
                        dialog.show()
                        if (
                            dialog.isOK &&
                                !approved &&
                                revision == generation &&
                                !project.isDisposed
                        )
                            change(name, selected)
                    } finally {
                        review.isEnabled = true
                        resumeRefresh()
                    }
                },
                modality,
            )
        }
    }

    /** Captures only reviewed revisions. A newly discovered command can never join this Apply. */
    fun prepare(): () -> Unit {
        if (!isModified) return {}
        val target = checkNotNull(folder)
        val key =
            locationKey?.takeIf { refresh.isEnabled }
                ?: throw ConfigurationException("Wait for the OpenCode commands to load.")
        val revision = generation
        val pending = changes.toMap()
        val reviewed = previews
        val expected = connectedKey
        val approvals = pending.filterValues { it != null }.keys
        var valid = false
        val completed =
            ProgressManager.getInstance()
                .runProcessWithProgressSynchronously(
                    Runnable {
                        val directory = target.resolve() ?: return@Runnable
                        if (OpenCodeCustomCommandSource.locationKey(directory) != key)
                            return@Runnable
                        if (approvals.isEmpty()) {
                            valid = true
                            return@Runnable
                        }
                        val live = target.connected(directory)
                        if (live?.key != expected) return@Runnable
                        if (live == null && !catalog.isOffline()) return@Runnable
                        val current =
                            if (live != null)
                                live.discover(approvals) {
                                    ProgressManager.checkCanceled()
                                    revision == generation && target.connected(directory) == live
                                } ?: return@Runnable
                            else
                                approvals.associateWith {
                                    ProgressManager.checkCanceled()
                                    OpenCodeCustomCommandSource.read(directory, it)?.preview()
                                }
                        valid =
                            target.connected(directory) == live &&
                                (live != null || catalog.isOffline()) &&
                                pending.all { (name, approval) ->
                                    ProgressManager.checkCanceled()
                                    approval == null ||
                                        (approval.locationKey == key &&
                                            reviewed[name]?.fingerprint == approval.fingerprint &&
                                            current[name] == reviewed[name])
                                }
                    },
                    "Checking OpenCode commands",
                    true,
                    project,
                )
        if (!completed) throw ConfigurationException("Command approval was cancelled.")
        if (
            !valid ||
                revision != generation ||
                target != currentFolder() ||
                !TrustedProjects.isProjectTrusted(project)
        ) {
            // Reconcile against fresh previews just like Refresh. One stale revision must not
            // discard pending revocations or unrelated reviews for this same working directory.
            if (target == currentFolder()) reload() else reset()
            throw ConfigurationException(
                "Could not verify the project and command revisions. Refresh the list and review the commands again.",
            )
        }
        return {
            for ((name, approval) in pending) {
                if (approval == null) store.revoke(key, name) else store.approve(approval)
            }
            if (expected != null) catalog.warm()
            reset()
        }
    }
}

internal class OpenCodeCommandReviewDialog(
    project: Project,
    command: OpenCodeCustomCommand,
    private val approved: Boolean,
) : DialogWrapper(project, true) {
    private val path =
        openCodeWrappingText("/${command.name} · ${command.origin}\n${command.sourcePath}")
    private val revision = "${command.fingerprint.take(12)}… · ${command.presentation.menus()}"
    private val source =
        JBTextArea(command.source, 14, 58).apply {
            accessibleContext.accessibleName = "OpenCode command definition"
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
            lineWrap = true
            caretPosition = 0
        }

    init {
        title = "Review OpenCode Command"
        setOKButtonText(if (approved) "Close" else "Approve Revision")
        init()
    }

    override fun createActions(): Array<Action> =
        if (approved) arrayOf(okAction) else super.createActions()

    override fun createCenterPanel(): JComponent = panel {
        row { cell(path).resizableColumn().align(AlignX.FILL) }
        row { label(revision) }
        row { cell(JBScrollPane(source)).resizableColumn().align(Align.FILL) }.resizableRow()
        row {
            comment(
                "Approval applies to this revision in this project. OpenCode runs commands by name. Shell blocks can run without a separate permission prompt.",
                MAX_LINE_LENGTH_WORD_WRAP,
            )
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = source
}
