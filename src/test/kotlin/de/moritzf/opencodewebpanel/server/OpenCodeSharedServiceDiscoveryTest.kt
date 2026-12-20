package de.moritzf.opencodewebpanel.server

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeSharedServiceDiscoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun automaticSharingRequiresPairingSupportAndRespectsDisabledAndOlderServices() {
        val registration = temp.root.toPath().resolve("registration")
        val config = temp.root.toPath().resolve("config")
        var version: String? = "2.0.17"
        val discovery =
            OpenCodeSharedServiceDiscovery(registration, config, { version }) {
                error("Detection must not start a service")
            }
        fun automatic(path: String = "opencode") = discovery.supportsAutomaticSharing(path)
        assertTrue(automatic())
        for (unsupported in listOf("1.18.31", "2.0.16", "3.0.0", "unknown", null)) {
            version = unsupported
            assertFalse(automatic())
        }
        Files.writeString(registration, """{"version":"2.5.1"}""")
        assertTrue("Desktop service without a standalone CLI", automatic())
        assertFalse("Do not bypass a missing custom executable", automatic("/custom/opencode"))
        version = "1.19.6"
        assertFalse(automatic())
        version = "2.5.1"
        assertTrue(automatic())
        Files.writeString(registration, """{"version":"2.0.16"}""")
        assertFalse(automatic())
        Files.delete(registration)
        Files.writeString(config, """{"disabled":true}""")
        assertFalse(automatic())
    }

    @Test
    fun passiveDiscoveryAndInvalidOrUnverifiableServicesNeverLaunch() {
        val file = temp.root.toPath().resolve("registration")
        val config = temp.root.toPath().resolve("config")
        var starts = 0
        val discovery =
            OpenCodeSharedServiceDiscovery(file, config, { "2.5.1" }) {
                starts++
                throw IOException()
            }
        fun failed(start: Boolean = false) =
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null, if (start) ({ "opencode" }) else null)
            }
        assertTrue(failed().canStart)
        for (invalid in
            listOf(
                """{"disabled":true}""",
                """{"disabled":1}""",
                """{"hostname":"0.0.0.0"}""",
                "{",
            )) {
            Files.writeString(config, invalid)
            assertFalse(failed(true).canStart)
        }
        Files.delete(config)
        Files.writeString(file, "{")
        assertFalse(failed(true).canStart)
        for (url in
            listOf(
                "http://example.org:49170",
                "http://localhost:20/path",
                "http://x@127.0.0.1:20",
                "http://127.0.0.1:1",
            )) {
            val registration =
                registrationForCurrentProcess(
                    """{"id":"test","pid":123,"version":"2.5.1","url":"$url","password":"registration"}""",
                )
            Files.writeString(file, registration)
            assertFalse(failed(true).canStart)
        }
        assertEquals(0, starts)
        Files.delete(file)
        assertTrue(failed(true).canStart)
        assertEquals(1, starts)
    }

    @Test
    fun aReusedPidOnlyCountsAsGoneWhenTheOldPortAlsoRefusesConnections() {
        val file = temp.root.toPath().resolve("registration")
        val config = temp.root.toPath().resolve("config")
        var starts = 0
        val discovery =
            OpenCodeSharedServiceDiscovery(file, config, { "2.5.1" }) {
                starts++
                throw IOException()
            }
        fun attempt() =
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null) { "opencode" }
            }
        val pid = ProcessHandle.current().pid()
        ServerSocket().use { socket ->
            socket.bind(InetSocketAddress("127.0.0.1", 0))
            val url = "http://127.0.0.1:${socket.localPort}"
            Files.writeString(
                file,
                """{"id":"test","pid":$pid,"version":"2.5.1","url":"$url","password":"fixture"}""",
            )
            Files.setLastModifiedTime(file, FileTime.fromMillis(1000))
            assertFalse(attempt().canStart)
        }
        assertEquals(0, starts)
        assertTrue(attempt().canStart)
        assertEquals(1, starts)
    }

    @Test
    fun coldStartRechecksExecutableSettingsAndPanelAfterTheVersionProbe() {
        val file = temp.root.toPath().resolve("registration")
        val config = temp.root.toPath().resolve("config")
        var version = "2.0.16"
        var active = true
        var duringProbe: () -> Unit = {}
        val discovery =
            OpenCodeSharedServiceDiscovery(
                file,
                config,
                {
                    duringProbe()
                    version
                },
            ) {
                error("No launch expected")
            }
        fun attempt() =
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null) { if (active) "opencode" else null }
            }
        assertFalse(attempt().canStart)
        version = "2.0.17"
        duringProbe = { active = false }
        assertTrue(attempt().canStart)
        active = true
        duringProbe = { Files.writeString(config, """{"disabled":true}""") }
        assertFalse(attempt().canStart)
        Files.delete(config)
        duringProbe = { Files.writeString(file, """{"id":"starting"}""") }
        assertFalse(attempt().canStart)
    }

    @Test
    fun coldStartWaitsForInfoReadinessWithoutRetryingPairingOrPassiveProbes() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val root = "http://127.0.0.1:${server.address.port}"
        val file = temp.root.toPath().resolve("service")
        val owner = ProcessHandle.current().pid()
        val registration =
            """{"id":"test","pid":$owner,"version":"2.6.4","url":"$root","password":"fixture"}"""
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        var startingStatus = 503
        var pairStatus = 200
        var launches = 0
        val discovery =
            OpenCodeSharedServiceDiscovery(file, file.resolveSibling("config"), { "2.6.4" }) {
                launches++
                Files.writeString(
                    file.resolveSibling("config"),
                    """{"password":"[REDACTED:env-secret:3553179fed92]"}""",
                )
                Files.writeString(file, registration)
                // A launcher may exit successfully before the service is ready.
                ProcessBuilder(
                        java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java")
                            .toString(),
                        "-version",
                    )
                    .start()
            }
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            calls.add(path)
            val (status, body) =
                when (path) {
                    "/api/info" ->
                        (if (calls.size == 1) startingStatus else 200) to
                            """{"pid":$owner,"version":"2.6.4"}"""
                    "/api/pair" -> pairStatus to """{"code":"first_code"}"""
                    "/auth/connect/first_code" -> 200 to """{"token":"client"}"""
                    else -> 404 to "{}"
                }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            Files.writeString(file, registration)
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null)
            }
            assertEquals(listOf("/api/info"), calls)
            assertEquals(0, launches)
            Files.delete(file)
            calls.clear()
            assertEquals(owner, discovery.discover(null) { "opencode" }.pid)
            assertEquals(
                listOf(
                    "/api/info",
                    "/api/info",
                    "/api/pair",
                    "/auth/connect/first_code",
                    "/api/info",
                ),
                calls,
            )
            assertEquals(1, launches)
            Files.delete(file)
            calls.clear()
            startingStatus = 401
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null) { "opencode" }
            }
            assertEquals(listOf("/api/info"), calls)
            Files.delete(file)
            calls.clear()
            startingStatus = 200
            pairStatus = 503
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null) { "opencode" }
            }
            assertEquals(listOf("/api/info", "/api/pair"), calls)
            assertEquals(3, launches)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun validatesOwnerBeforePairingAndScopesSnapshotsByExactLocation() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val root = "http://127.0.0.1:${server.address.port}"
        val file = temp.root.toPath().resolve("service")
        val registration =
            registrationForCurrentProcess(
                """{"id":"test","pid":123,"version":"2.5.1","url":"$root","password":"registration"}""",
            )
        val discovery = OpenCodeSharedServiceDiscovery(file, file.resolveSibling("config"))
        val owner = ProcessHandle.current().pid()
        var pid = owner + 1
        var version = "2.0.16"
        var pairs = 0
        var allowPairing = false
        server.createContext("/") { exchange ->
            val body =
                when (exchange.requestURI.path) {
                    "/api/info" -> """{"pid":$pid,"version":"$version"}"""
                    "/api/pair" -> {
                        pairs++
                        if (allowPairing) """{"code":"first_code"}""" else "{}"
                    }
                    "/auth/connect/first_code" ->
                        if (exchange.requestHeaders.getFirst("Accept") == "application/json")
                            """{"token":"client"}"""
                        else "{}"
                    "/api/session/active" ->
                        """{"data":{"ses_a":{"type":"running"},"ses_b":{"type":"running"}}}"""
                    "/api/session/ses_a" ->
                        """{"data":{"id":"ses_a","location":{"directory":"/a"}}}"""
                    "/api/session/ses_b" ->
                        """{"data":{"id":"ses_b","location":{"directory":"/a/b"}}}"""
                    "/api/location" -> """{"directory":"/a","project":{"id":"git"}}"""
                    else -> "{}"
                }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            Files.writeString(file, registration.replace("2.5.1", version))
            val tooOld =
                assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                    discovery.discover(null)
                }
            assertTrue(tooOld.detail.contains("2.0.17"))
            version = "2.0.17"
            Files.writeString(file, registration.replace("2.5.1", version))
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null) { error("Never launch on a PID mismatch") }
            }
            pid = owner
            version = "2.5.1"
            fun rejected() =
                assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                    discovery.discover(null) { error("A registered service must not be replaced") }
                }
            assertFalse(rejected().canStart)
            assertEquals(0, pairs)
            version = "2.0.17"
            assertFalse(rejected().canStart)
            assertEquals(1, pairs)
            allowPairing = true
            val endpoint = discovery.discover(null) { error("Reuse the registered service") }
            assertEquals("client", endpoint.token)
            assertSame(endpoint, discovery.discover(endpoint))
            assertEquals(2, pairs)
            assertFalse(endpoint.toString().contains(endpoint.token))
            assertNull(OpenCodeServerProtocol.fetchLocation(root, endpoint.auth, "/a/b"))
            assertEquals(
                setOf("ses_a"),
                OpenCodeServerProtocol.fetchBusySessionIds(
                    root,
                    endpoint.auth,
                    "/a",
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    scopeToLocation = true,
                ),
            )
        } finally {
            server.stop(0)
        }
    }

    private fun registrationForCurrentProcess(json: String) =
        com.google.gson.JsonParser.parseString(json)
            .asJsonObject
            .apply { addProperty("pid", ProcessHandle.current().pid()) }
            .toString()
}
