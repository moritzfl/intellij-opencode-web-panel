package de.moritzf.opencodewebpanel.toolWindow

import com.google.gson.JsonParser
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.net.URI
import javax.swing.JComponent
import org.cef.browser.CefFrame

internal const val OPEN_CODE_ZOOM_IN_ACTION_ID = "OpenCodeWebPanel.ZoomIn"
internal const val OPEN_CODE_ZOOM_OUT_ACTION_ID = "OpenCodeWebPanel.ZoomOut"
internal const val OPEN_CODE_RESET_ZOOM_ACTION_ID = "OpenCodeWebPanel.ResetZoom"
/** Reserved in plugin.xml so the shortcut is remappable in the IDE Keymap. */
internal const val OPEN_CODE_TOGGLE_AUTO_ACCEPT_ACTION_ID =
    "OpenCodeWebPanel.ToggleAutoAcceptPermissions"

/** Older clients, global projects and drafts can change the service-wide permission default. */
internal class OpenCodeAutoAcceptSession(
    val info: OpenCodeSessionInfo,
    private val generation: Long,
) {
    fun isCurrent(connection: OpenCodeServerConnection?, pageUrl: String?): Boolean {
        if (connection == null || connection.generation != generation) return false
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(connection.browserUrl, pageUrl))
            return false
        return info.id == OpenCodeServerProtocol.sessionIdFromUrl(pageUrl) &&
            !info.projectID.isNullOrBlank() &&
            !info.directory.isNullOrBlank()
    }

    fun matchesSharedProject(connection: OpenCodeServerConnection?, pageUrl: String?): Boolean =
        connection != null &&
            isCurrent(connection, pageUrl) &&
            unavailableReason(connection) == null

    fun unavailableReason(connection: OpenCodeServerConnection): String? =
        when {
            info.projectID == "global" ->
                "OpenCode has no project-specific permission scope for this conversation."
            info.projectID != connection.projectID ->
                "This conversation belongs to a different OpenCode project."
            !OpenCodeServerProtocol.isSameFilesystemPath(
                info.directory,
                connection.locationDirectory,
            ) -> "The conversation directory differs from this panel’s OpenCode directory."
            OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)?.let {
                it >= MINIMUM
            } != true -> "Project Auto-Accept requires OpenCode 2.0.28 or later."
            else -> null
        }

    companion object {
        private val MINIMUM = requireNotNull(OpenCodeServerProtocol.parseOpenCodeVersion("2.0.28"))
    }
}

internal enum class OpenCodeCommandScope {
    PANEL,
    COMPOSER,
    SESSION,
    DRAFT,
}

internal enum class OpenCodeBrowserCommand(
    val intellijActionID: String,
    val newLayoutBindings: List<OpenCodeCommandBinding>,
    val classicBindings: List<OpenCodeCommandBinding> = newLayoutBindings,
    val scope: OpenCodeCommandScope = OpenCodeCommandScope.PANEL,
) {
    NEW_SESSION(
        "OpenCodeWebPanel.NewSession",
        // CLI 2.2 also binds mod+t to a new side-pane tab while that pane has focus; mod+n only
        // reaches `tab.new`. mod+t stays as the fallback when mod+n is not consumed.
        newLayoutBindings = listOf(OpenCodeCommandBinding("tab.new", "mod+n,mod+t")),
        classicBindings = listOf(OpenCodeCommandBinding("session.new", "mod+shift+s")),
    ),
    CLOSE_TAB(
        "OpenCodeWebPanel.CloseTab",
        newLayoutBindings = listOf(OpenCodeCommandBinding("tab.close", "mod+w")),
    ),
    TOGGLE_HOME(
        "OpenCodeWebPanel.ToggleHome",
        newLayoutBindings = listOf(OpenCodeCommandBinding("home.toggle", "mod+b")),
        classicBindings = listOf(OpenCodeCommandBinding("sidebar.toggle", "mod+b")),
    ),
    CHOOSE_MODEL(
        "OpenCodeWebPanel.ChooseModel",
        newLayoutBindings = listOf(OpenCodeCommandBinding("model.choose", "mod+'")),
        scope = OpenCodeCommandScope.COMPOSER,
    ),
    CYCLE_AGENT(
        "OpenCodeWebPanel.CycleAgent",
        newLayoutBindings = listOf(OpenCodeCommandBinding("agent.cycle", "mod+.")),
        scope = OpenCodeCommandScope.COMPOSER,
    ),
    CYCLE_AGENT_REVERSE(
        "OpenCodeWebPanel.CycleAgentReverse",
        newLayoutBindings = listOf(OpenCodeCommandBinding("agent.cycle.reverse", "shift+mod+.")),
        scope = OpenCodeCommandScope.COMPOSER,
    ),
    CYCLE_THINKING_EFFORT(
        "OpenCodeWebPanel.CycleThinkingEffort",
        newLayoutBindings = listOf(OpenCodeCommandBinding("model.variant.cycle", "shift+mod+d")),
        scope = OpenCodeCommandScope.COMPOSER,
    ),
    ATTACH_FILES(
        "OpenCodeWebPanel.AttachFiles",
        newLayoutBindings = listOf(OpenCodeCommandBinding("file.attach", "mod+u")),
        scope = OpenCodeCommandScope.COMPOSER,
    ),
    CANCEL_OR_STOP(
        "OpenCodeWebPanel.CancelOrStop",
        newLayoutBindings = listOf(OpenCodeCommandBinding(null, "escape")),
    ),
    // CLI 2.x only: OpenCode's own toggle, so the panel never keeps a second state. No classic
    // binding; 1.x answers from the JVM instead of dispatching into the page. The IDE-side default
    // is Cmd+Alt+Shift+S (plugin.xml): OpenCode's own Cmd+Shift+A is IntelliJ's Search Everywhere.
    TOGGLE_AUTO_ACCEPT(
        OPEN_CODE_TOGGLE_AUTO_ACCEPT_ACTION_ID,
        newLayoutBindings = listOf(OpenCodeCommandBinding("permissions.autoaccept", "mod+shift+a")),
        classicBindings = emptyList(),
    ),
    // CLI 2.x navigation. The page-side chord is OpenCode's own default (overridden by the user's
    // OpenCode keybind like every other command here). Each IDE-side default lives in plugin.xml
    // and was chosen to be free in IntelliJ's live keymap; only commands verified on a real
    // OpenCode 2 page are listed. tab.reopenClosed is deliberately absent: it has two owners
    // (side pane vs. tab) and did not reopen a tab when dispatched, and bottom.toggle only
    // exists once the bottom pane has content.
    TOGGLE_REVIEW_PANEL(
        "OpenCodeWebPanel.ToggleReviewPanel",
        newLayoutBindings = listOf(OpenCodeCommandBinding("review.toggle", "mod+shift+r")),
        classicBindings = emptyList(),
    ),
    JUMP_TO_MESSAGE(
        "OpenCodeWebPanel.JumpToMessage",
        newLayoutBindings = listOf(OpenCodeCommandBinding("session.jumpToMessage", "mod+alt+g")),
        classicBindings = emptyList(),
        scope = OpenCodeCommandScope.SESSION,
    ),
    SEARCH_SESSIONS(
        "OpenCodeWebPanel.SearchSessions",
        newLayoutBindings = listOf(OpenCodeCommandBinding("sessions.search", "mod+shift+f")),
        classicBindings = emptyList(),
    ),
    OPEN_FILE(
        "OpenCodeWebPanel.OpenFile",
        newLayoutBindings = listOf(OpenCodeCommandBinding("file.open", "mod+p")),
        classicBindings = emptyList(),
        scope = OpenCodeCommandScope.COMPOSER,
    ),
    OPEN_SETTINGS(
        "OpenCodeWebPanel.OpenSettings",
        newLayoutBindings = listOf(OpenCodeCommandBinding("settings.open", "mod+comma")),
        classicBindings = emptyList(),
    ),
    // User-assigned IDE shortcuts. These chords are forwarded inside the page only.
    COMMAND_PALETTE("CommandPalette", "command.palette", "mod+k,mod+shift+p"),
    FOCUS_INPUT("FocusInput", "input.focus", "ctrl+l", OpenCodeCommandScope.COMPOSER),
    FIND_IN_SESSION("FindInSession", "session.search", "mod+f", OpenCodeCommandScope.SESSION),
    TOGGLE_SHELL("ToggleShell", "prompt.mode.toggle", "mod+shift+x", OpenCodeCommandScope.COMPOSER),
    CHOOSE_MCP("ChooseMcp", "mcp.toggle", "mod+;", OpenCodeCommandScope.SESSION),
    PREVIOUS_MESSAGE(
        "PreviousMessage",
        "message.previous",
        "mod+alt+[",
        OpenCodeCommandScope.SESSION,
    ),
    NEXT_MESSAGE("NextMessage", "message.next", "mod+alt+]", OpenCodeCommandScope.SESSION),
    PREVIOUS_SESSION("PreviousSession", "session.previous", "alt+arrowup"),
    NEXT_SESSION("NextSession", "session.next", "alt+arrowdown"),
    GO_BACK("GoBack", "common.goBack", "mod+["),
    GO_FORWARD("GoForward", "common.goForward", "mod+]"),
    CLOSE_SESSION("CloseSession", "tab.closeSession", "mod+alt+w", OpenCodeCommandScope.COMPOSER),
    TOGGLE_ARCHIVE("ToggleArchive", "session.archive", "mod+shift+s", OpenCodeCommandScope.SESSION),
    SELECT_PROJECT("SelectProject", "project.select", "mod+shift+o"),
    SELECT_WORKTREE(
        "SelectWorktree",
        "session.location.select",
        "mod+alt+o",
        OpenCodeCommandScope.DRAFT,
    ),
    CYCLE_LOCATION(
        "CycleLocation",
        "session.location.cycle",
        "mod+alt+l",
        OpenCodeCommandScope.DRAFT,
    ),
    CHOOSE_BRANCH("ChooseBranch", "session.branch.choose", "mod+alt+b", OpenCodeCommandScope.DRAFT);

    constructor(
        action: String,
        commandID: String,
        chord: String,
        scope: OpenCodeCommandScope = OpenCodeCommandScope.PANEL,
    ) : this(
        "OpenCodeWebPanel.$action",
        listOf(OpenCodeCommandBinding(commandID, chord)),
        emptyList(),
        scope,
    )
}

internal data class OpenCodeCommandBinding(val commandID: String?, val defaultKeybind: String)

internal data class OpenCodeResolvedKeybinds(
    val newLayout: List<String>,
    val classic: List<String>,
)

/**
 * Installs component-local actions so OpenCode shortcuts participate in IntelliJ's Keymap without
 * stealing the same chords from editors or other tool windows.
 */
internal class OpenCodeBrowserShortcutHandler(
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    private val parentDisposable: Disposable,
    private val paste: () -> Unit,
    /**
     * Runs the panel's single Auto-Accept Permissions action. The gear toggle and this shortcut
     * share it, so both always show the same enabled state.
     */
    private val toggleAutoAccept: () -> Unit,
) {
    fun install() {
        // JBCefBrowser already installs these native edit actions on macOS. Mirror that support on
        // Windows/Linux, including each user's remapped IDE shortcuts.
        if (!SystemInfo.isMac) {
            registerEditAction(IdeActions.ACTION_CUT) { it.cut() }
            registerEditAction(IdeActions.ACTION_COPY) { it.copy() }
            registerEditAction(IdeActions.ACTION_SELECT_ALL) { it.selectAll() }
            registerEditAction(IdeActions.ACTION_UNDO) { it.undo() }
            registerEditAction(IdeActions.ACTION_REDO) { it.redo() }
        }

        // The native browser child wins over JBCefBrowser's macOS Paste action on its parent.
        // Use the live IDE keymap (including Shift+Insert/remaps), never an AWT key dispatcher.
        val pasteAction =
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = paste()
            }
        pasteAction.registerCustomShortcutSet(
            checkNotNull(ActionManager.getInstance().getAction(IdeActions.ACTION_PASTE))
                .shortcutSet,
            browser.browserComponent as? JComponent ?: browser.component,
            parentDisposable,
        )

        // Auto-accept has its own handler below, including the shared-service scope check.
        OpenCodeBrowserCommand.entries
            .filterNot { it == OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT }
            .forEach(::registerOpenCodeCommand)
        registerZoomAction(OPEN_CODE_ZOOM_IN_ACTION_ID) {
            OpenCodeZoom.apply(OpenCodeZoom::zoomedIn)
        }
        registerZoomAction(OPEN_CODE_ZOOM_OUT_ACTION_ID) {
            OpenCodeZoom.apply(OpenCodeZoom::zoomedOut)
        }
        registerZoomAction(OPEN_CODE_RESET_ZOOM_ACTION_ID) {
            OpenCodeZoom.apply { OpenCodeSettingsState.DEFAULT_UI_ZOOM_PERCENT }
        }
        registerShortcut(
            OPEN_CODE_TOGGLE_AUTO_ACCEPT_ACTION_ID,
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = toggleAutoAccept()
            },
        )
    }

    private fun registerEditAction(actionID: String, operation: (CefFrame) -> Unit) {
        registerShortcut(
            actionID,
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    operation(browser.cefBrowser.focusedFrame ?: browser.cefBrowser.mainFrame)
                }
            },
        )
    }

    private fun registerOpenCodeCommand(command: OpenCodeBrowserCommand) {
        registerShortcut(
            command.intellijActionID,
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    dispatch(browser, serverManager, command)
                }

                override fun update(e: AnActionEvent) {
                    val connection = serverManager.getConnection()
                    e.presentation.isEnabled =
                        connection != null &&
                            isCommandAvailable(
                                command,
                                connection.browserUrl,
                                browser.cefBrowser.url,
                                connection.wireProtocol,
                                connection.version,
                            )
                }

                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            },
        )
    }

    private fun registerZoomAction(actionID: String, operation: () -> Unit) {
        registerShortcut(
            actionID,
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = operation()
            },
        )
    }

    private fun registerShortcut(actionID: String, action: AnAction) {
        val source =
            checkNotNull(ActionManager.getInstance().getAction(actionID)) {
                "Missing shortcut action $actionID"
            }
        action.registerCustomShortcutSet(source.shortcutSet, browser.component, parentDisposable)
    }

    internal companion object {
        /** True if a command was sent to JCEF. OpenCode decides whether to handle it. */
        fun dispatch(
            browser: JBCefBrowser,
            serverManager: OpenCodeServerBackend,
            command: OpenCodeBrowserCommand,
            verifiedSession: OpenCodeAutoAcceptSession? = null,
        ): Boolean {
            val connection = serverManager.getConnection() ?: return false
            val serverUrl = connection.browserUrl
            val pageUrl = browser.cefBrowser.url
            if (
                !isCommandAvailable(
                    command,
                    serverUrl,
                    pageUrl,
                    connection.wireProtocol,
                    connection.version,
                )
            )
                return false
            // A delayed JCEF script must not turn a project toggle into a global toggle
            // after navigation to a draft or Home.
            val scoped =
                command == OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT && !serverManager.ownsProcess
            if (scoped && verifiedSession?.matchesSharedProject(connection, pageUrl) != true)
                return false
            val script =
                if (OpenCodeServerProtocol.isRuneWebUi(connection.version)) {
                    val bindings =
                        command.newLayoutBindings.map { binding ->
                            val commandID =
                                if (command == OpenCodeBrowserCommand.CANCEL_OR_STOP) "prompt.stop"
                                else binding.commandID
                            commandID to binding.defaultKeybind
                        }
                    OpenCodeBrowserSnippets.buildRuneShortcutDispatchScript(
                        bindings,
                        requiredPageUrl = if (scoped) pageUrl else null,
                    )
                } else {
                    val keybinds =
                        resolveOpenCodeKeybinds(
                            command,
                            OpenCodeSettingsState.getInstance()
                                .localStorageSnapshot(serverManager.backendId),
                        )
                    OpenCodeBrowserSnippets.buildShortcutDispatchScript(
                        keybinds.newLayout,
                        keybinds.classic,
                        requiredPageUrl = if (scoped) pageUrl else null,
                    ) ?: return false
                }
            browser.cefBrowser.executeJavaScript(
                script,
                OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
                0,
            )
            return true
        }

        fun resolveOpenCodeKeybinds(
            command: OpenCodeBrowserCommand,
            snapshot: String?,
        ): OpenCodeResolvedKeybinds {
            val custom = runCatching {
                val snapshotObject =
                    JsonParser.parseString(snapshot.orEmpty())
                        .takeIf { it.isJsonObject }
                        ?.asJsonObject ?: return@runCatching emptyMap()
                val settingsValue =
                    snapshotObject
                        .get("settings.v3")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString ?: return@runCatching emptyMap()
                val settings =
                    JsonParser.parseString(settingsValue).takeIf { it.isJsonObject }?.asJsonObject
                        ?: return@runCatching emptyMap()
                val keybinds =
                    settings.get("keybinds")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: return@runCatching emptyMap()
                keybinds
                    .entrySet()
                    .mapNotNull { (commandID, value) ->
                        value
                            .takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                            ?.asString
                            ?.let { commandID to it }
                    }
                    .toMap()
            }
                .getOrDefault(emptyMap())

            fun resolve(bindings: List<OpenCodeCommandBinding>): List<String> =
                bindings.mapNotNull { binding ->
                    val keybind = binding.commandID?.let(custom::get) ?: binding.defaultKeybind
                    keybind.takeUnless { it.isBlank() || it.equals("none", ignoreCase = true) }
                }

            return OpenCodeResolvedKeybinds(
                newLayout = resolve(command.newLayoutBindings),
                classic = resolve(command.classicBindings),
            )
        }

        fun isCommandAvailable(
            command: OpenCodeBrowserCommand,
            serverUrl: String?,
            pageUrl: String?,
            wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V2_CLI,
        ): Boolean = isCommandAvailable(command, serverUrl, pageUrl, wireProtocol, version = null)

        fun isCommandAvailable(
            command: OpenCodeBrowserCommand,
            serverUrl: String?,
            pageUrl: String?,
            wireProtocol: OpenCodeWireProtocol,
            version: String?,
        ): Boolean {
            if (command.classicBindings.isEmpty() && wireProtocol != OpenCodeWireProtocol.V2_CLI)
                return false
            if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, pageUrl)) return false
            // Rune's home.toggle opens session search, not the Home route handled by this action.
            if (
                OpenCodeServerProtocol.isRuneWebUi(version) &&
                    command == OpenCodeBrowserCommand.TOGGLE_HOME
            )
                return false
            if (command.scope == OpenCodeCommandScope.PANEL) return true
            val path = runCatching { URI(pageUrl.orEmpty()).path }.getOrNull() ?: return false
            val sessionID = OpenCodeServerProtocol.sessionIdFromUrl(pageUrl)
            if (OpenCodeServerProtocol.isRuneWebUi(version)) {
                // Rune's MCP dialog resolves Session, Draft, and Home directories natively.
                if (command == OpenCodeBrowserCommand.CHOOSE_MCP) return true
                return when (command.scope) {
                    OpenCodeCommandScope.PANEL -> true
                    OpenCodeCommandScope.COMPOSER ->
                        sessionID != null ||
                            path == "/new-session" ||
                            pageUrl?.contains("directory=") == true
                    OpenCodeCommandScope.SESSION -> sessionID != null
                    OpenCodeCommandScope.DRAFT ->
                        sessionID == null &&
                            (path == "/new-session" ||
                                pageUrl?.contains("directory=") == true ||
                                pageUrl?.contains("draftId=") == true)
                }
            }
            return when (command.scope) {
                OpenCodeCommandScope.PANEL -> true
                OpenCodeCommandScope.COMPOSER ->
                    path == "/new-session" || Regex("/session(?:/|$)").containsMatchIn(path)
                OpenCodeCommandScope.SESSION -> sessionID != null
                OpenCodeCommandScope.DRAFT -> path == "/new-session"
            }
        }
    }
}
