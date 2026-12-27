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
    fun repliesOnceOnlyForEnabledSession() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_b", "per_b"))
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_a"))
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
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_queued"))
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

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_a"))
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_b", "per_b"))
        fixture.drain()

        assertEquals(listOf("per_b"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun disablingSessionCancelsQueuedReply() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_a"))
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
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.responder.eventReceived(
            permissionEvent("/tmp/project", "ses_a", "per_foreign").copy(backendId = "foreign"),
        )
        val created =
            OpenCodeGlobalEvent(
                "/tmp/project",
                "session.created",
                "evt_child",
                JsonParser.parseString("""{"info":{"id":"ses_child","parentID":"ses_a"}}""")
                    .asJsonObject,
            )
        fixture.responder.eventReceived(created.copy(backendId = "foreign"))
        fixture.responder.eventReceived(created.copy(directory = "/tmp/other"))
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_child"))
        fixture.drain()
        assertTrue(fixture.replies.isEmpty())

        fixture.responder.eventReceived(created)
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_owned"))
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

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_child"))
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

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_grand", "per_grand"))
        fixture.drain()

        assertEquals(listOf("per_grand"), fixture.replies.map(Reply::requestID))
        assertTrue(fixture.responder.isEffectivelyEnabled("ses_grand"))
        assertFalse(fixture.responder.isSessionEnabled("ses_grand"))
    }

    @Test
    fun sessionCreatedLinksChildWithoutSessionFetch() {
        val fixture = fixture(failedSessions = setOf("ses_child", "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
        )
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_child"))
        fixture.drain()

        assertEquals(listOf("per_child"), fixture.replies.map(Reply::requestID))
        assertTrue(fixture.responder.isEffectivelyEnabled("ses_child"))
    }

    @Test
    fun sessionCreatedLinksNestedGrandchildWithoutSessionFetch() {
        val fixture = fixture(failedSessions = setOf("ses_parent", "ses_child", "ses_grand"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()

        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_child", "ses_parent"),
        )
        fixture.responder.eventReceived(
            sessionCreatedEvent("/tmp/project", "ses_grand", "ses_child"),
        )
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_grand", "per_grand"))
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
    fun partialLineageOnAskRepliesWithoutWaitingForAncestorFetch() {
        val tasks = ArrayDeque<Runnable>()
        val replies = mutableListOf<Reply>()
        val responder =
            OpenCodePermissionAutoResponder(
                projectDirectory = { "/tmp/project" },
                serverConnection = { legacyConnection },
                executeAsync = tasks::addLast,
                scheduleAsync = { _, _ -> },
                loadPending = { _, _, _ -> OpenCodeProtocolResult.Success(emptyList()) },
                loadSession = { _, _, _, sessionID ->
                    when (sessionID) {
                        "ses_child" ->
                            OpenCodeSessionInfo(
                                title = sessionID,
                                parentID = "ses_parent",
                                id = sessionID,
                            )
                        else -> null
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

        fixture.responder.eventReceived(
            permissionEvent("/tmp/project", "ses_child_b", "per_child_b"),
        )
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    @Test
    fun disablingParentStopsChildReplies() {
        val fixture = fixture(parents = mapOf("ses_child" to "ses_parent"))
        fixture.responder.setSessionEnabled("ses_parent", true)
        fixture.drain()
        fixture.responder.setSessionEnabled("ses_parent", false)

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_child"))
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

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_child", "per_child"))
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

        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_a"))
        fixture.drain()

        assertEquals(listOf("per_a", "per_a"), fixture.replies.map(Reply::requestID))
    }

    @Test
    fun disposeCancelsQueuedReply() {
        val fixture = fixture()
        fixture.responder.setSessionEnabled("ses_a", true)
        fixture.drain()
        fixture.responder.eventReceived(permissionEvent("/tmp/project", "ses_a", "per_a"))

        fixture.responder.dispose()
        fixture.drain()

        assertTrue(fixture.replies.isEmpty())
    }

    private class Fixture(
        val responder: OpenCodePermissionAutoResponder,
        val tasks: ArrayDeque<Runnable>,
        val replies: MutableList<Reply>,
    ) {
        fun drain() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private fun fixture(
        pending: List<OpenCodePendingRequestSummary> = emptyList(),
        parents: Map<String, String?> = emptyMap(),
        children: Map<String, List<String>> = emptyMap(),
        pendingFailures: Int = 0,
        sessionFailures: Int = 0,
        replyFailures: Int = 0,
        failedSessions: Set<String> = emptySet(),
        backend: String = OpenCodeServerBackend.NATIVE_ID,
        directory: () -> String = { "/tmp/project" },
        connection: () -> OpenCodeServerConnection? = { legacyConnection },
    ): Fixture {
        val tasks = ArrayDeque<Runnable>()
        val replies = mutableListOf<Reply>()
        var remainingPendingFailures = pendingFailures
        var remainingSessionFailures = sessionFailures
        var remainingReplyFailures = replyFailures
        val responder =
            OpenCodePermissionAutoResponder(
                projectDirectory = directory,
                backendId = { backend },
                serverConnection = connection,
                executeAsync = tasks::addLast,
                scheduleAsync = { _, task -> tasks.addLast(task) },
                loadPending = { _, _, _ ->
                    if (remainingPendingFailures-- > 0) {
                        OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.IO)
                    } else {
                        OpenCodeProtocolResult.Success(pending)
                    }
                },
                loadSession = { _, _, _, sessionID ->
                    if (sessionID in failedSessions || remainingSessionFailures-- > 0) {
                        null
                    } else if (
                        !parents.containsKey(sessionID) &&
                            sessionID !in parents.values.filterNotNull()
                    ) {
                        // Unknown session: still resolve as a root so walk terminates.
                        OpenCodeSessionInfo(
                            title = sessionID,
                            parentID = null,
                            id = sessionID,
                        )
                    } else {
                        OpenCodeSessionInfo(
                            title = sessionID,
                            parentID = parents[sessionID],
                            id = sessionID,
                        )
                    }
                },
                loadChildren = { _, _, _, sessionID ->
                    children[sessionID].orEmpty().map { childID ->
                        OpenCodeSessionInfo(
                            title = childID,
                            parentID = sessionID,
                            id = childID,
                        )
                    }
                },
                reply = { _, _, directory, sessionID, requestID, response ->
                    replies += Reply(directory, sessionID, requestID, response)
                    remainingReplyFailures-- <= 0
                },
            )
        return Fixture(responder, tasks, replies)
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
                    """{"sessionID":"$sessionID","info":{"id":"$sessionID","title":"$sessionID","parentID":"$parentID"}}""",
                )
                .asJsonObject,
        )
    }
}
