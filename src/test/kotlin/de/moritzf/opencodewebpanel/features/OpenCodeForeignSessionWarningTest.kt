package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionAccess
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeForeignSessionWarningTest {
    @get:Rule val temp = TemporaryFolder()
    private val workspace = "/Users/me/web-ui"
    private var enabled = true
    private val sessions = mutableMapOf<String, OpenCodeSessionInfo>()
    private val loaded = mutableListOf<String>()
    private val warnings = mutableListOf<String>()
    private var clears = 0
    private var server =
        OpenCodeServerConnection(
            "http://localhost:1234",
            "",
            "1.18.0",
            OpenCodeWireProtocol.V1_18,
            1,
            0,
        )
    private val retries = mutableListOf<Runnable>()
    private val resolved = mutableListOf<OpenCodeSessionInfo>()

    private fun tracker(
        workspaceDirectory: () -> String = { workspace },
        executeAsync: (Runnable) -> Unit = { it.run() },
        deliver: (Runnable) -> Unit = { it.run() },
        onOutline: (String?) -> Unit = {},
    ) =
        OpenCodeDisplayedSession(
            warningEnabled = { enabled },
            connection = { server },
            workspaceDirectory = workspaceDirectory,
            loadSession = { _, sessionID ->
                loaded.add(sessionID)
                sessions[sessionID]
            },
            sessionAccess = { _, info ->
                when {
                    info.directory != workspace -> OpenCodeSessionAccess.NONE
                    info.projectID == "global" -> OpenCodeSessionAccess.DRAFT_ONLY
                    else -> OpenCodeSessionAccess.PROMPT
                }
            },
            executeAsync = executeAsync,
            deliver = deliver,
            retry = { _, task -> retries.add(task) },
            onResolved = { _, info -> resolved.add(info) },
            notify = { _, content -> warnings.add(content) },
            clearWarning = { clears += 1 },
            onOutline = onOutline,
        )

    private val warning = tracker()

    @Test
    fun sameFolderIsNotForeign() {
        assertFalse(OpenCodeForeignSessionPolicy.isForeign(workspace, workspace))
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("$workspace/", workspace))
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("C:/proj", "C:\\proj"))
    }

    @Test
    fun differentFolderAndSubdirectoryAreForeign() {
        assertTrue(OpenCodeForeignSessionPolicy.isForeign("/Users/me/other", workspace))
        assertTrue(OpenCodeForeignSessionPolicy.isForeign("$workspace/packages/app", workspace))
    }

    @Test
    fun distinctWorkspacesCanDifferOnlyInTrailingWhitespace() {
        org.junit.Assume.assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val plain = temp.newFolder("work").absolutePath
        val spaced = temp.newFolder("work ").absolutePath
        assertTrue(OpenCodeForeignSessionPolicy.isForeign(spaced, plain))
        assertTrue(OpenCodeForeignSessionPolicy.isForeign(plain, spaced))
    }

    @Test
    fun unknownDirectoryIsNotAMismatch() {
        assertFalse(OpenCodeForeignSessionPolicy.isForeign(null, workspace))
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("", workspace))
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("/Users/me/other", null))
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("   ", workspace))
    }

    @Test
    fun sandboxGuestPathCountsAsTheWorkspace() {
        assertFalse(
            OpenCodeForeignSessionPolicy.isForeign(
                "/c/Users/me/proj",
                "C:/Users/me/proj",
                SbxCli.guestToHostPathMappings("C:/Users/me/proj", includeIdentity = true),
            ),
        )
        assertTrue(
            OpenCodeForeignSessionPolicy.isForeign(
                "/c/Users/me/other",
                "C:/Users/me/proj",
                SbxCli.guestToHostPathMappings("C:/Users/me/proj", includeIdentity = true),
            ),
        )
    }

    @Test
    fun linuxSessionNamesDoNotBorrowWindowsSeparatorsOrHostAliases() {
        val guest = "/c/Users/me/proj"
        val host = "C:/Users/me/proj"
        val mappings = listOf(guest to host)
        for (path in listOf("/c/Users/me\\proj", "$guest\\")) {
            assertTrue(path, OpenCodeForeignSessionPolicy.isForeign(path, host, mappings))
        }
        assertTrue(
            OpenCodeForeignSessionPolicy.isForeign(
                "/repo\\app",
                "/repo/app",
                SbxCli.guestToHostPathMappings("/repo/app", includeIdentity = true),
            ),
        )
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("$guest/", host, mappings))
    }

    @Test
    fun sessionPathsCannotBypassNestedMountsOrRewriteLiteralHostNames() {
        val mounts = listOf("/repo" to "/repo", "/repo/docs" to "/external\\docs")
        for (path in listOf("/repo/./docs", "/repo//docs", "/repo/src/../docs", "/repo/\u0000")) {
            assertNull(path, OpenCodeHostPaths.translateGuestPath(path, mounts, literal = true))
        }
        assertEquals(
            "/external\\docs/sub\\folder",
            OpenCodeHostPaths.translateGuestPath("/repo/docs/sub\\folder", mounts, literal = true),
        )
    }

    @Test
    fun sandboxLookupKeepsTheOriginalGuestDirectoryEvenWithWarningsOff() {
        enabled = false
        val repo = temp.newFolder("repo").toPath().toRealPath()
        val alias = repo.resolveSibling("elsewhere")
        try {
            Files.createSymbolicLink(alias, repo)
        } catch (error: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(error)
        }
        val guestPath = SbxCli.guestBindPath(repo.toString())
        val prefixes = SbxCli.guestToHostPathMappings(repo.toString(), includeIdentity = true)
        assertTrue(
            OpenCodeForeignSessionPolicy.isForeign(alias.toString(), repo.toString(), prefixes),
        )
        assertFalse(OpenCodeForeignSessionPolicy.isForeign(guestPath, repo.toString(), prefixes))
        server =
            server.copy(
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                projectID = "project",
                locationDirectory = guestPath,
                ownedHostDirectory = repo.toString(),
                sandboxMounts = prefixes,
            )
        val session = info("ses_alias", alias.toString(), "Elsewhere").copy(projectID = "project")
        sessions[session.id] = session
        tracker().onDisplayedSessionChanged(session.id)
        assertEquals(session, resolved.single())
    }

    @Test
    fun guestPrefixTranslationCountsAsTheWorkspace() {
        val prefixes = listOf("/c/Users/me/proj" to "C:/Users/me/proj")
        assertFalse(
            OpenCodeForeignSessionPolicy.isForeign(
                "/C/Users/me/proj",
                "C:/Users/me/proj",
                guestToHostPrefixes = prefixes,
            ),
        )
        assertEquals(
            "C:/Users/me/proj/pkg",
            OpenCodeHostPaths.translateGuestPath("/c/Users/me/proj/pkg", prefixes),
        )
        assertTrue(
            OpenCodeForeignSessionPolicy.isForeign(
                "/c/Users/me/proj/pkg",
                "C:/Users/me/proj",
                guestToHostPrefixes = prefixes,
            ),
        )
    }

    @Test
    fun windowsGuestPathMappingWithoutGitKeepsTheExactCwd() {
        val root = temp.newFolder("outside-git").toPath().toRealPath()
        val workdir = Files.createDirectory(root.resolve("app"))
        Files.createDirectory(root.resolve("Other"))
        val guestRoot = SbxCli.guestBindPath(root.toString())
        val prefixes = listOf(guestRoot to root.toString())
        assertFalse(
            OpenCodeForeignSessionPolicy.isForeign("$guestRoot/app", workdir.toString(), prefixes),
        )
        assertTrue(OpenCodeForeignSessionPolicy.isForeign(guestRoot, workdir.toString(), prefixes))
        assertTrue(
            OpenCodeForeignSessionPolicy.isForeign(
                "$guestRoot/Other",
                workdir.toString(),
                prefixes,
            ),
        )
    }

    @Test
    fun sandboxWorkspaceSessionDoesNotPaintARedBorderOnWindows() {
        val root = temp.newFolder("repo").toPath().toRealPath()
        Files.createDirectory(root.resolve(".git"))
        val workdir = Files.createDirectory(root.resolve("app"))
        val linked = Files.createDirectory(root.resolve("linked-worktree"))
        Files.writeString(linked.resolve(".git"), "gitdir: ../.git/worktrees/linked-worktree\n")
        val guestRoot = SbxCli.guestBindPath(root.toString())
        val outlines = mutableListOf<String?>()
        server =
            server.copy(
                ownedHostDirectory = workdir.toString(),
                sandboxMounts =
                    SbxCli.guestToHostPathMappings(root.toString(), includeIdentity = true),
            )
        sessions["ses_here"] = info("ses_here", "$guestRoot/app", "Here")
        sessions["ses_root"] = info("ses_root", guestRoot, "Root")
        sessions["ses_linked"] = info("ses_linked", "$guestRoot/linked-worktree", "Linked")
        val local =
            tracker(
                workspaceDirectory = { error("Do not read pending YAML") },
                onOutline = outlines::add,
            )

        local.onDisplayedSessionChanged("ses_here")
        local.onDisplayedSessionChanged("ses_root")
        local.onDisplayedSessionChanged("ses_linked")

        assertEquals(listOf(null, null, null, "ses_linked"), outlines)
        assertFalse(
            OpenCodeForeignSessionPolicy.isForeign(
                "$guestRoot/app",
                root.toString(),
                listOf(guestRoot to root.toString()),
            ),
        )
        assertTrue(
            OpenCodeForeignSessionPolicy.isForeign(
                "$guestRoot/linked-worktree",
                root.toString(),
                listOf(guestRoot to root.toString()),
            ),
        )
    }

    @Test
    fun workspaceWarningsUseTheMountsOfEachLaunchAcrossPortChanges() {
        val id = "ses_mapped"
        val guest = "/home/agent/docs"
        sessions[id] = info(id, guest, "Docs")
        val local = tracker(workspaceDirectory = { error("Do not read pending YAML") })
        server =
            server.copy(ownedHostDirectory = workspace, sandboxMounts = listOf(guest to workspace))
        local.onDisplayedSessionChanged(id)
        assertTrue(warnings.isEmpty())
        val url = "http://localhost:9321"
        val remapped = server.copy(url = url, browserUrl = url)
        val replaced = remapped.copy(sandboxMounts = listOf(guest to "/other"))
        server = remapped
        local.recheck()
        assertTrue(warnings.isEmpty())
        server = replaced.copy(generation = 2)
        local.recheck()
        assertEquals(1, warnings.size)
    }

    @Test
    fun messageNamesBothDirectories() {
        val message =
            OpenCodeForeignSessionPolicy.message("Fix the build", "/Users/me/other", workspace)
        assertTrue(message.contains("\"Fix the build\""))
        assertTrue(message.contains("/Users/me/other"))
        assertTrue(message.contains(workspace))
        assertTrue(message.contains("other"))
        assertTrue(message.contains("web-ui"))
    }

    @Test
    fun untitledConversationStillNamesTheDirectories() {
        val message = OpenCodeForeignSessionPolicy.message("  ", "/tmp/other", "/tmp/web-ui")
        assertTrue(message.startsWith("This conversation belongs to"))
    }

    @Test
    fun foreignSelectionWarnsOnceUntilLeftAndReselected() {
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other chat")

        warning.onDisplayedSessionChanged("ses_other")
        warning.onDisplayedSessionChanged("ses_other")

        assertEquals(listOf("ses_other"), loaded)
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("Other chat"))

        warning.onDisplayedSessionChanged(null)
        warning.onDisplayedSessionChanged("ses_other")

        assertEquals(2, loaded.size)
        assertEquals(2, warnings.size)
    }

    @Test
    fun workspaceSessionClearsWithoutWarning() {
        sessions["ses_here"] = info("ses_here", workspace, "Here")

        warning.onDisplayedSessionChanged("ses_here")

        assertTrue(warnings.isEmpty())
        assertEquals(1, clears)
    }

    @Test
    fun foreignSelectionOutlinesThatSessionAndClearsWhenLeft() {
        val outlines = mutableListOf<String?>()
        val outlined = tracker(onOutline = outlines::add)
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other")
        sessions["ses_here"] = info("ses_here", workspace, "Here")

        outlined.onDisplayedSessionChanged("ses_other")
        outlined.onDisplayedSessionChanged("ses_other")
        outlined.recheck()
        outlined.onDisplayedSessionChanged("ses_here")

        assertEquals(listOf(null, "ses_other", "ses_other", null), outlines)
        assertEquals(1, warnings.size)
    }

    @Test
    fun suppressClearsTheOutline() {
        val outlines = mutableListOf<String?>()
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other")
        val pending = mutableListOf<Runnable>()
        val deferred = tracker(executeAsync = pending::add, onOutline = outlines::add)

        deferred.onDisplayedSessionChanged("ses_other")
        enabled = false
        deferred.suppress()
        pending.forEach { it.run() }

        assertEquals(listOf(null, null), outlines)
    }

    @Test
    fun classicConversationIsVerifiedWithWarningsDisabled() {
        enabled = false
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other")

        warning.onDisplayedSessionChanged("ses_other")

        assertEquals(listOf("ses_other"), loaded)
        assertFalse(warning.acceptsPrompt(server, "ses_other"))
        assertEquals("ses_other", warning.rejectedDraftSession(server))
        assertTrue(warnings.isEmpty())
        assertEquals(1, clears)
    }

    @Test
    fun promptAvailabilityFollowsOnlyTheVerifiedSessionAndServer() {
        enabled = false
        val ui = mutableListOf<Runnable>()
        val active = tracker(deliver = ui::add)
        val id = "ses_here"
        sessions[id] = info(id, workspace, "Here")
        active.onDisplayedSessionChanged(id)
        assertFalse(active.acceptsPrompt(server, id))
        assertEquals(null, active.rejectedDraftSession(server))
        ui.removeFirst().run()
        assertTrue(active.acceptsPrompt(server, id))
        assertEquals(null, active.rejectedDraftSession(server))
        assertFalse(active.acceptsPrompt(server.copy(generation = 2), id))
        assertFalse(active.acceptsPrompt(server.copy(url = "http://localhost:4321"), id))
        assertFalse(active.acceptsPrompt(server.copy(password = "rotated"), id))
        assertFalse(active.acceptsPrompt(server.copy(locationDirectory = "/other"), id))
        assertFalse(active.acceptsPrompt(server, "ses_other"))
        active.suppress()
        assertTrue(active.acceptsPrompt(server, id))
        sessions[id] = info(id, "$workspace/nested", "Moved")
        active.recheck()
        assertFalse(active.acceptsPrompt(server, id))
        ui.removeFirst().run()
        assertFalse(active.acceptsPrompt(server, id))
        assertEquals(id, active.rejectedDraftSession(server))
        assertEquals(null, active.rejectedDraftSession(server.copy(generation = 2)))
        sessions[id] = info(id, workspace, "Back")
        active.recheck()
        active.onDisplayedSessionChanged(null)
        ui.removeFirst().run()
        assertFalse(active.acceptsPrompt(server, id))
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun aGlobalConversationWithAnExactDirectoryCanAcceptUnsentContext() {
        server = server.copy(wireProtocol = OpenCodeWireProtocol.V2_CLI, projectID = "global")
        val id = "ses_global"
        sessions[id] = info(id, workspace, "Here").copy(projectID = "global")
        warning.onDisplayedSessionChanged(id)
        assertFalse(warning.acceptsPrompt(server, id))
        assertEquals(null, warning.rejectedDraftSession(server))
        sessions[id] = info(id, "/other", "Other").copy(projectID = "global")
        warning.recheck()
        assertEquals(id, warning.rejectedDraftSession(server))
    }

    @Test
    fun portChangeCanReopenOnlyTheVerifiedConversationOnTheSameServe() {
        val id = "ses_here"
        val nextUrl = "http://127.0.0.1:49126"
        val ui = mutableListOf<Runnable>()
        val active = tracker(deliver = ui::add)
        for (version in listOf("1.18.0", "2.5.1", "2.6.7")) {
            val v2 = version.startsWith("2")
            server =
                OpenCodeServerConnection(
                    "http://127.0.0.1:49123",
                    "test",
                    version,
                    if (v2) OpenCodeWireProtocol.V2_CLI else OpenCodeWireProtocol.V1_18,
                    7,
                    123,
                    locationDirectory = if (v2) workspace else null,
                    projectID = if (v2) "project" else null,
                    ownedHostDirectory = workspace,
                )
            sessions[id] = info(id, workspace, "Here").copy(projectID = server.projectID)
            val page =
                OpenCodeServerProtocol.buildServerSessionUrl(server.url, id, version, workspace)
            val next = server.copy(url = nextUrl, browserUrl = nextUrl)
            active.onDisplayedSessionChanged(id, force = true)
            assertEquals(null, active.sessionForPortChange(next, page))
            ui.removeFirst().run()
            assertEquals(id, active.sessionForPortChange(next, page))
            assertNull(
                active.sessionForPortChange(
                    next.copy(sandboxMounts = listOf(workspace to "/other")),
                    page,
                ),
            )
            assertFalse(active.acceptsPrompt(next, id))
            assertEquals(null, active.sessionForPortChange(next, "$page#settings"))
            assertEquals(null, active.sessionForPortChange(next, page.replace(id, "ses_other")))
            assertEquals(null, active.sessionForPortChange(next, page.replace(server.url, nextUrl)))
            assertEquals(null, active.sessionForPortChange(next.copy(generation = 8), page))
            assertEquals(null, active.sessionForPortChange(next.copy(password = "other"), page))
            assertEquals(
                null,
                active.sessionForPortChange(next.copy(ownedHostDirectory = "/other"), page),
            )
            assertEquals(
                null,
                active.sessionForPortChange(next.copy(locationDirectory = "/other"), page),
            )
            if (version == "2.6.7") {
                assertEquals(null, active.sessionForPortChange(next, "$page&session=$id"))
                assertEquals(
                    null,
                    active.sessionForPortChange(
                        next,
                        "${server.url}/?session=$id&directory=/other",
                    ),
                )
            }
            active.invalidate(id)
            assertEquals(null, active.sessionForPortChange(next, page))
            sessions[id] = sessions.getValue(id).copy(directory = "$workspace/nested")
            active.recheck()
            ui.removeFirst().run()
            assertEquals(null, active.sessionForPortChange(next, page))
        }
    }

    @Test
    fun globalDraftOnlyConversationCanReopenButNeverInheritsPromptAccess() {
        server =
            server.copy(
                version = "2.6.7",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                locationDirectory = workspace,
                projectID = "global",
            )
        val id = "ses_global"
        val page =
            OpenCodeServerProtocol.buildServerSessionUrl(server.url, id, server.version, workspace)
        sessions[id] = info(id, workspace, "Here").copy(projectID = "global")
        warning.onDisplayedSessionChanged(id)
        val url = "http://localhost:4321"
        val next = server.copy(url = url, browserUrl = url)
        assertEquals(id, warning.sessionForPortChange(next, page))
        assertFalse(warning.acceptsPrompt(next, id))
        assertFalse(warning.acceptsPrompt(server, id))
    }

    @Test
    fun invalidationRejectsBothResolvedAndPendingResultsBeforeTheUiRechecks() {
        val ui = mutableListOf<Runnable>()
        val active = tracker(deliver = ui::add)
        val id = "ses_here"
        sessions[id] = info(id, workspace, "Here")
        active.onDisplayedSessionChanged(id)
        active.invalidate("ses_elsewhere")
        ui.removeFirst().run()
        assertTrue(active.acceptsPrompt(server, id))
        active.invalidate(id)
        assertFalse(active.acceptsPrompt(server, id))
        active.recheck()
        active.invalidate(id)
        ui.removeFirst().run()
        assertFalse(active.acceptsPrompt(server, id))
        assertEquals(1, resolved.size)
        active.recheck()
        ui.removeFirst().run()
        assertTrue(active.acceptsPrompt(server, id))
    }

    @Test
    fun onlyAnUnresolvedSessionNeedsAnEventDrivenRetry() {
        enabled = false
        val id = "ses_here"
        assertFalse(warning.needsLookup())
        warning.onDisplayedSessionChanged(id)
        repeat(3) {
            assertFalse(warning.needsLookup())
            retries.removeFirst().run()
        }
        assertTrue(warning.needsLookup())
        sessions[id] = info(id, workspace, "Here")
        warning.recheck()
        assertFalse(warning.needsLookup())
        assertTrue(warning.acceptsPrompt(server, id))
        sessions[id] = info(id, "/other", "Other")
        warning.recheck()
        assertFalse(warning.needsLookup())
        assertFalse(warning.acceptsPrompt(server, id))
        server = server.copy(generation = 2)
        assertTrue(warning.needsLookup())
        warning.onDisplayedSessionChanged(null)
        assertFalse(warning.needsLookup())
    }

    @Test
    fun missingDirectoryDoesNotWarn() {
        sessions["ses_unknown"] =
            OpenCodeSessionInfo("Untitled", parentID = null, id = "ses_unknown")

        warning.onDisplayedSessionChanged("ses_unknown")

        assertTrue(warnings.isEmpty())
        assertEquals(1, clears)
    }

    @Test
    fun staleLookupDoesNotWarnAfterTheUserLeaves() {
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other")
        val pending = mutableListOf<Runnable>()
        val deferred = tracker(executeAsync = pending::add)

        deferred.onDisplayedSessionChanged("ses_other")
        deferred.onDisplayedSessionChanged("ses_here")
        pending.forEach { it.run() }

        assertTrue(warnings.isEmpty())
    }

    @Test
    fun optInRechecksTheSessionAlreadyOnScreen() {
        enabled = false
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other")
        warning.onDisplayedSessionChanged("ses_other")
        assertEquals(listOf("ses_other"), loaded)
        assertTrue(warnings.isEmpty())

        enabled = true
        warning.recheck()

        assertEquals(listOf("ses_other", "ses_other"), loaded)
        assertEquals(1, warnings.size)
    }

    @Test
    fun suppressDropsAnInFlightWarning() {
        sessions["ses_other"] = info("ses_other", "/Users/me/other", "Other")
        val pending = mutableListOf<Runnable>()
        val deferred = tracker(executeAsync = pending::add)

        deferred.onDisplayedSessionChanged("ses_other")
        enabled = false
        deferred.suppress()
        pending.forEach { it.run() }

        assertTrue(warnings.isEmpty())
    }

    @Test
    fun optimisticRouteResolvesBothScopeAndWarningAfterCreation() {
        server = server.copy(wireProtocol = OpenCodeWireProtocol.V2_CLI)
        warning.onDisplayedSessionChanged("ses_new")
        warning.onDisplayedSessionChanged("ses_new")
        assertTrue(warnings.isEmpty())
        assertTrue(resolved.isEmpty())
        val created = info("ses_new", "/other", "Other").copy(projectID = "project")
        sessions[created.id] = created
        retries.single().run()
        assertEquals(listOf(created), resolved)
        assertEquals(1, warnings.size)
        assertEquals(2, loaded.size)
    }

    @Test
    fun windowsSessionPathsFollowOpenCodeDriveAliases() {
        for (path in
            listOf(
                "/C:/Projects/App",
                "/C/Projects/App",
                "/cygdrive/C/Projects/App",
                "/mnt/C/Projects/App",
            )) {
            assertEquals("C:/Projects/App", OpenCodeDisplayedSession.windowsSessionPath(path))
        }
        for (path in listOf("//server/share", "/mnt/data/App", "D:/Projects/App")) {
            assertEquals(path, OpenCodeDisplayedSession.windowsSessionPath(path))
        }
    }

    @Test
    fun sharedLookupRecognizesDirectoryAliasesButNotSiblingFolders() {
        enabled = false
        val repo = temp.newFolder("repo").toPath()
        val alias = repo.resolveSibling("alias")
        try {
            Files.createSymbolicLink(alias, repo)
        } catch (_: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeTrue("Symlinks unavailable", false)
        }
        server =
            server.copy(
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                projectID = "project",
                locationDirectory = repo.toString(),
            )
        val session = info("ses_alias", alias.toString(), "Alias").copy(projectID = "project")
        sessions[session.id] = session
        warning.onDisplayedSessionChanged(session.id)
        assertEquals(repo.toString(), resolved.single().directory)
        // Prime the path cache while the alias still resolves. Windows keys are lexical.
        OpenCodeServerProtocol.filesystemPathKey(alias.toString())
        Files.delete(alias)
        warning.recheck()
        assertEquals(alias.toString(), resolved.last().directory)
        val nested = Files.createDirectory(repo.resolve("nested")).toString()
        Files.createSymbolicLink(alias, repo.resolve("nested"))
        warning.recheck()
        assertEquals(alias.toString(), resolved.last().directory)
        sessions[session.id] = session.copy(directory = nested)
        warning.recheck()
        assertEquals(nested, resolved.last().directory)
    }

    @Test
    fun sharedLookupWaitsForProjectIdentityWithWarningsOff() {
        enabled = false
        server = server.copy(wireProtocol = OpenCodeWireProtocol.V2_CLI, projectID = "project")
        val session = info("ses_new", workspace, "New")
        sessions[session.id] = session
        warning.onDisplayedSessionChanged(session.id)
        assertFalse(warning.needsLookup(session.id))
        assertTrue(resolved.isEmpty())
        val complete = session.copy(projectID = "project")
        sessions[session.id] = complete
        retries.single().run()
        assertFalse(warning.needsLookup(session.id))
        assertEquals(listOf(complete), resolved)
    }

    @Test
    fun movingAnOpenSessionRechecksWithoutNavigation() {
        val outlines = mutableListOf<String?>()
        val active = tracker(onOutline = outlines::add)
        sessions["ses_1"] = info("ses_1", workspace, "Here")
        active.onDisplayedSessionChanged("ses_1")
        sessions["ses_1"] = info("ses_1", "/other", "There")
        active.recheck()
        assertEquals("ses_1", outlines.last())
        sessions["ses_1"] = info("ses_1", workspace, "Here")
        active.recheck()
        assertEquals(null, outlines.last())
        assertEquals(1, warnings.size)
    }

    @Test
    fun delayedResultsCannotRestoreAnOldProjectOrConnection() {
        val ui = mutableListOf<Runnable>()
        val active = tracker(deliver = ui::add)
        sessions["ses_a"] = info("ses_a", "/other", "Other")
        active.onDisplayedSessionChanged("ses_a")
        active.onDisplayedSessionChanged("ses_b")
        ui.removeFirst().run()
        ui.removeFirst().run()
        active.onDisplayedSessionChanged("ses_a")
        retries.single().run()
        server = server.copy(generation = 2)
        ui.single().run()
        assertEquals(listOf("ses_a", "ses_b", "ses_a"), loaded)
        assertTrue(resolved.isEmpty())
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun symlinkTargetsAreRecheckedAcrossWorktrees() {
        val repo = temp.newFolder("repo").toPath()
        Files.createDirectory(repo.resolve(".git"))
        val app = Files.createDirectory(repo.resolve("app"))
        val other = Files.createDirectory(repo.resolve("other"))
        Files.writeString(other.resolve(".git"), "gitdir: ../.git/worktrees/other\n")
        val link = temp.root.toPath().resolve("current")
        try {
            Files.createSymbolicLink(link, app)
        } catch (error: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException(error)
        }
        val active = tracker(workspaceDirectory = { link.toString() })
        sessions["ses_repo"] = info("ses_repo", repo.toString(), "Workspace")
        active.onDisplayedSessionChanged("ses_repo")
        assertTrue(warnings.isEmpty())
        Files.delete(link)
        Files.createSymbolicLink(link, other)
        active.recheck()
        assertEquals(1, warnings.size)
    }

    @Test
    fun missingSessionRetriesStopAndReconnectCanRecover() {
        warning.onDisplayedSessionChanged("ses_new")
        repeat(3) { retries.removeFirst().run() }
        assertTrue(retries.isEmpty())
        assertTrue(warnings.isEmpty())
        sessions["ses_new"] = info("ses_new", "/other", "Other")
        warning.recheck()
        assertEquals(1, warnings.size)
    }

    @Test
    fun disabledWarningStillResolvesTheNativeScopeWithoutReadingMounts() {
        enabled = false
        server = server.copy(wireProtocol = OpenCodeWireProtocol.V2_CLI)
        val active = tracker(workspaceDirectory = { error("Unnecessary directory lookup") })
        sessions["ses_other"] = info("ses_other", "/other", "Other").copy(projectID = "project")
        active.onDisplayedSessionChanged("ses_other")
        assertEquals("ses_other", resolved.single().id)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun nestedMountOverridesHostSpellingAndParentMapping() {
        val mounts = listOf("/work" to "/repo", "/work/nested" to "/other")
        assertTrue(OpenCodeForeignSessionPolicy.isForeign("/work/nested", "/work/nested", mounts))
        assertFalse(OpenCodeForeignSessionPolicy.isForeign("/work/nested", "/other", mounts))
        assertFalse(
            OpenCodeForeignSessionPolicy.isForeign(
                "/work/nested-more",
                "/repo/nested-more",
                mounts,
            ),
        )
    }

    private fun info(
        id: String,
        directory: String,
        title: String,
    ): OpenCodeSessionInfo {
        return OpenCodeSessionInfo(
            title,
            parentID = null,
            id = id,
            directory = directory,
        )
    }
}
