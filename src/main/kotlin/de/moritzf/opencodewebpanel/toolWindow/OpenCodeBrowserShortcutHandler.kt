package de.moritzf.opencodewebpanel.toolWindow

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
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import javax.swing.JComponent
import org.cef.browser.CefFrame

internal const val OPEN_CODE_ZOOM_IN_ACTION_ID = "OpenCodeWebPanel.ZoomIn"
internal const val OPEN_CODE_ZOOM_OUT_ACTION_ID = "OpenCodeWebPanel.ZoomOut"
internal const val OPEN_CODE_RESET_ZOOM_ACTION_ID = "OpenCodeWebPanel.ResetZoom"

/** Older clients, global projects and drafts can change the service-wide permission default. */
internal class OpenCodeAutoAcceptSession(
    val info: OpenCodeSessionInfo,
    private val generation: Long,
) {
    fun isCurrent(connection: OpenCodeServerConnection?, pageUrl: String?): Boolean {
        if (connection == null || connection.generation != generation) return false
        return info.id == OpenCodeServerProtocol.sessionIdForPage(connection.browserUrl, pageUrl) &&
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
            // OpenCodeDisplayedSession already resolved aliases on the worker. Never
            // consult the path cache or touch the filesystem during an action update.
            info.directory != connection.locationDirectory ->
                "The conversation directory differs from this panel’s OpenCode directory."
            OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)?.let {
                it >= MINIMUM
            } != true -> "Project Auto-Accept requires OpenCode 2.0.28 or later."
            else -> null
        }

    companion object {
        private val MINIMUM = requireNotNull(OpenCodeServerProtocol.parseOpenCodeVersion("2.0.28"))
    }
}

/**
 * Installs component-local actions so OpenCode shortcuts participate in IntelliJ's Keymap without
 * stealing the same chords from editors or other tool windows.
 */
internal class OpenCodeBrowserShortcutHandler(
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    private val parentDisposable: Disposable,
    private val settingsBarrier: () -> Boolean = { false },
    private val cachedFrontend: () -> OpenCodeFrontend? = { null },
) {
    /** The gear toggle and this shortcut share one Auto-Accept action and scope check. */
    fun install(paste: () -> Unit, toggleAutoAccept: () -> Unit) {
        // JBCefBrowser already installs these native edit actions on macOS.
        if (!SystemInfo.isMac) {
            registerEditAction(IdeActions.ACTION_CUT) { it.cut() }
            registerEditAction(IdeActions.ACTION_COPY) { it.copy() }
            registerEditAction(IdeActions.ACTION_SELECT_ALL) { it.selectAll() }
            registerEditAction(IdeActions.ACTION_UNDO) { it.undo() }
            registerEditAction(IdeActions.ACTION_REDO) { it.redo() }
        }
        // The native browser child wins over JBCefBrowser's macOS Paste action on its parent.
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
            OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT.intellijActionID,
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
                    dispatch(command)
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = isAvailable(command)
                }

                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
            },
        )
    }

    private fun registerZoomAction(actionID: String, step: () -> Unit) {
        registerShortcut(
            actionID,
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) = step()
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

    private fun frontend(connection: OpenCodeServerConnection): OpenCodeFrontend? =
        if (connection.version == null) cachedFrontend()
        else OpenCodeBrowserSnippets.knownFrontend(connection.version)

    fun isAvailable(command: OpenCodeBrowserCommand): Boolean {
        val connection = serverManager.getConnection() ?: return false
        return isCommandAvailable(
            command,
            connection.browserUrl,
            browser.cefBrowser.url,
            connection.wireProtocol,
            frontend(connection),
            settingsBarrier(),
        )
    }

    /** Every delayed command stays on the route and connection where the user invoked it. */
    fun dispatch(
        command: OpenCodeBrowserCommand,
        verifiedSession: OpenCodeAutoAcceptSession? = null,
    ): Boolean {
        val connection = serverManager.getConnection() ?: return false
        val pageUrl = browser.cefBrowser.url ?: return false
        val frontend = frontend(connection) ?: return false
        if (
            !isCommandAvailable(
                command,
                connection.browserUrl,
                pageUrl,
                connection.wireProtocol,
                frontend,
                settingsBarrier(),
            )
        )
            return false
        if (
            command == OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT &&
                !isAutoAcceptDispatchAllowed(
                    connection,
                    pageUrl,
                    serverManager.ownsProcess,
                    verifiedSession,
                    frontend,
                )
        )
            return false
        val script =
            frontend.shortcuts.buildDispatchScript(command, pageUrl) {
                OpenCodeSettingsState.getInstance().localStorageSnapshot(serverManager.backendId)
            } ?: return false
        if (connection != serverManager.getConnection() || browser.cefBrowser.url != pageUrl)
            return false
        browser.cefBrowser.executeJavaScript(
            script,
            OpenCodeServerProtocol.buildServerRootUrl(connection.browserUrl),
            0,
        )
        return true
    }

    internal companion object {
        fun isCommandAvailable(
            command: OpenCodeBrowserCommand,
            serverUrl: String?,
            pageUrl: String?,
            wireProtocol: OpenCodeWireProtocol,
            frontend: OpenCodeFrontend?,
            settingsBarrier: Boolean = false,
        ): Boolean {
            if (frontend == null || pageUrl == null) return false
            if (!command.supportsClassic && wireProtocol != OpenCodeWireProtocol.V2_CLI)
                return false
            if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, pageUrl)) return false
            return frontend.shortcuts.isAvailable(command, pageUrl, settingsBarrier)
        }

        fun isAutoAcceptDispatchAllowed(
            connection: OpenCodeServerConnection,
            pageUrl: String?,
            ownsProcess: Boolean,
            verifiedSession: OpenCodeAutoAcceptSession?,
            frontend: OpenCodeFrontend? = OpenCodeBrowserSnippets.knownFrontend(connection.version),
        ): Boolean {
            if (
                frontend == null ||
                    pageUrl == null ||
                    !OpenCodeServerProtocol.isOpenCodeServerPage(connection.browserUrl, pageUrl) ||
                    !frontend.shortcuts.isAvailable(
                        OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT,
                        pageUrl,
                        false,
                    )
            )
                return false
            if (!ownsProcess)
                return verifiedSession?.matchesSharedProject(connection, pageUrl) == true
            if (!frontend.shortcuts.verifyOwnedAutoAcceptSession) return true
            val route = OpenCodeServerProtocol.navigationRoute(pageUrl) ?: return false
            return if (route.sessionID != null) {
                verifiedSession?.isCurrent(connection, pageUrl) == true
            } else {
                // Only an intentional global toggle may proceed on Home or in a draft.
                verifiedSession == null
            }
        }
    }
}
