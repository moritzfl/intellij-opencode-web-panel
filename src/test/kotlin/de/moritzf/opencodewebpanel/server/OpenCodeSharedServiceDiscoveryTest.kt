package de.moritzf.opencodewebpanel.server

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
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
    fun discoveryNeverStartsAndRejectsDisabledStaleAndForeignRegistrations() {
        val file = temp.root.toPath().resolve("registration")
        val config = temp.root.toPath().resolve("config")
        var starts = 0
        val discovery =
            OpenCodeSharedServiceDiscovery(file, config) {
                starts++
                false
            }
        fun failed(start: Boolean = false) =
            assertThrows(OpenCodeSharedServiceDiscovery.Failure::class.java) {
                discovery.discover(null, start)
            }
        assertTrue(failed().canStart)
        Files.writeString(config, """{"disabled":true}""")
        assertFalse(failed(true).canStart)
        Files.delete(config)
        for (url in
            listOf(
                "http://example.org:49170",
                "http://localhost:20/path",
                "http://x@127.0.0.1:20",
                "http://127.0.0.1:1",
            )) {
            Files.writeString(
                file,
                """{"id":"test","pid":123,"version":"2.5.1","url":"$url","password":"registration"}""",
            )
            assertFalse(failed(true).canStart)
        }
        assertEquals(0, starts)
        Files.delete(file)
        failed(true)
        assertEquals(1, starts)
    }

    @Test
    fun validatesOwnerBeforePairingAndScopesSnapshotsByExactLocation() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val root = "http://127.0.0.1:${server.address.port}"
        val file = temp.root.toPath().resolve("service")
        Files.writeString(
            file,
            """{"id":"test","pid":123,"version":"2.5.1","url":"$root","password":"registration"}""",
        )
        val discovery = OpenCodeSharedServiceDiscovery(file, file.resolveSibling("config"))
        val registration = Files.readString(file)
        var pid = 124
        var version = "2.0.16"
        var pairs = 0
        server.createContext("/") { exchange ->
            val body =
                when (exchange.requestURI.path) {
                    "/api/info" -> """{"pid":$pid,"version":"$version"}"""
                    "/api/pair" -> {
                        pairs++
                        """{"code":"first_code"}"""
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
                discovery.discover(null)
            }
            assertEquals(0, pairs)
            pid = 123
            val endpoint = discovery.discover(null)
            assertEquals("client", endpoint.token)
            assertSame(endpoint, discovery.discover(endpoint))
            assertEquals(1, pairs)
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
}
