package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent.Activity
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.objectMember
import de.moritzf.opencodewebpanel.server.stringMember

/**
 * Kotlin-side successor of the injected notification bridge's event reduction: turns one OpenCode
 * global event into either an IDE notification to show or a dismissal key for notifications that
 * became obsolete (request answered anywhere, session picked up work).
 *
 * The same verified outcome drives the IDE notification and Solid's audio fallback. Pending
 * requests restored after a reconnect stay silent. [process] may call [fetchSession] off the EDT.
 */
internal class OpenCodeNotificationEventProcessor(
    private val fetchSession: (OpenCodeNotificationServerIdentity, String) -> OpenCodeSessionInfo?,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        private const val IDLE_MERGE_WINDOW_MILLIS = 5_000L

        /** Event types that can affect notifications; everything else is filtered cheaply. */
        val RELEVANT_EVENT_TYPES: Set<String> =
            setOf(
                "session.status",
                "session.idle",
                "session.error",
                "permission.asked",
                "question.asked",
                "permission.replied",
                "question.replied",
                "question.rejected",
            )
    }

    sealed interface Outcome {
        /** Dismiss the notifications registered under [key] (`request:<id>` / `session:<id>`). */
        data class Dismiss(val key: String) : Outcome

        data class Notify(
            val payload: OpenCodeServerProtocol.SystemNotificationPayload,
            /** A newly asked request, failed turn, or completion we observed starting. */
            val live: Boolean = false,
            val rootID: String? = payload.sessionID,
            val required: Boolean = false,
            val formKind: String? = null,
        ) : Outcome
    }

    // Classic emits paired idle events even after a failure or cancellation. A slow session
    // lookup can outlast the merge window, so keep failures until the next busy/retry event.
    private data class SessionKey(
        val scope: OpenCodeNotificationServerIdentity,
        val sessionID: String,
    )

    private data class Turn(val activity: Activity, val atMillis: Long)

    private val turns =
        object : LinkedHashMap<SessionKey, Turn>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SessionKey, Turn>) =
                size > 512
        }

    fun invalidate(
        identity: OpenCodeNotificationServerIdentity,
        sessionID: String,
    ): Outcome.Dismiss {
        synchronized(turns) { turns.remove(SessionKey(identity, sessionID)) }
        return Outcome.Dismiss("owner:$sessionID")
    }

    fun process(
        event: OpenCodeGlobalEvent,
        identity: OpenCodeNotificationServerIdentity,
    ): Outcome? {
        if (event.backendId != identity.backendId || !identity.owns(event.directory)) return null
        val directory = identity.directory
        val properties = event.properties
        val type = event.type

        // An answered request makes its IDE notification obsolete everywhere.
        if (
            type == "permission.replied" ||
                type == "question.replied" ||
                type == "question.rejected"
        ) {
            val requestID = properties.stringMember("requestID") ?: return null
            if (!OpenCodeServerProtocol.isOpenCodeRecordId(requestID)) return null
            return Outcome.Dismiss("request:$requestID")
        }
        val sessionID = properties.stringMember("sessionID").orEmpty()
        if (type == "permission.asked" || type == "question.asked") {
            val id = properties.stringMember("id") ?: return null
            val reviewable =
                type == "permission.asked" &&
                    OpenCodeSessionApi.permissionScope(
                        properties,
                        identity.wireProtocol == OpenCodeWireProtocol.V2_CLI,
                    ) != null
            return pending(
                    OpenCodePendingNotificationRequest(type, id, sessionID, reviewable),
                    identity,
                )
                ?.copy(
                    live = true,
                    formKind =
                        properties.stringMember("formKind").takeIf { type == "question.asked" },
                )
        }
        val activity = event.activity ?: return null
        val globalError = type == "session.error" && !properties.has("sessionID")
        if (!globalError && !OpenCodeServerProtocol.isSessionId(sessionID)) return null
        val key = SessionKey(identity, sessionID)
        val previous =
            synchronized(turns) {
                if (activity == Activity.IDLE || globalError) turns[key]
                else turns.put(key, Turn(activity, nowMillis()))
            }
        when (activity) {
            Activity.BUSY -> return Outcome.Dismiss("session:$sessionID")
            Activity.INTERRUPTED -> return null
            Activity.IDLE ->
                if (properties.stringMember("outcome") != "succeeded" && skipIdle(previous))
                    return null
            Activity.FAILED -> Unit
        }
        val session =
            if (globalError) null
            else {
                fetchSession(identity, sessionID)?.takeIf {
                    it.id == sessionID && !it.archived && it.parentID == null
                } ?: return null
            }
        // A failed lookup leaves the paired event free to retry.
        if (activity == Activity.IDLE)
            synchronized(turns) { turns[key] = Turn(activity, nowMillis()) }
        val failed = activity == Activity.FAILED
        val sessionTitle = session?.title?.takeIf { it.isNotBlank() }
        val title = if (failed) "Session error" else "Response ready"
        val body =
            if (failed)
                listOfNotNull(sessionTitle, sessionErrorMessage(properties)).joinToString(": ")
            else sessionTitle ?: sessionID

        val id =
            event.recordId.ifBlank { listOf(type, directory, sessionID, body).joinToString("|") }
        return Outcome.Notify(
            OpenCodeServerProtocol.SystemNotificationPayload(
                id = id,
                directory = directory,
                // Navigation uses sessionID via buildServerSessionUrl; route stays a path hint.
                route =
                    OpenCodeServerProtocol.buildSessionRoute(
                        directory,
                        sessionID.takeIf { it.isNotBlank() },
                    ),
                title = title,
                body = body,
                kind = if (failed) "error" else "session",
                sessionID = sessionID,
            ),
            // Startup/reconnect may report sessions that were idle before this panel opened.
            live = failed || previous?.activity == Activity.BUSY,
        )
    }

    /**
     * A restored request follows the same checks as a live event, without retaining its resources.
     */
    fun pending(
        request: OpenCodePendingNotificationRequest,
        identity: OpenCodeNotificationServerIdentity,
    ): Outcome.Notify? {
        val permission =
            when (request.type) {
                "permission.asked" -> true
                "question.asked" -> false
                else -> return null
            }
        if (
            !OpenCodeServerProtocol.isSessionId(request.sessionID) ||
                !OpenCodeServerProtocol.isOpenCodeRecordId(request.id) ||
                permission && !OpenCodeServerProtocol.isPermissionId(request.id)
        )
            return null
        val session =
            fetchSession(identity, request.sessionID)?.takeIf {
                it.id == request.sessionID && !it.archived
            } ?: return null
        val subject =
            session.title.ifBlank { "New session" } +
                " in " +
                OpenCodeServerProtocol.projectDisplayName(identity.directory)
        return Outcome.Notify(
            OpenCodeServerProtocol.SystemNotificationPayload(
                id = request.id,
                directory = identity.directory,
                route = OpenCodeServerProtocol.buildSessionRoute(identity.directory, session.id),
                title = if (permission) "Permission required" else "Question",
                body = subject + if (permission) " needs permission" else " has a question",
                kind = if (permission) "permission" else "question",
                sessionID = session.id,
                requestID = request.id,
                canReviewPermission =
                    permission &&
                        request.reviewable &&
                        (identity.wireProtocol != OpenCodeWireProtocol.V2_CLI ||
                            session.hasProject),
            ),
            rootID = requestRoot(identity, session),
        )
    }

    /**
     * A nested request belongs to both its own tab and the root conversation for mute and sound.
     */
    private fun requestRoot(
        identity: OpenCodeNotificationServerIdentity,
        session: OpenCodeSessionInfo,
    ): String? {
        if (identity.wireProtocol != OpenCodeWireProtocol.V2_CLI || session.parentID == null)
            return session.id
        val seen = mutableSetOf(session.id)
        var current = session
        repeat(8) {
            val parent = current.parentID ?: return current.id
            if (!OpenCodeServerProtocol.isSessionId(parent) || !seen.add(parent)) return null
            current =
                fetchSession(identity, parent)?.takeIf { it.id == parent && !it.archived }
                    ?: return null
        }
        return current.id.takeIf { current.parentID == null }
    }

    fun reset() {
        synchronized(turns) { turns.clear() }
    }

    /** Error text and response bodies can contain prompts, tokens and provider diagnostics. */
    private fun sessionErrorMessage(properties: JsonObject): String =
        when (
            properties.stringMember("errorType")
                ?: properties.objectMember("error")?.stringMember("name")
        ) {
            "provider.auth",
            "ProviderAuthError" -> "Provider authentication failed"
            "provider.rate-limit" -> "Provider rate limit reached"
            "provider.quota" -> "Provider quota reached"
            "provider.invalid-request" -> "The provider rejected the request"
            "provider.timeout" -> "The provider timed out"
            "provider.transport" -> "Could not reach the provider"
            "provider.internal",
            "APIError" -> "The provider returned an error"
            "ContextOverflowError" -> "The conversation exceeded the model’s context limit"
            "MessageOutputLengthError" -> "The response exceeded the model’s output limit"
            "permission.rejected" -> "Permission was denied"
            "tool.execution" -> "A tool failed"
            else -> "See OpenCode for details"
        }

    private fun skipIdle(previous: Turn?): Boolean =
        when (previous?.activity) {
            Activity.FAILED,
            Activity.INTERRUPTED -> true
            Activity.IDLE -> nowMillis() - previous.atMillis < IDLE_MERGE_WINDOW_MILLIS
            Activity.BUSY,
            null -> false
        }
}
