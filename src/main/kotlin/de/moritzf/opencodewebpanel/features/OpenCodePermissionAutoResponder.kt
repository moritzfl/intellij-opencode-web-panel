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
        ) -> OpenCodeSessionInfo? =
        { url, auth, directory, sessionID ->
            OpenCodeServerProtocol.fetchSessionInfo(url, auth, directory, sessionID)
        },
    private val loadChildren:
        (
            serverUrl: String,
            authHeader: String,
            directory: String,
            sessionID: String,
        ) -> List<OpenCodeSessionInfo> =
        { url, auth, directory, sessionID ->
            OpenCodeServerProtocol.fetchSessionChildren(url, auth, directory, sessionID)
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
    }

    private val log = Logger.getInstance(OpenCodePermissionAutoResponder::class.java)
    private val disposed = AtomicBoolean()
    /** Per-session overrides; `false` blocks an inherited `true` from a parent session. */
    private val sessionAutoAccept = ConcurrentHashMap<String, Boolean>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    /** sessionID → parentID for sessions whose lineage has been resolved. */
    private val parentBySession = ConcurrentHashMap<String, String>()
    /** Sessions fetched at least once (roots have no entry in [parentBySession]). */
    private val resolvedSessions = ConcurrentHashMap.newKeySet<String>()
    /** Sessions whose full chain to a root has been resolved. */
    private val preparedLineages = ConcurrentHashMap.newKeySet<String>()
    private val lineageInFlight = ConcurrentHashMap.newKeySet<String>()
    private val prepareFailures = ConcurrentHashMap<String, Int>()

    fun isAvailable(): Boolean = legacyConnection() != null

    fun isSessionEnabled(sessionID: String): Boolean = sessionAutoAccept[sessionID] == true

    /** True when [sessionID] itself or one of its ancestors is enabled. */
    fun isEffectivelyEnabled(sessionID: String): Boolean {
        if (!isAvailable() || !OpenCodeServerProtocol.isSessionId(sessionID)) return false
        return effectiveOverride(sessionID) == true
    }

    fun isLineagePrepared(sessionID: String): Boolean = preparedLineages.contains(sessionID)

    /**
     * Resolves parent links without blocking action updates, so a child route reflects parent
     * state.
     */
    fun prepareSession(sessionID: String) {
        val connection = legacyConnection() ?: return
        if (
            !OpenCodeServerProtocol.isSessionId(sessionID) ||
                preparedLineages.contains(sessionID) ||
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
                        preparedLineages.add(sessionID)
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
        if (!value) {
            inFlight.removeIf { key -> key.startsWith("$sessionID:") }
            return
        }
        seedPendingRequests(connection, onlySessionID = sessionID)
    }

    override fun connected(backendId: String) {
        if (backendId != this.backendId() || !hasEnabledSession()) return
        val connection = legacyConnection() ?: return
        seedPendingRequests(connection)
    }

    override fun eventReceived(event: OpenCodeGlobalEvent) {
        if (event.backendId != backendId()) return
        if (event.type != "session.created" && event.type != "permission.asked") return
        val connection = legacyConnection() ?: return
        val directory = projectDirectory() ?: return
        if (!OpenCodeHostPaths.sameServerDirectory(event.backendId, event.directory, directory))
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
        considerRequest(event.directory, request, connection, attempt = 0)
    }

    private fun considerRequest(
        directory: String,
        request: OpenCodePendingRequestSummary,
        connection: OpenCodeServerConnection,
        attempt: Int,
    ) {
        if (effectiveOverride(request.sessionID) == true) {
            enqueueReply(directory, request, connection, attempt = 0)
            return
        }
        if (!hasEnabledSession()) return
        // Parent may not be cached yet (subagent). Resolve lineage, then retry.
        executeAsync(
            Runnable {
                if (!isCurrentDirectory(directory, connection)) return@Runnable
                val resolved = resolveLineage(directory, request.sessionID, connection)
                if (!isCurrentDirectory(directory, connection)) return@Runnable
                if (resolved) {
                    preparedLineages.add(request.sessionID)
                }
                if (effectiveOverride(request.sessionID) == true) {
                    enqueueReply(directory, request, connection, attempt = 0)
                    return@Runnable
                }
                if (!resolved && attempt < MAX_RETRIES) {
                    scheduleRetry(attempt) {
                        considerRequest(directory, request, connection, attempt + 1)
                    }
                }
            },
        )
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
                prefetchChildLineage(directory, connection, onlySessionID)
                if (!hasEnabledTarget(onlySessionID) || !isCurrentDirectory(directory, connection))
                    return@Runnable
                val authHeader = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
                val requests =
                    (loadPending(connection.url, authHeader, directory)
                            as? OpenCodeProtocolResult.Success)
                        ?.value
                if (!isCurrentDirectory(directory, connection)) return@Runnable
                if (requests == null) {
                    if (attempt < MAX_RETRIES && hasEnabledTarget(onlySessionID)) {
                        scheduleRetry(attempt) {
                            seedPendingRequests(connection, onlySessionID, attempt + 1)
                        }
                    }
                    return@Runnable
                }
                // Resolve unknown lineages so a parent enable covers already-pending children.
                var unresolvedLineage = false
                if (hasEnabledSession()) {
                    requests
                        .map { it.sessionID }
                        .distinct()
                        .forEach { sessionID ->
                            if (
                                effectiveOverride(sessionID) != true &&
                                    resolveLineage(directory, sessionID, connection)
                            ) {
                                preparedLineages.add(sessionID)
                            } else if (
                                effectiveOverride(sessionID) == null &&
                                    !preparedLineages.contains(sessionID)
                            ) {
                                unresolvedLineage = true
                            }
                        }
                }
                if (!isCurrentDirectory(directory, connection)) return@Runnable
                requests
                    .asSequence()
                    .filter { onlySessionID == null || effectiveOverride(it.sessionID) == true }
                    .filter { effectiveOverride(it.sessionID) == true }
                    .forEach { enqueueReply(directory, it, connection, attempt = 0) }
                if (unresolvedLineage && attempt < MAX_RETRIES && hasEnabledTarget(onlySessionID)) {
                    scheduleRetry(attempt) {
                        seedPendingRequests(connection, onlySessionID, attempt + 1)
                    }
                }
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
                !isCurrentForRequest(directory, request.sessionID, connection) ||
                !inFlight.add(inFlightKey)
        ) {
            return
        }
        executeAsync(
            Runnable {
                var shouldRetry = false
                try {
                    if (!isCurrentForRequest(directory, request.sessionID, connection))
                        return@Runnable
                    val accepted =
                        reply(
                            connection.url,
                            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                            directory,
                            request.sessionID,
                            request.id,
                            OpenCodePermissionResponse.ONCE,
                        )
                    if (!accepted) {
                        shouldRetry = attempt < MAX_RETRIES
                        if (!shouldRetry) {
                            log.info(
                                "Auto-accept permission reply failed for ${request.id} in ${request.sessionID}",
                            )
                        }
                    }
                } finally {
                    inFlight.remove(inFlightKey)
                }
                if (shouldRetry && isCurrentForRequest(directory, request.sessionID, connection)) {
                    scheduleRetry(attempt) {
                        enqueueReply(directory, request, connection, attempt + 1)
                    }
                }
            },
        )
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        sessionAutoAccept.clear()
        inFlight.clear()
        parentBySession.clear()
        resolvedSessions.clear()
        preparedLineages.clear()
        lineageInFlight.clear()
        prepareFailures.clear()
    }

    private fun scheduleRetry(attempt: Int, action: () -> Unit) {
        scheduleAsync(
            RETRY_DELAY_MILLIS * (attempt + 1),
            Runnable { if (!disposed.get()) action() },
        )
    }

    /** Returns true only when the complete chain reaches a root or a previously resolved root. */
    private fun resolveLineage(
        directory: String,
        sessionID: String,
        connection: OpenCodeServerConnection,
    ): Boolean {
        var current: String? = sessionID
        val seen = mutableSetOf<String>()
        while (current != null && seen.add(current)) {
            if (!isCurrentDirectory(directory, connection)) return false
            if (resolvedSessions.contains(current)) {
                current = parentBySession[current]
                continue
            }
            val info =
                loadSession(
                    connection.url,
                    OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                    directory,
                    current,
                )
            if (info == null || !isCurrentDirectory(directory, connection)) {
                // Don't mark resolved on failure — a later attempt may succeed.
                return false
            }
            rememberSession(info.id, info.parentID)
            current = info.parentID
        }
        return true
    }

    private fun rememberSession(sessionID: String, parentID: String?) {
        if (parentID != null && OpenCodeServerProtocol.isSessionId(parentID)) {
            parentBySession[sessionID] = parentID
        } else {
            parentBySession.remove(sessionID)
        }
        // Publish resolved last: readers that observe it must also observe the parent link.
        resolvedSessions.add(sessionID)
    }

    private fun rememberCreated(event: OpenCodeGlobalEvent, connection: OpenCodeServerConnection) {
        val info = event.properties.objectMember("info") ?: return
        val id =
            info.stringMember("id")?.takeIf(OpenCodeServerProtocol::isSessionId)
                ?: event.properties
                    .stringMember("sessionID")
                    ?.takeIf(OpenCodeServerProtocol::isSessionId)
                ?: return
        val parentID = info.stringMember("parentID")?.takeIf(OpenCodeServerProtocol::isSessionId)
        rememberSession(id, parentID)
        if (effectiveOverride(id) == true) {
            seedPendingRequests(connection)
        }
    }

    private fun prefetchChildLineage(
        directory: String,
        connection: OpenCodeServerConnection,
        onlySessionID: String?,
    ) {
        val roots =
            if (onlySessionID != null) {
                listOf(onlySessionID)
            } else {
                sessionAutoAccept.mapNotNull { (id, enabled) -> id.takeIf { enabled } }
            }
        val seen = mutableSetOf<String>()
        for (root in roots) {
            walkChildren(directory, root, connection, seen, depth = 0)
        }
    }

    private fun walkChildren(
        directory: String,
        sessionID: String,
        connection: OpenCodeServerConnection,
        seen: MutableSet<String>,
        depth: Int,
    ) {
        if (
            depth > MAX_CHILD_DEPTH ||
                !seen.add(sessionID) ||
                !isCurrentDirectory(directory, connection)
        )
            return
        val children =
            loadChildren(
                connection.url,
                OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                directory,
                sessionID,
            )
        if (!isCurrentDirectory(directory, connection)) return
        for (child in children) {
            if (!OpenCodeServerProtocol.isSessionId(child.id)) continue
            rememberSession(child.id, child.parentID ?: sessionID)
            walkChildren(directory, child.id, connection, seen, depth + 1)
        }
    }

    private fun effectiveOverride(sessionID: String): Boolean? {
        var current: String? = sessionID
        val seen = mutableSetOf<String>()
        while (current != null && seen.add(current)) {
            sessionAutoAccept[current]?.let {
                return it
            }
            current = parentBySession[current]
        }
        return null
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

    private fun isCurrentForRequest(
        directory: String,
        sessionID: String,
        connection: OpenCodeServerConnection,
    ): Boolean {
        if (!isCurrentDirectory(directory, connection)) return false
        return effectiveOverride(sessionID) == true
    }
}
