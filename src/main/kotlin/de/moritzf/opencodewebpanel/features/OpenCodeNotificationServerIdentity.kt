package de.moritzf.opencodewebpanel.features

import com.intellij.util.text.SemVer
import de.moritzf.opencodewebpanel.features.OpenCodeNotificationEventProcessor.Outcome.Notify
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodePendingRequestSummary
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionAccess
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.util.concurrent.TimeUnit

/** The reader captures the identity. Only the notification worker reads live server state. */
internal data class OpenCodeNotificationServerIdentity(
    val generation: Long,
    val serverUrl: String,
    val notificationEpoch: Long,
    val directory: String,
    val backendId: String = OpenCodeServerBackend.NATIVE_ID,
    val wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    /** Solid needs a WAV fallback in JCEF. Rune plays its own WAV clips. */
    val useIdeSounds: Boolean = false,
) {
    fun key(value: String) = "$backendId/$generation/$notificationEpoch/$value"

    fun owns(directory: String) =
        OpenCodeHostPaths.sameReportedDirectory(backendId, this.directory, directory)

    private fun matches(connection: OpenCodeServerConnection) =
        connection.url == serverUrl &&
            connection.generation == generation &&
            connection.wireProtocol == wireProtocol &&
            (wireProtocol != OpenCodeWireProtocol.V2_CLI ||
                connection.locationDirectory == directory)

    private fun OpenCodeServerConnection.cliAtLeast(minimum: SemVer) =
        wireProtocol == OpenCodeWireProtocol.V2_CLI &&
            OpenCodeServerProtocol.parseOpenCodeVersion(version)?.let { it >= minimum } == true

    private fun access(connection: OpenCodeServerConnection, info: OpenCodeSessionInfo) =
        OpenCodeSessionApi.sessionAccess(connection, info, directory) { first, second ->
            samePromptDirectory(backendId, first, second)
        }

    /** A session-by-ID endpoint can return a conversation from another Location. */
    fun fetchSession(
        connection: OpenCodeServerConnection,
        sessionID: String,
        requirePromptAccess: Boolean = false,
    ): OpenCodeSessionInfo? {
        if (!matches(connection)) return null
        val info =
            OpenCodeServerProtocol.fetchSessionInfo(
                serverUrl,
                OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                directory,
                sessionID,
                wireProtocol = wireProtocol,
            ) ?: return null
        val access = access(connection, info)
        return info.takeIf {
            access == OpenCodeSessionAccess.PROMPT ||
                !requirePromptAccess && access == OpenCodeSessionAccess.DRAFT_ONLY
        }
    }

    fun pendingRequests(
        connection: OpenCodeServerConnection,
        path: String,
    ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> {
        if (!matches(connection))
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        return OpenCodeServerProtocol.fetchPendingRequestsResult(
            serverUrl,
            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
            path,
            directory,
            wireProtocol = wireProtocol,
            version = connection.version,
        )
    }

    /**
     * A request can be answered while its session is loading. Restored requests are already a live
     * snapshot.
     */
    fun recheck(
        alert: Notify,
        connection: OpenCodeServerConnection,
        stillCurrent: () -> Boolean = { true },
    ): Notify? {
        if (!matches(connection) || !stillCurrent()) return null
        val payload = alert.payload
        if (payload.kind == "session") {
            if (hasRunningChild(connection, payload.sessionID, stillCurrent)) return null
            return alert.takeIf { stillCurrent() }
        }
        if (!alert.live || payload.requestID.isEmpty()) return alert
        val path =
            if (payload.kind == "permission") OpenCodeServerProtocol.PERMISSION_LIST_PATH
            else OpenCodeServerProtocol.QUESTION_LIST_PATH
        val pending =
            pendingRequests(connection, path) as? OpenCodeProtocolResult.Success
                ?: return alert.copy(
                    live = false,
                    payload = payload.copy(canReviewPermission = false),
                )
        val request = pending.value.singleOrNull { it.id == payload.requestID } ?: return null
        if (request.sessionID != payload.sessionID) return null
        if (payload.kind != "permission") return alert
        // Solid 2.4.4 started prompting for required requests even with Auto-Accept on.
        // Follow the pending request, which can be newer than the event.
        return alert.copy(
            required = request.required && connection.cliAtLeast(REQUIRED_PERMISSION),
            payload =
                if (payload.canReviewPermission && request.permission == null)
                    payload.copy(canReviewPermission = false)
                else payload,
        )
    }

    private fun hasRunningChild(
        connection: OpenCodeServerConnection,
        sessionID: String,
        stillCurrent: () -> Boolean,
    ): Boolean {
        if (!connection.cliAtLeast(RUNNING_CHILD) || connection.projectID.isNullOrBlank())
            return false
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        // Share one read budget with the active snapshot so later permissions can get through.
        val started = System.nanoTime()
        val active =
            OpenCodeServerProtocol.fetchBusySessionIds(
                serverUrl,
                auth,
                directory,
                connectTimeoutMillis = CHILD_LOOKUP_MILLIS,
                readTimeoutMillis = CHILD_LOOKUP_MILLIS,
                wireProtocol = wireProtocol,
            ) ?: return false
        if (active.none { it != sessionID }) return false
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        if (elapsed >= CHILD_LOOKUP_MILLIS) return false
        // session.active is server-wide. Only direct children in this workspace can wake this root.
        return OpenCodeServerProtocol.fetchSessionChildren(
                serverUrl,
                auth,
                directory,
                sessionID,
                readTimeoutMillis = CHILD_LOOKUP_MILLIS - elapsed.toInt(),
                wireProtocol = wireProtocol,
                stillCurrent = stillCurrent,
            )
            .any {
                it.id != sessionID &&
                    it.id in active &&
                    it.parentID == sessionID &&
                    access(connection, it) != OpenCodeSessionAccess.NONE
            }
    }

    private companion object {
        const val CHILD_LOOKUP_MILLIS = 3_000
        val RUNNING_CHILD = requireNotNull(OpenCodeServerProtocol.parseOpenCodeVersion("2.2.1"))
        val REQUIRED_PERMISSION =
            requireNotNull(OpenCodeServerProtocol.parseOpenCodeVersion("2.4.4"))
    }
}
