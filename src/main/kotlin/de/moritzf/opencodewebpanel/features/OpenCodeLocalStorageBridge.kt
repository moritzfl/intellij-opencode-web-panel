package de.moritzf.opencodewebpanel.features

import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol

internal class OpenCodeLocalStorageBridge(
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    /**
     * Null when the page-to-JVM callback channel could not be created; no sync is installed then.
     */
    private val syncCallback: () -> String?,
    private val alertCallback: () -> String?,
) {
    fun restore(frameUrl: String?) {
        val connection = serverManager.getConnection() ?: return
        val serverUrl = connection.browserUrl
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, frameUrl)) return
        val snapshot =
            OpenCodeSettingsState.getInstance().localStorageSnapshot(serverManager.backendId)
        val script =
            OpenCodeBrowserSnippets.frontend(connection.version)
                .storage
                .buildRestoreOpenCodeLocalStorageScript(snapshot) ?: return
        if (!connection.sameProcess(serverManager.getConnection())) return
        browser.cefBrowser.executeJavaScript(
            script,
            OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
            0,
        )
    }

    fun installSync(frameUrl: String?) {
        val connection = serverManager.getConnection() ?: return
        val serverUrl = connection.browserUrl
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, frameUrl)) return
        val script =
            OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                syncCallback(),
                connection,
                alertCallback(),
            ) ?: return
        if (!connection.sameProcess(serverManager.getConnection())) return
        browser.cefBrowser.executeJavaScript(
            script,
            OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
            0,
        )
    }

    fun sync(snapshot: String?) {
        val text = snapshot?.trim() ?: return
        val sanitized = OpenCodeSettingsState.sanitizeOpenCodeLocalStorageSnapshot(text)
        if (sanitized == "{}" && text != "{}") return
        val settings = OpenCodeSettingsState.getInstance()
        if (settings.localStorageSnapshot(serverManager.backendId) != sanitized) {
            settings.setLocalStorageSnapshot(serverManager.backendId, sanitized)
        }
    }
}
