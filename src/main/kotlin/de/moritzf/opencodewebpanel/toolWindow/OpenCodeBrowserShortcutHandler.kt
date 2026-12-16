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
    fun matchesSharedProject(connection: OpenCodeServerConnection?, pageUrl: String?): Boolean {
        if (connection == null || connection.generation != generation) return false
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(connection.browserUrl, pageUrl))
            return false
        return info.id == OpenCodeServerProtocol.sessionIdFromUrl(pageUrl) &&
            !info.projectID.isNullOrBlank() &&
            info.projectID != "global" &&
            info.projectID == connection.projectID &&
            OpenCodeServerProtocol.isSameFilesystemPath(
                info.directory,
                connection.locationDirectory,
            ) &&
            OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)?.let {
                it >= MINIMUM
            } == true
    }

    companion object {
        private val MINIMUM = requireNotNull(OpenCodeServerProtocol.parseOpenCodeVersion("2.0.28"))
    }
}

internal enum class OpenCodeBrowserCommand(
    val intellijActionID: String,
    val newLayoutBindings: List<OpenCodeCommandBinding>,
    val classicBindings: List<OpenCodeCommandBinding> = newLayoutBindings,
    val composerOnly: Boolean = false,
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
        composerOnly = true,
    ),
    CYCLE_AGENT(
        "OpenCodeWebPanel.CycleAgent",
        newLayoutBindings = listOf(OpenCodeCommandBinding("agent.cycle", "mod+.")),
        composerOnly = true,
    ),
    CYCLE_AGENT_REVERSE(
        "OpenCodeWebPanel.CycleAgentReverse",
        newLayoutBindings = listOf(OpenCodeCommandBinding("agent.cycle.reverse", "shift+mod+.")),
        composerOnly = true,
    ),
    CYCLE_THINKING_EFFORT(
        "OpenCodeWebPanel.CycleThinkingEffort",
        newLayoutBindings = listOf(OpenCodeCommandBinding("model.variant.cycle", "shift+mod+d")),
        composerOnly = true,
    ),
    ATTACH_FILES(
        "OpenCodeWebPanel.AttachFiles",
        newLayoutBindings = listOf(OpenCodeCommandBinding("file.attach", "mod+u")),
        composerOnly = true,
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
        composerOnly = true,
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
        composerOnly = true,
    ),
    OPEN_SETTINGS(
        "OpenCodeWebPanel.OpenSettings",
        newLayoutBindings = listOf(OpenCodeCommandBinding("settings.open", "mod+comma")),
        classicBindings = emptyList(),
    ),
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
                    val serverUrl = serverManager.getBrowserUrl()
                    e.presentation.isEnabled =
                        isCommandAvailable(command, serverUrl, browser.cefBrowser.url)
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
            if (!isCommandAvailable(command, serverUrl, pageUrl)) return false
            // A delayed JCEF script must not turn a project toggle into a global toggle
            // after navigation to a draft or Home.
            val scoped =
                command == OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT && !serverManager.ownsProcess
            if (scoped && verifiedSession?.matchesSharedProject(connection, pageUrl) != true)
                return false
            val keybinds =
                resolveOpenCodeKeybinds(
                    command,
                    OpenCodeSettingsState.getInstance()
                        .localStorageSnapshot(serverManager.backendId),
                )
            val script =
                OpenCodeBrowserSnippets.buildShortcutDispatchScript(
                    keybinds.newLayout,
                    keybinds.classic,
                    requiredPageUrl = if (scoped) pageUrl else null,
                ) ?: return false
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
        ): Boolean {
            return OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, pageUrl) &&
                (!command.composerOnly || isComposerRoute(pageUrl))
        }

        private fun isComposerRoute(pageUrl: String?): Boolean {
            val path = runCatching { URI(pageUrl.orEmpty()).path }.getOrNull() ?: return false
            return path == "/new-session" || Regex("/session(?:/|$)").containsMatchIn(path)
        }
    }
}
