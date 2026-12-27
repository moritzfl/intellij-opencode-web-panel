package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeBrowserAuth
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxExtraMount
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxMountedPaths
import de.moritzf.opencodewebpanel.server.SbxSandboxRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeNavigationRequestsTest {
    @get:Rule val temp = TemporaryFolder()
    private val service =
        OpenCodeServerConnection(
            "http://127.0.0.1:4096",
            "fixture",
            "2.6.4",
            OpenCodeWireProtocol.V2_CLI,
            1,
            0,
            browserUrl = "http://ocwp-abc.localhost:4096",
        )
    private var connection: OpenCodeServerConnection? = service
    private val solid =
        "/server/${OpenCodeServerProtocol.encodeDirectory(service.browserUrl)}/session"
    private var url = "${service.browserUrl}/?session=ses_first"
    private var revision = 1L
    private var disposed = false
    private var parked: OpenCodeBrowserAuth? = null
    private var session: OpenCodeSessionInfo? =
        OpenCodeSessionInfo("", null, "ses_first", "/actual workspace ")
    private var lookups = 0
    private var onLookup = {}
    private val requests =
        OpenCodeNavigationRequests(
            { url },
            { connection },
            { revision },
            { disposed },
            { server, id ->
                assertEquals(connection, server)
                assertEquals("ses_first", id)
                lookups++
                onLookup()
                session
            },
            { parked },
        )

    @Test
    fun cliSessionsUseOnlyTheirVerifiedLocationAcrossFrontends() {
        for (route in
            listOf(
                "/?session=ses_first",
                "/?directory=/wrong&session=ses_first",
                "/?location%5Bdirectory%5D=/wrong&session=ses_first",
                "$solid/ses_first",
            )) {
            url = service.browserUrl + route
            val request = checkNotNull(requests.begin())
            assertTrue(request.sessionScoped)
            assertEquals(listOf("/actual workspace "), request.resolveBases("/payload", "/project"))
        }
        assertEquals(4, lookups)
    }

    @Test
    fun missingMismatchedOrMovedSessionCannotFallBackToTheProject() {
        val valid = checkNotNull(session)
        url += "&directory=/wrong"
        for (invalid in
            listOf(
                null,
                valid.copy(id = "ses_other"),
                valid.copy(directory = null),
                valid.copy(directory = "relative"),
                valid.copy(directory = "/invalid\u0000path"),
            )) {
            session = invalid
            assertNull(requests.begin()!!.resolveBases("/project"))
        }
        session = valid
        onLookup = { requests.invalidate() }
        assertNull(requests.begin()!!.resolveBases("/project"))
        onLookup = { revision++ }
        assertNull(requests.begin()!!.resolveBases("/project"))
    }

    @Test
    fun malformedRouteCannotBecomeADraft() {
        for (query in
            listOf(
                "session=ses_first&session=ses_other",
                "session=bad",
                "session=",
                "session=ses_",
                "session=ses_first&directory=/wrong&location%5Bdirectory%5D=/actual",
                "directory=/invalid%00dir",
                "directory=relative",
            )) {
            url = "${service.browserUrl}/?$query"
            assertNull(query, requests.begin())
        }
        for (path in
            listOf(
                "$solid/invalid",
                "$solid//ses_first",
                "$solid/invalid?session=ses_first",
                "$solid/ses_first?session=ses_other",
                "$solid/ses_first?session=ses_first",
                "$solid/ses_first/extra",
                "${solid.replace("/session", "/%73ession")}/ses_first",
                "$solid%2Fses_first",
                "/new-session?session=ses_first",
                "$solid/ses_first/session/ses_other",
                "$solid/ses_first%2Fother",
                "/server/${OpenCodeServerProtocol.encodeDirectory(service.url)}/session/ses_first",
                "/server/foreign/session/ses_first",
                "/extra$solid/ses_first",
                "/settings/session/ses_first",
                "/session/ses_first",
            )) {
            url = service.browserUrl + path
            assertNull(path, requests.begin())
        }
        assertEquals(0, lookups)
    }

    @Test
    fun newClickAfterMoveUsesTheCurrentLocationEvenWhenTheUrlDidNotChange() {
        val first = checkNotNull(requests.begin())
        assertEquals(listOf("/actual workspace "), first.resolveBases())
        session = checkNotNull(session).copy(directory = "/other")
        requests.invalidate()
        assertFalse(first.isCurrent())
        assertEquals(listOf("/other"), requests.begin()!!.resolveBases("/project"))
        assertEquals(2, lookups)
    }

    @Test
    fun classicServerTabsResolveTheirSessionAndRejectConflictingProjectRoutes() {
        for (protocol in
            listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V1_18_EMBEDDED_V2)) {
            connection = service.copy(wireProtocol = protocol, version = "1.19.6")
            url = "${service.browserUrl}$solid/ses_first"
            val current = checkNotNull(requests.begin())
            assertTrue(current.sessionScoped)
            assertEquals(listOf("/actual workspace "), current.resolveBases("/project"))
            url = "${service.browserUrl}/L3RtcA/session/ses_first"
            assertNull(requests.begin()!!.resolveBases("/project"))
            val key = OpenCodeServerProtocol.encodeDirectory("/actual workspace ")
            url = "${service.browserUrl}/$key/session/ses_first"
            assertEquals(listOf("/actual workspace "), requests.begin()!!.resolveBases("/project"))
        }
        session = null
        url = "${service.browserUrl}$solid/ses_first"
        assertNull(requests.begin()!!.resolveBases("/project"))
        assertEquals(7, lookups)
    }

    @Test
    fun onlyDraftsUseLocalResolution() {
        url = "${service.browserUrl}/?directory=/draft"
        assertEquals(listOf("/draft", "/project"), requests.begin()!!.resolveBases("/project"))
        url = "${service.browserUrl}/L3RtcA/session/ses_first"
        connection = service.copy(wireProtocol = OpenCodeWireProtocol.UNKNOWN)
        assertNull(requests.begin())
        parked = OpenCodeBrowserAuth(service.browserUrl, service.password)
        connection = null
        url = "${service.browserUrl}/?session=ses_first&directory=/retained"
        assertNull(requests.begin())
        url = "${service.browserUrl}/?directory=/retained"
        assertEquals(listOf("/retained", "/project"), requests.begin()!!.resolveBases("/project"))
        assertEquals(0, lookups)
    }

    @Test
    fun sandboxDraftKeepsItsOwnDirectoryAndAliasesWhileParked() {
        val repo = temp.newFolder("repo").canonicalPath
        val directory = SbxCli.guestBindPath(temp.newFolder("repo", "app").canonicalPath)
        val alias = "/home/agent/docs" to "/shared"
        val paths =
            SbxMountedPaths(
                SbxLaunchSpec.defaults(repo).copy(workingDirectory = "./app"),
                SbxSandboxRecord("vm", "fixture", "opencode", repo),
                listOf(SbxExtraMount(alias.second, alias.first)),
                null,
                null,
            )
        url = service.browserUrl
        connection =
            service.copy(ownedHostDirectory = paths.hostDirectory, sandboxMounts = paths.mounts)
        val live = checkNotNull(requests.begin())
        assertEquals(listOf(directory), live.resolveBases("/next"))
        assertTrue(alias in live.guestToHostPrefixes)
        assertFalse(live.guestToHostPrefixes.any { it.first == it.second })
        connection =
            service.copy(ownedHostDirectory = paths.hostDirectory, sandboxMounts = emptyList())
        assertFalse(live.isCurrent())
        connection = null
        parked = OpenCodeBrowserAuth(url, service.password, "vm", paths)
        val draft = checkNotNull(requests.begin())
        assertEquals(listOf(directory), draft.resolveBases("/next"))
        assertEquals(live.guestToHostPrefixes, draft.guestToHostPrefixes)
        parked = OpenCodeBrowserAuth(url, service.password, "replacement", paths)
        assertFalse(draft.isCurrent())
    }

    @Test
    fun latestRequestWinsAcrossEditorProjectViewAndDiffLookups() {
        val first = checkNotNull(requests.begin())
        val second = checkNotNull(requests.begin())
        assertFalse(first.isCurrent())
        assertTrue(second.isCurrent())
        revision++
        assertFalse(second.isCurrent())
        val third = checkNotNull(requests.begin())
        url = "${service.browserUrl}/?session=ses_next"
        assertFalse(third.isCurrent())
        val fourth = checkNotNull(requests.begin())
        connection = service.copy(generation = 2)
        assertFalse(fourth.isCurrent())
        val fifth = checkNotNull(requests.begin())
        disposed = true
        assertFalse(fifth.isCurrent())
        assertNull(requests.begin())
    }

    @Test
    fun onlyTheCurrentProjectOriginOrExplicitlyParkedDocumentMayNavigate() {
        url = service.url
        assertNull(requests.begin())
        url = service.browserUrl
        val paired = checkNotNull(requests.begin())
        connection = null
        assertFalse(paired.isCurrent())
        assertNull(requests.begin())
        parked = OpenCodeBrowserAuth(service.url, service.password)
        assertNull(requests.begin())
        url = service.url
        val retained = checkNotNull(requests.begin())
        assertTrue(retained.isCurrent())
        parked = null
        assertFalse(retained.isCurrent())
    }
}
