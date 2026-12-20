package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeToolPartChange
import de.moritzf.opencodewebpanel.server.OpenCodeToolSelection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.util.concurrent.atomic.AtomicLong

/** A newer editor, directory or diff request supersedes any pending navigation from this panel. */
internal class OpenCodeNavigationRequests(
    private val currentUrl: () -> String?,
    private val currentConnection: () -> OpenCodeServerConnection?,
    private val browserRevision: () -> Long,
    private val disposed: () -> Boolean,
    private val resolveSession: (OpenCodeServerConnection, String) -> OpenCodeSessionInfo?,
    private val parkedOrigin: () -> String? = { null },
) {
    private val generation = AtomicLong()

    inner class Request(
        val connection: OpenCodeServerConnection?,
        route: OpenCodeServerProtocol.NavigationRoute,
        val isCurrent: () -> Boolean,
    ) {
        val sessionID = route.sessionID
        val routeDirectory = route.directory
        val sessionScoped
            get() = sessionID != null

        /**
         * Run on a worker. Server tabs across both Solid generations omit the directory. Read the
         * session's own directory (1.x) or Location (2.x) on every navigation. Only drafts can use
         * the configured project as a fallback.
         */
        fun resolveBases(vararg fallback: String?): List<String>? {
            if (!isCurrent()) return null
            if (sessionID == null) {
                return listOfNotNull(routeDirectory, *fallback)
                    .filter { it.isNotBlank() }
                    .distinct()
            }
            val info = resolveSession(connection ?: return null, sessionID) ?: return null
            val directory = info.directory ?: return null
            if (
                info.id != sessionID ||
                    !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                    (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI &&
                        routeDirectory != null &&
                        directory != routeDirectory) ||
                    !isCurrent()
            )
                return null
            return listOf(directory)
        }

        /** Diff rows and their source buttons must read the same ordered assistant-owned calls. */
        fun toolChanges(
            directory: String,
            tool: OpenCodeToolSelection,
        ): List<OpenCodeToolPartChange>? {
            if (connection == null || sessionID == null || !isCurrent()) return null
            val result =
                OpenCodeServerProtocol.fetchToolPartChanges(
                    connection.url,
                    OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                    directory,
                    sessionID,
                    tool.messageByPart.keys.toList(),
                    wireProtocol = connection.wireProtocol,
                    messageByPart = tool.messageByPart,
                    scriptFiles = tool.scriptFiles,
                )
            if (!isCurrent()) return null
            return (result as? OpenCodeProtocolResult.Success)?.value
        }
    }

    fun invalidate() {
        generation.incrementAndGet()
    }

    fun begin(): Request? {
        if (disposed()) return null
        val revision = browserRevision()
        val url = currentUrl() ?: return null
        val connection = currentConnection()
        // An owned server can leave its document parked during Stop. Shared Disconnect unloads it.
        val origin = connection?.browserUrl ?: parkedOrigin() ?: return null
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(origin, url)) return null
        val id = generation.incrementAndGet()
        val route = OpenCodeServerProtocol.navigationRoute(url) ?: return null
        // Stop hides the document but can leave callbacks queued. The old origin permits
        // local drafts only: there is no live server to verify a session's current Location.
        if (
            route.sessionID != null &&
                (connection == null || connection.wireProtocol == OpenCodeWireProtocol.UNKNOWN)
        )
            return null
        return Request(connection, route) {
            !disposed() &&
                generation.get() == id &&
                browserRevision() == revision &&
                currentUrl() == url &&
                (if (connection == null) currentConnection() == null && parkedOrigin() == origin
                else
                    currentConnection()?.let {
                        connection.sameProcess(it) &&
                            it.browserUrl == origin &&
                            it.wireProtocol == connection.wireProtocol
                    } == true)
        }
    }
}
