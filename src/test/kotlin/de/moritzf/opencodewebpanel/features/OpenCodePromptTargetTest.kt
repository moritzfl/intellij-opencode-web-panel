package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodePromptTargetTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun draftRoutesDistinguishStartupAndHomeFromIneligiblePages() {
        val rune = connection("/workspace")
        val solid = connection(null, OpenCodeWireProtocol.V1_18)
        val session = OpenCodeSessionInfo("Chat", null, "ses_test", "/workspace", "project")
        fun destination(
            route: String,
            server: OpenCodeServerConnection = rune,
            loaded: Boolean = true,
            info: OpenCodeSessionInfo? = session,
        ) = draftDestination(server, server.browserUrl + route, loaded, 5, 6, info)
        val unavailable = OpenCodeChatInputService.Unavailable
        assertNull(destination("/"))
        assertNull(destination("/", solid, loaded = false))
        val home = destination("/", solid) as OpenCodeChatInputService.Target
        assertTrue(home.home)
        assertEquals(unavailable, destination("/?view=other", solid))
        assertEquals(unavailable, destination("/#view", solid))
        assertNull(destination("/?directory=/workspace", loaded = false))
        assertNull(draftDestination(rune, "about:blank", false, 5, 6, null))
        assertEquals(unavailable, draftDestination(rune, "https://example.org/", true, 5, 6, null))
        for (path in
            listOf(
                "/?session=ses_test&settings=1",
                "/?session=ses_test&settings=0",
                "/?session=ses_test&view=review",
                "/?session=ses_test&draftId=another",
                "/?session=ses_test&directory=/other",
                "/?directory=/other",
                "/?settings=1",
                "/?session=bad",
                "/?directory=/first&directory=/second",
                "/?session=ses_test&session=ses_test",
                "/?directory=/workspace&draftId=another",
                "/new-session?draftId=one",
                "/unknown/page",
            )) assertEquals(path, unavailable, destination(path))
        assertEquals(
            unavailable,
            destination("/?session=ses_test", info = session.copy(directory = "/other")),
        )
        assertEquals(
            unavailable,
            destination("/?session=ses_test", info = session.copy(projectID = "elsewhere")),
        )
        assertEquals(
            OpenCodeChatInputService.Target(
                5,
                7,
                OpenCodeServerProtocol.NavigationRoute(null, "/workspace"),
                6,
            ),
            destination("/?directory=/workspace"),
        )
        val draft =
            (destination("/new-session?draftId=one", solid) as OpenCodeChatInputService.Target)
                .copy(revision = home.revision + 1)
        assertEquals("one", draft.draftID)
        assertFalse(draft.home)
        assertTrue(home.opens(draft, "one"))
        assertFalse(home.opens(draft, null))
        assertFalse(home.opens(draft, "two"))
        assertFalse(home.opens(draft.copy(panelGeneration = 7), "one"))
        assertFalse(home.opens(draft.copy(serverGeneration = 8), "one"))
        assertFalse(home.opens(draft.copy(documentRevision = 1), "one"))
        assertFalse(home.opens(draft.copy(revision = home.revision + 3), "one"))
        assertFalse(home.opens(draft.copy(sandboxShadowedRoots = listOf(Path.of("/new"))), "one"))
        assertFalse(draft.opens(draft.copy(draftID = "two"), "two"))
        for (server in listOf(solid, rune.copy(version = "2.5.1"))) {
            for (path in
                listOf(
                    "/new-session",
                    "/new-session?draftId=",
                    "/new-session?draftId=%20",
                    "/new-session?draftId=one%2Ftwo",
                    "/new-session?draftId=${"a".repeat(129)}",
                    "/new-session?draftId=one&draftId=two",
                    "/new-session?draftId=one&directory=/other",
                    "/new-session?draftId=one#view",
                    OpenCodeServerProtocol.buildServerSessionUrl(server.browserUrl, "ses_test")
                        .removeSuffix("/ses_test")
                        .removePrefix(server.browserUrl),
                )) assertEquals(path, unavailable, destination(path, server))
        }
        assertTrue(destination("/?session=ses_test") is OpenCodeChatInputService.Target)
        assertTrue(
            destination(
                OpenCodeServerProtocol.buildServerSessionUrl(solid.browserUrl, "ses_test")
                    .removePrefix(solid.browserUrl),
                solid,
            )
                is OpenCodeChatInputService.Target,
        )
    }

    @Test
    fun promptDestinationsRequireAnUnambiguousConversationOnTheCurrentFrontend() {
        val rune = connection("/workspace")
        val solid = rune.copy(version = "2.5.1")
        val legacy = connection(null, OpenCodeWireProtocol.V1_18)
        val runeUrl = "${rune.browserUrl}/?directory=%2Fworkspace&session=ses_test"
        val solidUrl = OpenCodeServerProtocol.buildServerSessionUrl(solid.browserUrl, "ses_test")
        fun id(server: OpenCodeServerConnection, url: String) =
            OpenCodeServerProtocol.promptSessionId(server, url)
        assertEquals("ses_test", id(rune, runeUrl))
        assertEquals("ses_test", id(rune, "${rune.browserUrl}/?session=ses_test"))
        assertEquals("ses_test", id(solid, solidUrl))
        assertEquals("ses_test", id(legacy, solidUrl))
        assertNull(id(solid, runeUrl))
        assertNull(
            id(
                solid,
                OpenCodeServerProtocol.buildProjectUrl(solid.browserUrl, "/workspace") +
                    "/ses_test",
            ),
        )
        assertNull(id(rune, solidUrl))
        assertNull(id(rune, runeUrl.replace("workspace", "other")))
        for ((server, url) in listOf(solid to solidUrl, legacy to solidUrl, rune to runeUrl)) {
            val separator = if ('?' in url) '&' else '?'
            for (query in
                listOf(
                    "settings=",
                    "view=settings",
                    "session=ses_test",
                    "directory=/other",
                    "draftId=one",
                )) {
                assertNull(id(server, "$url$separator$query"))
                assertEquals(
                    OpenCodeChatInputService.Unavailable,
                    draftDestination(server, "$url$separator$query", true, 1, 1, null),
                )
            }
            assertNull(id(server, "$url#view"))
            assertNull(id(server, url.replace("://", "://user@")))
            assertNull(id(server, url.replace(server.browserUrl, server.url)))
        }
    }

    @Test
    fun draftDirectoryRequiresTheExactWorkspaceAndLiveSession() {
        val root = temp.newFolder("draft").toPath().toRealPath()
        val dir = root.toString()
        val other = temp.newFolder("other").toPath().toRealPath().toString()
        val connection = connection(dir)
        val route = OpenCodeServerProtocol.NavigationRoute("ses_test", null)
        val session = OpenCodeSessionInfo("Chat", null, "ses_test", dir, "project")
        fun resolve(
            target: OpenCodeServerProtocol.NavigationRoute = route,
            info: OpenCodeSessionInfo? = session,
            server: OpenCodeServerConnection = connection,
            workspace: String = dir,
        ) =
            verifiedDraftDirectory(
                OpenCodeServerBackend.NATIVE_ID,
                server,
                target,
                root,
                workspace,
            ) { _, id ->
                assertEquals("ses_test", id)
                info
            }
        assertEquals(dir, resolve())
        assertNull(resolve(info = null))
        assertNull(resolve(info = session.copy(id = "ses_other")))
        assertNull(resolve(info = session.copy(directory = other)))
        assertNull(resolve(info = session.copy(projectID = "other")))
        assertNull(resolve(workspace = other))
        assertNull(resolve(server = connection.copy(locationDirectory = null)))
        assertNull(resolve(server = connection.copy(sandboxShadowedRoots = listOf(root))))
        assertNull(resolve(target = route.copy(directory = other)))
        assertNull(resolve(target = OpenCodeServerProtocol.NavigationRoute(null, other)))
        assertEquals(
            dir,
            resolve(target = OpenCodeServerProtocol.NavigationRoute(null, dir), info = null),
        )
        val legacy = connection(null, OpenCodeWireProtocol.V1_18)
        assertEquals(dir, resolve(server = legacy))
        assertEquals(dir, resolve(server = legacy, target = route.copy(sessionID = null)))
        assertNull(resolve(server = legacy, info = session.copy(directory = other)))
        assertEquals(
            dir,
            resolve(
                server = connection.copy(projectID = "global"),
                info = session.copy(projectID = "global"),
            ),
        )
    }

    @Test
    fun fileReferencesKeepLiteralNamesAndCheckTheLiveMountAndFileIdentity() {
        val directory = temp.newFolder("file-project").toPath().toRealPath()
        val hidden = Files.createDirectory(directory.resolve("src"))
        val visible = Files.createDirectory(directory.resolve("src-other"))
        val path = Files.writeString(visible.resolve("100%20 #.kt"), "first")
        val other = Files.writeString(hidden.resolve("Sample.kt"), "hidden")
        val file =
            OpenCodeProjectFile.capture(path.toFile(), directory.toString(), listOf(hidden))!!
        assertEquals("file:src-other/100%20 #.kt", file.reference)
        assertNull(
            OpenCodeProjectFile.capture(other.toFile(), directory.toString(), listOf(hidden)),
        )
        assertFalse(file.isCurrent(directory, listOf(visible)))
        assertFalse(file.isCurrent(directory, listOf(path)))
        assertFalse(file.isCurrent(null, emptyList()))
        val backend = "sbx:test"
        val server =
            connection(SbxCli.guestBindPath(directory.toString()))
                .copy(sandboxShadowedRoots = listOf(hidden))
        val target =
            resolveOpenCodePromptTarget(backend, server, "ses_test", directory.toString())!!
        fun current(source: OpenCodeProjectFile) =
            target.isCurrent(backend, server, "ses_test", directory.toString(), true, source)
        assertTrue(current(file))
        assertFalse(current(OpenCodeProjectFile.capture(other.toFile(), directory.toString())!!))
        Files.writeString(path, "edited")
        assertTrue(current(file))
        Files.move(path, path.resolveSibling("moved.kt"))
        assertFalse(current(file))
        Files.createDirectory(path)
        assertFalse(current(file))
    }

    @Test
    fun retargetedSymlinksCannotAttachAnotherFileEvenInsideTheProject() {
        val directory = temp.newFolder("link-project").toPath().toRealPath()
        val first = Files.writeString(directory.resolve("First.kt"), "first")
        val second = Files.writeString(directory.resolve("Second.kt"), "second")
        val link = directory.resolve("Current.kt")
        assumeTrue("Symbolic links are required", createLink(link, first))
        val file = OpenCodeProjectFile.capture(link.toFile(), directory.toString())!!
        assertEquals("file:Current.kt", file.reference)
        assertTrue(file.isCurrent(directory, emptyList()))
        assertFalse(file.isCurrent(directory, listOf(first)))
        assertFalse(file.isCurrent(directory, listOf(link)))
        assertTrue(file.isCurrent(directory, listOf(second)))
        Files.delete(link)
        Files.createSymbolicLink(link, second)
        assertFalse(file.isCurrent(directory, emptyList()))
    }

    @Test
    fun nativeTargetRequiresTheWholeConnectionSnapshotAndCurrentTrust() {
        val root = temp.newFolder("project").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val connection = connection(root.toString())
        val target =
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection,
                "ses_test",
                root.toString(),
            )!!

        assertEquals(root, target.hostIdentity)
        assertTrue(current(target, connection, root.toString()))
        assertFalse(current(target, connection, root.toString(), trusted = false))
        assertFalse(current(target, connection, root.toString(), sessionID = "ses_other"))
        assertFalse(current(target, connection, other.toString()))
        for (changed in
            listOf(
                connection.copy(locationDirectory = other.toString()),
                connection.copy(projectID = "other-project"),
                connection.copy(projectRoot = other.toString()),
                connection.copy(browserUrl = "http://other.localhost"),
                connection.copy(wireProtocol = OpenCodeWireProtocol.V1_18),
                connection.copy(version = "2.6.6"),
            )) {
            assertFalse(current(target, changed, root.toString()))
        }
    }

    @Test
    fun symlinkRetargetingInvalidatesCapturedHostIdentity() {
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        val link = temp.getRoot().toPath().resolve("project-link")
        assumeTrue("Symbolic links are required", createLink(link, first))
        val connection = connection(first.toString())
        val target =
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection,
                "ses_test",
                link.toString(),
            )!!
        assertTrue(current(target, connection, link.toString()))
        assertTrue(target.sameDirectory(first.toString(), link.toString()))

        Files.delete(link)
        assumeTrue("Symbolic links are required", createLink(link, second))

        assertFalse(current(target, connection, link.toString()))
        assertFalse(target.sameDirectory(first.toString(), link.toString()))
    }

    @Test
    fun sandboxUsesLexicalGuestPathsAndStillChecksHostIdentity() {
        val root = temp.newFolder("sandbox-project").toPath().toRealPath()
        val guest = SbxCli.guestBindPath(root.toString())
        val connection = connection(guest)
        val target =
            resolveOpenCodePromptTarget("sbx:test", connection, "ses_test", root.toString())!!

        assertEquals(guest, target.mappedDirectory)
        assertNull(
            resolveOpenCodePromptTarget(
                "sbx:test",
                connection.copy(sandboxShadowedRoots = listOf(root)),
                "ses_test",
                root.toString(),
            ),
        )
        assertTrue(target.sameDirectory(guest, "$guest/"))
        assertFalse(target.sameDirectory(guest, guest.uppercase()))
        assertTrue(current(target, connection, root.toString(), backendId = "sbx:test"))
        assertFalse(
            current(
                target,
                connection.copy(locationDirectory = "/another/workspace"),
                root.toString(),
                backendId = "sbx:test",
            ),
        )
    }

    @Test
    fun missingDirectoriesAndLocationsFailClosed() {
        val root = temp.newFolder("project").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val missing = temp.getRoot().toPath().resolve("missing")
        assertNull(
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection(root.toString()),
                "ses_test",
                missing.toString(),
            ),
        )
        assertNull(
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection(other.toString()),
                "ses_test",
                root.toString(),
            ),
        )
        assertNull(
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection(null),
                "ses_test",
                root.toString(),
            ),
        )

        val v1 = connection(null, OpenCodeWireProtocol.V1_18)
        val target =
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                v1,
                "ses_test",
                root.toString(),
            )!!
        assertTrue(current(target, v1, root.toString()))
    }

    private fun current(
        target: OpenCodePromptTarget,
        connection: OpenCodeServerConnection,
        hostDirectory: String,
        backendId: String = OpenCodeServerBackend.NATIVE_ID,
        sessionID: String = "ses_test",
        trusted: Boolean = true,
    ) = target.isCurrent(backendId, connection, sessionID, hostDirectory, trusted)

    private fun connection(
        directory: String?,
        protocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V2_CLI,
    ) =
        OpenCodeServerConnection(
            "http://127.0.0.1:4096",
            "pw",
            if (protocol == OpenCodeWireProtocol.V2_CLI) "2.6.7" else "1.18.0",
            protocol,
            7L,
            123L,
            locationDirectory = directory,
            projectID = if (protocol == OpenCodeWireProtocol.V2_CLI) "project" else null,
            projectRoot = directory,
            browserUrl = "http://ocwp-test.localhost",
        )

    private fun createLink(link: Path, target: Path): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
}
