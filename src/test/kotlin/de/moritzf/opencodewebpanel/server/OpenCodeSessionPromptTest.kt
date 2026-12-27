package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCodeSessionPromptTest {
    private val directory = "/workspace/with space"
    private val prompt = "Explain this selection.\n```kotlin\nval answer = 42\n```"

    private data class Request(
        val method: String,
        val path: String,
        val query: String?,
        val auth: String?,
        val body: JsonObject?,
    )

    @Test
    fun recoveryWritesToTheSameHistoryAsTheWebPanel() {
        for (protocol in
            OpenCodeWireProtocol.entries.filterNot { it == OpenCodeWireProtocol.UNKNOWN }) {
            withServer(protocol) { connection, requests ->
                val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
                assertEquals(
                    OpenCodeProtocolResult.Success(Unit),
                    OpenCodeSessionPrompt.continueInterrupted(
                        connection,
                        auth,
                        "ses_chat",
                        directory,
                    ),
                )
                val request = requests.single()
                assertEquals("POST", request.method)
                assertEquals(auth, request.auth)
                if (protocol == OpenCodeWireProtocol.V2_CLI) {
                    assertEquals("/api/session/ses_chat/prompt", request.path)
                    assertNull(request.query)
                    assertEquals("""{"text":"Continue","resume":true}""", request.body.toString())
                } else {
                    assertEquals("/session/ses_chat/prompt_async", request.path)
                    assertEquals("directory=$directory", request.query?.replace('+', ' '))
                    assertEquals(
                        """{"parts":[{"type":"text","text":"Continue"}]}""",
                        request.body.toString(),
                    )
                }
            }
        }
    }

    @Test
    fun recoveryRejectsInvalidTargetsAndNeverReplaysAnAmbiguousPost() {
        for (protocol in listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V2_CLI)) {
            for (status in listOf(409, 500, null)) {
                withServer(protocol, promptStatus = status) { connection, requests ->
                    fun resume(id: String, path: String) =
                        OpenCodeSessionPrompt.continueInterrupted(
                            connection,
                            "Basic fixture",
                            id,
                            path,
                        )
                    val invalid =
                        OpenCodeProtocolResult.Failure(
                            OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
                        )
                    assertEquals(invalid, resume("invalid", directory))
                    assertEquals(invalid, resume("ses_chat", "relative"))
                    val result = resume("ses_chat", directory) as OpenCodeProtocolResult.Failure
                    assertEquals(status, result.statusCode)
                    assertEquals(1, requests.size)
                }
            }
        }
    }

    @Test
    fun v1ReverifiesSessionAndSendsOneAsyncPrompt() {
        for (protocol in
            listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V1_18_EMBEDDED_V2)) {
            withServer(protocol) { connection, requests ->
                assertEquals(OpenCodeSessionPromptResult.Sent, start(connection))
                assertEquals(
                    listOf(
                        "GET" to "/session/ses_explain",
                        "POST" to "/session/ses_explain/prompt_async",
                    ),
                    requests.map { it.method to it.path },
                )
                assertEquals(
                    listOf("directory=$directory"),
                    requests.map { it.query?.replace('+', ' ') }.distinct(),
                )
                val body = requests[1].body!!
                assertEquals("text", body.getAsJsonArray("parts")[0].asJsonObject["type"].asString)
                assertEquals(
                    prompt,
                    body.getAsJsonArray("parts")[0].asJsonObject.stringMember("text"),
                )
                assertNull(body.get("text"))
                assertEquals(
                    listOf(OpenCodeServerProtocol.buildBasicAuthHeader("pw")),
                    requests.map { it.auth }.distinct(),
                )
            }
        }
    }

    @Test
    fun v2VerifiesProjectAndLocationBeforeSendingFlatPrompt() {
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, requests ->
            assertEquals(OpenCodeSessionPromptResult.Sent, start(connection))
            assertEquals(
                listOf(
                    "GET" to "/api/session/ses_explain",
                    "POST" to "/api/session/ses_explain/prompt",
                ),
                requests.map { it.method to it.path },
            )
            assertEquals(listOf(null), requests.map { it.query }.distinct())
            assertEquals(prompt, requests[1].body?.stringMember("text"))
            assertNull(requests[1].body?.get("parts"))
        }
        // Dedicated backends do not cache the Location's project ID; the session must still
        // supply a project-specific identity and the exact directory.
        withServer(
            OpenCodeWireProtocol.V2_CLI,
            connectionModifier = { it.copy(projectID = null) },
        ) { connection, requests ->
            assertEquals(OpenCodeSessionPromptResult.Sent, start(connection))
            assertEquals(listOf("GET", "POST"), requests.map { it.method })
        }
    }

    @Test
    fun mismatchedOrIncompleteLocationNeverReceivesPrompt() {
        val invalidSessions =
            listOf<(JsonObject) -> Unit>(
                { it.objectMember("location")?.addProperty("directory", "/another/workspace") },
                { it.remove("location") },
                {
                    it.remove("location")
                    it.addProperty("directory", directory)
                },
                { it.addProperty("projectID", "another-project") },
                { it.addProperty("projectID", "global") },
                { it.remove("projectID") },
            )
        for (modify in invalidSessions) {
            withServer(OpenCodeWireProtocol.V2_CLI, sessionModifier = modify) { connection, requests
                ->
                assertEquals(
                    OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED,
                    start(connection),
                )
                assertEquals(listOf("GET"), requests.map { it.method })
            }
        }
        withServer(
            OpenCodeWireProtocol.V2_CLI,
            connectionModifier = { it.copy(locationDirectory = "/another/workspace") },
        ) { connection, requests ->
            assertEquals(
                OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED,
                start(connection),
            )
            assertEquals(listOf("GET"), requests.map { it.method })
        }
        withServer(
            OpenCodeWireProtocol.V2_CLI,
            connectionModifier = { it.copy(locationDirectory = null) },
        ) { connection, requests ->
            assertEquals(
                OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED,
                start(connection),
            )
            assertEquals(listOf("GET"), requests.map { it.method })
        }
        for (modify in
            listOf<(JsonObject) -> Unit>(
                { it.addProperty("directory", "/another/workspace") },
                { it.remove("directory") },
                {
                    it.addProperty("directory", "/another/workspace")
                    it.add("location", JsonObject().apply { addProperty("directory", directory) })
                },
            )) {
            withServer(OpenCodeWireProtocol.V1_18, sessionModifier = modify) { connection, requests
                ->
                assertEquals(
                    OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED,
                    start(connection),
                )
                assertEquals(listOf("GET"), requests.map { it.method })
            }
        }
    }

    @Test
    fun staleTargetStopsBeforeGetOrBeforePost() {
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, requests ->
            assertEquals(
                OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED,
                start(connection, stillCurrent = { false }),
            )
            assertEquals(emptyList<Request>(), requests.toList())
        }
        lateinit var requests: List<Request>
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, captured ->
            requests = captured
            assertEquals(
                OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED,
                start(connection, stillCurrent = { requests.isEmpty() }),
            )
            assertEquals(listOf("GET"), captured.map { it.method })
        }
    }

    @Test
    fun invalidRequestAndUnconfirmedPostAreNotRetried() {
        withServer(OpenCodeWireProtocol.V2_CLI) { connection, requests ->
            assertEquals(
                OpenCodeSessionPromptResult.Failure.INVALID_REQUEST,
                start(connection, sessionID = "invalid"),
            )
            assertEquals(
                OpenCodeSessionPromptResult.Failure.INVALID_REQUEST,
                start(connection, prompt = " "),
            )
            assertEquals(emptyList<Request>(), requests.toList())
        }
        for (status in listOf(409, null)) {
            withServer(OpenCodeWireProtocol.V2_CLI, promptStatus = status) { connection, requests ->
                assertEquals(
                    OpenCodeSessionPromptResult.Failure.PROMPT_NOT_CONFIRMED,
                    start(connection),
                )
                assertEquals(listOf("GET", "POST"), requests.map { it.method })
            }
        }
        withServer(
            OpenCodeWireProtocol.UNKNOWN,
        ) { connection, requests ->
            assertEquals(
                OpenCodeSessionPromptResult.Failure.UNSUPPORTED_SERVER,
                start(connection),
            )
            assertEquals(emptyList<Request>(), requests.toList())
        }
    }

    private fun start(
        connection: OpenCodeServerConnection,
        sessionID: String = "ses_explain",
        prompt: String = this.prompt,
        stillCurrent: () -> Boolean = { true },
    ) =
        OpenCodeSessionPrompt.send(
            connection,
            OpenCodeServerProtocol.buildBasicAuthHeader("pw"),
            sessionID,
            directory,
            prompt,
            stillCurrent,
        ) { first, second ->
            first == second
        }

    private fun withServer(
        protocol: OpenCodeWireProtocol,
        promptStatus: Int? = 204,
        connectionModifier: (OpenCodeServerConnection) -> OpenCodeServerConnection = { it },
        sessionModifier: (JsonObject) -> Unit = {},
        test: (OpenCodeServerConnection, List<Request>) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<Request>()
        val cli = protocol == OpenCodeWireProtocol.V2_CLI
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val requestText = exchange.requestBody.bufferedReader().use { it.readText() }
            val body = if (requestText.isBlank()) null else parseJsonObject(requestText)
            requests +=
                Request(
                    exchange.requestMethod,
                    path,
                    exchange.requestURI.query,
                    exchange.requestHeaders.getFirst("Authorization"),
                    body,
                )
            if (exchange.requestMethod == "POST") {
                if (promptStatus != null) exchange.sendResponseHeaders(promptStatus, -1)
                exchange.close()
                return@createContext
            }
            val session =
                JsonObject().apply {
                    addProperty("id", "ses_explain")
                    addProperty("title", "Explanation")
                    if (cli) {
                        addProperty("projectID", "project")
                        add(
                            "location",
                            JsonObject().apply { addProperty("directory", directory) },
                        )
                    } else {
                        addProperty("directory", directory)
                    }
                    sessionModifier(this)
                }
            val response =
                if (cli) {
                    JsonObject().apply { add("data", session) }.toString()
                } else {
                    session.toString()
                }
            val bytes = response.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val connection =
                connectionModifier(
                    OpenCodeServerConnection(
                        "http://127.0.0.1:${server.address.port}",
                        "pw",
                        if (cli) "2.6.7" else "1.18.0",
                        protocol,
                        1L,
                        0L,
                        locationDirectory = if (cli) directory else null,
                        projectID = if (cli) "project" else null,
                    ),
                )
            test(connection, requests)
        } finally {
            server.stop(0)
        }
    }
}
