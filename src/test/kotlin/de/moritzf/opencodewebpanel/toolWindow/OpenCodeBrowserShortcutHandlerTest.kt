package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeResolvedKeybinds
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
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
            val keybinds = OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(command, null)
            assertTrue(command.name, keybinds.newLayout.isNotEmpty())
            assertTrue(
                "classic binding for ${command.name}",
                keybinds.classic.isNotEmpty() == command.supportsClassic,
            )
        }
    }

    @Test
    fun autoAcceptUsesOpenCodesNativeToggleAndOnlyForItsLayout() {
        val keybinds =
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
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
        fun OpenCodeAutoAcceptSession.matchesSharedProject(
            connection: OpenCodeServerConnection,
            page: String,
        ) =
            OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                connection,
                page,
                false,
                this,
            )
        assertTrue(verified.matchesSharedProject(service, url))
        assertFalse(verified.matchesSharedProject(service.copy(version = "2.0.17"), url))
        assertFalse(verified.matchesSharedProject(service.copy(generation = 3), url))
        assertFalse(
            verified.matchesSharedProject(service.copy(locationDirectory = "/project"), url),
        )
        // Only the worker may turn an alternate spelling into the verified Location.
        val unresolved =
            OpenCodeAutoAcceptSession(
                session.copy(directory = "/project/nested/"),
                service.generation,
            )
        assertFalse(unresolved.matchesSharedProject(service, url))
        assertFalse(verified.matchesSharedProject(service.copy(projectID = "other"), url))
        assertFalse(verified.matchesSharedProject(service, "${service.browserUrl}/new-session"))
        assertFalse(verified.matchesSharedProject(service, url.replace("ses_test", "ses_other")))
        assertFalse(verified.matchesSharedProject(service, url.replace("ocwp-a", "ocwp-b")))
        val wrongKey =
            url.replace(
                OpenCodeServerProtocol.encodeDirectory(service.browserUrl),
                OpenCodeServerProtocol.encodeDirectory(service.url),
            )
        assertFalse(verified.matchesSharedProject(service, wrongKey))
        for (owned in listOf(false, true)) {
            for (page in
                listOf(
                    wrongKey,
                    "${service.browserUrl}/?session=ses_test",
                    OpenCodeServerProtocol.buildServerSessionUrl(service.url, session.id),
                )) {
                assertFalse(
                    page,
                    OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                        service,
                        page,
                        owned,
                        verified,
                    ),
                )
            }
        }
        val global =
            OpenCodeAutoAcceptSession(session.copy(projectID = "global"), service.generation)
        assertFalse(global.matchesSharedProject(service.copy(projectID = "global"), url))
    }

    @Test
    fun ownedRuneAutoAcceptRequiresCurrentSessionOrIntentionalGlobalToggle() {
        val connection =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "fixture",
                "2.6.1",
                OpenCodeWireProtocol.V2_CLI,
                2,
                0,
                locationDirectory = "/project/nested",
                projectID = "project",
                browserUrl = "http://ocwp-a.localhost:4096",
            )
        val info = OpenCodeSessionInfo("Test", null, "ses_test", "/project/nested", "project")
        val verified = OpenCodeAutoAcceptSession(info, connection.generation)
        val sessionUrl =
            OpenCodeServerProtocol.buildServerSessionUrl(
                connection.browserUrl,
                info.id,
                connection.version,
                connection.locationDirectory,
            )
        val homeUrl =
            OpenCodeServerProtocol.buildServerSessionUrl(
                connection.browserUrl,
                null,
                connection.version,
                connection.locationDirectory,
            )
        val draftUrl = "${connection.browserUrl}/new-session?draftId=example"
        fun allowed(
            url: String,
            session: OpenCodeAutoAcceptSession?,
            owned: Boolean = true,
        ) =
            OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                connection,
                url,
                owned,
                session,
            )

        assertTrue(allowed(sessionUrl, verified))
        assertFalse(
            allowed(
                sessionUrl,
                OpenCodeAutoAcceptSession(info.copy(archived = true), connection.generation),
            ),
        )
        assertFalse(
            allowed(
                sessionUrl,
                OpenCodeAutoAcceptSession(info.copy(directory = "/other"), connection.generation),
            ),
        )
        assertFalse(
            allowed(
                sessionUrl,
                OpenCodeAutoAcceptSession(info.copy(projectID = "other"), connection.generation),
            ),
        )
        assertFalse(allowed(sessionUrl, null))
        assertFalse(allowed(sessionUrl.replace("ses_test", "ses_other"), verified))
        assertFalse(
            allowed(sessionUrl, OpenCodeAutoAcceptSession(info, connection.generation + 1)),
        )
        assertTrue(allowed(homeUrl, null))
        assertFalse(allowed("${connection.browserUrl}/?directory=%2Fother", null))
        assertFalse(allowed(homeUrl, verified))
        assertTrue(allowed(draftUrl, null))
        assertFalse(allowed(draftUrl, verified))
        assertFalse(allowed("$sessionUrl&session=ses_other", null))
        assertFalse(allowed("$draftUrl&session=ses_other", null))
        assertFalse(allowed("$sessionUrl&location=other", verified))
        assertFalse(allowed("$sessionUrl#settings", verified))
        assertFalse(allowed("$draftUrl&directory=%2Fother", null))
        assertFalse(allowed("$draftUrl&draftId=another", null))
        assertFalse(allowed("${connection.browserUrl}/?settings=false&tab=other", null))

        // Shared Service never uses the owned global-toggle branch.
        assertTrue(allowed(sessionUrl, verified, owned = false))
        // A restored Rune session can retain the draft directory after navigation.
        assertTrue(
            allowed(
                "${connection.browserUrl}/?session=ses_test&directory=%2Fother",
                verified,
                owned = false,
            ),
        )
        assertFalse(allowed(sessionUrl, null, owned = false))
        assertFalse(allowed(homeUrl, null, owned = false))
    }

    @Test
    fun ownedSolidAutoAcceptRequiresCurrentSessionOrIntentionalGlobalToggle() {
        val connection =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "fixture",
                "2.5.1",
                OpenCodeWireProtocol.V2_CLI,
                2,
                0,
                locationDirectory = "/project/nested",
                projectID = "project",
            )
        val info = OpenCodeSessionInfo("Test", null, "ses_test", "/project/nested", "project")
        val verified = OpenCodeAutoAcceptSession(info, connection.generation)
        val sessionUrl =
            OpenCodeServerProtocol.buildServerSessionUrl(
                connection.browserUrl,
                info.id,
                connection.version,
                connection.locationDirectory,
            )
        val homeUrl =
            OpenCodeServerProtocol.buildServerSessionUrl(
                connection.browserUrl,
                null,
                connection.version,
                connection.locationDirectory,
            )

        fun allowed(
            page: String,
            session: OpenCodeAutoAcceptSession?,
            server: OpenCodeServerConnection = connection,
        ) = OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(server, page, true, session)
        assertFalse(allowed(sessionUrl, null))
        assertFalse(allowed(homeUrl, verified))
        assertTrue(allowed(sessionUrl, verified))
        assertTrue(allowed(homeUrl, null))
        assertTrue(allowed("${connection.browserUrl}/new-session?draftId=example", null))
        assertFalse(allowed("$sessionUrl?directory=%2Fother", verified))
        assertFalse(allowed("$sessionUrl#other", verified))
        assertFalse(allowed("${connection.browserUrl}/new-session?directory=%2Fother", null))
        val redirect = OpenCodeServerProtocol.buildSessionRoute("/project/nested", info.id)
        assertFalse(allowed("${connection.browserUrl}$redirect", verified))
        assertFalse(allowed(sessionUrl, verified, connection.copy(projectID = "other")))
        assertFalse(allowed(sessionUrl, verified, connection.copy(locationDirectory = null)))
        assertTrue(allowed(sessionUrl, verified, connection.copy(version = "2.0.17")))
        val global =
            OpenCodeAutoAcceptSession(info.copy(projectID = "global"), connection.generation)
        assertTrue(allowed(sessionUrl, global, connection.copy(projectID = "global")))
        assertFalse(allowed(sessionUrl, global))
    }

    @Test
    fun autoAcceptRechecksTheLiveSessionEvenWhenTheUrlHasNotChanged() {
        val directory = java.nio.file.Path.of(".").toRealPath().toString()
        val info = OpenCodeSessionInfo("Test", null, "ses_test", directory, "project")
        val verified = OpenCodeAutoAcceptSession(info, 1)
        assertTrue(verified.stillOwns("native", directory, info.copy(title = "Changed")))
        for (invalid in
            listOf(
                null,
                info.copy(id = "ses_other"),
                info.copy(projectID = "global"),
                info.copy(archived = true),
                info.copy(directory = "$directory/.."),
                info.copy(directory = null),
            )) assertFalse(verified.stillOwns("native", directory, invalid))
        assertTrue(verified.stillOwns("sbx", "/workspace", info.copy(directory = "/workspace/")))
        assertFalse(verified.stillOwns("sbx", "/workspace", info.copy(directory = "/workspace/.")))
    }

    @Test
    fun dispatchPinsEveryCommandToItsInvokingRoute() {
        val url = "http://127.0.0.1:4141/?session=ses_123"
        OpenCodeBrowserCommand.entries.forEach { command ->
            for (frontend in listOf(OpenCodeSolidFrontend, OpenCodeRuneFrontend)) {
                val script =
                    frontend.shortcuts.buildDispatchScript(command, url) {
                        assertEquals(
                            "Unexpected mirrored keymap read",
                            OpenCodeSolidFrontend,
                            frontend,
                        )
                        null
                    }
                if (
                    frontend == OpenCodeRuneFrontend &&
                        command == OpenCodeBrowserCommand.TOGGLE_HOME
                ) {
                    assertNull(script)
                } else {
                    assertTrue(command.name, script?.contains("location.href !== '$url'") == true)
                }
            }
        }
    }

    @Test
    fun runeSettingsBarrierBlocksOnlyRuneDispatchUntilReload() {
        val origin = "http://127.0.0.1:4141"
        val session = "$origin/?session=ses_123"
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.OPEN_FILE,
                origin,
                session,
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeRuneFrontend,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.OPEN_FILE,
                origin,
                session,
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeRuneFrontend,
                settingsBarrier = true,
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.OPEN_FILE,
                origin,
                OpenCodeServerProtocol.buildServerSessionUrl(origin, "ses_123"),
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
                settingsBarrier = true,
            ),
        )
        assertTrue(OpenCodeRuneFrontend.shortcuts.isSettingsRoute("$session&settings="))
        assertFalse(OpenCodeRuneFrontend.shortcuts.isSettingsRoute("$session&settings=0"))
        assertFalse(OpenCodeRuneFrontend.shortcuts.isSettingsRoute("$session&settings=false"))
        assertTrue(OpenCodeRuneFrontend.shortcuts.isSettingsRoute("$session&settings=FALSE"))
        assertFalse(OpenCodeRuneFrontend.shortcuts.isSettingsRoute("$session&notsettings="))
        assertTrue(OpenCodeBrowserSnippets.isSettingsRoute(null, "$session&settings="))
        assertFalse(
            OpenCodeBrowserSnippets.isSettingsRoute(OpenCodeSolidFrontend, "$session&settings="),
        )
    }

    @Test
    fun nullVersionReconnectFailsClosedAndKeepsFrontendIdentity() {
        val origin = "http://127.0.0.1:4141"
        val session = "$origin/?session=ses_123"
        assertNull(OpenCodeBrowserSnippets.knownFrontend(null))
        assertNull(OpenCodeBrowserSnippets.knownFrontend("development"))
        assertEquals(OpenCodeSolidFrontend, OpenCodeBrowserSnippets.knownFrontend("2.5.1"))
        assertEquals(OpenCodeRuneFrontend, OpenCodeBrowserSnippets.knownFrontend(" v2.6.1 "))
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.OPEN_FILE,
                origin,
                session,
                OpenCodeWireProtocol.V2_CLI,
                frontend = null,
                settingsBarrier = true,
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.OPEN_FILE,
                origin,
                session,
                OpenCodeWireProtocol.V2_CLI,
                frontend = OpenCodeRuneFrontend,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.COMMAND_PALETTE,
                origin,
                "$session&settings=",
                OpenCodeWireProtocol.V2_CLI,
                frontend = null,
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.COMMAND_PALETTE,
                origin,
                "$session&settings=",
                OpenCodeWireProtocol.V2_CLI,
                frontend = OpenCodeSolidFrontend,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.COMMAND_PALETTE,
                origin,
                "$session&settings=",
                OpenCodeWireProtocol.V2_CLI,
                frontend = OpenCodeRuneFrontend,
            ),
        )
        val connection =
            OpenCodeServerConnection(
                origin,
                "fixture",
                null,
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
            )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                connection,
                session,
                ownsProcess = true,
                verifiedSession = null,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                connection,
                session,
                ownsProcess = true,
                verifiedSession = null,
                frontend = OpenCodeRuneFrontend,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                connection,
                OpenCodeServerProtocol.buildServerSessionUrl(origin, "ses_123"),
                ownsProcess = true,
                verifiedSession = null,
                frontend = OpenCodeSolidFrontend,
            ),
        )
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
                OpenCodeBrowserCommand.COMMAND_PALETTE to "mod+k,mod+shift+p",
                OpenCodeBrowserCommand.FOCUS_INPUT to "ctrl+l",
                OpenCodeBrowserCommand.FIND_IN_SESSION to "mod+f",
                OpenCodeBrowserCommand.TOGGLE_SHELL to "mod+shift+x",
                OpenCodeBrowserCommand.CHOOSE_MCP to "mod+;",
                OpenCodeBrowserCommand.PREVIOUS_MESSAGE to "mod+alt+[",
                OpenCodeBrowserCommand.NEXT_MESSAGE to "mod+alt+]",
                OpenCodeBrowserCommand.PREVIOUS_SESSION to "alt+arrowup",
                OpenCodeBrowserCommand.NEXT_SESSION to "alt+arrowdown",
                OpenCodeBrowserCommand.GO_BACK to "mod+[",
                OpenCodeBrowserCommand.GO_FORWARD to "mod+]",
                OpenCodeBrowserCommand.CLOSE_SESSION to "mod+alt+w",
                OpenCodeBrowserCommand.TOGGLE_ARCHIVE to "mod+shift+s",
                OpenCodeBrowserCommand.SELECT_PROJECT to "mod+shift+o",
                OpenCodeBrowserCommand.SELECT_WORKTREE to "mod+alt+o",
                OpenCodeBrowserCommand.CYCLE_LOCATION to "mod+alt+l",
                OpenCodeBrowserCommand.CHOOSE_BRANCH to "mod+alt+b",
            )

        expected.forEach { (command, chord) ->
            val keybinds = OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(command, null)
            assertEquals(command.name, listOf(chord), keybinds.newLayout)
            assertTrue(command.name, keybinds.classic.isEmpty())
        }
        // An OpenCode keybind override is honoured, as for every other forwarded command.
        assertTrue(
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL,
                """{"settings.v3":"{\"keybinds\":{\"review.toggle\":\"alt+r\"}}"}""",
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+r"), classic = emptyList()),
        )
    }

    @Test
    fun draftAndConversationShortcutsOnlyRunOnTheirOwnRoutes() {
        val origin = "http://127.0.0.1:4141"
        val draft = "$origin/new-session?draftId=example"
        val session = OpenCodeServerProtocol.buildServerSessionUrl(origin, "ses_123")
        fun available(
            command: OpenCodeBrowserCommand,
            url: String,
            protocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V2_CLI,
        ) =
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                command,
                origin,
                url,
                protocol,
                OpenCodeSolidFrontend,
            )
        assertTrue(available(OpenCodeBrowserCommand.SELECT_WORKTREE, draft))
        assertFalse(available(OpenCodeBrowserCommand.SELECT_WORKTREE, session))
        assertTrue(available(OpenCodeBrowserCommand.FIND_IN_SESSION, session))
        assertFalse(available(OpenCodeBrowserCommand.FIND_IN_SESSION, draft))
        assertFalse(
            available(OpenCodeBrowserCommand.COMMAND_PALETTE, session, OpenCodeWireProtocol.V1_18),
        )
        assertTrue(available(OpenCodeBrowserCommand.FOCUS_INPUT, draft))
        assertTrue(available(OpenCodeBrowserCommand.FOCUS_INPUT, session))
        assertFalse(available(OpenCodeBrowserCommand.FOCUS_INPUT, "$origin/"))
        for (page in
            listOf(
                "$origin/server/key/session/ses_123",
                "$origin/?session=ses_123",
                "$session?session=ses_123",
                "$origin/x/session/ses_123",
            )) {
            assertFalse(page, available(OpenCodeBrowserCommand.FOCUS_INPUT, page))
            assertFalse(page, available(OpenCodeBrowserCommand.FIND_IN_SESSION, page))
            assertFalse(page, available(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, page))
        }
        assertTrue(
            available(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                "$origin/L3RtcA/session",
                OpenCodeWireProtocol.V1_18,
            ),
        )
        assertFalse(available(OpenCodeBrowserCommand.CHOOSE_MCP, draft))
    }

    @Test
    fun runeQueryRoutesUseTheirOwnScopesAndRejectMismatchedHome() {
        val origin = "http://127.0.0.1:4141"
        val session = "$origin/?session=ses_123"
        val directoryOnly = "$origin/?directory=%2Ftmp%2Fproject"
        val draft = "$directoryOnly&draft_id=example"
        fun available(command: OpenCodeBrowserCommand, url: String) =
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                command,
                origin,
                url,
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeRuneFrontend,
            )

        assertTrue(available(OpenCodeBrowserCommand.FOCUS_INPUT, session))
        assertTrue(available(OpenCodeBrowserCommand.FOCUS_INPUT, directoryOnly))
        assertTrue(available(OpenCodeBrowserCommand.FIND_IN_SESSION, session))
        assertFalse(available(OpenCodeBrowserCommand.FIND_IN_SESSION, directoryOnly))
        assertTrue(available(OpenCodeBrowserCommand.SELECT_WORKTREE, draft))
        assertTrue(available(OpenCodeBrowserCommand.SELECT_WORKTREE, directoryOnly))
        assertFalse(available(OpenCodeBrowserCommand.SELECT_WORKTREE, session))
        assertTrue(available(OpenCodeBrowserCommand.CHOOSE_MCP, session))
        assertTrue(available(OpenCodeBrowserCommand.CHOOSE_MCP, draft))
        assertTrue(available(OpenCodeBrowserCommand.CHOOSE_MCP, "$origin/"))
        assertFalse(available(OpenCodeBrowserCommand.TOGGLE_HOME, session))
        assertFalse(
            available(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, "$session&session=ses_other"),
        )
        assertFalse(available(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, "$origin/?session=bad"))
        assertFalse(available(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, "$session&%73ettings="))
        assertFalse(
            available(
                OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT,
                "$session&directory=/a&directory=/b",
            ),
        )
        assertFalse(
            available(
                OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT,
                "$origin/session/ses_1?session=ses_2",
            ),
        )
        assertFalse(
            available(
                OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT,
                "$origin/new-session?session=ses_2",
            ),
        )
    }

    @Test
    fun runeSessionCommandsRejectDraftsAndSettings() {
        val origin = "http://127.0.0.1:4141"
        val session = "$origin/?session=ses_123"
        val draft = "$origin/?directory=%2Ftmp%2Fproject&draftId=example"
        val settings = "$session&settings="
        val notSettings = "$session&notsettings="
        fun available(command: OpenCodeBrowserCommand, url: String) =
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                command,
                origin,
                url,
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeRuneFrontend,
            )

        listOf(OpenCodeBrowserCommand.OPEN_FILE, OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL)
            .forEach { command ->
                assertTrue(command.name, available(command, session))
                assertFalse(command.name, available(command, draft))
                assertFalse(command.name, available(command, "$origin/"))
                assertFalse(command.name, available(command, settings))
                assertTrue(command.name, available(command, notSettings))
            }
    }

    @Test
    fun runeDraftLocationsRequireACandidateRouteAndLiveDraftEvidence() {
        val origin = "http://127.0.0.1:4141"
        val commands =
            listOf(
                OpenCodeBrowserCommand.SELECT_WORKTREE,
                OpenCodeBrowserCommand.CYCLE_LOCATION,
                OpenCodeBrowserCommand.CHOOSE_BRANCH,
            )
        fun available(command: OpenCodeBrowserCommand, url: String) =
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                command,
                origin,
                url,
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeRuneFrontend,
            )

        commands.forEach { command ->
            assertTrue(command.name, available(command, "$origin/?draft_id=example"))
            assertTrue(command.name, available(command, "$origin/?draftId=example"))
            assertTrue(command.name, available(command, "$origin/new-session"))
            assertTrue(command.name, available(command, "$origin/?directory=%2Ftmp%2Fproject"))
            assertFalse(command.name, available(command, "$origin/?directory="))
            assertFalse(command.name, available(command, "$origin/?directory=relative"))
            assertFalse(command.name, available(command, "$origin/?directory=%2Fa%00b"))
            assertFalse(command.name, available(command, "$origin/?directory=/a&directory=/b"))
            assertFalse(command.name, available(command, "$origin/?directory=/a&session=ses_123"))
            assertFalse(command.name, available(command, "$origin/?directory=/a&settings"))
            assertFalse(command.name, available(command, "$origin/"))
            val dispatch =
                requireNotNull(OpenCodeRuneFrontend.shortcuts.buildDispatchScript(command))
            assertTrue(command.name, dispatch.contains("/draft-composer/composer"))
            assertTrue(command.name, dispatch.contains("/location-pickers/location-branch"))
            assertFalse(command.name, available(command, "$origin/?notdirectory=%2Ftmp%2Fproject"))
            assertFalse(command.name, available(command, "$origin/?notdraftId=example"))
            assertFalse(command.name, available(command, "$origin/?draftId="))
            assertFalse(
                command.name,
                available(command, "$origin/?session=ses_123&draftId=example"),
            )
        }
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.FOCUS_INPUT,
                origin,
                "$origin/?notdirectory=%2Ftmp%2Fproject",
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeRuneFrontend,
            ),
        )
    }

    @Test
    fun solidRouteGatesKeepTheirPathSemantics() {
        val origin = "http://127.0.0.1:4141"
        fun available(command: OpenCodeBrowserCommand, url: String) =
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                command,
                origin,
                url,
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
            )

        assertTrue(available(OpenCodeBrowserCommand.SELECT_WORKTREE, "$origin/new-session"))
        assertFalse(available(OpenCodeBrowserCommand.SELECT_WORKTREE, "$origin/?draftId=example"))
        assertFalse(
            available(OpenCodeBrowserCommand.FOCUS_INPUT, "$origin/?directory=%2Ftmp%2Fproject"),
        )
        assertTrue(available(OpenCodeBrowserCommand.OPEN_FILE, "$origin/new-session"))
        assertTrue(available(OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL, "$origin/"))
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
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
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
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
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
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.NEW_SESSION,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+t"), classic = listOf("alt+s")),
        )
    }

    @Test
    fun customOpenCodeKeybindOverridesDefault() {
        val snapshot = """{"settings.v3":"{\"keybinds\":{\"agent.cycle\":\"alt+j\"}}"}"""

        assertTrue(
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+j"), classic = listOf("alt+j")),
        )
    }

    @Test
    fun cycleAgentReverseUsesOpenCodeDefaultChord() {
        val keybinds =
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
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
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT_REVERSE,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = listOf("alt+k"), classic = listOf("alt+k")),
        )
    }

    @Test
    fun disabledOpenCodeKeybindDisablesBridgeCommand() {
        val snapshot = """{"settings.v3":"{\"keybinds\":{\"agent.cycle\":\"none\"}}"}"""

        assertTrue(
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
                OpenCodeBrowserCommand.CYCLE_AGENT,
                snapshot,
            ) == OpenCodeResolvedKeybinds(newLayout = emptyList(), classic = emptyList()),
        )
    }

    @Test
    fun malformedSnapshotFallsBackToOpenCodeDefault() {
        assertTrue(
            OpenCodeSolidFrontend.shortcuts.resolveOpenCodeKeybinds(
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
                OpenCodeServerProtocol.buildServerSessionUrl(serverUrl, "ses_123"),
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "$serverUrl/new-session?draftId=draft",
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "$serverUrl/",
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
            ),
        )
        assertFalse(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.CHOOSE_MODEL,
                serverUrl,
                "https://example.com/session/ses_123",
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
            ),
        )
        assertTrue(
            OpenCodeBrowserShortcutHandler.isCommandAvailable(
                OpenCodeBrowserCommand.NEW_SESSION,
                serverUrl,
                "$serverUrl/",
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeSolidFrontend,
            ),
        )
    }

    @Test
    fun shortcutDispatchScriptSelectsLayoutAndDispatchesCancelableKeyboardEvent() {
        val script =
            OpenCodeSolidFrontend.shortcuts.buildShortcutDispatchScript(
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
            OpenCodeSolidFrontend.shortcuts.buildShortcutDispatchScript(
                newLayoutKeybinds = listOf("mod+'"),
                classicKeybinds = listOf("escape"),
            )!!

        assertTrue(script.contains("""'mod+\''"""))
        assertTrue(script.contains("'escape'"))
        assertTrue(script.contains("escape: 'Escape'"))
        assertTrue(script.contains("\"'\": 'Quote'"))
    }

    @Test
    fun pinnedSolidShortcutNeedsOnlyTheCapturedUrlNotAComposer() {
        val url = "http://127.0.0.1:4141/"
        val script =
            OpenCodeSolidFrontend.shortcuts.buildShortcutDispatchScript(
                newLayoutKeybinds = listOf("mod+shift+a"),
                classicKeybinds = emptyList(),
                requiredPageUrl = url,
            )!!

        assertTrue(script.contains("if (location.href !== '$url') return;"))
        assertFalse(script.contains("composer-editor"))
    }

    @Test
    fun shortcutDispatchScriptIsMissingWithoutBindings() {
        assertNull(
            OpenCodeSolidFrontend.shortcuts.buildShortcutDispatchScript(emptyList(), emptyList()),
        )
    }
}
