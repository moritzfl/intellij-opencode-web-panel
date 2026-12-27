package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventStream
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeNotificationEventProcessorTest {

    private val sessions = mutableMapOf<String, OpenCodeSessionInfo>()
    private var now = 1_000_000L
    private val fetchedSessions = mutableListOf<String>()
    private val processor =
        OpenCodeNotificationEventProcessor(
            fetchSession = { _, sessionID ->
                fetchedSessions.add(sessionID)
                sessions[sessionID]?.let { if (it.id.isEmpty()) it.copy(id = sessionID) else it }
            },
            nowMillis = { now },
        )

    private fun OpenCodeNotificationEventProcessor.process(
        event: OpenCodeGlobalEvent,
        idleScope: String = "current",
    ) = process(event, OpenCodeNotificationServerIdentity(1, idleScope, 0, "/tmp/project"))

    private fun event(
        type: String,
        propertiesJson: String = "{}",
        recordId: String = "",
    ): OpenCodeGlobalEvent {
        val properties = JsonParser.parseString(propertiesJson).asJsonObject as JsonObject
        return OpenCodeGlobalEvent("/tmp/project", type, recordId, properties)
    }

    private fun notify(
        outcome: OpenCodeNotificationEventProcessor.Outcome?,
    ): OpenCodeServerProtocol.SystemNotificationPayload {
        return (outcome as OpenCodeNotificationEventProcessor.Outcome.Notify).payload
    }

    @Test
    fun answeredRequestsDismissByRequestKey() {
        for (type in listOf("permission.replied", "question.replied", "question.rejected")) {
            val outcome = processor.process(event(type, """{"requestID":"per_1"}"""))
            assertEquals(
                OpenCodeNotificationEventProcessor.Outcome.Dismiss("request:per_1"),
                outcome,
            )
        }
        assertNull(processor.process(event("permission.replied", "{}")))
        assertNull(
            processor.process(event("permission.replied", """{"requestID":"per/../evil"}""")),
        )
    }

    @Test
    fun busySessionsDismissBySessionKey() {
        val outcome =
            processor.process(
                event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""),
            )
        assertEquals(OpenCodeNotificationEventProcessor.Outcome.Dismiss("session:ses_1"), outcome)

        val retry =
            processor.process(
                event("session.status", """{"sessionID":"ses_1","status":{"type":"retry"}}"""),
            )
        assertEquals(OpenCodeNotificationEventProcessor.Outcome.Dismiss("session:ses_1"), retry)
    }

    @Test
    fun idleSessionNotifiesWithSessionTitle() {
        sessions["ses_1"] = OpenCodeSessionInfo("Fix the build", parentID = null)

        val payload =
            notify(
                processor.process(
                    event(
                        "session.status",
                        """{"sessionID":"ses_1","status":{"type":"idle"}}""",
                        recordId = "evt_1",
                    ),
                ),
            )

        assertEquals("Response ready", payload.title)
        assertEquals("Fix the build", payload.body)
        assertEquals("session", payload.kind)
        assertEquals("ses_1", payload.sessionID)
        assertEquals("evt_1", payload.id)
        assertEquals(
            OpenCodeServerProtocol.buildSessionRoute("/tmp/project", "ses_1"),
            payload.route,
        )
    }

    @Test
    fun pairedIdleEventsMergeWithinWindowButNotBeyond() {
        sessions["ses_1"] = OpenCodeSessionInfo("Fix the build", parentID = null)

        assertTrue(
            processor.process(event("session.idle", """{"sessionID":"ses_1"}"""))
                is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )
        // The paired session.status idle event arrives moments later and must merge.
        now += 100
        assertNull(
            processor.process(
                event("session.status", """{"sessionID":"ses_1","status":{"type":"idle"}}"""),
            ),
        )
        // A genuine re-idle after the merge window must notify again.
        now += 5_000
        assertTrue(
            processor.process(event("session.idle", """{"sessionID":"ses_1"}"""))
                is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )
    }

    @Test
    fun cliExecutionOutcomesDistinguishFailureAndCancellationFromReady() {
        val scope =
            OpenCodeNotificationServerIdentity(
                1,
                "current",
                0,
                "/tmp/project",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
            )
        sessions["ses_1"] = OpenCodeSessionInfo("Build", parentID = null)
        fun execution(outcome: String, extra: String = "") =
            processor.process(
                checkNotNull(
                    OpenCodeGlobalEventStream.parseCliEvent(
                        """{"id":"evt_$outcome","type":"session.execution.$outcome","data":{"sessionID":"ses_1"$extra}}""",
                        scope.directory,
                    ),
                ),
                scope,
            )
        for (reason in listOf("user", "shutdown", "superseded", "inactivity")) {
            execution("started")
            assertNull(execution("interrupted", ""","reason":"$reason""""))
        }
        assertTrue(fetchedSessions.isEmpty())
        execution("started")
        val failed =
            notify(
                execution(
                    "failed",
                    ""","error":{"type":"provider.invalid-request","message":"private input","response":{"body":"private response"}}""",
                ),
            )
        assertEquals("Session error", failed.title)
        assertEquals("error", failed.kind)
        assertEquals("ses_1", failed.sessionID)
        assertTrue(failed.body.contains("Build"))
        assertFalse(failed.body.contains("private"))
        execution("started")
        assertEquals("Response ready", notify(execution("succeeded")).title)
        sessions["ses_1"] = OpenCodeSessionInfo("Subtask", parentID = "ses_parent")
        assertNull(execution("failed"))
    }

    @Test
    fun classicErrorsAndCancellationsConsumeFollowingIdlePairsUntilTheNextTurn() {
        sessions["ses_1"] = OpenCodeSessionInfo("Build", parentID = null)
        fun status(value: String) =
            processor.process(
                event("session.status", """{"sessionID":"ses_1","status":{"type":"$value"}}"""),
            )
        fun error(name: String) =
            processor.process(
                event(
                    "session.error",
                    """{"sessionID":"ses_1","error":{"name":"$name","data":{}}}""",
                ),
            )
        fun duplicateIdles() {
            repeat(2) {
                assertNull(status("idle"))
                assertNull(processor.process(event("session.idle", """{"sessionID":"ses_1"}""")))
            }
        }
        status("busy")
        assertNull(error("MessageAbortedError"))
        duplicateIdles()
        assertTrue(fetchedSessions.isEmpty())
        status("busy")
        assertEquals("Session error", notify(error("APIError")).title)
        now += 10_000
        duplicateIdles()
        assertEquals(listOf("ses_1"), fetchedSessions)
        status("busy")
        assertEquals("Response ready", notify(status("idle")).title)
        duplicateIdles()
        status("retry")
        assertEquals("Response ready", notify(status("idle")).title)
        assertEquals(3, fetchedSessions.size)
    }

    @Test
    fun unavailableSessionOnErrorCannotTurnTheNextIdleIntoSuccess() {
        assertNull(processor.process(event("session.error", """{"sessionID":"ses_1"}""")))
        sessions["ses_1"] = OpenCodeSessionInfo("Recovered", parentID = null)
        val idle = event("session.idle", """{"sessionID":"ses_1"}""")
        assertNull(processor.process(idle))
        assertEquals("Response ready", notify(processor.process(idle, idleScope = "other")).title)
        processor.reset()
        assertEquals("Response ready", notify(processor.process(idle)).title)
    }

    @Test
    fun lifecycleResetClearsIdleMergeState() {
        sessions["ses_1"] = OpenCodeSessionInfo("Fix the build", parentID = null)
        assertTrue(
            processor.process(event("session.idle", """{"sessionID":"ses_1"}"""))
                is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )

        processor.reset()

        assertTrue(
            processor.process(event("session.idle", """{"sessionID":"ses_1"}"""))
                is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )
    }

    @Test
    fun idleMergeStateIsScopedToServerIdentity() {
        sessions["ses_1"] = OpenCodeSessionInfo("Fix the build", parentID = null)

        assertTrue(
            processor.process(event("session.idle", """{"sessionID":"ses_1"}"""), idleScope = "old")
                is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )
        assertTrue(
            processor.process(event("session.idle", """{"sessionID":"ses_1"}"""), idleScope = "new")
                is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )
    }

    @Test
    fun idleNotificationsSkipUnknownAndChildSessions() {
        assertNull(processor.process(event("session.idle", """{"sessionID":"ses_unknown"}""")))

        // A failed lookup must not consume the paired idle event's dedupe opportunity.
        sessions["ses_unknown"] = OpenCodeSessionInfo("Recovered", parentID = null)
        assertTrue(
            processor.process(
                event("session.status", """{"sessionID":"ses_unknown","status":{"type":"idle"}}"""),
            ) is OpenCodeNotificationEventProcessor.Outcome.Notify,
        )

        now += 10_000
        sessions["ses_child"] = OpenCodeSessionInfo("Subtask", parentID = "ses_parent")
        assertNull(processor.process(event("session.idle", """{"sessionID":"ses_child"}""")))
    }

    @Test
    fun sessionErrorUsesSafeCategoriesAndSkipsChildSessions() {
        sessions["ses_x"] = OpenCodeSessionInfo("", null)
        val payload =
            notify(
                processor.process(
                    event("session.error", """{"sessionID":"ses_x","error":"boom"}"""),
                ),
            )
        assertEquals("Session error", payload.title)
        assertEquals("See OpenCode for details", payload.body)

        val objectError =
            notify(
                processor.process(
                    event(
                        "session.error",
                        """{"error":{"name":"APIError","data":{"message":"provider failed"}}}""",
                    ),
                ),
            )
        assertEquals("The provider returned an error", objectError.body)

        val namedError =
            notify(
                processor.process(
                    event(
                        "session.error",
                        """{"error":{"name":"ContextOverflowError","data":{}}}""",
                    ),
                ),
            )
        assertEquals("The conversation exceeded the model’s context limit", namedError.body)

        sessions["ses_known"] = OpenCodeSessionInfo("Fix the build", parentID = null)
        val titledError =
            notify(
                processor.process(
                    event(
                        "session.error",
                        """{"sessionID":"ses_known","error":{"name":"APIError","data":{"message":"provider failed"}}}""",
                    ),
                ),
            )
        assertEquals("Fix the build: The provider returned an error", titledError.body)
        assertFalse(titledError.toString().contains("provider failed"))

        val defaultBody = notify(processor.process(event("session.error", "{}")))
        assertEquals("See OpenCode for details", defaultBody.body)
        assertEquals(
            OpenCodeServerProtocol.buildSessionRoute("/tmp/project", null),
            defaultBody.route,
        )

        sessions["ses_child"] = OpenCodeSessionInfo("Subtask", parentID = "ses_parent")
        assertNull(processor.process(event("session.error", """{"sessionID":"ses_child"}""")))
    }

    @Test
    fun permissionAndQuestionRequestsCarryRequestId() {
        sessions["ses_1"] = OpenCodeSessionInfo("Fix the build", parentID = null)

        val permission =
            notify(
                processor.process(
                    event("permission.asked", """{"id":"per_1","sessionID":"ses_1"}"""),
                ),
            )
        assertEquals("Permission required", permission.title)
        assertEquals("Fix the build in project needs permission", permission.body)
        assertEquals("permission", permission.kind)
        assertEquals("per_1", permission.requestID)
        assertTrue(OpenCodeServerProtocol.isPermissionNotification(permission))
        assertFalse(permission.canReviewPermission)

        sessions["ses_untitled"] = OpenCodeSessionInfo("", null)
        val question =
            notify(
                processor.process(
                    event("question.asked", """{"id":"que_1","sessionID":"ses_untitled"}"""),
                ),
            )
        assertEquals("Question", question.title)
        assertEquals("New session in project has a question", question.body)
        assertEquals("question", question.kind)
    }

    @Test
    fun liveAndRestoredPermissionsOnlyOfferReviewWithReadableScopeAndPromptAccess() {
        val legacy = OpenCodeNotificationServerIdentity(1, "current", 0, "/tmp/project")
        val modern = legacy.copy(wireProtocol = OpenCodeWireProtocol.V2_CLI)
        val fields = """"id":"per_1","sessionID":"ses_1""""
        val read =
            event("permission.asked", """{$fields,"permission":"read","patterns":["file"]}""")
        val edit = event("permission.asked", """{$fields,"action":"edit","resources":["file"]}""")
        val restored =
            OpenCodePendingNotificationRequest("permission.asked", "per_1", "ses_1", true)
        val session = OpenCodeSessionInfo("Build", null, projectID = "global")
        sessions["ses_1"] = session
        assertTrue(notify(processor.process(read, legacy)).canReviewPermission)
        assertFalse(notify(processor.process(edit, modern)).canReviewPermission)
        assertFalse(notify(processor.pending(restored, modern)).canReviewPermission)
        sessions["ses_1"] = session.copy(projectID = "project")
        assertTrue(notify(processor.process(edit, modern)).canReviewPermission)
        assertEquals(
            notify(processor.process(edit, modern)),
            notify(processor.pending(restored, modern)),
        )
        assertFalse(
            notify(processor.pending(restored.copy(reviewable = false), modern))
                .canReviewPermission,
        )
        assertFalse(notify(processor.process(read, modern)).canReviewPermission)
        assertFalse(notify(processor.process(edit, legacy)).canReviewPermission)
    }

    @Test
    fun requestsRequireAValidIdAndAnActiveSessionFromTheSameBackend() {
        val asked = event("permission.asked", """{"id":"per_1","sessionID":"ses_1"}""")
        for (invalid in
            listOf(
                """{"sessionID":"ses_1"}""",
                """{"id":"per_1","sessionID":"other"}""",
                """{"id":"per_","sessionID":"ses_1"}""",
                """{"id":"que_1","sessionID":"ses_1"}""",
            )) assertNull(processor.process(event("permission.asked", invalid)))
        assertNull(processor.process(asked.copy(backendId = "service:other")))
        assertNull(processor.process(asked.copy(directory = "/other")))
        assertTrue(fetchedSessions.isEmpty())
        assertNull(processor.process(asked))
        sessions["ses_1"] = OpenCodeSessionInfo("Another conversation", null, "ses_2")
        assertNull(processor.process(asked))
        sessions["ses_1"] = OpenCodeSessionInfo("Archived", null, archived = true)
        assertNull(processor.process(asked))
    }

    @Test
    fun irrelevantEventsAreIgnoredWithoutSessionLookups() {
        assertNull(processor.process(event("message.part.updated", """{"sessionID":"ses_1"}""")))
        assertNull(processor.process(event("session.status", """{"sessionID":"ses_1"}""")))
        assertTrue(fetchedSessions.isEmpty())
    }

    @Test
    fun fallbackIdIsStablePerEventContent() {
        sessions["ses_1"] = OpenCodeSessionInfo("Fix the build", parentID = null)
        val first = notify(processor.process(event("session.idle", """{"sessionID":"ses_1"}""")))
        now += 10_000
        val second = notify(processor.process(event("session.idle", """{"sessionID":"ses_1"}""")))
        assertEquals(first.id, second.id)
        assertTrue(first.id.contains("session.idle"))
    }
}
