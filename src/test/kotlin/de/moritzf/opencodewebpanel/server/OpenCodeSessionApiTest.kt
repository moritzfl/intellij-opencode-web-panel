package de.moritzf.opencodewebpanel.server

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeSessionApiTest {
    @Test
    fun toolChangesStayBoundToTheClickedAssistantEvenWhenCallIdsRecur() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val response = AtomicReference("")
        val path = "/api/session/ses_1/message"
        server.createContext(path) { exchange ->
            requests.add(exchange.requestURI.toString())
            val bytes = response.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            fun fetch(owners: Map<String, String>) =
                OpenCodeServerProtocol.fetchToolPartChanges(
                    "http://127.0.0.1:${server.address.port}",
                    "Basic test",
                    "/project",
                    "ses_1",
                    owners.keys.toList(),
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    messageByPart = owners,
                )
            fun change(id: String, file: String) =
                """{"type":"tool","id":"$id","name":"execute","state":{"status":"completed","metadata":{"files":[{"file":"$file","patch":"patch","additions":1,"deletions":1}]}}}"""
            fun assistant(id: String, vararg parts: String) =
                """{"type":"assistant","id":"$id","content":[${parts.joinToString(",")}]}"""
            val one = change("call_1", "first.kt")
            val two = change("call_2", "second.kt")
            val other = change("call_1", "unrelated.kt")
            val owners = mapOf("call_2" to "msg_a", "call_1" to "msg_a")
            response.set("""{"data":${assistant("msg_a", one, two)}}""")
            val result = fetch(owners) as OpenCodeProtocolResult.Success
            assertEquals(
                listOf("second.kt", "first.kt"),
                result.value.map { it.diffs.single().file },
            )
            assertEquals(listOf("$path/msg_a"), requests)

            val invalid =
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
            for (bad in
                listOf(
                    assistant("msg_a", one, one, two),
                    assistant("msg_a", one),
                    assistant("msg_b", other, two),
                    assistant("msg_a", one, two.replace("completed", "running")),
                    assistant("msg_a", one, two).replace("assistant", "user"),
                )) {
                response.set(bad)
                assertEquals(invalid, fetch(owners))
            }
            val split = owners + ("call_2" to "msg_b")
            response.set(
                """{"data":[${assistant("msg_b", other, two)},${assistant("msg_a", one)}]}""",
            )
            val grouped = fetch(split) as OpenCodeProtocolResult.Success
            assertEquals(
                listOf("second.kt", "first.kt"),
                grouped.value.map { it.diffs.single().file },
            )
            assertEquals("$path?limit=50", requests.last())
            response.set("""{"data":[${assistant("msg_b", other, two)}]}""")
            assertEquals(invalid, fetch(split))
            response.set("""{"data":[${assistant("msg_b", two)}],"cursor":{"next":"repeat"}}""")
            assertEquals(invalid, fetch(split))
            val count = requests.size
            assertEquals(
                OpenCodeProtocolResult.Failure(
                    OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
                ),
                fetch(mapOf("call_1" to "msg_a/../b")),
            )
            assertEquals(count, requests.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun pendingQuestionsUseTheFormRouteForEveryCliTwoFrontend() {
        val request = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            request.set(exchange.requestURI.toString())
            val bytes = "{\"data\":[]}".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            for ((version, expectedPath) in
                listOf(
                    "2.0.3" to "/api/form/request",
                    "2.0.4" to "/api/form",
                    "2.5.1" to "/api/form",
                    "2.6.1" to "/api/form",
                )) {
                val result =
                    OpenCodeServerProtocol.fetchPendingRequestsResult(
                        url,
                        "Basic test",
                        OpenCodeServerProtocol.QUESTION_LIST_PATH,
                        "/workspace",
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
                        version = version,
                    )
                assertEquals(
                    OpenCodeProtocolResult.Success(emptyList<OpenCodePendingRequestSummary>()),
                    result,
                )
                assertEquals(
                    expectedPath + "?location%5Bdirectory%5D=%2Fworkspace",
                    request.get(),
                )
            }
            OpenCodeServerProtocol.fetchPendingRequestsResult(
                url,
                "Basic test",
                OpenCodeServerProtocol.QUESTION_LIST_PATH,
                "/workspace",
                wireProtocol = OpenCodeWireProtocol.V1_18,
            )
            assertEquals("/question?directory=%2Fworkspace", request.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun formFetchKeepsValidSessionsWhenGlobalElicitationIsPresent() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes =
                """{"data":[{"id":"frm_global","sessionID":"global"},{"id":"frm_1","sessionID":"ses_1"}]}"""
                    .toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchPendingRequestsResult(
                    "http://127.0.0.1:${server.address.port}",
                    "Basic test",
                    OpenCodeServerProtocol.QUESTION_LIST_PATH,
                    "/workspace",
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    version = "2.6.1",
                )
            assertEquals(
                OpenCodeProtocolResult.Success(
                    listOf(OpenCodePendingRequestSummary("frm_1", "ses_1")),
                ),
                result,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun malformedMessageResponsesAreFailuresInsteadOfEmptyHistory() {
        val body = AtomicReference("")
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val bytes = body.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            for (protocol in listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V2_CLI)) {
                for (invalid in
                    listOf("<html>SPA</html>", "{}", "{\"data\":null}", "[null]", "[{}]")) {
                    body.set(invalid)
                    requests.set(0)
                    assertEquals(
                        "$protocol: $invalid",
                        OpenCodeProtocolResult.Failure(
                            OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                        ),
                        OpenCodeServerProtocol.fetchLastMessageJsonResult(
                            "http://127.0.0.1:${server.address.port}",
                            "Basic test",
                            "/workspace",
                            "ses_test",
                            wireProtocol = protocol,
                        ),
                    )
                    assertEquals(
                        "Malformed v1 must not fall through to the other store",
                        1,
                        requests.get(),
                    )
                }
            }
            for ((protocol, empty, count) in
                listOf(
                    Triple(OpenCodeWireProtocol.V1_18, "[]", 2),
                    Triple(OpenCodeWireProtocol.V2_CLI, "{\"data\":[]}", 1),
                )) {
                body.set(empty)
                requests.set(0)
                assertEquals(
                    OpenCodeProtocolResult.Success(null),
                    OpenCodeServerProtocol.fetchLastMessageJsonResult(
                        "http://127.0.0.1:${server.address.port}",
                        "Basic test",
                        "/workspace",
                        "ses_test",
                        wireProtocol = protocol,
                    ),
                )
                assertEquals(count, requests.get())
            }
        } finally {
            server.stop(0)
        }
    }
}
