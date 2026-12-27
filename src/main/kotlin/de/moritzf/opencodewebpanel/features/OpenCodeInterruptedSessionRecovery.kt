package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeNavigationAnalysis
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeRecoveryMessage
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeSessionPrompt
import de.moritzf.opencodewebpanel.server.OpenCodeSessionSummary
import de.moritzf.opencodewebpanel.server.OpenCodeSuspendResume
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class OpenCodeRecoveryContext(
    val server: OpenCodeServerConnection,
    val directory: String,
    val claimKey: String,
    val trustRevision: Long,
) {
    val authHeader = OpenCodeServerProtocol.buildBasicAuthHeader(server.password)
}

/** Latest-token claim used to keep one recovery pass active per project and trigger. */
internal class OpenCodeRecoveryClaimRegistry {
    private enum class State {
        READY,
        IN_PROGRESS,
        DONE,
    }

    private data class Claim(
        val token: Long,
        val state: State,
        val attemptedSessionIDs: Set<String> = emptySet(),
    )

    private val claims = ConcurrentHashMap<String, Claim>()

    fun reserve(key: String, token: Long): Boolean {
        var reserved = false
        claims.compute(key) { _, current ->
            if (current != null && current.token > token) return@compute current
            when (current?.token) {
                token if current.state == State.READY -> {
                    reserved = true
                    current.copy(state = State.IN_PROGRESS)
                }
                token -> current
                else -> {
                    reserved = true
                    Claim(token, State.IN_PROGRESS)
                }
            }
        }
        return reserved
    }

    fun complete(key: String, token: Long, completed: Boolean) {
        claims.computeIfPresent(key) { _, current ->
            if (current.token != token || current.state != State.IN_PROGRESS) {
                current
            } else if (completed) {
                current.copy(state = State.DONE)
            } else {
                current.copy(state = State.READY)
            }
        }
    }

    fun markSessionAttempted(key: String, token: Long, sessionID: String): Boolean {
        var marked = false
        claims.computeIfPresent(key) { _, current ->
            if (
                current.token != token ||
                    current.state != State.IN_PROGRESS ||
                    sessionID in current.attemptedSessionIDs
            ) {
                current
            } else {
                marked = true
                current.copy(attemptedSessionIDs = current.attemptedSessionIDs + sessionID)
            }
        }
        return marked
    }

    fun attemptedSessionIDs(key: String, token: Long): Set<String> {
        return claims[key]?.takeIf { it.token == token }?.attemptedSessionIDs.orEmpty()
    }
}

/**
 * Resumes recent turns that were interrupted by a server restart or system suspend. Recovery is
 * claimed once per workspace and server generation or wake. Failed reads can be retried, but even
 * an unconfirmed POST consumes its session's claim.
 */
internal class OpenCodeInterruptedSessionRecovery
internal constructor(
    private val backendId: String,
    private val projectDirectory: () -> String?,
    private val enabled: () -> Boolean,
    private val isDisposed: () -> Boolean,
    private val connection: () -> OpenCodeServerConnection?,
    private val workspaceCurrent: (OpenCodeRecoveryContext) -> Boolean,
    private val fetchRecentSessions:
        (
            context: OpenCodeRecoveryContext,
            maxAgeMillis: Long,
            limit: Int,
        ) -> OpenCodeProtocolResult<List<OpenCodeSessionSummary>>,
    private val fetchLastMessage:
        (
            context: OpenCodeRecoveryContext,
            sessionID: String,
        ) -> OpenCodeProtocolResult<OpenCodeRecoveryMessage?>,
    private val fetchBusySessions: (OpenCodeRecoveryContext) -> Set<String>?,
    private val fetchSession: (OpenCodeRecoveryContext, String) -> OpenCodeSessionInfo?,
    private val sendContinuePrompt:
        (
            context: OpenCodeRecoveryContext,
            sessionID: String,
        ) -> OpenCodeProtocolResult<Unit>,
    private val executeAsync: ((() -> Unit) -> Unit),
    private val sleep: (Long) -> Unit,
    private val generationClaims: OpenCodeRecoveryClaimRegistry,
    private val suspendClaims: OpenCodeRecoveryClaimRegistry,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(
        project: Project,
        serverManager: OpenCodeServerBackend,
        projectDirectory: () -> String?,
        panelDisposed: () -> Boolean,
    ) : this(
        backendId = serverManager.backendId,
        projectDirectory = projectDirectory,
        enabled = {
            serverManager.ownsProcess &&
                OpenCodeSettingsState.getInstance().autoContinueInterruptedSessions &&
                TrustedProjects.isProjectTrusted(project)
        },
        isDisposed = { project.isDisposed || panelDisposed() },
        connection = serverManager::getConnection,
        workspaceCurrent = { context ->
            project.isCurrentOpenCodeWorkspace(serverManager, context.server, context.directory)
        },
        fetchRecentSessions = { context, maxAgeMillis, limit ->
            OpenCodeServerProtocol.fetchRecentSessionsResult(
                context.server.url,
                context.authHeader,
                context.directory,
                maxAgeMillis = maxAgeMillis,
                limit = limit,
            )
        },
        fetchLastMessage = { context, sessionID ->
            OpenCodeServerProtocol.fetchLastMessageResult(
                context.server.url,
                context.authHeader,
                context.directory,
                sessionID,
                wireProtocol = context.server.wireProtocol,
            )
        },
        fetchBusySessions = { context ->
            OpenCodeServerProtocol.fetchBusySessionIds(
                context.server.url,
                context.authHeader,
                context.directory,
                wireProtocol = context.server.wireProtocol,
            )
        },
        fetchSession = { context, sessionID ->
            OpenCodeServerProtocol.fetchSessionInfo(
                context.server.url,
                context.authHeader,
                context.directory,
                sessionID,
                wireProtocol = context.server.wireProtocol,
            )
        },
        sendContinuePrompt = { context, sessionID ->
            OpenCodeSessionPrompt.continueInterrupted(
                context.server,
                context.authHeader,
                sessionID,
                context.directory,
            )
        },
        executeAsync = { task -> ApplicationManager.getApplication().executeOnPooledThread(task) },
        sleep = Thread::sleep,
        generationClaims = sharedGenerationClaims,
        suspendClaims = sharedSuspendClaims,
    )

    companion object {
        private val sharedGenerationClaims = OpenCodeRecoveryClaimRegistry()
        private val sharedSuspendClaims = OpenCodeRecoveryClaimRegistry()

        private const val SUSPEND_RECOVERY_FRESHNESS_MILLIS = 10 * 60 * 1000L
        private const val COMPLETED_AFTER_SLACK_MILLIS = 5_000L
        private const val CHECK_INTERVAL_MILLIS =
            OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS * 1000L
        private const val SEVERED_SETTLE_POLL_INTERVAL_MILLIS = 20_000L
        private const val SEVERED_SETTLE_POLL_ATTEMPTS = 6
        private const val RESTART_RECOVERY_RETRY_BACKOFF_MILLIS = 2_000L
        private const val RESTART_RECOVERY_ATTEMPTS = 3
        private const val SESSION_FETCH_LIMIT = 100
    }

    @Volatile private var lastSuspendResume: OpenCodeSuspendResume? = null
    private val trustRevision = AtomicLong()

    /** A grant during a suspended poll must not revive work started before Safe Mode. */
    fun revokeTrust() {
        trustRevision.incrementAndGet()
        lastSuspendResume = null
    }

    /** Safe after every page load; only one valid pass runs per server generation and project. */
    fun checkAndContinue() = startRecovery(null)

    /** Runs once per suspend/resume and polls pre-sleep unsettled turns until they settle. */
    fun onResumedFromSuspend(wake: OpenCodeSuspendResume) = startRecovery(wake)

    private fun startRecovery(wake: OpenCodeSuspendResume?) {
        val revision = trustRevision.get()
        if (isDisposed() || !enabled()) return
        val server = connection() ?: return
        if (
            server.generation <= 0L ||
                server.startedAtMillis <= 0L ||
                server.wireProtocol == OpenCodeWireProtocol.UNKNOWN ||
                server.needsLocation
        )
            return
        if (wake != null) {
            if (!wake.matches(backendId, server)) return
            lastSuspendResume = wake
        }
        val claims = if (wake == null) generationClaims else suspendClaims
        val token = wake?.resumedAtMillis ?: server.generation

        executeAsync {
            // Page loads arrive on the EDT. Resolve the saved directory and host links here.
            if (
                revision != trustRevision.get() ||
                    isDisposed() ||
                    !enabled() ||
                    connection() != server
            )
                return@executeAsync
            val directory = projectDirectory() ?: return@executeAsync
            val key =
                OpenCodeHostPaths.serverDirectoryKey(backendId, directory) ?: return@executeAsync
            val context =
                OpenCodeRecoveryContext(server, directory, "$backendId\u0000$key", revision)
            if (!claims.reserve(context.claimKey, token)) return@executeAsync
            var completed = false
            try {
                completed = recover(context, wake, claims, token)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                thisLogger().warn("Failed to check for interrupted OpenCode sessions", e)
            } finally {
                claims.complete(context.claimKey, token, completed)
            }
        }
    }

    private fun recover(
        context: OpenCodeRecoveryContext,
        wake: OpenCodeSuspendResume?,
        claims: OpenCodeRecoveryClaimRegistry,
        token: Long,
    ): Boolean {
        val window =
            OpenCodeServerProtocol.RECENT_SESSION_WINDOW_MILLIS +
                (wake?.gap ?: recentSuspendGapMillis(context.server))
        val sessions = fetchSessionsWithRetry(context, window) ?: return false
        val attempted = claims.attemptedSessionIDs(context.claimKey, token)
        var candidates = sessions.filterNot(attempted::contains)
        val observed = mutableMapOf<String, OpenCodeRecoveryMessage>()
        val createdBefore =
            wake?.let { it.lastAliveMillis + CHECK_INTERVAL_MILLIS }
                ?: context.server.startedAtMillis
        val attempts =
            if (wake == null) RESTART_RECOVERY_ATTEMPTS else 1 + SEVERED_SETTLE_POLL_ATTEMPTS
        for (attempt in 0 until attempts) {
            if (!stillEligible(context)) return false
            if (candidates.isEmpty()) return true
            if (attempt > 0) {
                sleep(
                    if (wake == null) RESTART_RECOVERY_RETRY_BACKOFF_MILLIS * attempt
                    else SEVERED_SETTLE_POLL_INTERVAL_MILLIS,
                )
            }
            val remaining = mutableListOf<String>()
            for (sessionID in candidates) {
                if (!stillEligible(context)) return false
                val lastMessage =
                    when (val result = fetchLastMessage(context, sessionID)) {
                        is OpenCodeProtocolResult.Success -> result.value ?: continue
                        is OpenCodeProtocolResult.Failure -> {
                            logFailure("fetch last message", sessionID, result)
                            remaining.add(sessionID)
                            continue
                        }
                    }
                val previous = observed.put(sessionID, lastMessage)
                if (previous != null && !lastMessage.matchesRetry(previous, polling = wake != null))
                    continue
                // A rename or move can refresh a listing without changing the last message.
                if (!lastMessage.recent(nowMillis(), window)) continue
                if (wake == null) {
                    if (!lastMessage.interruptedByRestart(createdBefore)) continue
                } else if (
                    !lastMessage.severedBySuspend(
                        createdBefore,
                        wake.resumedAtMillis - CHECK_INTERVAL_MILLIS - COMPLETED_AFTER_SLACK_MILLIS,
                    )
                ) {
                    if (lastMessage.streamingBefore(createdBefore)) remaining.add(sessionID)
                    continue
                }
                if (!continueIfVerified(context, sessionID, lastMessage, window, claims, token))
                    remaining.add(sessionID)
            }
            candidates = remaining
        }
        return candidates.isEmpty() && stillEligible(context)
    }

    /** Only unavailable reads are retryable. Every write consumes the claim, even on timeout. */
    private fun continueIfVerified(
        context: OpenCodeRecoveryContext,
        sessionID: String,
        lastMessage: OpenCodeRecoveryMessage,
        window: Long,
        claims: OpenCodeRecoveryClaimRegistry,
        token: Long,
    ): Boolean {
        if (!stillEligible(context)) return true
        val busy = fetchBusySessions(context) ?: return false
        if (sessionID in busy || !stillEligible(context)) return true
        // A turn may have finished, been stopped or received a reply while we checked activity.
        when (val latest = fetchLastMessage(context, sessionID)) {
            is OpenCodeProtocolResult.Failure -> return false
            is OpenCodeProtocolResult.Success -> if (latest.value != lastMessage) return true
        }
        if (!stillEligible(context)) return true
        // A conversation can be moved, archived or reverted during a suspend poll. Session-by-ID
        // requests address the current owner, independently of the earlier list query.
        val info = fetchSession(context, sessionID) ?: return false
        if (
            info.id != sessionID ||
                info.parentID != null ||
                info.archived ||
                info.hasRevert ||
                info.interruptedByUser ||
                info.title == OpenCodeNavigationAnalysis.TITLE
        )
            return true
        val verified =
            OpenCodeSessionApi.verifiedLocation(context.server, info, context.directory) { a, b ->
                samePromptDirectory(backendId, a, b)
            }
        if (!verified || !stillEligible(context)) return true
        // This reads the spec and resolves host links; recheck opt-in and connection afterwards.
        if (!workspaceCurrent(context) || !stillEligible(context)) return true
        if (!lastMessage.recent(nowMillis(), window)) return true
        if (!claims.markSessionAttempted(context.claimKey, token, sessionID)) return true
        val result = sendContinuePrompt(context, sessionID)
        if (result is OpenCodeProtocolResult.Failure)
            logFailure("continue session", sessionID, result)
        return true
    }

    private fun fetchSessionsWithRetry(
        context: OpenCodeRecoveryContext,
        maxAgeMillis: Long,
    ): List<String>? {
        repeat(RESTART_RECOVERY_ATTEMPTS) { attempt ->
            if (!stillEligible(context) || !workspaceCurrent(context)) return null
            when (
                val result =
                    fetchRecentSessions(
                        context,
                        maxAgeMillis,
                        SESSION_FETCH_LIMIT,
                    )
            ) {
                is OpenCodeProtocolResult.Success ->
                    return result.value.mapNotNull { session ->
                        val directory =
                            session.directory?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        session.id.takeIf {
                            session.parentID == null &&
                                session.title != OpenCodeNavigationAnalysis.TITLE &&
                                OpenCodeServerProtocol.isSessionId(it) &&
                                samePromptDirectory(backendId, directory, context.directory)
                        }
                    }
                is OpenCodeProtocolResult.Failure ->
                    logFailure("list recent sessions", null, result)
            }
            if (attempt + 1 < RESTART_RECOVERY_ATTEMPTS) {
                if (!stillEligible(context)) return null
                sleep(RESTART_RECOVERY_RETRY_BACKOFF_MILLIS * (attempt + 1))
            }
        }
        return null
    }

    private fun stillEligible(context: OpenCodeRecoveryContext): Boolean {
        if (
            context.trustRevision != trustRevision.get() ||
                isDisposed() ||
                !enabled() ||
                connection() != context.server
        )
            return false
        return OpenCodeHostPaths.sameServerDirectory(
            backendId,
            projectDirectory(),
            context.directory,
        )
    }

    private fun logFailure(
        action: String,
        sessionID: String?,
        failure: OpenCodeProtocolResult.Failure,
    ) {
        val status = failure.statusCode?.let { ", HTTP $it" }.orEmpty()
        val session = sessionID?.let { " for $it" }.orEmpty()
        thisLogger().warn("Failed to $action$session (${failure.kind}$status)")
    }

    private fun recentSuspendGapMillis(server: OpenCodeServerConnection): Long {
        val suspend = lastSuspendResume ?: return 0L
        if (
            server.generation <= suspend.generation ||
                server.startedAtMillis < suspend.resumedAtMillis
        )
            return 0L
        if (nowMillis() - suspend.resumedAtMillis !in 0L..SUSPEND_RECOVERY_FRESHNESS_MILLIS)
            return 0L
        return suspend.gap.coerceAtLeast(0L)
    }
}
