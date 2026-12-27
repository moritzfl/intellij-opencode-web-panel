package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonParser
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodePendingRequestSummary
import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodePermissionAutoResponderTest {

    private val legacyConnection =
        OpenCodeServerConnection(
            "http://127.0.0.1:4096",
            "password",
            "1.19.6",
            OpenCodeWireProtocol.V1_18,
            generation = 1,
            startedAtMillis = 1,
        )

    private data class Reply(
        val directory: String,
        val sessionID: String,
        val requestID: String,
        val response: OpenCodePermissionResponse,
    )

    @Test
    fun foreignOrUnidentifiedSessionsCannotInheritPermission() {
        for (invalid in
            listOf(
                OpenCodeSessionInfo("Child", "ses_parent", "ses_child", "/tmp/other"),
                OpenCodeSessionInfo("Child", "ses_parent", "ses_child"),
                OpenCodeSessionInfo("Child", "ses_parent", "ses_wrong", "/tmp/project"),
                OpenCodeSessionInfo(
                    "Child",
                    "ses_parent",
                    "ses_child",
                    "/tmp/project",
                    archived = true,
                ),
            )) {
            val fixture = fixture(sessions = mapOf("ses_child" to invalid))
            fixture.responder.setSessionEnabled("ses_parent", true)
            fixture.drain()
            fixture.responder.prepareSession("ses_child")
            fixture.ask("ses_child", "per_child")
            fixture.drain()
            assertFalse(fixture.responder.isLineagePrepared("ses_child"))
            assertFalse(fixture.responder.isEffectivelyEnabled("ses_child"))
            assertTrue(fixture.replies.isEmpty())
        }
    }

    @Test
    fun createdEventsRequireConsistentSessionAndDirectoryEvidence() {
        val fixture = fixture(failedSessions = setOf("ses_child"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        for (info in
            listOf(
                """{"id":"ses_child","parentID":"ses_parent"}""",
                """{"id":"ses_child","parentID":"ses_parent","directory":"/tmp/other"}""",
                """{"id":"ses_child","parentID":"ses_parent","location":{"directory":"/tmp/project"}}""",
                """{"id":"ses_child","parentID":"ses_parent","directory":"/tmp/project","location":{}}""",
                """{"id":"ses_child","parentID":"ses_parent","directory":"/tmp/other","location":{"directory":"/tmp/project"}}""",
                """{"id":"ses_other","parentID":"ses_parent","directory":"/tmp/project"}""",
            )) {
            val payload =
                JsonParser.parseString("""{"sessionID":"ses_child","info":$info}""").asJsonObject
            fixture.responder.eventReceived(
                OpenCodeGlobalEvent("/tmp/project", "session.created", "evt_1", payload),
            )
            fixture.drain()
            assertFalse(fixture.responder.isEffectivelyEnabled("ses_child"))
            assertFalse(fixture.responder.isEffectivelyEnabled("ses_other"))
        }
    }

    @Test
    fun childrenResponsesCannotSupplyForeignOrGuessedParents() {
        val fixture =
            fixture(
                pending =
                    listOf("ses_foreign", "ses_orphan", "ses_other").map {
                        OpenCodePendingRequestSummary("per_$it", it)
                    },
                children = mapOf("ses_parent" to listOf("ses_foreign", "ses_orphan", "ses_other")),
                sessions =
                    mapOf(
                        "ses_foreign" to
                            OpenCodeSessionInfo("Child", "ses_parent", "ses_foreign", "/tmp/other"),
                        "ses_orphan" to
                            OpenCodeSessionInfo("Child", null, "ses_orphan", "/tmp/project"),
                        "ses_other" to
                            OpenCodeSessionInfo("Child", "ses_else", "ses_other", "/tmp/project"),
                    ),
                failedSessions = setOf("ses_foreign", "ses_orphan", "ses_other"),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun queuedRepliesRecheckTheLiveSessionRequestAndWorkspace() {
        val sessions = mutableMapOf<String, OpenCodeSessionInfo>()
        var current = true
        val fixture = fixture(sessions = sessions, workspaceCurrent = { current })
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.ask("ses_a", "per_foreign")
        sessions["ses_a"] = OpenCodeSessionInfo("Moved", null, "ses_a", "/tmp/other")
        fixture.drain()
        sessions.clear()
        fixture.ask("ses_a", "per_reassigned")
        fixture.pending["per_reassigned"] = "ses_other"
        fixture.drain()
        fixture.ask("ses_a", "per_gone")
        fixture.pending.remove("per_gone")
        fixture.drain()
        fixture.ask("ses_a", "per_untrusted")
        current = false
        fixture.drain()
        current = true
        fixture.ask("ses_a", "per_here")
        fixture.drain()
        assertEquals(listOf("per_here"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun invalidatedSessionsAndNewStreamsCannotReuseStaleParentLinks() {
        for (change in
            listOf("session.moved", "session.deleted", "session.archived", "reconnect")) {
            val fixture = fixture(failedSessions = setOf("ses_child"))
            fixture.responder.setSessionEnabled("ses_parent", true)
            fixture.drain()
            fixture.responder.eventReceived(
                sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
            )
            fixture.drain()
            assertTrue(fixture.responder.isEffectivelyEnabled("ses_child"))
            if (change == "reconnect") fixture.responder.connected(OpenCodeServerBackend.NATIVE_ID)
            else
                fixture.responder.eventReceived(
                    OpenCodeGlobalEvent(
                        "/tmp/other",
                        change,
                        "evt_2",
                        JsonParser.parseString("""{"sessionID":"ses_child"}""").asJsonObject,
                    ),
                )
            fixture.ask("ses_child", "per_queued")
            fixture.drain()
            assertTrue(fixture.replies.isEmpty())
            assertFalse(fixture.responder.isEffectivelyEnabled("ses_child"))
        }
    }

    @Test
    fun revokingTrustClearsLegacyApprovalsAndInFlightChildEvidence() {
        lateinit var fixture: Fixture
        fixture =
            fixture(
                failedSessions = setOf("ses_child"),
                workspaceCurrent = {
                    fixture.responder.clearApprovals()
                    true
                },
            )
        val responder = fixture.responder
        responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        responder.eventReceived(sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"))
        fixture.drain()
        assertTrue(responder.isEffectivelyEnabled("ses_child"))
        fixture.ask("ses_child", "per_queued")
        fixture.drain()
        assertTrue(fixture.replies.isEmpty())
        assertFalse(responder.isSessionEnabled("ses_parent"))
        assertFalse(responder.isEffectivelyEnabled("ses_child"))
        responder.setSessionEnabled("ses_parent", true)
        assertFalse(responder.isEffectivelyEnabled("ses_child"))
    }

    @Test
    fun classicArchiveRevokesAutoAcceptWhileOrdinarySessionUpdatesPreserveIt() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fun update(time: String) {
            fixture.responder.eventReceived(
                OpenCodeGlobalEvent(
                    "/tmp/project",
                    "session.updated",
                    "evt_change",
                    JsonParser.parseString(
                            """{"sessionID":"ses_a","info":{"id":"ses_a","time":$time}}""",
                        )
                        .asJsonObject,
                ),
            )
        }
        update("""{"created":1,"updated":2}""")
        assertTrue(fixture.responder.isSessionEnabled("ses_a"))
        fixture.ask("ses_a", "per_queued")
        update("""{"created":1,"updated":2,"archived":3}""")
        fixture.drain()
        assertFalse(fixture.responder.isSessionEnabled("ses_a"))
        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun lateOptOutAndLostAcknowledgementsNeverReplayAnAnsweredRequest() {
        lateinit var fixture: Fixture
        var cancel = true
        fixture =
            fixture(
                replyFailures = 1,
                workspaceCurrent = {
                    if (cancel) fixture.responder.setSessionEnabled("ses_a", false)
                    true
                },
            )
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.ask("ses_a", "per_cancel")
        fixture.drain()
        assertTrue(fixture.replies.isEmpty())
        fixture.pending.clear()
        cancel = false
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.ask("ses_a", "per_answered")
        fixture.tasks.removeFirst().run()
        fixture.pending.clear()
        fixture.drain()
        assertEquals(listOf("per_answered"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun childEvidenceCannotOverrideALaterMoveOrPassToAnotherProcess() {
        var connection = legacyConnection
        val sessions = mutableMapOf<String, OpenCodeSessionInfo>()
        val unavailable = mutableSetOf("ses_child")
        val fixture =
            fixture(
                connection = { connection },
                sessions = sessions,
                failedSessions = unavailable,
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        val created = sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent")
        fixture.responder.eventReceived(created)
        fixture.drain()
        connection = connection.copy(generation = 2)
        fixture.ask("ses_child", "per_restarted")
        fixture.drain()
        fixture.pending.clear()
        fixture.responder.eventReceived(created)
        fixture.drain()
        unavailable.clear()
        sessions["ses_child"] =
            OpenCodeSessionInfo("Moved", "ses_parent", "ses_child", "/tmp/other")
        fixture.ask("ses_child", "per_moved")
        fixture.drain()
        assertFalse(fixture.responder.isEffectivelyEnabled("ses_child"))
        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun cyclicAncestryCannotInheritEvenIfOneNodeWasEnabled() {
        val fixture = fixture(parents = mapOf("ses_a" to "ses_b", "ses_b" to "ses_a"))
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.responder.prepareSession("ses_b")
        fixture.ask("ses_b", "per_b")
        fixture.drain()
        assertFalse(fixture.responder.isLineagePrepared("ses_b"))
        assertFalse(fixture.responder.isEffectivelyEnabled("ses_b"))
        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun malformedLookupOrLostStreamCannotUseOldCreationEvidence() {
        for (cause in listOf("invalid", "timeout", "reconnect")) {
            lateinit var fixture: Fixture
            var reset = cause == "reconnect"
            val failure =
                when (cause) {
                    "invalid" ->
                        OpenCodeProtocolResult.Failure(
                            OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                        )
                    "timeout" ->
                        OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.TIMEOUT)
                    else ->
                        OpenCodeProtocolResult.Failure(
                            OpenCodeProtocolResult.Failure.Kind.HTTP,
                            404,
                        )
                }
            fixture =
                fixture(
                    failedSessions = setOf("ses_child"),
                    sessionFailure = failure,
                    workspaceCurrent = {
                        if (reset) {
                            reset = false
                            fixture.responder.connected(OpenCodeServerBackend.NATIVE_ID)
                        }
                        true
                    },
                )
            fixture.responder.setSessionEnabled("ses_parent", true)
            fixture.drain()
            fixture.responder.eventReceived(
                sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
            )
            fixture.drain()
            fixture.ask("ses_child", "per_child")
            fixture.drain()
            assertTrue(cause, fixture.replies.isEmpty())
        }
    }

    @Test
    fun repliesOnceOnlyForEnabledSession() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()

        fixture.ask("ses_b", "per_b")
        fixture.ask("ses_a", "per_a")
        fixture.drain()

        assertEquals(
            listOf(
                Reply(
                    "/tmp/project",
                    "ses_a",
                    "per_a",
                    OpenCodePermissionResponse.ONCE,
                ),
            ),
            fixture.replies,
        )
    }

    @Test
    fun nativeAutoAcceptDisablesLegacyWorkEvenAfterAQueuedReply() {
        var connection = legacyConnection
        val fixture = fixture(connection = { connection })
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.ask("ses_a", "per_queued")
        assertEquals(1, fixture.tasks.size)

        connection =
            connection.copy(
                version = "2.4.4",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                generation = 2,
            )
        assertFalse(fixture.responder.isAvailable())
        assertFalse(fixture.responder.isEffectivelyEnabled("ses_a"))
        fixture.responder.prepareSession("ses_b")
        fixture.responder.setSessionEnabled("ses_b", true)
        fixture.responder.connected(OpenCodeServerBackend.NATIVE_ID)
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_native"))
        assertFalse(fixture.responder.isSessionEnabled("ses_b"))
        assertEquals(1, fixture.tasks.size)

        fixture.drain()
        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun enablingSessionAnswersOnlyItsAlreadyPendingRequests() {
        val fixture =
            fixture(
                pending =
                    listOf(
                        OpenCodePendingRequestSummary("per_a", "ses_a"),
                        OpenCodePendingRequestSummary("per_b", "ses_b"),
                    ),
            )

        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()

        assertEquals(listOf("per_a"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun sessionTogglesRemainIndependent() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.responder.setSessionEnabled("ses_b", true)
        fixture.drain()
        fixture.responder.setSessionEnabled("ses_a", false)

        assertFalse(fixture.responder.isSessionEnabled("ses_a"))
        assertTrue(fixture.responder.isSessionEnabled("ses_b"))

        fixture.ask("ses_a", "per_a")
        fixture.ask("ses_b", "per_b")
        fixture.drain()

        assertEquals(listOf("per_b"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun disablingSessionCancelsQueuedReply() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.ask("ses_a", "per_a")
        fixture.responder.setSessionEnabled("ses_a", false)

        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun ignoresOtherDirectoriesAndMalformedRequests() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()

        fixture.responder.eventReceived(permissionEvent("/tmp/other", "ses_a", "per_other"))
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "bad", "per_bad"))
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "bad"))
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun sandboxAutoAcceptMatchesLiteralLinuxDirectoriesForEventsAndQueuedReplies() {
        val backend = "sbx:fixture"
        var directory = "/tmp/project"
        val fixture = fixture(backend = backend, directory = { directory })
        fun ask(path: String, id: String) {
            fixture.pending[id] = "ses_a"
            fixture.responder.eventReceived(
                permissionEvent(path, "ses_a", id).copy(backendId = backend),
            )
        }
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        ask("/tmp\\project", "per_other")
        ask("$directory\\", "per_another")
        ask("$directory/", "per_here")
        fixture.drain()
        assertEquals(listOf("per_here"), fixture.replies.map(Reply::requestID))
        ask(directory, "per_queued")
        directory = "/tmp\\project"
        fixture.drain()
        assertEquals(listOf("per_here"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun foreignEventsCannotReplyOrSeedPermissionLineage() {
        val fixture = fixture(failedSessions = setOf("ses_child"))
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.responder.eventReceived(
            permissionEvent("/tmp/project", "ses_a", "per_foreign").copy(backendId = "foreign"),
        )
        val created = sessionCreatedEvent("/tmp/project", "ses_child", "ses_a")
        fixture.responder.eventReceived(created.copy(backendId = "foreign"))
        fixture.responder.eventReceived(created.copy(directory = "/tmp/other"))
        fixture.ask("ses_child", "per_child")
        fixture.drain()
        assertTrue(fixture.replies.isEmpty())

        fixture.pending.clear()
        fixture.responder.eventReceived(created)
        fixture.ask("ses_child", "per_owned")
        fixture.drain()
        assertEquals(listOf("per_owned"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun reconnectReseedsAllEnabledSessions() {
        val fixture =
            fixture(
                pending =
                    listOf(
                        OpenCodePendingRequestSummary("per_a", "ses_a"),
                        OpenCodePendingRequestSummary("per_b", "ses_b"),
                        OpenCodePendingRequestSummary("per_c", "ses_c"),
                    ),
            )
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.responder.setSessionEnabled("ses_b", true)
        fixture.drain()
        fixture.replies.clear()

        fixture.responder.connected(OpenCodeServerBackend.NATIVE_ID)
        fixture.drain()

        assertEquals(listOf("per_a", "per_b"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun reconnectIgnoresForeignBackend() {
        val fixture = fixture(pending = listOf(OpenCodePendingRequestSummary("per_a", "ses_a")))
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.replies.clear()

        fixture.responder.connected("sbx:other")
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun parentEnableCoversChildSessionPermissions() {
        val fixture = fixture(parents = mapOf("ses_child" to "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.ask("ses_child", "per_child")
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
        assertTrue(fixture.responder.isEffectivelyEnabled("ses_child"))
        assertFalse(fixture.responder.isSessionEnabled("ses_child"))
    }

    @Test
    fun parentEnableCoversNestedGrandchildSessionPermissions() {
        val fixture =
            fixture(
                parents =
                    mapOf(
                        "ses_child" to "ses_parent",
                        "ses_grand" to "ses_child",
                    ),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.ask("ses_grand", "per_grand")
        fixture.drain()

        assertEquals(listOf("per_grand"), fixture.replies.map(Reply::requestID))
        assertTrue(fixture.responder.isEffectivelyEnabled("ses_grand"))
        assertFalse(fixture.responder.isSessionEnabled("ses_grand"))
    }

    @Test
    fun verifiedCreationLinksChildWhileSessionFetchIsUnavailable() {
        val fixture = fixture(failedSessions = setOf("ses_child", "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
        )
        fixture.ask("ses_child", "per_child")
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
        assertTrue(fixture.responder.isEffectivelyEnabled("ses_child"))
    }

    @Test
    fun verifiedCreationLinksNestedGrandchildWhileSessionFetchIsUnavailable() {
        val fixture = fixture(failedSessions = setOf("ses_parent", "ses_child", "ses_grand"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
        )
        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_grand", "ses_child"),
        )
        fixture.ask("ses_grand", "per_grand")
        fixture.drain()

        assertEquals(listOf("per_grand"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun sessionCreatedAfterAskSeedsPendingChild() {
        val fixture =
            fixture(
                pending = listOf(OpenCodePendingRequestSummary("per_child", "ses_child")),
                failedSessions = setOf("ses_child"),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        assertTrue(fixture.replies.isEmpty())

        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
        )
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun enablingParentPrefetchesChildrenWhenSessionGetFails() {
        val fixture =
            fixture(
                pending = listOf(OpenCodePendingRequestSummary("per_child", "ses_child")),
                failedSessions = setOf("ses_child"),
                children = mapOf("ses_parent" to listOf("ses_child")),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun enablingParentPrefetchesNestedGrandchildren() {
        val fixture =
            fixture(
                pending = listOf(OpenCodePendingRequestSummary("per_grand", "ses_grand")),
                failedSessions = setOf("ses_child", "ses_grand"),
                children =
                    mapOf(
                        "ses_parent" to listOf("ses_child"),
                        "ses_child" to listOf("ses_grand"),
                    ),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        assertEquals(listOf("per_grand"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun verifiedChildCanInheritWhileTheEnabledParentIsNotYetVisible() {
        val tasks = ArrayDeque<Runnable>()
        val replies = mutableListOf<Reply>()
        val pending = mutableListOf<OpenCodePendingRequestSummary>()
        val responder =
            OpenCodePermissionAutoResponder(
                projectDirectory = { "/tmp/project" },
                serverConnection = { legacyConnection },
                workspaceCurrent = { _, _ -> true },
                executeAsync = tasks::addLast,
                scheduleAsync = { _, _ -> },
                loadPending = { _, _, _ -> OpenCodeProtocolResult.Success(pending) },
                loadSession = { _, _, _, sessionID ->
                    when (sessionID) {
                        "ses_child" ->
                            OpenCodeProtocolResult.Success(
                                OpenCodeSessionInfo(
                                    title = sessionID,
                                    parentID = "ses_parent",
                                    id = sessionID,
                                    directory = "/tmp/project",
                                ),
                            )
                        else ->
                            OpenCodeProtocolResult.Failure(
                                OpenCodeProtocolResult.Failure.Kind.HTTP,
                                404,
                            )
                    }
                },
                loadChildren = { _, _, _, _ -> emptyList() },
                reply = { _, _, directory, sessionID, requestID, response ->
                    replies += Reply(directory, sessionID, requestID, response)
                    true
                },
            )
        responder.setSessionEnabled("ses_parent", true)
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
        pending += OpenCodePendingRequestSummary("per_child", "ses_child")
        responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_child"))
        while (tasks.isNotEmpty()) tasks.removeFirst().run()

        assertEquals(listOf("per_child"), replies.map(Reply::requestID))
    }

    @Test
    fun preparingChildReflectsEnabledParentBeforePermissionArrives() {
        val fixture = fixture(parents = mapOf("ses_child" to "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.responder.prepareSession("ses_child")
        fixture.drain()

        assertTrue(fixture.responder.isEffectivelyEnabled("ses_child"))
    }

    @Test
    fun partialLineageStillReflectsKnownEnabledParent() {
        val fixture =
            fixture(
                parents =
                    mapOf(
                        "ses_child" to "ses_parent",
                        "ses_parent" to "ses_grandparent",
                    ),
                failedSessions = setOf("ses_parent"),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.responder.prepareSession("ses_child")
        fixture.drain()

        assertTrue(fixture.responder.isEffectivelyEnabled("ses_child"))
        assertFalse(fixture.responder.isLineagePrepared("ses_child"))
    }

    @Test
    fun disablingInheritedChildToggleExcludesOnlyThatChild() {
        val fixture =
            fixture(
                parents =
                    mapOf(
                        "ses_child" to "ses_parent",
                        "ses_sibling" to "ses_parent",
                    ),
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        fixture.responder.prepareSession("ses_child")
        fixture.responder.prepareSession("ses_sibling")
        fixture.drain()

        fixture.responder.setEffectivelyEnabled("ses_child", false)

        assertTrue(fixture.responder.isSessionEnabled("ses_parent"))
        assertFalse(fixture.responder.isEffectivelyEnabled("ses_child"))
        assertTrue(fixture.responder.isEffectivelyEnabled("ses_sibling"))
    }

    @Test
    fun childDisableOverridesOverlappingParentAndChildEnables() {
        val fixture = fixture(parents = mapOf("ses_child" to "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.responder.setSessionEnabled("ses_child", true)
        fixture.drain()
        fixture.responder.prepareSession("ses_child")
        fixture.drain()

        fixture.responder.setEffectivelyEnabled("ses_child", false)

        assertTrue(fixture.responder.isSessionEnabled("ses_parent"))
        assertFalse(fixture.responder.isSessionEnabled("ses_child"))
        assertFalse(fixture.responder.isEffectivelyEnabled("ses_child"))
    }

    @Test
    fun enablingParentAnswersPendingChildRequests() {
        val fixture =
            fixture(
                pending =
                    listOf(
                        OpenCodePendingRequestSummary("per_child", "ses_child"),
                        OpenCodePendingRequestSummary("per_other", "ses_other"),
                    ),
                parents = mapOf("ses_child" to "ses_parent"),
            )

        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun enabledParentDoesNotCoverAnotherParentsChild() {
        val fixture =
            fixture(
                parents =
                    mapOf(
                        "ses_child_a" to "ses_parent_a",
                        "ses_child_b" to "ses_parent_b",
                    ),
            )
        fixture.responder.setSessionEnabled("ses_parent_a", true)
        fixture.drain()

        fixture.ask("ses_child_b", "per_child_b")
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun disablingParentStopsChildReplies() {
        val fixture = fixture(parents = mapOf("ses_child" to "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        fixture.responder.setSessionEnabled("ses_parent", false)

        fixture.ask("ses_child", "per_child")
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun retriesTransientPendingListFailure() {
        val fixture =
            fixture(
                pending = listOf(OpenCodePendingRequestSummary("per_a", "ses_a")),
                pendingFailures = 1,
            )

        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()

        assertEquals(listOf("per_a"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun retriesTransientLineageFailure() {
        val fixture =
            fixture(
                parents = mapOf("ses_child" to "ses_parent"),
                sessionFailures = 1,
            )
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.ask("ses_child", "per_child")
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun enablingParentRetriesPendingChildLineageFailure() {
        val fixture =
            fixture(
                pending = listOf(OpenCodePendingRequestSummary("per_child", "ses_child")),
                parents = mapOf("ses_child" to "ses_parent"),
                sessionFailures = 1,
            )

        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun retriesTransientReplyFailure() {
        val fixture = fixture(replyFailures = 1)
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()

        fixture.ask("ses_a", "per_a")
        fixture.drain()

        assertEquals(listOf("per_a", "per_a"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun disposeCancelsQueuedReply() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.ask("ses_a", "per_a")

        fixture.responder.dispose()
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    private inner class Fixture(
        val responder: OpenCodePermissionAutoResponder,
        val tasks: ArrayDeque<Runnable>,
        val replies: MutableList<Reply>,
        val pending: MutableMap<String, String>,
    ) {
        fun ask(session: String, id: String) {
            pending[id] = session
            responder.eventReceived(permissionEvent("/tmp/project", session, id))
        }

        fun drain() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private fun fixture(
        pending: List<OpenCodePendingRequestSummary> = emptyList(),
        parents: Map<String, String?> = emptyMap(),
        children: Map<String, List<String>> = emptyMap(),
        sessions: Map<String, OpenCodeSessionInfo> = emptyMap(),
        workspaceCurrent: () -> Boolean = { true },
        pendingFailures: Int = 0,
        sessionFailures: Int = 0,
        replyFailures: Int = 0,
        failedSessions: Set<String> = emptySet(),
        sessionFailure: OpenCodeProtocolResult.Failure =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 404),
        backend: String = OpenCodeServerBackend.NATIVE_ID,
        directory: () -> String = { "/tmp/project" },
        connection: () -> OpenCodeServerConnection? = { legacyConnection },
    ): Fixture {
        val tasks = ArrayDeque<Runnable>()
        val replies = mutableListOf<Reply>()
        val live = pending.associate { it.id to it.sessionID }.toMutableMap()
        var remainingPendingFailures = pendingFailures
        var remainingSessionFailures = sessionFailures
        var remainingReplyFailures = replyFailures
        val responder =
            OpenCodePermissionAutoResponder(
                projectDirectory = directory,
                backendId = { backend },
                serverConnection = connection,
                workspaceCurrent = { _, _ -> workspaceCurrent() },
                executeAsync = tasks::addLast,
                scheduleAsync = { _, task -> tasks.addLast(task) },
                loadPending = { _, _, _ ->
                    if (remainingPendingFailures-- > 0) {
                        OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.IO)
                    } else {
                        OpenCodeProtocolResult.Success(
                            live.map { OpenCodePendingRequestSummary(it.key, it.value) },
                        )
                    }
                },
                loadSession = { _, _, _, sessionID ->
                    if (sessionID in failedSessions || remainingSessionFailures-- > 0) {
                        sessionFailure
                    } else {
                        OpenCodeProtocolResult.Success(
                            sessions[sessionID]
                                ?: OpenCodeSessionInfo(
                                    title = sessionID,
                                    parentID =
                                        parents[sessionID]
                                            ?: children.entries
                                                .firstOrNull { sessionID in it.value }
                                                ?.key,
                                    id = sessionID,
                                    directory = directory(),
                                ),
                        )
                    }
                },
                loadChildren = { _, _, _, sessionID ->
                    children[sessionID].orEmpty().map { childID ->
                        sessions[childID]
                            ?: OpenCodeSessionInfo(
                                title = childID,
                                parentID = sessionID,
                                id = childID,
                                directory = directory(),
                            )
                    }
                },
                reply = { _, _, directory, sessionID, requestID, response ->
                    replies += Reply(directory, sessionID, requestID, response)
                    remainingReplyFailures-- <= 0
                },
            )
        return Fixture(responder, tasks, replies, live)
    }

    private fun permissionEvent(
        directory: String,
        sessionID: String,
        requestID: String,
    ): OpenCodeGlobalEvent {
        return OpenCodeGlobalEvent(
            directory,
            "permission.asked",
            "evt_1",
            JsonParser.parseString("""{"id":"$requestID","sessionID":"$sessionID"}""").asJsonObject,
        )
    }

    private fun sessionCreatedEvent(
        directory: String,
        sessionID: String,
        parentID: String,
    ): OpenCodeGlobalEvent {
        return OpenCodeGlobalEvent(
            directory,
            "session.created",
            "evt_created",
            JsonParser.parseString(
                    """{"sessionID":"$sessionID","info":{"id":"$sessionID","title":"$sessionID","parentID":"$parentID","directory":"$directory"}}""",
                )
                .asJsonObject,
        )
    }
}
