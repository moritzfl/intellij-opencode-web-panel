package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.util.concurrent.atomic.AtomicLong

/** A newer editor, directory or diff request supersedes any pending navigation from this panel. */
internal class OpenCodeNavigationRequests(
    private val currentUrl: () -> String?,
    private val currentConnection: () -> OpenCodeServerConnection?,
    private val browserRevision: () -> Long,
    private val disposed: () -> Boolean,
    private val parkedOrigin: () -> String? = { null },
) {
    private val generation = AtomicLong()

    class Request(
        val pageUrl: String,
        val connection: OpenCodeServerConnection?,
        val isCurrent: () -> Boolean,
    )

    fun begin(): Request? {
        if (disposed()) return null
        val revision = browserRevision()
        val url = currentUrl() ?: return null
        val connection = currentConnection()
        // An owned server can leave its document parked during Stop. Shared Disconnect unloads it.
        val origin = connection?.browserUrl ?: parkedOrigin() ?: return null
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(origin, url)) return null
        val id = generation.incrementAndGet()
        return Request(url, connection) {
            !disposed() &&
                generation.get() == id &&
                browserRevision() == revision &&
                currentUrl() == url &&
                (if (connection == null) currentConnection() == null && parkedOrigin() == origin
                else
                    currentConnection()?.let {
                        connection.sameProcess(it) && it.browserUrl == origin
                    } == true)
        }
    }
}
