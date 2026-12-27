package de.moritzf.opencodewebpanel.server

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCodeSessionApiTest {
    @Test
    fun aMalformedWorkingTreeResponseCannotAuthorizeAnEmptyDiffFallback() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val body = AtomicReference("")
        server.createContext("/api/vcs/diff") { exchange ->
            val bytes = body.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            fun fetch(json: String): OpenCodeProtocolResult<List<OpenCodeSnapshotFileDiff>> {
                body.set(json)
                return OpenCodeSessionApi.fetchVcsDiffResult(
                    "http://127.0.0.1:${server.address.port}",
                    "Basic test",
                    "/project",
                    "working",
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                )
            }
            val invalid =
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
            for (entry in
                listOf(
                    "null",
                    "{}",
                    """{"file":null,"patch":"p"}""",
                    """{"file":42,"patch":"p"}""",
                    """{"file":"","patch":"p"}""",
                    """{"file":"bad\u0000name","patch":"p"}""",
                    """{"file":"other.kt"}""",
                    """{"file":"other.kt","patch":null}""",
                    """{"file":"other.kt","patch":true}""",
                    """{"file":"other.kt","patch":"p"}""",
                    """{"file":"other.kt","patch":"p","additions":0,"deletions":0}""",
                    """{"file":"other.kt","patch":"p","status":"modified"}""",
                    """{"file":"other.kt","patch":"p","status":"unknown"}""",
                    """{"file":"other.kt","patch":"p","additions":-1}""",
                    """{"file":"other.kt","patch":"p","deletions":0.5}""",
                )) {
                assertEquals(
                    invalid,
                    fetch("""{"location":{"directory":"/project"},"data":[$entry]}"""),
                )
                assertEquals(
                    invalid,
                    fetch(
                        """{"location":{"directory":"/project"},"data":[{"file":"real.kt","patch":"p","additions":0,"deletions":0,"status":"modified"},$entry]}""",
                    ),
                )
            }
            assertEquals(invalid, fetch("[]"))
            assertEquals(invalid, fetch("""{"location":null,"data":[]}"""))
            assertEquals(invalid, fetch("""{"location":{"directory":"/project "},"data":[]}"""))
            val empty = OpenCodeProtocolResult.Success(emptyList<OpenCodeSnapshotFileDiff>())
            assertEquals(empty, fetch("""{"location":{"directory":"/project"},"data":[]}"""))
            assertEquals(invalid, fetch("""{"data":[]}"""))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun navigationReadsDoNotFollowRedirectsToAnotherSessionOrLocation() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val followed = AtomicInteger()
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", "/different-owner")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/different-owner") { exchange ->
            followed.incrementAndGet()
            val body = """{"data":[]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val root = "http://127.0.0.1:${server.address.port}"
            val protocol = OpenCodeWireProtocol.V2_CLI
            val redirected =
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 302)
            assertEquals(
                redirected,
                OpenCodeSessionApi.fetchSessionDiffResult(
                    root,
                    "Basic test",
                    "/project",
                    "ses_one",
                    "msg_first",
                    wireProtocol = protocol,
                ),
            )
            assertEquals(
                redirected,
                OpenCodeSessionApi.fetchVcsDiffResult(
                    root,
                    "Basic test",
                    "/project",
                    "working",
                    wireProtocol = protocol,
                ),
            )
            val one = mapOf("call_one" to "msg_first")
            for (owners in listOf(one, one + ("call_two" to "msg_second"))) {
                assertEquals(
                    redirected,
                    OpenCodeSessionApi.fetchToolPartChanges(
                        root,
                        "Basic test",
                        "/project",
                        "ses_one",
                        OpenCodeToolSelection(owners),
                        wireProtocol = protocol,
                    ),
                )
            }
            assertEquals(
                redirected,
                OpenCodeSessionApi.fetchToolPartChanges(
                    root,
                    "Basic test",
                    "/project",
                    "ses_one",
                    OpenCodeToolSelection(
                        mapOf("prt_one" to "msg_first", "prt_two" to "msg_second"),
                    ),
                ),
            )
            assertEquals(0, followed.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun sessionLookupRejectsOtherOwnersAndRedirects() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val followed = AtomicInteger()
        server.createContext("/api/session/") { exchange ->
            val id = exchange.requestURI.path.substringAfterLast('/')
            if (id == "ses_redirect") {
                exchange.responseHeaders.add("Location", "/api/session/redirected")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            } else {
                if (id == "redirected") followed.incrementAndGet()
                val body =
                    """{"data":{"id":"ses_actual","location":{"directory":"/actual "}}}"""
                        .toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            fun fetch(id: String) =
                OpenCodeSessionApi.fetchSessionInfo(
                    "http://127.0.0.1:${server.address.port}",
                    "",
                    "/stale",
                    id,
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                )
            assertEquals("/actual ", fetch("ses_actual")?.directory)
            assertNull(fetch("ses_other"))
            assertNull(fetch("ses_redirect"))
            assertEquals(
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY),
                OpenCodeSessionApi.fetchSessionInfoResult(
                    "http://127.0.0.1:${server.address.port}",
                    "",
                    "/stale",
                    "ses_other",
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                ),
            )
            assertEquals(0, followed.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun classicToolReadsVerifyBothAssistantAndPartEnvelopes() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val response = AtomicReference("")
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val path = "/session/ses_1/message"
        server.createContext(path) { exchange ->
            requests.add(exchange.requestURI.toString())
            val bytes = response.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val one = mapOf("prt_1" to "msg_a")
            fun fetch(
                owners: Map<String, String> = one,
                protocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
            ) =
                OpenCodeSessionApi.fetchToolPartChanges(
                    "http://127.0.0.1:${server.address.port}",
                    "",
                    "/with space",
                    "ses_1",
                    OpenCodeToolSelection(owners),
                    wireProtocol = protocol,
                )
            val part =
                """{"type":"tool","id":"prt_1","messageID":"msg_a","sessionID":"ses_1","tool":"edit",
                "state":{"status":"completed","metadata":{"filediff":{"file":"src/A.kt","patch":"first"}}}}"""
            val message =
                """{"info":{"sessionID":"ses_1","id":"msg_a","role":"assistant"},"parts":[$part]}"""
            response.set(message)
            for (protocol in
                listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V1_18_EMBEDDED_V2)) {
                val changes = (fetch(protocol = protocol) as OpenCodeProtocolResult.Success).value
                assertEquals("first", changes.single().diffs.single().patch)
                assertEquals("$path/msg_a?directory=%2Fwith+space", requests.last())
            }
            val invalid =
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
            for (bad in
                listOf(
                    message.replaceFirst("ses_1", "ses_other"),
                    message.replaceFirst("msg_a", "msg_other"),
                    message.replace("assistant", "user"),
                    message.replace(part, part.replace("msg_a", "msg_other")),
                    message.replace(part, part.replace("ses_1", "ses_other")),
                    message.replace(part, "$part,$part"),
                    message.replace("edit", "read"),
                    message.replace("completed", "error"),
                    message.replace(""""file":"src/A.kt"""", """"file":null"""),
                    message.replace(""""patch":"first"""", """"patch":false"""),
                    message.replace(""""filediff":""", """"files":[],"filediff":"""),
                    message.replace(""""tool":"edit"""", """"tool":"edit","name":"read""""),
                    """{"data":$message}""",
                )) {
                response.set(bad)
                assertEquals(invalid, fetch())
            }
            val other =
                message
                    .replace("msg_a", "msg_b")
                    .replace("prt_1", "prt_2")
                    .replace("first", "second")
            val both = mapOf("prt_2" to "msg_b", "prt_1" to "msg_a")
            response.set("[$message,$other]")
            val changes = (fetch(both) as OpenCodeProtocolResult.Success).value
            assertEquals(listOf("second", "first"), changes.map { it.diffs.single().patch })
            assertEquals("$path?directory=%2Fwith+space&limit=50", requests.last())
            response.set("[$message,$message,$other]")
            assertEquals(invalid, fetch(both))
        } finally {
            server.stop(0)
        }
    }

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
            fun fetch(
                owners: Map<String, String>,
                scripts: Map<String, List<String>> = emptyMap(),
            ) =
                OpenCodeServerProtocol.fetchToolPartChanges(
                    "http://127.0.0.1:${server.address.port}",
                    "Basic test",
                    "/project",
                    "ses_1",
                    OpenCodeToolSelection(owners, scripts),
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                )
            fun change(id: String, file: String) =
                """{"type":"tool","id":"$id","name":"edit","state":{"status":"completed","metadata":{"files":[{"file":"$file","patch":"patch","additions":1,"deletions":1}]}}}"""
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
                    assistant("msg_a", one.replace("edit", "read"), two),
                    assistant("msg_a", one.replace("edit", "execute"), two),
                    assistant("msg_a", one, two.replace("completed", "running")),
                    assistant(
                        "msg_a",
                        one,
                        two.replace(""""name":"edit"""", """"tool":"read","name":"edit""""),
                    ),
                    assistant("msg_a", one, two).replace("assistant", "user"),
                    assistant("msg_a", one, two).replaceFirst("{", """{"data":null,"""),
                    """{"id":"msg_other","data":${assistant("msg_a", one, two)}}""",
                    assistant("msg_a", one, two).replaceFirst("{", """{"sessionID":"ses_other","""),
                    assistant("msg_a", one.replaceFirst("{", """{"messageID":"msg_other","""), two),
                )) {
                response.set(bad)
                assertEquals(invalid, fetch(owners))
            }
            val input = """"input":{"path":"written.kt"}"""
            fun write(metadata: String) =
                """{"type":"tool","id":"call_2","name":"write","state":{"status":"completed",$input,"metadata":$metadata}}"""
            response.set(assistant("msg_a", one, write("{}")))
            val writeOnly = (fetch(owners) as OpenCodeProtocolResult.Success).value.first()
            assertEquals("written.kt", writeOnly.fileHint)
            assertEquals(emptyList<OpenCodeSnapshotFileDiff>(), writeOnly.diffs)
            val valid = """{"file":"written.kt","patch":"first"}"""
            for (bad in
                listOf(
                    "null",
                    "false",
                    "{}",
                    """{"file":null}""",
                    """{"file":"\u0000"}""",
                    """{"relativePath":"another.kt"}""",
                    """{"file":"","patch":"p"}""",
                    """{"file":"bad.kt","patch":null}""",
                    """{"file":"bad.kt","deletions":0.1}""",
                    """{"file":"bad.kt","status":"unknown"}""",
                )) {
                response.set(assistant("msg_a", one, write("""{"files":[$valid,$bad]}""")))
                assertEquals(bad, invalid, fetch(owners))
            }
            for (bad in
                listOf(
                    write("null"),
                    write("""{"files":null}"""),
                    write("""{"files":[]}"""),
                    write("""{"filediff":null}"""),
                    write("""{"filediff":{"patch":"p"}}"""),
                    write("{}").replace("write", "patch"),
                    write("{}").replace(input, """"input":{"filePath":"A.kt","path":"B.kt"}"""),
                )) {
                response.set(assistant("msg_a", one, bad))
                assertEquals(bad, invalid, fetch(owners))
            }
            val cliPath = """{"file":"src/Main.kt","relativePath":"other.kt","patch":"ok"}"""
            response.set(assistant("msg_a", one, write("""{"files":[$cliPath]}""")))
            assertEquals(
                "src/Main.kt",
                (fetch(owners) as OpenCodeProtocolResult.Success).value.first().diffs.single().file,
            )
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
            val three = change("call_3", "third.kt")
            response.set(
                """{"data":[${assistant("msg_b", two)},${assistant("msg_a", one)},${assistant("msg_a", three)}]}""",
            )
            assertEquals(invalid, fetch(split + ("call_3" to "msg_a")))
            response.set("""{"data":[${assistant("msg_b", other, two)}]}""")
            assertEquals(invalid, fetch(split))
            response.set("""{"data":[${assistant("msg_b", two)}],"cursor":{"next":"repeat"}}""")
            assertEquals(invalid, fetch(split))

            val paths = listOf("src/100%20 #?:.md", "written.kt", "removed.kt")
            val recorded = mapOf("call_1" to paths)
            val script =
                """{"type":"tool","id":"call_1","name":"execute","state":{"status":"error","metadata":{"files":[
                    {"file":"${paths[0]}","patch":"@@ -1 +1 @@\n-old\n+new","additions":1,"deletions":1,"status":"modified"},
                    {"file":"written.kt","status":"added"},
                    {"file":"removed.kt","status":"deleted","deletions":4}
                ]}}}"""
            for (status in listOf("completed", "error", "running")) {
                response.set(assistant("msg_a", script.replace("error", status), two))
                val value = (fetch(owners, recorded) as OpenCodeProtocolResult.Success).value
                assertEquals(false, value.first().recordedScript)
                assertEquals(true, value.last().recordedScript)
                assertEquals(paths, value.last().diffs.map { it.file })
                assertEquals(
                    listOf("@@ -1 +1 @@\n-old\n+new", null, null),
                    value.last().diffs.map { it.patch },
                )
            }
            // A script cannot authorize someone else's path or a partial list from a stale row.
            for (bad in
                listOf(
                    script.replace("execute", "edit"),
                    script.replace("error", "pending"),
                    script.replace("written.kt", "other.kt"),
                    script.replace("deleted", "unknown"),
                    script.replace(""""deletions":4""", """"deletions":-4"""),
                    script.replace(""""deletions":4""", """"deletions":1.5"""),
                    script.replace(""""deletions":4""", """"deletions":9007199254740992"""),
                    script.replace(""""deletions":4""", """"deletions":18446744073709551616"""),
                    script.replace(""""deletions":4""", """"deletions":"4""""),
                    script.replace(""""status":"added"""", """"status":"added","patch":null"""),
                    script.replace(""""files":""", """"jobID":null,"files":"""),
                    script
                        .replace("error", "completed")
                        .replace(""""files":""", """"background":true,"files":"""),
                )) {
                response.set(assistant("msg_a", bad, two))
                assertEquals(invalid, fetch(owners, recorded))
            }
            response.set(assistant("msg_a", script, two))
            assertEquals(invalid, fetch(owners))
            assertEquals(invalid, fetch(owners, mapOf("call_1" to paths.reversed())))
            assertEquals(invalid, fetch(owners, mapOf("call_1" to paths.take(2))))
            val count = requests.size
            for (bad in
                listOf(emptyMap(), mapOf("call_1" to "msg_"), mapOf("call_1" to "msg_a/../b"))) {
                assertEquals(
                    OpenCodeProtocolResult.Failure(
                        OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
                    ),
                    fetch(bad),
                )
            }
            assertEquals(count, requests.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun permissionReviewKeepsRequestedAndDurableRulesSeparateAcrossProtocols() {
        val id = """"id":"per_req","sessionID":"ses_one""""
        fun parse(fields: String, cli: Boolean) =
            (OpenCodeSessionApi.parsePendingRequestsResult("""[{$id,$fields}]""", cli = cli)
                    as OpenCodeProtocolResult.Success)
                .value
                .single()
                .permission
        for (cli in listOf(false, true)) {
            val action = if (cli) "action" else "permission"
            val resources = if (cli) "resources" else "patterns"
            val save = if (cli) "save" else "always"
            val once = """"$action":"read","$resources":[" a#?.txt ","src/foo"]"""
            val fields = """$once,"$save":["*"]"""
            val scope = OpenCodePermissionScope("read", listOf(" a#?.txt ", "src/foo"), listOf("*"))
            assertEquals(scope, parse(fields, cli))
            assertEquals(scope.copy(save = emptyList()), parse(once, cli))
            assertEquals(scope.copy(save = emptyList()), parse("""$once,"$save":[]""", cli))
            assertNull(parse(fields, !cli))
            for (invalid in
                listOf(
                    """$once,"$save":null""",
                    """$once,"$save":[true]""",
                    """$once,"$save":["", "ok"]""",
                    """$fields,"${if (cli) "patterns" else "resources"}":["other"]""",
                    once.replace("\"read\"", "true"),
                    once.replace("\"read\"", "\" \""),
                    once.replace("\"src/foo\"", "42"),
                    once.replace("\"src/foo\"", "\"\\u0000\""),
                    once.replace("src/foo", "x".repeat(16 * 1024)),
                    once.replace("src/foo", "é".repeat(8 * 1024)),
                    """"$action":"read","$resources":[]""",
                    """"$action":"read","$resources":[${List(129) { "\"path\"" }.joinToString()}]""",
                )) assertNull(parse(invalid, cli))

            for (changed in
                listOf(fields.replace("read", "edit"), fields.replace("foo", "bar"), once)) {
                assertEquals(
                    OpenCodeProtocolResult.Failure(
                        OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                    ),
                    OpenCodeSessionApi.parsePendingRequestsResult(
                        """[{$id,$fields},{$id,$changed}]""",
                        cli = cli,
                    ),
                )
            }
        }
    }

    @Test
    fun pendingReadsValidateLocationAndRequestOwnershipBeforeReconciling() {
        val body = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = body.get().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val invalid =
                OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
            for (path in
                listOf(
                    OpenCodeServerProtocol.PERMISSION_LIST_PATH,
                    OpenCodeServerProtocol.QUESTION_LIST_PATH,
                )) {
                fun fetch(
                    json: String,
                ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> {
                    body.set(json)
                    return OpenCodeServerProtocol.fetchPendingRequestsResult(
                        "http://127.0.0.1:${server.address.port}",
                        "Basic test",
                        path,
                        "/workspace ",
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
                        version = "2.6.1",
                    )
                }
                val request = """{"id":"req_1","sessionID":"ses_1"}"""
                val location = """"location":{"directory":"/workspace "}"""
                assertEquals(
                    OpenCodeProtocolResult.Success(
                        listOf(OpenCodePendingRequestSummary("req_1", "ses_1")),
                    ),
                    fetch("""{$location,"data":[$request,$request]}"""),
                )
                for (json in
                    listOf(
                        "[]",
                        """{"data":[]}""",
                        """{"data":[$request]}""",
                        """{"location":null,"data":[]}""",
                        """{"location":{},"data":[]}""",
                        """{"location":{"directory":"/workspace"},"data":[$request]}""",
                        """{"location":{"directory":"/other"},"data":[]}""",
                        """{$location,"data":{}}""",
                        """{$location,"data":[$request,{"id":"req_1","sessionID":"ses_2"}]}""",
                        """{$location,"data":[{"id":"req_1","sessionID":"global"},$request]}""",
                    )) assertEquals(json, invalid, fetch(json))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun onlyACompleteActiveSnapshotCanResetTheBusyBadge() {
        val body = AtomicReference("")
        val owner = AtomicReference("""{"data":{"id":"ses_1","location":{"directory":"/other"}}}""")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes =
                (if (exchange.requestURI.path == "/api/session/ses_1") owner else body)
                    .get()
                    .toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            fun fetch(
                json: String,
                protocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V2_CLI,
            ): Set<String>? {
                body.set(json)
                return OpenCodeServerProtocol.fetchBusySessionIds(
                    "http://127.0.0.1:${server.address.port}",
                    "Basic test",
                    "/workspace",
                    wireProtocol = protocol,
                    scopeToLocation = true,
                )
            }
            val session = """"ses_1":{"type":"running"}"""
            val active = """{"data":{$session}}"""
            for (json in
                listOf(
                    "{}",
                    """{$session}""",
                    """{"data":[],$session}""",
                    """{"data":null}""",
                    """{"data":{"ses_1":false}}""",
                    """{"data":{$session,"ses_2":{}}}""",
                    """{"data":{"ses_1":{"type":"idle"}}}""",
                    """{"data":{"ses_1":{"type":"busy"}}}""",
                    """{"data":{"ses_bad/id":{"type":"running"}}}""",
                )) assertNull(json, fetch(json))
            assertNull(fetch("""{$session}""", OpenCodeWireProtocol.V1_18))
            assertEquals(
                emptySet<String>(),
                OpenCodeSessionApi.parseBusySessionIds("""{"data":null,$session}"""),
            )
            assertEquals(emptySet<String>(), fetch("""{"data":{}}"""))
            assertEquals(emptySet<String>(), fetch(active))
            owner.set("""{"data":{"id":"ses_1","location":null}}""")
            assertNull(fetch(active))
            owner.set("""{"data":{"id":"ses_1","location":{"directory":"/workspace"}}}""")
            assertEquals(setOf("ses_1"), fetch(active))
            assertEquals(
                setOf("ses_1"),
                fetch("""{"ses_1":{"type":"retry"}}""", OpenCodeWireProtocol.V1_18),
            )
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
            val bytes = """{"location":{"directory":"/workspace"},"data":[]}""".toByteArray()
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
                """{"location":{"directory":"/workspace"},"data":[{"id":"frm_global","sessionID":"global"},{"id":"frm_1","sessionID":"ses_1"}]}"""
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
                    listOf(
                        "<html>SPA</html>",
                        "{}",
                        "{\"data\":null}",
                        "[null]",
                        "[{}]",
                        """[{"info":{"role":"user","id":"msg_valid","sessionID":"ses_wrong"}}]""",
                        """{"data":[{"type":"user","id":"msg_valid","sessionID":"ses_wrong"}]}""",
                        """[{"info":{"role":"user","id":"msg_valid"}}]""",
                        """{"data":[{"type":"user","time":{"created":1}}]}""",
                        """[{"info":{"role":"user","id":"msg_valid","sessionID":"ses_test","time":{"created":1}},"parts":{}}]""",
                        """{"data":[{"type":"user","id":"msg_valid","time":{"created":1},"text":null}]}""",
                        """{"data":[{"type":"assistant","id":"msg_valid","time":{"created":1},"content":{}}]}""",
                        """{"data":[{"type":"assistant","id":"msg_valid","time":{"created":1},"content":[null]}]}""",
                        """{"data":[{"type":"assistant","id":"msg_valid","time":{"created":1},"content":[{}]}]}""",
                        """[{"info":{"role":"user","id":"msg_valid","sessionID":"ses_test","time":{"created":1}},"parts":[{"type":"text","sessionID":"ses_wrong"}]}]""",
                        """[{"info":{"role":"user","id":"msg_valid","sessionID":"ses_test","time":{"created":1}},"parts":[{"type":"text","messageID":"msg_wrong"}]}]""",
                        """{data:[{"type":"user","id":"msg_valid","time":{"created":1},"text":"Hello"}]}""",
                        """[{"info":{"role":"user"}},{"info":{"role":"assistant"}}]""",
                        """{"data":[{"type":"user"},{"type":"assistant"}]}""",
                    )) {
                    body.set(invalid)
                    requests.set(0)
                    assertEquals(
                        "$protocol: $invalid",
                        OpenCodeProtocolResult.Failure(
                            OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                        ),
                        OpenCodeServerProtocol.fetchLastMessageResult(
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
            for ((protocol, empty) in
                listOf(
                    OpenCodeWireProtocol.V1_18 to "[]",
                    OpenCodeWireProtocol.V2_CLI to "{\"data\":[]}",
                )) {
                body.set(empty)
                requests.set(0)
                assertEquals(
                    OpenCodeProtocolResult.Success(null),
                    OpenCodeServerProtocol.fetchLastMessageResult(
                        "http://127.0.0.1:${server.address.port}",
                        "Basic test",
                        "/workspace",
                        "ses_test",
                        wireProtocol = protocol,
                    ),
                )
                assertEquals(1, requests.get())
            }
        } finally {
            server.stop(0)
        }
    }
}
