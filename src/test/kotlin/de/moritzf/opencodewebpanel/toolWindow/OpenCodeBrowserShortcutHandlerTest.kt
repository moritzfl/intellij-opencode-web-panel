package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeBrowserShortcutHandlerTest {
    @Test
    fun everyOpenCodeCommandResolvesDefaultKeybinds() {
        OpenCodeBrowserCommand.entries.forEach { command ->
            val keybinds = OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(command, null)
            assertTrue(command.name, keybinds.newLayout.isNotEmpty())
            assertTrue(
                "classic binding for ${command.name}",
                keybinds.classic.isNotEmpty() || command.classicBindings.isEmpty(),
            )
        }
    }

    @Test
    fun autoAcceptUsesOpenCodesNativeToggleAndOnlyForItsLayout() {
        val keybinds =
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT,
                null,
            )

        // 1.x has no such page command: its toggle is answered from the JVM instead.
        assertEquals(listOf("mod+shift+a"), keybinds.newLayout)
        assertTrue(keybinds.classic.isEmpty())
    }

    @Test
    fun sharedAutoAcceptRequiresTheVerifiedSessionAndCurrentLocation() {
        val service =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "fixture",
                "2.0.28",
                OpenCodeWireProtocol.V2_CLI,
                2,
                0,
                locationDirectory = "/project/nested",
                projectID = "project",
                browserUrl = "http://ocwp-a.localhost:4096",
            )
        val session = OpenCodeSessionInfo("Test", null, "ses_test", "/project/nested", "project")
        val verified = OpenCodeAutoAcceptSession(session, service.generation)
        val url = OpenCodeServerProtocol.buildServerSessionUrl(service.browserUrl, session.id)
        assertTrue(verified.matchesSharedProject(service, url))
        assertFalse(verified.matchesSharedProject(service.copy(version = "2.0.17"), url))
        assertFalse(verified.matchesSharedProject(service.copy(generation = 3), url))
        assertFalse(
            verified.matchesSharedProject(service.copy(locationDirectory = "/project"), url),
        )
        assertFalse(verified.matchesSharedProject(service.copy(projectID = "other"), url))
        assertFalse(verified.matchesSharedProject(service, "${service.browserUrl}/new-session"))
        assertFalse(verified.matchesSharedProject(service, url.replace("ses_test", "ses_other")))
        assertFalse(verified.matchesSharedProject(service, url.replace("ocwp-a", "ocwp-b")))
        val global =
            OpenCodeAutoAcceptSession(session.copy(projectID = "global"), service.generation)
        assertFalse(global.matchesSharedProject(service.copy(projectID = "global"), url))
    }

    @Test
    fun navigationCommandsForwardOpenCodesOwnChordsOnlyToItsLayout() {
        // Each entry is the OpenCode command's own default chord, forwarded only to the CLI 2.x
        // layout; OpenCode 1.x has none of these commands.
        val expected =
            mapOf(
                OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL to "mod+shift+r",
                OpenCodeBrowserCommand.JUMP_TO_MESSAGE to "mod+alt+g",
                OpenCodeBrowserCommand.SEARCH_SESSIONS to "mod+shift+f",
                OpenCodeBrowserCommand.OPEN_FILE to "mod+p",
                OpenCodeBrowserCommand.OPEN_SETTINGS to "mod+comma",
            )

        expected.forEach { (command, chord) ->
            val keybinds = OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(command, null)
            assertEquals(command.name, listOf(chord), keybinds.newLayout)
            assertTrue(command.name, keybinds.classic.isEmpty())
        }
        // An OpenCode keybind override is honoured, as for every other forwarded command.
        assertTrue(
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL,
                """{"settings.v3":"{\"keybinds\":{\"review.toggle\":\"alt+r\"}}"}""",
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+r"), classic = emptyList()),
        )
    }

    @Test
    fun unverifiedCommandsAreNotForwarded() {
        // tab.reopenClosed has two owners (side pane vs. tab) and did not reopen a tab when
        // dispatched; bottom.toggle only exists once the bottom pane has content. Neither is
        // a reliable shortcut, so neither gets one.
        val ids = OpenCodeBrowserCommand.entries.map { it.intellijActionID }
        assertFalse(ids.any { it.contains("ReopenClosedTab") })
        assertFalse(ids.any { it.contains("BottomPanel") })
    }

    @Test
    fun newSessionUsesLayoutSpecificOpenCodeCommands() {
        val keybinds =
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.NEW_SESSION,
                null,
            )

        // mod+n first: CLI 2.2 consumes mod+t for a side-pane tab while that pane is focused.
        assertEquals(listOf("mod+n,mod+t"), keybinds.newLayout)
        assertEquals(listOf("mod+shift+s"), keybinds.classic)
    }

    @Test
    fun closeTabUsesOpenCodeTabCloseCommand() {
        val keybinds =
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CLOSE_TAB,
                null,
            )

        assertEquals(listOf("mod+w"), keybinds.newLayout)
        assertEquals(listOf("mod+w"), keybinds.classic)
    }

    @Test
    fun customOpenCodeKeybindsOverrideEachLayoutDefault() {
        val snapshot =
            """{"settings.v3":"{\"keybinds\":{\"tab.new\":\"alt+t\",\"session.new\":\"alt+s\"}}"}"""

        assertTrue(
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.NEW_SESSION,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+t"), classic = listOf("alt+s")),
        )
    }

    @Test
    fun customOpenCodeKeybindOverridesDefault() {
        val snapshot = """{"settings.v3":"{\"keybinds\":{\"agent.cycle\":\"alt+j\"}}"}"""

        assertTrue(
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+j"), classic = listOf("alt+j")),
        )
    }

    @Test
    fun cycleAgentReverseUsesOpenCodeDefaultChord() {
        val keybinds =
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT_REVERSE,
                null,
            )

        assertEquals(listOf("shift+mod+."), keybinds.newLayout)
        assertEquals(listOf("shift+mod+."), keybinds.classic)
    }

    @Test
    fun customOpenCodeKeybindOverridesCycleAgentReverse() {
        val snapshot = """{"settings.v3":"{\"keybinds\":{\"agent.cycle.reverse\":\"alt+k\"}}"}"""

        assertTrue(
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT_REVERSE,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+k"), classic = listOf("alt+k")),
        )
    }

    @Test
    fun disabledOpenCodeKeybindDisablesBridgeCommand() {
        val snapshot = """{"settings.v3":"{\"keybinds\":{\"agent.cycle\":\"none\"}}"}"""

        assertTrue(
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = emptyList(), classic = emptyList()),
        )
    }

    @Test
    fun malformedSnapshotFallsBackToOpenCodeDefault() {
        assertTrue(
            OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT,
                "not-json",
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("mod+."), classic = listOf("mod+.")),
        )
    }

    @Test
    fun composerCommandsAreEnabledOnlyOnOpenCodeComposerRoutes() {
        val serverUrl = "http://127.0.0.1:4141"

        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "$serverUrl/server/key/session/ses_123",
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "$serverUrl/new-session?draftId=draft",
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "$serverUrl/",
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "https://example.com/session/ses_123",
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.NEW_SESSION,
                serverUrl,
                "$serverUrl/",
            ),
        )
    }

    @Test
    fun shortcutDispatchScriptSelectsLayoutAndDispatchesCancelableKeyboardEvent() {
        val script =
            OpenCodeBrowserSnippets.buildShortcutDispatchScript(
                newLayoutKeybinds = listOf("mod+t"),
                classicKeybinds = listOf("mod+shift+s"),
            )!!

        assertTrue(script.contains("titlebar-v2"))
        assertTrue(script.contains("new KeyboardEvent('keydown'"))
        assertTrue(script.contains("navigator.platform"))
        assertTrue(script.contains("event.defaultPrevented"))
        assertTrue(script.contains("'mod+t'"))
        assertTrue(script.contains("'mod+shift+s'"))
        assertFalse(script.contains("sendKeyEvent"))
    }

    @Test
    fun shortcutDispatchScriptEscapesQuoteKeybindsAndMapsNamedKeys() {
        val script =
            OpenCodeBrowserSnippets.buildShortcutDispatchScript(
                newLayoutKeybinds = listOf("mod+'"),
                classicKeybinds = listOf("escape"),
            )!!

        assertTrue(script.contains("""'mod+\''"""))
        assertTrue(script.contains("'escape'"))
        assertTrue(script.contains("escape: 'Escape'"))
        assertTrue(script.contains("\"'\": 'Quote'"))
    }

    @Test
    fun shortcutDispatchScriptIsMissingWithoutBindings() {
        assertNull(OpenCodeBrowserSnippets.buildShortcutDispatchScript(emptyList(), emptyList()))
    }
}
