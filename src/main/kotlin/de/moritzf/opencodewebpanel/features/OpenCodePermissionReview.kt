package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import de.moritzf.opencodewebpanel.server.OpenCodePermissionScope
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo

/** Snapshot shown to the user. Changes to a conversation title do not change its identity. */
internal class OpenCodePermissionReview(
    val session: OpenCodeSessionInfo,
    val directory: String,
    val requestID: String,
    val scope: OpenCodePermissionScope,
) {
    val canSave: Boolean
        get() = scope.save.isNotEmpty() && session.hasProject

    fun matches(other: OpenCodePermissionReview) =
        directory == other.directory &&
            session.id == other.session.id &&
            session.projectID == other.session.projectID &&
            session.parentID == other.session.parentID &&
            requestID == other.requestID &&
            scope == other.scope
}

/** Never replay an IDE decision. OpenCode 1.x even addresses the reply by request ID alone. */
internal class OpenCodePermissionRequest(
    private val identity: OpenCodeNotificationServerIdentity,
    private val connection: OpenCodeServerConnection,
    private val sessionID: String,
    private val requestID: String,
    private val current: () -> Boolean,
) {
    private val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)

    fun review(): OpenCodePermissionReview? {
        if (!OpenCodeServerProtocol.isPermissionId(requestID) || !current()) return null
        val session =
            identity.fetchSession(connection, sessionID, requirePromptAccess = true) ?: return null
        if (!current()) return null
        val pending =
            identity.pendingRequests(connection, OpenCodeServerProtocol.PERMISSION_LIST_PATH)
                as? OpenCodeProtocolResult.Success ?: return null
        val request = pending.value.singleOrNull { it.id == requestID } ?: return null
        val scope = request.permission ?: return null
        if (request.sessionID != sessionID || !current()) return null
        return OpenCodePermissionReview(session, identity.directory, requestID, scope)
    }

    enum class Result {
        SENT,
        STALE,
        FAILED,
    }

    fun reply(reviewed: OpenCodePermissionReview, response: OpenCodePermissionResponse): Result {
        if (response == OpenCodePermissionResponse.ALWAYS && !reviewed.canSave) return Result.STALE
        val fresh = review() ?: return Result.STALE
        if (!reviewed.matches(fresh)) return Result.STALE
        val sent =
            OpenCodeServerProtocol.replyToPermission(
                connection.url,
                auth,
                identity.directory,
                sessionID,
                requestID,
                response,
                wireProtocol = connection.wireProtocol,
            )
        return if (sent) Result.SENT else Result.FAILED
    }
}
