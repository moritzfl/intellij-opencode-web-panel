package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeNavigationAnalysis
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeSessionSummary
import de.moritzf.opencodewebpanel.server.OpenCodeSuspendResume
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.recoveryMessageFixture
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeInterruptedSessionRecoveryTest {
    @Test
    fun staleCompletionCannotReleaseNewerClaim() {
        val claims = OpenCodeRecoveryClaimRegistry()
        assertEquals(true, claims.reserve("/project", 1L))
        assertEquals(true, claims.reserve("/project", 2L))

        claims.complete("/project", 1L, completed = false)

        assertEquals(false, claims.reserve("/project", 2L))
        claims.complete("/project", 2L, completed = false)
        assertEquals(true, claims.reserve("/project", 2L))
    }

    @Test
    fun delayedOlderPassCannotDisplaceANewerGenerationOrReplayItsPrompts() {
        val claims = OpenCodeRecoveryClaimRegistry()
        assertEquals(true, claims.reserve("/project", 2L))
        assertEquals(true, claims.markSessionAttempted("/project", 2L, "ses_once"))
        assertEquals(false, claims.reserve("/project", 1L))
        claims.complete("/project", 2L, completed = false)
        assertEquals(true, claims.reserve("/project", 2L))
        assertEquals(false, claims.markSessionAttempted("/project", 2L, "ses_once"))
    }

    private class Harness {
        var enabled = true
        var disposed = false
        var workspaceCurrent = true
        var backendId = OpenCodeServerBackend.NATIVE_ID
        var directory = "/project"
        var serverUrl = "http://127.0.0.1:4096"
        var password = "pw"
        var generation = 1L
        var serverStartedAtMillis = 1_000L
        var clock: Long? = null
        var protocol = OpenCodeWireProtocol.V1_18
        var location: String? = null
        var projectID: String? = null
        var listCalls = 0
        var messageCalls = 0
        val sent = mutableListOf<String>()
        val sessionResults = ArrayDeque<OpenCodeProtocolResult<List<OpenCodeSessionSummary>>>()
        var fetchMessage: (String) -> OpenCodeProtocolResult<String?> = {
            OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":500}}""")
        }
        var busy: () -> Set<String>? = { emptySet() }
        var fetchSession: (String) -> OpenCodeSessionInfo? = { session(it) }

        fun session(id: String) = OpenCodeSessionInfo("Chat", null, id, directory, projectID)

        var sendResult: OpenCodeProtocolResult<Unit> = OpenCodeProtocolResult.Success(Unit)
        var onSleep: () -> Unit = {}

        fun wake(): OpenCodeSuspendResume {
            clock = 2_000_000L
            return OpenCodeSuspendResume(backendId, generation, 1_000_000L, checkNotNull(clock))
        }

        fun recovery(
            claims: OpenCodeRecoveryClaimRegistry = OpenCodeRecoveryClaimRegistry(),
            execute: (() -> Unit) -> Unit = { it() },
        ): OpenCodeInterruptedSessionRecovery {
            return OpenCodeInterruptedSessionRecovery(
                backendId = backendId,
                projectDirectory = { directory },
                enabled = { enabled },
                isDisposed = { disposed },
                connection = {
                    OpenCodeServerConnection(
                        serverUrl,
                        password,
                        null,
                        protocol,
                        generation,
                        serverStartedAtMillis,
                        location,
                        projectID,
                    )
                },
                workspaceCurrent = { workspaceCurrent },
                fetchRecentSessions = { _, _, _ ->
                    listCalls++
                    sessionResults.removeFirst()
                },
                fetchLastMessage = { _, sessionID ->
                    messageCalls++
                    when (val result = fetchMessage(sessionID)) {
                        is OpenCodeProtocolResult.Failure -> result
                        is OpenCodeProtocolResult.Success ->
                            OpenCodeProtocolResult.Success(
                                result.value?.let { checkNotNull(recoveryMessageFixture(it)) },
                            )
                    }
                },
                fetchBusySessions = { busy() },
                fetchSession = { _, sessionID -> fetchSession(sessionID) },
                sendContinuePrompt = { _, sessionID ->
                    sent.add(sessionID)
                    sendResult
                },
                executeAsync = execute,
                sleep = { onSleep() },
                generationClaims = claims,
                suspendClaims = OpenCodeRecoveryClaimRegistry(),
                nowMillis = { clock ?: serverStartedAtMillis },
            )
        }

        fun sessions(vararg ids: String): OpenCodeProtocolResult<List<OpenCodeSessionSummary>> {
            return OpenCodeProtocolResult.Success(
                ids.map { OpenCodeSessionSummary(it, 1L, directory = directory) },
            )
        }
    }

    @Test
    fun failedSessionListLeavesGenerationRetryableThenValidRunIsDone() {
        val harness = Harness()
        harness.sessionResults.add(
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503),
        )
        harness.sessionResults.add(harness.sessions("ses_1"))
        val recovery = harness.recovery()

        recovery.checkAndContinue()
        recovery.checkAndContinue()
        recovery.checkAndContinue()

        assertEquals(2, harness.listCalls)
        assertEquals(listOf("ses_1"), harness.sent)
    }

    @Test
    fun diagnosticConversationIsNotResumedByRestartOrSuspendRecovery() {
        val harness = Harness()
        val diagnostics =
            OpenCodeProtocolResult.Success(
                listOf(
                    OpenCodeSessionSummary(
                        "ses_diag",
                        1L,
                        directory = harness.directory,
                        title = OpenCodeNavigationAnalysis.TITLE,
                    ),
                ),
            )
        harness.sessionResults.add(diagnostics)
        harness.sessionResults.add(diagnostics)
        val recovery = harness.recovery()
        recovery.checkAndContinue()
        recovery.onResumedFromSuspend(harness.wake())
        assertEquals(2, harness.listCalls)
        assertEquals(0, harness.messageCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun recoverySkipsUnlocatedForeignAndChildSessionsBeforeReadingMessages() {
        val harness = Harness()
        val sessions =
            OpenCodeProtocolResult.Success(
                listOf(
                    OpenCodeSessionSummary("ses_missing", 1L),
                    OpenCodeSessionSummary("ses_unknown", 1L, directory = ""),
                    OpenCodeSessionSummary("ses_foreign", 1L, directory = "/elsewhere"),
                    OpenCodeSessionSummary("ses_nested", 1L, directory = "/project/app"),
                    OpenCodeSessionSummary("ses_child", 1L, "ses_root", "/project"),
                    OpenCodeSessionSummary("ses_root", 1L, directory = "/project/"),
                ),
            )
        harness.sessionResults.add(sessions)
        harness.sessionResults.add(sessions)
        val recovery = harness.recovery()
        recovery.checkAndContinue()
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success(
                """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"name":"FetchError"}}""",
            )
        }
        recovery.onResumedFromSuspend(harness.wake())
        assertEquals(listOf("ses_root", "ses_root"), harness.sent)
        assertEquals(4, harness.messageCalls)
    }

    @Test
    fun equalGenerationAndDirectoryUseSeparateClaimsAcrossBackends() {
        val claims = OpenCodeRecoveryClaimRegistry()
        val harness = Harness()
        for (backend in listOf("native:project", "sbx:project")) {
            harness.backendId = backend
            harness.sessionResults.add(harness.sessions("ses_same"))
            harness.recovery(claims).checkAndContinue()
            harness.recovery(claims).checkAndContinue()
        }
        assertEquals(2, harness.listCalls)
        assertEquals(listOf("ses_same", "ses_same"), harness.sent)
    }

    @Test
    fun queuedWorkDoesNotSwitchToANewerServerOrRunAfterOptOut() {
        val harness = Harness()
        var run = {}
        val recovery = harness.recovery(execute = { run = it })
        recovery.checkAndContinue()
        harness.generation++
        run()
        recovery.checkAndContinue()
        harness.enabled = false
        run()
        assertEquals(0, harness.listCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun immediateRetrustCannotReviveQueuedRecoveryOrAnInFlightLookup() {
        val harness = Harness()
        var run = {}
        val recovery = harness.recovery(execute = { run = it })
        recovery.checkAndContinue()
        recovery.revokeTrust()
        run()
        assertEquals(0, harness.listCalls)

        harness.sessionResults.add(harness.sessions("ses_live"))
        harness.fetchSession = { id -> harness.session(id).also { recovery.revokeTrust() } }
        recovery.checkAndContinue()
        run()
        assertEquals(1, harness.listCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun missingServerLaunchTimeNeverAuthorizesARestartPrompt() {
        val harness = Harness()
        harness.serverStartedAtMillis = 0L
        harness.sessionResults.add(harness.sessions("ses_live"))
        harness.recovery().checkAndContinue()
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun recoveryRequiresALiveMatchingProjectAndAnIdleRootConversation() {
        val harness =
            Harness().apply {
                protocol = OpenCodeWireProtocol.V2_CLI
                projectID = "project"
            }
        harness.sessionResults.add(
            harness.sessions(
                "ses_elsewhere",
                "ses_project",
                "ses_global",
                "ses_diagnostic",
                "ses_child",
                "ses_archived",
                "ses_revert",
                "ses_stopped",
                "ses_mismatch",
                "ses_busy",
                "ses_ok",
            ),
        )
        val verified = mutableListOf<String>()
        harness.busy = { setOf("ses_busy") }
        harness.fetchSession = { id ->
            verified += id
            with(harness.session(id)) {
                when (id) {
                    "ses_elsewhere" -> copy(directory = "/other")
                    "ses_project" -> copy(projectID = "elsewhere")
                    "ses_global" -> copy(projectID = "global")
                    "ses_diagnostic" -> copy(title = OpenCodeNavigationAnalysis.TITLE)
                    "ses_child" -> copy(parentID = "ses_root")
                    "ses_archived" -> copy(archived = true)
                    "ses_revert" -> copy(hasRevert = true)
                    "ses_stopped" -> copy(interruptedByUser = true)
                    "ses_mismatch" -> copy(id = "ses_other")
                    else -> this
                }
            }
        }
        val recovery = harness.recovery()
        recovery.checkAndContinue()
        assertEquals(0, harness.listCalls)
        harness.location = harness.directory
        recovery.checkAndContinue()
        assertEquals(false, "ses_busy" in verified)
        assertEquals(listOf("ses_ok"), harness.sent)
    }

    @Test
    fun userChangesDuringFinalSessionLookupCancelTheWrite() {
        val changes =
            listOf<Harness.() -> Unit>(
                { enabled = false },
                { disposed = true },
                { workspaceCurrent = false },
                { projectID = "other" },
                { generation++ },
                { password += "2" },
                { directory = "/elsewhere" },
            )
        for (change in changes) {
            val harness = Harness()
            harness.sessionResults.add(harness.sessions("ses_live"))
            harness.fetchSession = { id -> harness.session(id).also { harness.change() } }
            harness.recovery().checkAndContinue()
            assertEquals(emptyList<String>(), harness.sent)
        }
    }

    @Test
    fun onlyTheOwningGenerationCanResumeAndEachWakeConsumesAtMostOnePost() {
        val harness = Harness().apply { backendId = "sbx:fixture" }
        val recovery = harness.recovery()
        val wake = harness.wake()
        recovery.onResumedFromSuspend(wake.copy(backendId = "native:other"))
        recovery.onResumedFromSuspend(wake.copy(generation = 0))
        recovery.onResumedFromSuspend(wake.copy(lastAliveMillis = 100L))
        assertEquals(0, harness.listCalls)
        harness.sessionResults.add(harness.sessions("ses_turn"))
        harness.sessionResults.add(harness.sessions("ses_turn"))
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success(
                """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"name":"FetchError"}}""",
            )
        }
        harness.sendResult =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.TIMEOUT)
        recovery.onResumedFromSuspend(wake)
        recovery.checkAndContinue()
        recovery.onResumedFromSuspend(wake)
        assertEquals(2, harness.listCalls)
        assertEquals(listOf("ses_turn"), harness.sent)
    }

    @Test
    fun suspendRecoveryChecksTheLiteralGuestDirectoryAfterPolling() {
        val harness =
            Harness().apply {
                backendId = "sbx:fixture"
                directory = "/c/work/project"
            }
        harness.sessionResults.add(harness.sessions("ses_moved", "ses_here"))
        var moved = false
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success(
                if (!moved) """{"type":"assistant","time":{"created":900000}}"""
                else
                    """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"name":"FetchError"}}""",
            )
        }
        harness.onSleep = { moved = true }
        harness.fetchSession = { id ->
            harness.session(id).let {
                if (moved && id == "ses_moved") it.copy(directory = "/c/work\\project") else it
            }
        }
        harness.recovery().onResumedFromSuspend(harness.wake())
        assertEquals(listOf("ses_here"), harness.sent)
    }

    @Test
    fun failedReadRechecksTheMessageAndSessionBeforeAttemptingOneWrite() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_retry"))
        harness.busy = { if (harness.messageCalls == 1) null else emptySet() }
        var lookups = 0
        harness.fetchSession = { id -> if (++lookups == 1) null else harness.session(id) }
        harness.recovery().checkAndContinue()
        assertEquals(5, harness.messageCalls)
        assertEquals(listOf("ses_retry"), harness.sent)
    }

    @Test
    fun retryCannotSwitchToAnotherUnansweredMessage() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_retry"))
        var id = "msg_original"
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success("""{"type":"user","id":"$id","time":{"created":500}}""")
        }
        harness.busy = { if (id == "msg_original") null else emptySet() }
        harness.onSleep = { id = "msg_replacement" }
        harness.recovery().checkAndContinue()
        assertEquals(2, harness.messageCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun anEditToTheSameMessageDuringARetryOrActivityCheckCancelsRecovery() {
        for (retry in listOf(false, true)) {
            val harness = Harness()
            harness.sessionResults.add(harness.sessions("ses_edit"))
            var text = "Original"
            harness.fetchMessage = {
                OpenCodeProtocolResult.Success(
                    """{"id":"msg_same","type":"user","time":{"created":500},"text":"$text"}""",
                )
            }
            harness.busy = {
                text = "Edited"
                if (retry && harness.messageCalls == 1) null else emptySet()
            }
            harness.recovery().checkAndContinue()
            assertEquals("retry=$retry", 2, harness.messageCalls)
            assertEquals(emptyList<String>(), harness.sent)
        }
    }

    @Test
    fun aSuspendPollOnlyFollowsTheOriginalStreamingTurn() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_replaced", "ses_retimed", "ses_original"))
        var settled = false
        harness.fetchMessage = { session ->
            val id = if (settled && session == "ses_replaced") "msg_new" else "msg_old"
            val created = if (settled && session == "ses_retimed") 910_000 else 900_000
            val completion = if (settled) ""","completed":2000000""" else ""
            val error = if (settled) ""","error":{"name":"FetchError"}""" else ""
            OpenCodeProtocolResult.Success(
                """{"id":"$id","type":"assistant","time":{"created":$created$completion}$error}""",
            )
        }
        harness.onSleep = { settled = true }
        harness.recovery().onResumedFromSuspend(harness.wake())
        assertEquals(listOf("ses_original"), harness.sent)
    }

    @Test
    fun aTurnThatExpiresDuringTheLastReadIsNotSent() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_late"))
        harness.fetchSession = { id -> harness.session(id).also { harness.clock = 400_000L } }
        harness.recovery().checkAndContinue()
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun delayedRecoverySkipsExpiredAndFutureTurnsEvenWhenTheListIsRecent() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_renamed"))
        harness.clock = 400_000L
        val recovery = harness.recovery()
        recovery.checkAndContinue()
        harness.sessionResults.add(harness.sessions("ses_old", "ses_future"))
        harness.fetchMessage = { id ->
            val created = if (id == "ses_old") 1_000L else 900_000L
            val completed = if (id == "ses_old") 2_000_000L else 2_000_001L
            OpenCodeProtocolResult.Success(
                """{"type":"assistant","time":{"created":$created,"completed":$completed},"error":{"name":"FetchError"}}""",
            )
        }
        recovery.onResumedFromSuspend(harness.wake())
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun onlyAReplacementLaunchedAfterWakingUsesTheExtendedRestartWindow() {
        val harness = Harness()
        val recovery = harness.recovery()
        harness.sessionResults.add(harness.sessions())
        recovery.onResumedFromSuspend(harness.wake())
        harness.serverStartedAtMillis = 990_000L
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":900000}}""")
        }
        harness.sessionResults.add(harness.sessions("ses_same"))
        recovery.checkAndContinue()
        harness.generation++
        harness.serverStartedAtMillis = 2_001_000L
        harness.clock = 2_002_000L
        harness.sessionResults.add(harness.sessions("ses_new"))
        recovery.checkAndContinue()
        assertEquals(listOf("ses_new"), harness.sent)
    }

    @Test
    fun stoppedOrReplacedMessageWhileCheckingActivityCancelsRecovery() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_stopped", "ses_changed"))
        var checking = false
        harness.busy = {
            checking = true
            emptySet()
        }
        harness.fetchMessage = { id ->
            val latest =
                if (!checking) """{"id":"msg_old","type":"user","time":{"created":500}}"""
                else if (id == "ses_stopped")
                    """{"type":"assistant","time":{"created":600,"completed":700},"error":{"name":"MessageAbortedError"}}"""
                else """{"id":"msg_new","type":"user","time":{"created":500}}"""
            checking = false
            OpenCodeProtocolResult.Success(latest)
        }
        harness.recovery().checkAndContinue()
        assertEquals(4, harness.messageCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun exhaustedListRetriesReleaseClaimForLaterCheck() {
        val harness = Harness()
        repeat(3) {
            harness.sessionResults.add(
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503),
            )
        }
        harness.sessionResults.add(harness.sessions("ses_1"))
        val recovery = harness.recovery()

        recovery.checkAndContinue()
        assertEquals(3, harness.listCalls)
        assertEquals(emptyList<String>(), harness.sent)

        recovery.checkAndContinue()
        assertEquals(4, harness.listCalls)
        assertEquals(listOf("ses_1"), harness.sent)
    }

    @Test
    fun restartRecoveryRetainsCandidateAfterTransientMessageFailure() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_1"))
        harness.fetchMessage = {
            if (harness.messageCalls == 1) {
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503)
            } else {
                OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":500}}""")
            }
        }
        val recovery = harness.recovery()

        recovery.checkAndContinue()

        assertEquals(3, harness.messageCalls)
        assertEquals(listOf("ses_1"), harness.sent)
    }

    @Test
    fun recentSessionMetadataDoesNotMakeAnOldUnansweredPromptEligible() {
        val harness = Harness().apply { serverStartedAtMillis = 1_000_000L }
        harness.sessionResults.add(harness.sessions("ses_renamed", "ses_recent"))
        harness.fetchMessage = { id ->
            val at = if (id == "ses_renamed") 1_000 else 999_000
            OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":$at}}""")
        }
        harness.recovery().checkAndContinue()
        assertEquals(listOf("ses_recent"), harness.sent)
    }

    @Test
    fun turnStartedOnLiveServerIsNeverContinued() {
        // Fresh-start race: the user's first prompt lands while the recovery pass is still
        // running; its unanswered user message must not be mistaken for a restart casualty.
        val harness = Harness()
        harness.serverStartedAtMillis = 1_000L
        harness.sessionResults.add(harness.sessions("ses_live", "ses_dead"))
        harness.fetchMessage = { sessionID ->
            if (sessionID == "ses_live") {
                OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":2000}}""")
            } else {
                OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":500}}""")
            }
        }
        val recovery = harness.recovery()

        recovery.checkAndContinue()

        assertEquals(listOf("ses_dead"), harness.sent)
    }

    @Test
    fun eligibilityAbortReleasesGenerationClaim() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_1"))
        harness.sessionResults.add(harness.sessions("ses_1"))
        var firstFetch = true
        harness.fetchMessage = {
            if (firstFetch) {
                firstFetch = false
                harness.enabled = false
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503)
            } else {
                OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":500}}""")
            }
        }
        val recovery = harness.recovery()

        recovery.checkAndContinue()
        harness.enabled = true
        recovery.checkAndContinue()

        assertEquals(2, harness.listCalls)
        assertEquals(listOf("ses_1"), harness.sent)
    }

    @Test
    fun incompleteMixedRunNeverReplaysAnAttemptedContinuation() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_attempted", "ses_retry"))
        harness.sessionResults.add(harness.sessions("ses_attempted", "ses_retry"))
        val fetches = mutableMapOf<String, Int>()
        harness.fetchMessage = { sessionID ->
            val count = (fetches[sessionID] ?: 0) + 1
            fetches[sessionID] = count
            if (sessionID == "ses_retry" && count <= 3) {
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503)
            } else {
                OpenCodeProtocolResult.Success("""{"type":"user","time":{"created":500}}""")
            }
        }
        // A 500 is ambiguous: the server may have accepted the write before failing the response.
        harness.sendResult =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 500)
        val recovery = harness.recovery()

        recovery.checkAndContinue()
        recovery.checkAndContinue()

        assertEquals(2, harness.listCalls)
        assertEquals(listOf("ses_attempted", "ses_retry"), harness.sent)
        assertEquals(2, fetches["ses_attempted"])
    }

    @Test
    fun failedContinuationPostIsNotRepeatedForSameGeneration() {
        for (status in listOf(409, 500)) {
            val harness = Harness()
            harness.sessionResults.add(harness.sessions("ses_$status"))
            harness.sendResult =
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, status)
            val recovery = harness.recovery()

            recovery.checkAndContinue()
            recovery.checkAndContinue()

            assertEquals("HTTP $status", listOf("ses_$status"), harness.sent)
            assertEquals("HTTP $status", 1, harness.listCalls)
        }
    }

    @Test
    fun suspendPollingRetainsCandidateAfterTransientMessageFailure() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_1"))
        harness.fetchMessage = {
            if (harness.messageCalls == 1) {
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503)
            } else {
                OpenCodeProtocolResult.Success(
                    """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"name":"FetchError"}}""",
                )
            }
        }
        val recovery = harness.recovery()

        recovery.onResumedFromSuspend(harness.wake())

        assertEquals(3, harness.messageCalls)
        assertEquals(listOf("ses_1"), harness.sent)
    }

    @Test
    fun suspendRecoveryRetriesTransientSessionListFailure() {
        val harness = Harness()
        harness.sessionResults.add(
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 503),
        )
        harness.sessionResults.add(harness.sessions("ses_1"))
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success(
                """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"name":"FetchError"}}""",
            )
        }
        val recovery = harness.recovery()

        recovery.onResumedFromSuspend(harness.wake())

        assertEquals(2, harness.listCalls)
        assertEquals(listOf("ses_1"), harness.sent)
    }

    @Test
    fun disablingDuringSuspendPollStopsFurtherFetchesAndWrites() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_1"))
        harness.fetchMessage = {
            OpenCodeProtocolResult.Success("""{"type":"assistant","time":{"created":900000}}""")
        }
        harness.onSleep = { harness.enabled = false }
        val recovery = harness.recovery()

        recovery.onResumedFromSuspend(harness.wake())

        assertEquals(1, harness.messageCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }

    @Test
    fun serverRestartBeforeSuspendWriteCancelsContinuation() {
        val harness = Harness()
        harness.sessionResults.add(harness.sessions("ses_1"))
        harness.fetchMessage = {
            harness.generation++
            OpenCodeProtocolResult.Success(
                """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"name":"FetchError"}}""",
            )
        }
        val recovery = harness.recovery()

        recovery.onResumedFromSuspend(harness.wake())

        assertEquals(1, harness.messageCalls)
        assertEquals(emptyList<String>(), harness.sent)
    }
}
