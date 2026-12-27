package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodePendingRequestSummary
import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.objectMember
import de.moritzf.opencodewebpanel.server.stringMember
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transient auto-accept bridge for OpenCode 1.x. OpenCode 2 handles auto-accept in its web app.
 *
 * OpenCode's SPA still keys auto-accept as `base64(directory)/session` (and the classic settings
 * toggle reads `params.dir`), but 1.18's default routes are directoryless
 * (`/server/<key>/session/<id>`). That leaves the built-in toggle disabled or scoped to a directory
 * the new UI no longer exposes. This class answers `permission.asked` from the JVM event stream
 * instead, scoped to the panel's project directory.
 *
 * Opt-in covers one displayed session and, via parentID lineage, nested subagent children.
 *
 * Nothing is persisted. State dies with the tool-window content. Explicit deny rules never emit an
 * ask event, so they remain effective.
 */
internal class OpenCodePermissionAutoResponder(
    private val projectDirectory: () -> String?,
    private val serverConnection: () -> OpenCodeServerConnection?,
    private val workspaceCurrent: (OpenCodeServerConnection, String) -> Boolean,
    private val executeAsync: (Runnable) -> Unit = { task ->
        ApplicationManager.getApplication().executeOnPooledThread(task)
    },
    private val scheduleAsync: (delayMillis: Long, task: Runnable) -> Unit = { delay, task ->
        AppExecutorUtil.getAppScheduledExecutorService()
            .schedule(task, delay, TimeUnit.MILLISECONDS)
    },
    private val loadPending:
        (
            serverUrl: String,
            authHeader: String,
            directory: String,
        ) -> OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> =
        { url, auth, directory ->
            OpenCodeServerProtocol.fetchPendingRequestsResult(
                url,
                auth,
                OpenCodeServerProtocol.PERMISSION_LIST_PATH,
                directory,
            )
        },
    private val loadSession:
        (
            serverUrl: String,
            authHeader: String,
            directory: String,
            sessionID: String,
        ) -> OpenCodeProtocolResult<OpenCodeSessionInfo> =
        { url, auth, directory, sessionID ->
            OpenCodeSessionApi.fetchSessionInfoResult(url, auth, directory, sessionID)
        },
    private val loadChildren:
        (
            serverUrl: String,
            authHeader: String,
            directory: String,
            sessionID: String,
        ) -> List<OpenCodeSessionInfo> =
        { url, auth, directory, sessionID ->
            OpenCodeServerProtocol.fetchSessionChildren(url, auth, directory, sessionID).toList()
        },
    private val reply:
        (
            serverUrl: String,
            authHeader: String,
            directory: String,
            sessionID: String,
            requestID: String,
            response: OpenCodePermissionResponse,
        ) -> Boolean =
        { url, auth, directory, sessionID, requestID, response ->
            OpenCodeServerProtocol.replyToPermission(
                url,
                auth,
                directory,
                sessionID,
                requestID,
                response,
            )
        },
    private val backendId: () -> String = { OpenCodeServerBackend.NATIVE_ID },
) : OpenCodeGlobalEventListener {

    private companion object {
        private const val MAX_RETRIES = 2
        private const val RETRY_DELAY_MILLIS = 500L
        private const val MAX_CHILD_DEPTH = 8
        private const val MAX_CHILD_LOOKUPS = 32
    }

    private val log = Logger.getInstance(OpenCodePermissionAutoResponder::class.java)
    private val disposed = AtomicBoolean()
    /** Per-session overrides; `false` blocks an inherited `true` from a parent session. */
    private val sessionAutoAccept = ConcurrentHashMap<String, Boolean>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** A scoped session.created or children row can precede availability of session.get. */
    private class Parent(val id: String?, val childRecordGeneration: Long? = null)

    // Replace the map on invalidation. An outstanding REST read may only populate its old map.
    @Volatile private var parents = ConcurrentHashMap<String, Parent>()
    private val lineageInFlight = ConcurrentHashMap.newKeySet<String>()
    private val prepareFailures = ConcurrentHashMap<String, Int>()

    fun isAvailable(): Boolean = legacyConnection() != null

    fun isSessionEnabled(sessionID: String): Boolean = sessionAutoAccept[sessionID] == true

    /** True when [sessionID] itself or one of its ancestors is enabled. */
    fun isEffectivelyEnabled(sessionID: String): Boolean {
        if (!isAvailable() || !OpenCodeServerProtocol.isSessionId(sessionID)) return false
        return effectiveOverride(sessionID) == true
    }

    fun isLineagePrepared(sessionID: String): Boolean {
        val links = parents
        var current = sessionID
        repeat(MAX_CHILD_DEPTH + 1) {
            val link = links[current] ?: return false
            current = link.id ?: return true
        }
        return false
    }

    /**
     * Resolves parent links without blocking action updates, so a child route reflects parent
     * state.
     */
    fun prepareSession(sessionID: String) {
        val connection = legacyConnection() ?: return
        if (
            !OpenCodeServerProtocol.isSessionId(sessionID) ||
                isLineagePrepared(sessionID) ||
                (prepareFailures[sessionID] ?: 0) > MAX_RETRIES ||
                !lineageInFlight.add(sessionID)
        ) {
            return
        }
        val directory = projectDirectory()?.takeIf(String::isNotBlank)
        if (directory == null) {
            lineageInFlight.remove(sessionID)
            return
        }
        executeAsync(
            Runnable {
                try {
                    if (!isCurrentDirectory(directory, connection)) return@Runnable
                    val resolved = resolveLineage(directory, sessionID, connection)
                    if (!isCurrentDirectory(directory, connection)) return@Runnable
                    if (resolved) {
                        prepareFailures.remove(sessionID)
                    } else {
                        val failures = prepareFailures.merge(sessionID, 1, Int::plus) ?: 1
                        if (failures <= MAX_RETRIES) {
                            scheduleRetry(failures - 1) {
                                if (isCurrentDirectory(directory, connection))
                                    prepareSession(sessionID)
                            }
                        }
                    }
                } finally {
                    lineageInFlight.remove(sessionID)
                }
            },
        )
    }

    /**
     * A child `false` overrides an enabled ancestor without changing that ancestor or its siblings.
     */
    fun setEffectivelyEnabled(sessionID: String, value: Boolean) {
        setSessionEnabled(sessionID, value)
    }

    fun setSessionEnabled(sessionID: String, value: Boolean) {
        val connection = legacyConnection() ?: return
        if (!OpenCodeServerProtocol.isSessionId(sessionID)) return
        if (sessionAutoAccept.put(sessionID, value) == value) return
        if (value) seedPendingRequests(connection, onlySessionID = sessionID)
    }

    override fun connected(backendId: String) {
        if (backendId != this.backendId()) return
        // A missed move or deletion makes remembered parent links unsafe. Retain explicit choices.
        clearLineage()
        if (!hasEnabledSession()) return
        val connection = legacyConnection() ?: return
        seedPendingRequests(connection)
    }

    override fun sessionInvalidated(backendId: String, sessionID: String) {
        if (backendId != this.backendId()) return
        sessionAutoAccept.remove(sessionID)
        // A child lookup may have been in flight while its ancestor moved.
        if (parents.isNotEmpty() || lineageInFlight.isNotEmpty() || hasEnabledSession())
            clearLineage()
    }

    override fun eventReceived(event: OpenCodeGlobalEvent) {
        if (event.backendId != backendId()) return
        if (event.invalidatesSession) {
            sessionInvalidated(event.backendId, event.sessionID ?: return)
            return
        }
        if (event.type != "session.created" && event.type != "permission.asked") return
        val connection = legacyConnection() ?: return
        val directory = projectDirectory() ?: return
        if (!OpenCodeHostPaths.sameReportedDirectory(event.backendId, event.directory, directory))
            return
        if (event.type == "session.created") {
            rememberCreated(event, connection)
            return
        }
        val request =
            OpenCodePendingRequestSummary(
                id =
                    event.properties
                        .stringMember("id")
                        ?.takeIf(OpenCodeServerProtocol::isPermissionId) ?: return,
                sessionID =
                    event.properties
                        .stringMember("sessionID")
                        ?.takeIf(OpenCodeServerProtocol::isSessionId) ?: return,
            )
        enqueueReply(directory, request, connection, attempt = 0)
    }

    private fun seedPendingRequests(
        connection: OpenCodeServerConnection,
        onlySessionID: String? = null,
        attempt: Int = 0,
    ) {
        val directory = projectDirectory()?.takeIf(String::isNotBlank) ?: return
        executeAsync(
            Runnable {
                if (!hasEnabledTarget(onlySessionID) || !isCurrentDirectory(directory, connection))
                    return@Runnable
                val authHeader = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
                val requests =
                    (loadPending(connection.url, authHeader, directory)
                            as? OpenCodeProtocolResult.Success)
                        ?.value
                if (!hasEnabledTarget(onlySessionID) || !isCurrentDirectory(directory, connection))
                    return@Runnable
                if (requests == null) {
                    if (attempt < MAX_RETRIES && hasEnabledTarget(onlySessionID)) {
                        scheduleRetry(attempt) {
                            seedPendingRequests(connection, onlySessionID, attempt + 1)
                        }
                    }
                    return@Runnable
                }
                val unknown =
                    requests.mapNotNullTo(mutableSetOf()) {
                        it.sessionID.takeIf { id -> effectiveOverride(id) == null }
                    }
                if (unknown.isNotEmpty())
                    prefetchChildLineage(directory, connection, onlySessionID, unknown)
                requests.forEach { enqueueReply(directory, it, connection, attempt = 0) }
            },
        )
    }

    private fun enqueueReply(
        directory: String,
        request: OpenCodePendingRequestSummary,
        connection: OpenCodeServerConnection,
        attempt: Int,
    ) {
        val inFlightKey = "${request.sessionID}:${request.id}"
        if (
            !OpenCodeServerProtocol.isPermissionId(request.id) ||
                !OpenCodeServerProtocol.isSessionId(request.sessionID) ||
                !hasEnabledSession() ||
                sessionAutoAccept[request.sessionID] == false ||
                !inFlight.add(inFlightKey)
        ) {
            return
        }
        executeAsync(
            Runnable {
                val result =
                    try {
                        replyIfPending(directory, request, connection)
                    } finally {
                        inFlight.remove(inFlightKey)
                    }
                if (
                    result != ReplyResult.RETRY ||
                        !isCurrentDirectory(directory, connection) ||
                        !hasEnabledSession()
                )
                    return@Runnable
                if (attempt < MAX_RETRIES) {
                    scheduleRetry(attempt) {
                        enqueueReply(directory, request, connection, attempt + 1)
                    }
                } else log.info("Could not verify or answer a pending OpenCode permission request")
            },
        )
    }

    private enum class ReplyResult {
        DONE,
        SKIP,
        RETRY,
    }

    /** Every retry starts with fresh evidence, including after a lost POST response. */
    private fun replyIfPending(
        directory: String,
        request: OpenCodePendingRequestSummary,
        connection: OpenCodeServerConnection,
    ): ReplyResult {
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        val links = parents
        var current = request.sessionID
        val seen = mutableSetOf<String>()
        while (seen.add(current) && seen.size <= MAX_CHILD_DEPTH + 1) {
            if (!isCurrentDirectory(directory, connection) || !hasEnabledSession())
                return ReplyResult.SKIP
            val enabled = sessionAutoAccept[current]
            if (enabled == false) return ReplyResult.SKIP
            val result = loadSession(connection.url, auth, directory, current)
            if (links !== parents || !isCurrentDirectory(directory, connection))
                return ReplyResult.SKIP
            when (result) {
                is OpenCodeProtocolResult.Success -> {
                    val info = result.value
                    if (!belongsTo(info, current, directory)) {
                        links.remove(current)
                        return ReplyResult.SKIP
                    }
                    links[current] = Parent(info.parentID)
                }
                is OpenCodeProtocolResult.Failure -> {
                    // A just-created subagent can have a scoped creation/children record before
                    // session.get finds it. Never fall back on contradictory or malformed data.
                    if (result.kind == OpenCodeProtocolResult.Failure.Kind.INVALID_BODY) {
                        links.remove(current)
                        return ReplyResult.SKIP
                    }
                    if (
                        result.statusCode != 404 ||
                            (current == request.sessionID || enabled != true) &&
                                links[current]?.childRecordGeneration != connection.generation
                    )
                        return ReplyResult.RETRY
                }
            }
            if (enabled == true) {
                // A 1.x reply is addressed by request ID alone. The pending list must still bind
                // that exact request to the session the user enabled.
                val pending =
                    (loadPending(connection.url, auth, directory)
                            as? OpenCodeProtocolResult.Success)
                        ?.value ?: return ReplyResult.RETRY
                if (
                    pending.singleOrNull { it.id == request.id }?.sessionID != request.sessionID ||
                        !workspaceCurrent(connection, directory) ||
                        !isCurrentDirectory(directory, connection) ||
                        links !== parents ||
                        effectiveOverride(request.sessionID) != true
                )
                    return ReplyResult.SKIP
                val accepted =
                    reply(
                        connection.url,
                        auth,
                        directory,
                        request.sessionID,
                        request.id,
                        OpenCodePermissionResponse.ONCE,
                    )
                return if (accepted) ReplyResult.DONE else ReplyResult.RETRY
            }
            current = links[current]?.id ?: return ReplyResult.SKIP
        }
        return ReplyResult.SKIP
    }

    fun clearApprovals() {
        sessionAutoAccept.clear()
        clearLineage()
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        clearApprovals()
        inFlight.clear()
        lineageInFlight.clear()
    }

    private fun clearLineage() {
        parents = ConcurrentHashMap()
        prepareFailures.clear()
    }

    private fun scheduleRetry(attempt: Int, action: () -> Unit) {
        scheduleAsync(
            RETRY_DELAY_MILLIS * (attempt + 1),
            Runnable { if (!disposed.get()) action() },
        )
    }

    /** Returns true only when the complete chain reaches a root. */
    private fun resolveLineage(
        directory: String,
        sessionID: String,
        connection: OpenCodeServerConnection,
    ): Boolean {
        val links = parents
        var current: String? = sessionID
        val seen = mutableSetOf<String>()
        while (current != null) {
            if (!seen.add(current) || seen.size > MAX_CHILD_DEPTH + 1) return false
            if (!isCurrentDirectory(directory, connection)) return false
            val known = links[current]
            if (known != null) {
                current = known.id
                continue
            }
            val info =
                (loadSession(
                        connection.url,
                        OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                        directory,
                        current,
                    )
                        as? OpenCodeProtocolResult.Success)
                    ?.value
            if (
                info == null ||
                    links !== parents ||
                    !belongsTo(info, current, directory) ||
                    !isCurrentDirectory(directory, connection)
            ) {
                // Don't mark resolved on failure — a later attempt may succeed.
                return false
            }
            links[current] = Parent(info.parentID)
            current = info.parentID
        }
        return true
    }

    private fun belongsTo(info: OpenCodeSessionInfo, id: String, directory: String): Boolean =
        info.id == id &&
            !info.archived &&
            info.parentID != id &&
            (info.parentID == null || OpenCodeServerProtocol.isSessionId(info.parentID)) &&
            OpenCodeHostPaths.sameReportedDirectory(backendId(), info.directory, directory)

    private fun rememberCreated(event: OpenCodeGlobalEvent, connection: OpenCodeServerConnection) {
        val record = event.properties.objectMember("info") ?: return
        val info = OpenCodeSessionApi.parseSessionInfoObject(record) ?: return
        if (
            event.properties.has("sessionID") &&
                event.properties.stringMember("sessionID") != info.id
        )
            return
        if (record.has("directory") && record.stringMember("directory") != info.directory) return
        if (!belongsTo(info, info.id, event.directory)) return
        parents[info.id] =
            Parent(info.parentID, connection.generation.takeIf { info.parentID != null })
        if (effectiveOverride(info.id) == true) {
            seedPendingRequests(connection)
        }
    }

    private fun prefetchChildLineage(
        directory: String,
        connection: OpenCodeServerConnection,
        onlySessionID: String?,
        unknown: MutableSet<String>,
    ) {
        val roots =
            if (onlySessionID != null) {
                listOf(onlySessionID)
            } else {
                sessionAutoAccept.mapNotNull { (id, enabled) -> id.takeIf { enabled } }
            }
        val seen = mutableSetOf<String>()
        val links = parents
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        fun walkChildren(sessionID: String, depth: Int) {
            if (
                depth >= MAX_CHILD_DEPTH ||
                    seen.size >= MAX_CHILD_LOOKUPS ||
                    unknown.isEmpty() ||
                    !seen.add(sessionID) ||
                    links !== parents ||
                    !hasEnabledTarget(onlySessionID) ||
                    !isCurrentDirectory(directory, connection)
            )
                return
            val children = loadChildren(connection.url, auth, directory, sessionID)
            if (links !== parents || !isCurrentDirectory(directory, connection)) return
            val verified = children.filter { child ->
                OpenCodeServerProtocol.isSessionId(child.id) &&
                    child.parentID == sessionID &&
                    belongsTo(child, child.id, directory)
            }
            for (child in verified) {
                links[child.id] = Parent(sessionID, connection.generation)
                unknown.remove(child.id)
            }
            for (child in verified) {
                if (unknown.isEmpty() || seen.size >= MAX_CHILD_LOOKUPS) break
                walkChildren(child.id, depth + 1)
            }
        }
        for (root in roots) walkChildren(root, 0)
    }

    private fun effectiveOverride(sessionID: String): Boolean? {
        val links = parents
        var current: String? = sessionID
        val seen = mutableSetOf<String>()
        var nearest: Boolean? = null
        while (current != null) {
            if (!seen.add(current) || seen.size > MAX_CHILD_DEPTH + 1) return null
            if (nearest == null) nearest = sessionAutoAccept[current]
            current = links[current]?.id
        }
        return nearest
    }

    private fun hasEnabledTarget(onlySessionID: String?): Boolean {
        return if (onlySessionID == null) hasEnabledSession()
        else sessionAutoAccept[onlySessionID] == true
    }

    private fun hasEnabledSession(): Boolean = sessionAutoAccept.containsValue(true)

    private fun legacyConnection(): OpenCodeServerConnection? {
        if (disposed.get()) return null
        return serverConnection()?.takeIf {
            it.wireProtocol == OpenCodeWireProtocol.V1_18 ||
                it.wireProtocol == OpenCodeWireProtocol.V1_18_EMBEDDED_V2
        }
    }

    private fun isCurrentDirectory(
        directory: String,
        connection: OpenCodeServerConnection,
    ): Boolean {
        return connection.sameProcess(legacyConnection()) &&
            OpenCodeHostPaths.sameServerDirectory(backendId(), projectDirectory(), directory)
    }
}
