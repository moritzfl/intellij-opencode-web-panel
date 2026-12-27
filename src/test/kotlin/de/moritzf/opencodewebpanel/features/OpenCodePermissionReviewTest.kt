package de.moritzf.opencodewebpanel.features

import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.features.OpenCodeNotificationEventProcessor.Outcome.Notify
import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import de.moritzf.opencodewebpanel.server.OpenCodePermissionScope
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenCodePermissionReviewTest {
    private val current = AtomicBoolean(true)
    private val requests = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    private val identity =
        OpenCodeNotificationServerIdentity(1, url, 0, "/workspace", "sbx:fixture")
    private val connection =
        OpenCodeServerConnection(
            url,
            "fixture",
            "2.6.7",
            OpenCodeWireProtocol.V2_CLI,
            1,
            0,
            locationDirectory = identity.directory,
            projectID = "project",
        )
    private val classicSession =
        """{"id":"ses_one","directory":"/workspace","projectID":"project"}"""
    private val session =
        """{"id":"ses_one","location":{"directory":"/workspace"},"projectID":"project"}"""
    private val child =
        """{"id":"ses_child","parentID":"ses_one","location":{"directory":"/workspace"},"projectID":"project"}"""

    private fun siblings(count: Int) =
        (1..count).joinToString(",") { child.replace("ses_child", "ses_$it") }

    private val pending =
        """{"id":"per_1","sessionID":"ses_one","action":"read","resources":["sample"],"save":["*"]}"""
    @Volatile private var info = session
    @Volatile private var permissions = pending
    @Volatile private var active = ""
    @Volatile private var children = ""
    @Volatile private var childPage: (String) -> String = { """{"data":[$children]}""" }
    @Volatile private var beforeResponse: (String) -> Unit = {}
    @Volatile private var postStatus = 200

    @Before
    fun start() {
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.bufferedReader().use { it.readText() }
            requests += "${exchange.requestMethod} ${exchange.requestURI} $body".trimEnd()
            val response =
                when (path) {
                    "/api/session/ses_one" -> """{"data":$info}"""
                    "/api/session/active" -> """{"data":{$active}}"""
                    "/api/session",
                    "/session/ses_one/children" -> childPage(exchange.requestURI.rawQuery.orEmpty())
                    "/session/ses_one" -> classicSession
                    "/api/permission/request",
                    "/api/form" ->
                        """{"location":{"directory":"/workspace"},"data":[$permissions]}"""
                    "/permission" -> "[$permissions]"
                    else -> "true"
                }.toByteArray()
            beforeResponse(path)
            exchange.sendResponseHeaders(
                if (exchange.requestMethod == "POST") postStatus else 200,
                response.size.toLong(),
            )
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
    }

    @After fun stop() = server.stop(0)

    private fun request(server: OpenCodeServerConnection = connection, id: String = "per_1") =
        OpenCodePermissionRequest(
            identity.copy(wireProtocol = server.wireProtocol),
            server,
            "ses_one",
            id,
            current::get,
        )

    private fun posts() = requests.filter { it.startsWith("POST") }

    private fun alert(kind: String, requestID: String = "") =
        Notify(
            OpenCodeServerProtocol.SystemNotificationPayload(
                "event",
                identity.directory,
                "",
                "Title",
                "Body",
                kind,
                "ses_one",
                requestID,
                canReviewPermission = kind == "permission",
            ),
            live = true,
        )

    @Test
    fun lateAlertsRequireTheSamePendingRequestAndSession() {
        val scope = identity.copy(wireProtocol = connection.wireProtocol)
        val permission = alert("permission", "per_1")
        val question = alert("question", "frm_1")
        assertEquals(permission, scope.recheck(permission, connection))
        assertTrue(
            requests.single().startsWith("GET /api/permission/request?location%5Bdirectory%5D="),
        )
        permissions = pending.replace("ses_one", "ses_other")
        assertNull(scope.recheck(permission, connection))
        permissions = ""
        assertNull(scope.recheck(permission, connection))
        assertNull(scope.recheck(question, connection))
        permissions = """{"id":"frm_1","sessionID":"ses_one"}"""
        assertEquals(question, scope.recheck(question, connection))
        assertTrue(requests.last().startsWith("GET /api/form?location%5Bdirectory%5D="))
        permissions = """{"id":"per_1","sessionID":"ses_one"}"""
        assertFalse(checkNotNull(scope.recheck(permission, connection)).payload.canReviewPermission)
        permissions = "{}"
        val fallback = checkNotNull(scope.recheck(permission, connection))
        assertFalse(fallback.live)
        assertFalse(fallback.payload.canReviewPermission)
        requests.clear()
        assertNull(scope.recheck(permission, connection.copy(generation = 2)))
        val restored = permission.copy(live = false)
        assertEquals(restored, scope.recheck(restored, connection))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun onlyAStillRequiredPermissionOverridesAutomaticApprovalFrom244() {
        val scope = identity.copy(wireProtocol = connection.wireProtocol)
        val permission = alert("permission", "per_1")
        val mandatory = permission.copy(required = true)
        assertEquals(permission, scope.recheck(mandatory, connection))
        permissions = pending.dropLast(1) + ""","metadata":{"required":true}}"""
        assertEquals(permission, scope.recheck(permission, connection.copy(version = "2.4.3")))
        assertEquals(mandatory, scope.recheck(permission, connection.copy(version = "2.4.4")))
        permissions = permissions.replace("true", "\"true\"")
        assertEquals(permission, scope.recheck(mandatory, connection))
    }

    @Test
    fun responseReadyWaitsForDirectSubagentsInTheSameLocationOnly() {
        val scope = identity.copy(wireProtocol = connection.wireProtocol)
        val ready = alert("session")
        val error = alert("error")
        children = child
        assertEquals(ready, scope.recheck(ready, connection))
        assertEquals(listOf("GET /api/session/active"), requests)
        active = """"ses_child":{"type":"running"}"""
        assertNull(scope.recheck(ready, connection))
        assertEquals(
            "GET /api/session?directory=%2Fworkspace&parentID=ses_one&limit=50",
            requests.last(),
        )
        children = child.replace("ses_one", "ses_parent")
        assertEquals(ready, scope.recheck(ready, connection))
        children = child.replace("/workspace", "/elsewhere")
        assertEquals(ready, scope.recheck(ready, connection))
        children =
            """{"id":"ses_child","parentID":"ses_one","directory":"/workspace","projectID":"project"}"""
        assertEquals(ready, scope.recheck(ready, connection))
        children = child.replace("\"project\"", "\"another\"")
        assertEquals(ready, scope.recheck(ready, connection))
        children = child.dropLast(1) + ""","time":{"archived":1}}"""
        assertEquals(ready, scope.recheck(ready, connection))
        children = child
        requests.clear()
        assertEquals(error, scope.recheck(error, connection))
        assertEquals(ready, scope.recheck(ready, connection.copy(version = "2.0.17")))
        assertEquals(ready, scope.recheck(ready, connection.copy(projectID = null)))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun responseReadyFindsAnOlderRunningChildAndStopsAtTheFirstMatch() {
        val scope = identity.copy(wireProtocol = connection.wireProtocol)
        val ready = alert("session")
        val query = "GET /api/session?directory=%2Fworkspace&parentID=ses_one&limit=50"
        val siblings = siblings(49)
        active = """"ses_child":{"type":"running"}"""
        childPage = { params ->
            val last = if ("cursor=" in params) child else child.replace("/workspace", "/elsewhere")
            """{"data":[$siblings,$last],"cursor":{"next":"next +&"}}"""
        }
        assertNull(scope.recheck(ready, connection))
        assertEquals(
            listOf("GET /api/session/active", query, "$query&cursor=next+%2B%26"),
            requests,
        )

        requests.clear()
        active = """"ses_1":{"type":"running"}"""
        assertNull(scope.recheck(ready, connection))
        assertEquals(listOf("GET /api/session/active", query), requests)

        requests.clear()
        active = """"ses_unrelated":{"type":"running"}"""
        assertEquals(ready, scope.recheck(ready, connection))
        assertEquals("Repeated cursor", 3, requests.size)
        requests.clear()
        childPage = { """{"data":[$siblings],"cursor":{"next":"unused"}}""" }
        assertEquals(ready, scope.recheck(ready, connection))
        assertEquals("Short final page", 2, requests.size)
    }

    @Test
    fun responseReadyBoundsChildLookupsWhenOtherProjectsAreBusy() {
        val scope = identity.copy(wireProtocol = connection.wireProtocol)
        val ready = alert("session")
        val siblings = siblings(50)
        active = """"ses_unrelated":{"type":"running"}"""
        childPage = { """{"data":[$siblings],"cursor":{"next":"page-${requests.size}"}}""" }
        assertEquals(ready, scope.recheck(ready, connection))
        assertEquals("One active lookup and at most ten pages", 11, requests.size)
        for (cursor in listOf("", " ", "x".repeat(16385))) {
            requests.clear()
            childPage = { """{"data":[$siblings],"cursor":{"next":"$cursor"}}""" }
            assertEquals(ready, scope.recheck(ready, connection))
            assertEquals("Invalid cursor", 2, requests.size)
        }
        for (page in
            listOf(
                """{"data":[$siblings,{}],"cursor":{"next":"oversized"}}""",
                """{"data":{},"cursor":{"next":"invalid"}}""",
                """{"data":[$siblings],"cursor":{"next":42}}""",
                """[$siblings]""",
                "Invalid response",
            )) {
            requests.clear()
            childPage = { page }
            assertEquals(ready, scope.recheck(ready, connection))
            assertEquals("Invalid child page", 2, requests.size)
        }
    }

    @Test
    fun childLookupsStopWhenTheServerChangesOrTheReadBudgetExpires() {
        val scope = identity.copy(wireProtocol = connection.wireProtocol)
        active = """"ses_unrelated":{"type":"running"}"""
        val siblings = siblings(50)
        childPage = { """{"data":[$siblings],"cursor":{"next":"page-${requests.size}"}}""" }
        assertNull(scope.recheck(alert("session"), connection) { false })
        assertTrue(requests.isEmpty())
        for ((path, expected) in listOf("/api/session/active" to 1, "/api/session" to 2)) {
            requests.clear()
            current.set(true)
            beforeResponse = { if (it == path) current.set(false) }
            assertNull(scope.recheck(alert("session"), connection, current::get))
            assertEquals("Stale server after $path", expected, requests.size)
        }

        requests.clear()
        beforeResponse = {}
        val sequence =
            OpenCodeSessionApi.fetchSessionChildren(
                url,
                "",
                identity.directory,
                "ses_one",
                wireProtocol = connection.wireProtocol,
                readTimeoutMillis = 3000,
                nanoTime = { TimeUnit.MILLISECONDS.toNanos(1500L * requests.size) },
            )
        assertTrue(requests.isEmpty())
        assertEquals(100, sequence.count())
        assertEquals("No third page after two slow reads", 2, requests.size)
    }

    @Test
    fun classicChildrenAlwaysUseOneDirectoryScopedRequest() {
        val child = """{"id":"ses_child","parentID":"ses_one","directory":"/my app"}"""
        for (protocol in
            listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V1_18_EMBEDDED_V2)) {
            requests.clear()
            childPage = {
                if (protocol == OpenCodeWireProtocol.V1_18) "[$child]"
                else """{"data":[$child],"cursor":{"next":"unused"}}"""
            }
            val result =
                OpenCodeServerProtocol.fetchSessionChildren(
                    url,
                    "",
                    "/my app",
                    "ses_one",
                    wireProtocol = protocol,
                )
            assertEquals("ses_child", result.single().id)
            assertEquals(listOf("GET /session/ses_one/children?directory=%2Fmy+app"), requests)
        }
    }

    @Test
    fun missingProjectIdentityNeverQualifiesAsAGlobalConversation() {
        val server = connection.copy(projectID = null)
        val scope = identity.copy(wireProtocol = server.wireProtocol)
        assertEquals("project", scope.fetchSession(server, "ses_one")?.projectID)
        info = session.replace("\"project\"", "\"global\"")
        assertEquals("global", scope.fetchSession(server, "ses_one")?.projectID)
        assertNull(request(server).review())
        for (invalid in listOf("null", "0", "\"\"", "\" global\"", "\"project\\u0000id\"")) {
            info = session.replace("\"project\"", invalid)
            assertNull(scope.fetchSession(server, "ses_one"))
            assertNull(request(server).review())
        }
        assertTrue(posts().isEmpty())
    }

    @Test
    fun rechecksTheScopeBeforePostingOnceToTheRightEndpoint() {
        for (cli in listOf(true, false)) {
            val client =
                if (cli) request()
                else
                    request(
                        connection.copy(
                            wireProtocol = OpenCodeWireProtocol.V1_18,
                            version = "1.18.0",
                            locationDirectory = null,
                            projectID = null,
                        ),
                    )
            permissions =
                if (cli) pending
                else
                    pending
                        .replace("action", "permission")
                        .replace("resources", "patterns")
                        .replace("save", "always")
            for (decision in OpenCodePermissionResponse.entries) {
                requests.clear()
                val reviewed = checkNotNull(client.review())
                assertTrue(reviewed.canSave)
                assertEquals(
                    OpenCodePermissionScope("read", listOf("sample"), listOf("*")),
                    reviewed.scope,
                )
                val before = requests.toList()
                assertEquals(2, before.size)
                assertEquals(
                    OpenCodePermissionRequest.Result.SENT,
                    client.reply(reviewed, decision),
                )
                val post =
                    if (cli)
                        """POST /api/session/ses_one/permission/per_1/reply {"decision":"${decision.jsonValue}"}"""
                    else
                        """POST /permission/per_1/reply?directory=%2Fworkspace {"reply":"${decision.jsonValue}"}"""
                assertEquals(before + before + post, requests)
            }
        }
    }

    @Test
    fun aChangedScopeOwnerOrSessionCannotUseTheEarlierDecision() {
        val client = request()
        val review = checkNotNull(client.review())
        for (replacement in
            listOf(
                "",
                pending.replace("ses_one", "ses_two"),
                pending.replace("per_1", "per_2"),
                pending.replace("read", "edit"),
                pending.replace("sample", "other"),
                pending.replace("*", "sample.*"),
                pending.replace("[\"*\"]", "null"),
                "$pending,${pending.replace("ses_one", "ses_two")}",
                "$pending,${pending.replace("sample", "other")}",
            )) {
            permissions = replacement
            assertEquals(
                OpenCodePermissionRequest.Result.STALE,
                client.reply(review, OpenCodePermissionResponse.ONCE),
            )
        }
        permissions = pending
        for (replacement in
            listOf(
                classicSession,
                session.replace("/workspace", "/elsewhere"),
                session.replace("/workspace", "/workspace/."),
                session.replace("ses_one", "ses_two"),
                session.replace("project\"", "different\""),
                session.dropLast(1) + ""","parentID":"ses_parent"}""",
                session.dropLast(1) + ""","time":{"archived":1}}""",
            )) {
            info = replacement
            assertEquals(
                OpenCodePermissionRequest.Result.STALE,
                client.reply(review, OpenCodePermissionResponse.REJECT),
            )
        }
        assertTrue(posts().isEmpty())
    }

    @Test
    fun expiredNotificationsSettingsChangesAndReconnectsCannotAuthorizeReplies() {
        val client = request()
        val review = checkNotNull(client.review())
        requests.clear()
        assertNull(request(connection.copy(generation = 2L)).review())
        assertNull(request(connection.copy(url = "http://127.0.0.1:1")).review())
        assertNull(identity.fetchSession(connection, "ses_one"))
        assertNull(request(id = "que_1").review())
        current.set(false)
        assertNull(client.review())
        assertTrue(requests.isEmpty())
        for (phase in listOf("/api/session/ses_one", "/api/permission/request")) {
            current.set(true)
            beforeResponse = { if (it == phase) current.set(false) }
            assertEquals(
                OpenCodePermissionRequest.Result.STALE,
                client.reply(review, OpenCodePermissionResponse.ALWAYS),
            )
            assertFalse(current.get())
        }
        assertTrue(posts().isEmpty())
    }

    @Test
    fun noDurableGrantWithoutASavedPatternOrVerifiedProjectAndNoRetryOnFailure() {
        val client = request()
        permissions = pending.replace("[\"*\"]", "[]")
        val review = checkNotNull(client.review())
        assertFalse(review.canSave)
        assertEquals(
            OpenCodePermissionRequest.Result.STALE,
            client.reply(review, OpenCodePermissionResponse.ALWAYS),
        )
        info = session.replace("\"project\"", "\"global\"")
        assertNull(request(connection.copy(projectID = "global")).review())
        assertTrue(posts().isEmpty())
        info = session
        postStatus = 500
        assertEquals(
            OpenCodePermissionRequest.Result.FAILED,
            client.reply(review, OpenCodePermissionResponse.ONCE),
        )
        assertEquals(1, posts().size)
    }
}
