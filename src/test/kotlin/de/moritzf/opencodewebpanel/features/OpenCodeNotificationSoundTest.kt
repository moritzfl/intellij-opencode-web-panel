package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonParser
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventStream
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeNotificationSoundTest {

    private val played = mutableListOf<String?>()
    private val sessions = mutableMapOf<String, OpenCodeSessionInfo>()
    private val defaults = OpenCodeSoundSettings()

    private val seen = mutableListOf<String>()
    private val generations = mutableMapOf<String, Long>()
    private val processor =
        OpenCodeNotificationEventProcessor(
            fetchSession = { owner, id ->
                seen += owner.backendId
                sessions[id]?.copy(id = id)
            },
        )

    private fun event(
        type: String,
        propertiesJson: String = "{}",
        backendId: String = OpenCodeServerBackend.NATIVE_ID,
    ): OpenCodeGlobalEvent {
        val properties = JsonParser.parseString(propertiesJson).asJsonObject
        return OpenCodeGlobalEvent("/tmp/project", type, "", properties, backendId = backendId)
    }

    private fun handle(
        event: OpenCodeGlobalEvent,
        settings: OpenCodeSoundSettings = defaults,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ) {
        val identity =
            OpenCodeNotificationServerIdentity(
                generations[event.backendId] ?: 1L,
                "current",
                0,
                "/tmp/project",
                event.backendId,
                wireProtocol,
                useIdeSounds = true,
            )
        if (event.invalidatesSession) {
            processor.invalidate(identity, checkNotNull(event.sessionID))
            return
        }
        val outcome =
            processor.process(event, identity) as? OpenCodeNotificationEventProcessor.Outcome.Notify
                ?: return
        OpenCodeAlertPreferences(settings, open = sessions.keys)
            .soundId(outcome, identity)
            ?.let(played::add)
    }

    @Test
    fun idleStatusPlaysAgentSoundOncePerBusyTransition() {
        sessions["ses_1"] = OpenCodeSessionInfo("Done", parentID = null)
        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"idle"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_AGENT), played)

        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        assertEquals(
            listOf(OpenCodeSoundSettings.DEFAULT_AGENT, OpenCodeSoundSettings.DEFAULT_AGENT),
            played,
        )
    }

    @Test
    fun cliPlaysOneErrorOnFailureAndNothingOnInterruption() {
        sessions["ses_1"] = OpenCodeSessionInfo("Main", parentID = null)
        fun execution(outcome: String, extra: String = "") =
            handle(
                checkNotNull(
                    OpenCodeGlobalEventStream.parseCliEvent(
                        """{"id":"evt_$outcome","type":"session.execution.$outcome","data":{"sessionID":"ses_1"$extra}}""",
                        "/tmp/project",
                    ),
                ),
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
            )
        execution("started")
        execution("interrupted", ""","reason":"user"""")
        handle(
            event("session.idle", """{"sessionID":"ses_1"}"""),
            wireProtocol = OpenCodeWireProtocol.V2_CLI,
        )
        assertTrue(played.isEmpty())
        assertTrue(seen.isEmpty())
        execution("started")
        execution("failed", ""","error":{"type":"provider.timeout","message":"Timeout"}""")
        handle(
            event("session.idle", """{"sessionID":"ses_1"}"""),
            wireProtocol = OpenCodeWireProtocol.V2_CLI,
        )
        assertEquals(listOf(defaults.errors), played)
        assertEquals(1, seen.size)
        execution("started")
        execution("succeeded")
        assertEquals(listOf(defaults.errors, defaults.agent), played)
    }

    @Test
    fun classicErrorsConsumeBusyEvenWhenCancelledMutedOrUnresolved() {
        sessions["ses_1"] = OpenCodeSessionInfo("Main", parentID = null)
        fun error(name: String, enabled: Boolean = true) {
            handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
            handle(
                event("session.error", """{"sessionID":"ses_1","error":{"name":"$name"}}"""),
                defaults.copy(errorsEnabled = enabled),
            )
            handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"idle"}}"""))
            handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        }
        error("MessageAbortedError")
        error("APIError", enabled = false)
        assertTrue(played.isEmpty())
        error("APIError")
        sessions.clear()
        error("APIError")
        sessions["ses_1"] = OpenCodeSessionInfo("Main", parentID = null)
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        assertEquals(listOf(defaults.errors), played)
    }

    @Test
    fun archivedAndInvalidatedSessionsCannotPlayOldCues() {
        val busy = event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}""")
        val idle = event("session.idle", """{"sessionID":"ses_1"}""")
        sessions["ses_1"] = OpenCodeSessionInfo("Archived", null, archived = true)
        handle(busy)
        handle(idle)
        handle(event("session.error", """{"sessionID":"ses_1"}"""))
        sessions["ses_1"] = OpenCodeSessionInfo("Restored", null)
        handle(busy)
        handle(event("session.archived", """{"sessionID":"ses_1"}"""))
        handle(idle)
        assertTrue(played.isEmpty())
    }

    @Test
    fun startupIdleEventsDoNotSpillIntoFirstConversation() {
        sessions["ses_1"] = OpenCodeSessionInfo("Already idle", parentID = null)
        sessions["ses_2"] = OpenCodeSessionInfo("Also idle", parentID = null)

        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"idle"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        handle(event("session.status", """{"sessionID":"ses_2","status":{"type":"idle"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_2"}"""))

        assertTrue(played.isEmpty())

        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"idle"}}"""))

        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_AGENT), played)
    }

    @Test
    fun skipsChildSessionsAndUnresolvedSessionsForAgent() {
        sessions["ses_child"] = OpenCodeSessionInfo("sub", parentID = "ses_parent")
        handle(event("session.status", """{"sessionID":"ses_child","status":{"type":"busy"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_child"}"""))
        handle(event("session.status", """{"sessionID":"ses_missing","status":{"type":"busy"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_missing"}"""))
        assertTrue(played.isEmpty())
    }

    @Test
    fun failedSessionLookupKeepsBusyForRetryAndTransientReconnect() {
        generations[OpenCodeServerBackend.NATIVE_ID] = 1
        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        assertTrue(played.isEmpty())

        generations[OpenCodeServerBackend.NATIVE_ID] = 1
        sessions["ses_1"] = OpenCodeSessionInfo("Done", parentID = null)
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_AGENT), played)

        handle(event("session.status", """{"sessionID":"ses_2","status":{"type":"busy"}}"""))
        generations[OpenCodeServerBackend.NATIVE_ID] = 2
        sessions["ses_2"] = OpenCodeSessionInfo("New server", null)
        handle(event("session.idle", """{"sessionID":"ses_2"}"""))
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_AGENT), played)
    }

    @Test
    fun backendRestartDoesNotClearOtherBackendsBusyState() {
        sessions["ses_native"] = OpenCodeSessionInfo("Done", parentID = null)
        sessions["ses_sbx"] = OpenCodeSessionInfo("Done", parentID = null)
        handle(event("session.status", """{"sessionID":"ses_native","status":{"type":"busy"}}"""))
        handle(
            event(
                "session.status",
                """{"sessionID":"ses_sbx","status":{"type":"busy"}}""",
                backendId = SBX,
            ),
        )
        // A new server generation on one backend must only invalidate that backend's sessions.
        generations[SBX] = 2
        handle(event("session.idle", """{"sessionID":"ses_native"}"""))
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_AGENT), played)
        // The sandbox backend's busy marker was cleared by its own reconnect.
        handle(event("session.idle", """{"sessionID":"ses_sbx"}""", backendId = SBX))
        assertEquals(1, played.size)
    }

    companion object {
        private const val SBX = "sbx:some-sandbox"
    }

    @Test
    fun idleLookupUsesEventBackendId() {
        sessions["ses_1"] = OpenCodeSessionInfo("Done", parentID = null)
        handle(
            event(
                "session.status",
                """{"sessionID":"ses_1","status":{"type":"busy"}}""",
                backendId = SBX,
            ),
        )
        handle(event("session.idle", """{"sessionID":"ses_1"}""", backendId = SBX))
        assertEquals(listOf(SBX), seen)
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_AGENT), played)
    }

    @Test
    fun respectsAgentDisabled() {
        sessions["ses_1"] = OpenCodeSessionInfo("Done", parentID = null)
        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
        handle(
            event("session.idle", """{"sessionID":"ses_1"}"""),
            settings = defaults.copy(agentEnabled = false),
        )
        handle(event("session.idle", """{"sessionID":"ses_1"}"""))
        assertTrue(played.isEmpty())
    }

    @Test
    fun permissionSoundRequiresALiveRequestAndAVerifiedSession() {
        val request = event("permission.asked", """{"id":"per_1","sessionID":"ses_1"}""")
        handle(request)
        sessions["ses_1"] = OpenCodeSessionInfo("Build", null, archived = true)
        handle(request)
        sessions["ses_1"] = OpenCodeSessionInfo("Build", null)
        handle(request.copy(directory = "/other"))
        handle(request, defaults.copy(permissionsEnabled = false))
        assertTrue(played.isEmpty())
        handle(request)
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_PERMISSIONS), played)
        val scope =
            OpenCodeNotificationServerIdentity(1, "current", 0, "/tmp/project", useIdeSounds = true)
        val restored =
            checkNotNull(
                processor.pending(
                    OpenCodePendingNotificationRequest("permission.asked", "per_1", "ses_1"),
                    scope,
                ),
            )
        val preferences = OpenCodeAlertPreferences(defaults)
        assertNull(preferences.soundId(restored, scope))
        val live =
            processor.process(request, scope) as OpenCodeNotificationEventProcessor.Outcome.Notify
        assertNull(preferences.soundId(live, scope.copy(useIdeSounds = false)))
        assertNull(preferences.soundId(live, scope) { it == "ses_1" })
        assertEquals(defaults.permissions, preferences.soundId(live, scope) { it == "ses_other" })
    }

    @Test
    fun solidUsesOnlyThisPanelsOpenTabsAndTheAskingSessionsRoot() {
        val scope =
            OpenCodeNotificationServerIdentity(
                1,
                "current",
                0,
                "/tmp/project",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                useIdeSounds = true,
            )
        sessions["ses_root"] = OpenCodeSessionInfo("Build", null)
        sessions["ses_parent"] = OpenCodeSessionInfo("Test", "ses_root")
        sessions["ses_child"] = OpenCodeSessionInfo("Inspect", "ses_parent")
        fun asked(type: String = "permission") =
            processor.process(
                event(
                    "$type.asked",
                    """{"id":"per_1","sessionID":"ses_child","formKind":"question"}""",
                ),
                scope,
            ) as OpenCodeNotificationEventProcessor.Outcome.Notify
        val permission = asked()
        val question = asked("question")
        val tab = setOf("ses_root")
        val preferences =
            OpenCodeAlertPreferences(
                defaults.copy(questionsEnabled = true, questions = "alert-04"),
                open = tab,
            )
        assertEquals("ses_root", question.rootID)
        assertEquals("alert-04", preferences.soundId(question, scope))
        assertEquals(defaults.permissions, preferences.soundId(permission, scope))
        val other = OpenCodeAlertPreferences(defaults, open = setOf("ses_other"))
        assertNull(other.soundId(permission, scope))
        assertNull(OpenCodeAlertPreferences(null, open = tab).soundId(permission, scope))
        val automated = OpenCodeAlertPreferences(defaults, open = tab, automatic = true)
        assertNull(automated.soundId(permission, scope))
        assertEquals(
            defaults.permissions,
            automated.soundId(permission.copy(required = true), scope),
        )
        assertNull(automated.soundId(question, scope))
        for (silenced in
            listOf(
                OpenCodeAlertPreferences(defaults, muted = tab, open = setOf("ses_child")),
                OpenCodeAlertPreferences(defaults, muted = setOf("ses_child"), open = tab),
                OpenCodeAlertPreferences(defaults, open = tab, hidden = true),
            )) {
            assertTrue(silenced.silences(permission))
            assertNull(silenced.soundId(permission, scope))
        }
        assertEquals(defaults.permissions, preferences.soundId(permission, scope))
        sessions["ses_parent"] = OpenCodeSessionInfo("Cycle", "ses_child")
        assertNull(asked().rootID)
        sessions.remove("ses_parent")
        assertNull(preferences.soundId(asked(), scope))
    }

    @Test
    fun formSoundsFollowTheirCategoryWithoutOfferingPermissionApproval() {
        val scope =
            OpenCodeNotificationServerIdentity(
                1,
                "current",
                0,
                "/tmp/project",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                useIdeSounds = true,
            )
        sessions["ses_1"] = OpenCodeSessionInfo("Build", null)
        val preferences =
            OpenCodeAlertPreferences(
                defaults.copy(questionsEnabled = true),
                open = setOf("ses_1"),
                automatic = true,
            )
        fun cue(kind: String): String? {
            val event =
                checkNotNull(
                    OpenCodeGlobalEventStream.parseCliEvent(
                        """{"id":"evt_1","type":"form.created","data":{"form":{
                          "id":"frm_1","sessionID":"ses_1","metadata":{"kind":"$kind","detail":"ignored"}
                        }}}""",
                        scope.directory,
                    ),
                )
            assertTrue("ignored" !in event.properties.toString())
            val alert =
                processor.process(event, scope) as OpenCodeNotificationEventProcessor.Outcome.Notify
            assertEquals("question", alert.payload.kind)
            assertEquals(false, alert.payload.canReviewPermission)
            return preferences.soundId(alert, scope)
        }
        assertEquals(defaults.questions, cue("question"))
        assertEquals(defaults.questions, cue("mcp-elicitation"))
        assertEquals(defaults.permissions, cue("websearch.provider"))
        assertNull(cue("unknown"))
    }

    @Test
    fun sessionErrorPlaysErrorsSoundAndSkipsChildren() {
        sessions["ses_1"] = OpenCodeSessionInfo("Main", parentID = null)
        sessions["ses_child"] = OpenCodeSessionInfo("sub", parentID = "ses_1")
        handle(event("session.error", """{"sessionID":"ses_child"}"""))
        assertTrue(played.isEmpty())
        handle(event("session.error", """{"sessionID":"ses_1"}"""))
        assertEquals(listOf(OpenCodeSoundSettings.DEFAULT_ERRORS), played)
    }

    @Test
    fun usesCustomSoundIdsFromSettings() {
        sessions["ses_1"] = OpenCodeSessionInfo("Done", parentID = null)
        val custom = defaults.copy(agent = "alert-05", permissions = "yup-01", errors = "nope-12")
        handle(
            event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""),
            settings = custom,
        )
        handle(event("session.idle", """{"sessionID":"ses_1"}"""), settings = custom)
        handle(
            event("permission.asked", """{"id":"per_1","sessionID":"ses_1"}"""),
            settings = custom,
        )
        handle(event("session.error", """{"sessionID":"ses_1"}"""), settings = custom)
        assertEquals(listOf("alert-05", "yup-01", "nope-12"), played)
    }

    @Test
    fun ignoresBusyStatus() {
        handle(event("session.status", """{"sessionID":"ses_1","status":{"type":"busy"}}"""))
        assertTrue(played.isEmpty())
    }
}
