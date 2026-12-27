package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCodeNavigationAnalysisTest {
    private val directory = "/workspace/with space"
    private val prompt = """Investigate selected reference: "example.Missing"."""

    private data class Request(
        val method: String,
        val path: String,
        val query: String?,
        val auth: String?,
        val body: JsonObject?,
    )

    @Test
    fun startsNewSearchOnlySessionAndSubmitsOnePromptOnEachProtocol() {
        withServer(OpenCodeWireProtocol.V1_18) { connection, requests ->
            assertEquals(
                OpenCodeNavigationAnalysisResult.Started("ses_diagnostics"),
                start(connection),
            )
            assertEquals(listOf("GET", "POST", "POST"), requests.map { it.method })
            assertEquals(
                listOf("/config", "/session", "/session/ses_diagnostics/prompt_async"),
                requests.map { it.path },
            )
            assertEquals(
                listOf("directory=$directory"),
                requests.map { it.query?.replace('+', ' ') }.distinct(),
            )
            val create = requests[1].body!!
            assertEquals(OpenCodeNavigationAnalysis.TITLE, create.stringMember("title"))
            assertNull(create.get("parentID"))
            assertEquals(
                """[{"permission":"*","pattern":"*","action":"deny"},{"permission":"glob","pattern":"*","action":"allow"},{"permission":"grep","pattern":"*","action":"allow"}]""",
                create.get("permission").toString(),
            )
            assertEquals(
                prompt,
                requests[2].body!!.getAsJsonArray("parts")[0].asJsonObject.stringMember("text"),
            )
        }
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, requests ->
            assertEquals(
                OpenCodeNavigationAnalysisResult.Started("ses_diagnostics"),
                start(connection),
            )
            assertEquals(
                listOf("/api/session", "/api/session/ses_diagnostics/prompt"),
                requests.map { it.path },
            )
            assertEquals(listOf("POST", "POST"), requests.map { it.method })
            val create = requests[0].body!!
            assertEquals(directory, create.objectMember("location")?.stringMember("directory"))
            assertNull(create.get("parentID"))
            assertEquals(
                """[{"action":"*","resource":"*","effect":"deny"},{"action":"glob","resource":"*","effect":"allow"},{"action":"grep","resource":"*","effect":"allow"}]""",
                create.get("permissions").toString(),
            )
            assertEquals(prompt, requests[1].body?.stringMember("text"))
            assertEquals(
                listOf(OpenCodeServerProtocol.buildBasicAuthHeader("pw")),
                requests.map { it.auth }.distinct(),
            )
        }
    }

    @Test
    fun olderV1RequiresExplicitlyDisabledSharingBeforeCreatingAnything() {
        for (config in listOf("{}", """{"share":"auto"}""", "<html>Home</html>")) {
            withServer(OpenCodeWireProtocol.V1_18, config = config) { connection, requests ->
                assertEquals(
                    OpenCodeNavigationAnalysisResult.Failure.SHARING_NOT_DISABLED,
                    start(connection),
                )
                assertEquals(listOf("/config"), requests.map { it.path })
                assertEquals(
                    OpenCodeNavigationAnalysisResult.Started("ses_diagnostics"),
                    start(connection.copy(version = "1.19.6")),
                )
                assertEquals(
                    listOf("/config", "/session", "/session/ses_diagnostics/prompt_async"),
                    requests.map { it.path },
                )
            }
        }
    }

    @Test
    fun neverSendsPromptIfLocationOrPermissionRulesAreNotVerified() {
        val invalidResponses: List<(JsonObject) -> Unit> =
            listOf(
                { it.remove("permissions") },
                { it.objectMember("location")?.addProperty("directory", "/another/workspace") },
                {
                    it.remove("location")
                    it.addProperty("directory", directory)
                },
                { it.remove("projectID") },
                { it.addProperty("projectID", "global") },
                { it.addProperty("projectID", " global ") },
                { it.add("time", JsonObject().apply { addProperty("archived", 1) }) },
                { it.addProperty("parentID", "ses_parent") },
                { it.addProperty("id", "ses_/invalid") },
                { it.add("share", JsonObject()) },
            )
        for (modify in invalidResponses) {
            withServer(OpenCodeWireProtocol.V2_CLI, modify = modify) { connection, requests ->
                assertEquals(
                    OpenCodeNavigationAnalysisResult.Failure.SESSION_NOT_VERIFIED,
                    start(connection),
                )
                assertEquals(listOf("/api/session"), requests.map { it.path })
            }
        }
    }

    @Test
    fun aNewDiagnosticsConversationMustBelongToTheConnectedProject() {
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, requests ->
            for (invalid in
                listOf(
                    connection.copy(projectID = "global"),
                    connection.copy(locationDirectory = null),
                    connection.copy(locationDirectory = "/other"),
                )) {
                assertEquals(
                    OpenCodeNavigationAnalysisResult.Failure.SESSION_NOT_VERIFIED,
                    start(invalid),
                )
            }
            assertEquals(emptyList<Request>(), requests.toList())
        }
        for (returned in listOf(null, "other", "project")) {
            withServer(
                OpenCodeWireProtocol.V2_CLI,
                modify = { it.addProperty("projectID", returned) },
            ) { connection, requests ->
                val result = start(connection.copy(projectID = "project"))
                if (returned == "project") {
                    assertEquals(
                        OpenCodeNavigationAnalysisResult.Started("ses_diagnostics"),
                        result,
                    )
                    assertEquals(2, requests.size)
                } else {
                    assertEquals(
                        OpenCodeNavigationAnalysisResult.Failure.SESSION_NOT_VERIFIED,
                        result,
                    )
                    assertEquals(listOf("/api/session"), requests.map { it.path })
                }
            }
        }
    }

    @Test
    fun aHostAliasCannotVerifyAnotherGuestLocationForDiagnostics() {
        org.junit.Assume.assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val root = Files.createTempDirectory("ocwp-navigation-guest").toRealPath()
        val alias = root.resolve("alias")
        try {
            org.junit.Assume.assumeTrue(
                runCatching { Files.createSymbolicLink(alias, root) }.isSuccess,
            )
            withServer(
                OpenCodeWireProtocol.V2_CLI,
                modify = {
                    it.objectMember("location")?.addProperty("directory", alias.toString())
                },
            ) { connection, requests ->
                val result =
                    OpenCodeServerProtocol.startNavigationAnalysis(
                        connection.copy(
                            locationDirectory = root.toString(),
                            sandboxMounts = listOf(root.toString() to root.toString()),
                        ),
                        root.toString(),
                        prompt,
                    ) {
                        true
                    }
                assertEquals(OpenCodeNavigationAnalysisResult.Failure.SESSION_NOT_VERIFIED, result)
                assertEquals(listOf("/api/session"), requests.map { it.path })
            }
        } finally {
            Files.deleteIfExists(alias)
            Files.delete(root)
        }
    }

    @Test
    fun supersededConnectionCannotSubmitPromptAndUnknownProtocolsDoNotWrite() {
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, requests ->
            assertEquals(
                OpenCodeNavigationAnalysisResult.Failure.UNSUPPORTED_SERVER,
                start(connection.copy(wireProtocol = OpenCodeWireProtocol.UNKNOWN)),
            )
            assertEquals(emptyList<Request>(), requests.toList())
            assertEquals(
                OpenCodeNavigationAnalysisResult.Failure.WORKSPACE_CHANGED,
                start(connection) { requests.isEmpty() },
            )
            assertEquals(listOf("/api/session"), requests.map { it.path })
        }
    }

    private fun start(
        connection: OpenCodeServerConnection,
        stillCurrent: () -> Boolean = { true },
    ) = OpenCodeServerProtocol.startNavigationAnalysis(connection, directory, prompt, stillCurrent)

    private fun withServer(
        protocol: OpenCodeWireProtocol,
        config: String = """{"share":"disabled"}""",
        modify: (JsonObject) -> Unit = {},
        test: (OpenCodeServerConnection, List<Request>) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<Request>()
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.bufferedReader().use { parseJsonObject(it.readText()) }
            requests +=
                Request(
                    exchange.requestMethod,
                    path,
                    exchange.requestURI.query,
                    exchange.requestHeaders.getFirst("Authorization"),
                    body,
                )
            val response =
                when (path) {
                    "/config" -> config
                    "/session" ->
                        body!!
                            .apply {
                                addProperty("id", "ses_diagnostics")
                                addProperty("directory", directory)
                                modify(this)
                            }
                            .toString()
                    "/api/session" ->
                        JsonObject()
                            .apply {
                                add(
                                    "data",
                                    body!!.apply {
                                        addProperty("id", "ses_diagnostics")
                                        addProperty("projectID", "project")
                                        modify(this)
                                    },
                                )
                            }
                            .toString()
                    else -> "{}"
                }.toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            test(
                OpenCodeServerConnection(
                    "http://127.0.0.1:${server.address.port}",
                    "pw",
                    if (protocol == OpenCodeWireProtocol.V2_CLI) "2.6.7" else "1.18.31",
                    protocol,
                    1L,
                    0L,
                    locationDirectory =
                        if (protocol == OpenCodeWireProtocol.V2_CLI) directory else null,
                ),
                requests,
            )
        } finally {
            server.stop(0)
        }
    }
}
