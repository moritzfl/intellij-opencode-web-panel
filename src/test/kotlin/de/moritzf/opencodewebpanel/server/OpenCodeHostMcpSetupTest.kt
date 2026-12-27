package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeHostMcpSetupTest {
    @get:Rule val temp = TemporaryFolder()
    private val url = "http://127.0.0.1:64342/stream"
    private val server = status(stream = url)
    private val remote = """{"type":"remote","url":"http://localhost:64342/stream"}"""

    @Test
    fun customConfigDirectoryReplacesXdgOnTwoXAndOverridesItOnOneX() {
        val xdg = temp.newFolder("xdg").toPath()
        val custom = temp.newFolder("custom").toPath()
        val matching = """{"mcp":{"idea":$remote}}"""
        val disabled = """{"mcp":{"idea":{"type":"remote","url":"$url","enabled":false}}}"""
        val stale = matching.replace("64342", "54321")
        val regular = Files.writeString(xdg.resolve("opencode.json"), matching)
        Files.writeString(custom.resolve("config.json"), "ignored")
        fun check(one: OpenCodeHostMcpEntryState, two: OpenCodeHostMcpEntryState) {
            val setup = OpenCodeHostMcpSetup.load(server, xdg, custom)
            for (version in listOf("1.18.0", "1.19.6")) {
                assertEquals(version, one, setup.forHostVersion(version).entry)
            }
            for (version in listOf("2.0.17", "2.5.1", "2.6.7")) {
                assertEquals(version, two, setup.forHostVersion(version).entry)
            }
        }
        check(OpenCodeHostMcpEntryState.CURRENT, OpenCodeHostMcpEntryState.MISSING)
        Files.writeString(custom.resolve("opencode.json"), stale)
        check(OpenCodeHostMcpEntryState.STALE, OpenCodeHostMcpEntryState.STALE)
        Files.writeString(custom.resolve("opencode.jsonc"), "// override\n$disabled")
        check(OpenCodeHostMcpEntryState.DISABLED, OpenCodeHostMcpEntryState.DISABLED)
        Files.writeString(regular, "broken")
        check(OpenCodeHostMcpEntryState.INVALID, OpenCodeHostMcpEntryState.DISABLED)
        Files.writeString(custom.resolve("opencode.jsonc"), matching)
        check(OpenCodeHostMcpEntryState.INVALID, OpenCodeHostMcpEntryState.CURRENT)
        assertEquals("broken", Files.readString(regular))
        assertEquals("ignored", Files.readString(custom.resolve("config.json")))
    }

    @Test
    fun matchesEnabledRemoteEntriesInLegacyAndNativeJsonc() {
        for (config in
            listOf(
                """{"mcp":{"legacy":$remote}}""",
                """{"mcp":{"other":{"enabled":false},"legacy":$remote}}""",
                """{"mcp":{"servers":$remote,"timeout":{"type":"local","command":["server"]}}}""",
                """{"mcp":{"servers":{"idea":$remote},"legacy":$remote}}""",
                """{"mcp":{"timeout":2000,"servers":{"idea":$remote}}}""",
                """{"mcp":{"timeout":{"startup":2000},"servers":{"idea":$remote}}}""",
                """
                {
                  // Global JSONC settings
                  "mcp": {
                    "servers": {
                      "idea": $remote,
                      "external": { "type": "remote", "url": "https://example.com/mcp" }
                    },
                  }
                }
                """
                    .trimIndent(),
            )) {
            val result = OpenCodeHostMcpSetup.evaluate(server, listOf(config))
            assertEquals(OpenCodeHostMcpEntryState.CURRENT, result.entry)
            assertEquals(url, result.endpoint)
        }
    }

    @Test
    fun distinguishesDisabledEntriesFromStaleAndMissingEndpoints() {
        val disabled = """{"type":"remote","url":"$url","disabled":true}"""
        for (json in
            listOf(
                """{"mcp":{"servers":{"idea":$disabled}}}""",
                """{"mcp":{"idea":{"type":"remote","url":"$url","enabled":false}}}""",
            )) {
            val result = OpenCodeHostMcpSetup.evaluate(server, listOf(json))
            assertEquals(OpenCodeHostMcpEntryState.DISABLED, result.entry)
            assertEquals(url, result.endpoint)
        }
        val both = """{"mcp":{"servers":{"inactive":$disabled,"active":$remote}}}"""
        assertEquals(
            OpenCodeHostMcpEntryState.CURRENT,
            OpenCodeHostMcpSetup.evaluate(server, listOf(both)).entry,
        )

        val stale =
            OpenCodeHostMcpSetup.evaluate(
                server,
                listOf(
                    """{"mcp":{"servers":{"idea":{"type":"remote","url":"http://localhost:9999/stream"}}}}""",
                ),
            )
        assertEquals(OpenCodeHostMcpEntryState.STALE, stale.entry)

        val missing =
            OpenCodeHostMcpSetup.evaluate(
                server,
                listOf(
                    """{"mcp":{"servers":{"external":{"type":"remote","url":"https://example.com/mcp"}}}}""",
                ),
            )
        assertEquals(OpenCodeHostMcpEntryState.MISSING, missing.entry)
    }

    @Test
    fun serverPrecedenceFollowsTheHostVersionAndDocumentOrder() {
        val disabled = """{"type":"remote","url":"$url","disabled":true}"""
        val legacy = """{"mcp":{"idea":$remote}}"""
        val native = """{"mcp":{"servers":{"idea":$disabled}}}"""
        val both = """{"mcp":{"servers":{"idea":$disabled},"idea":$remote}}"""
        fun setup(vararg files: String) = OpenCodeHostMcpSetup.evaluate(server, files.toList())
        assertEquals(OpenCodeHostMcpEntryState.DISABLED, setup(both).entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, setup(both).forHostVersion("1.19.6").entry)
        assertEquals(OpenCodeHostMcpEntryState.DISABLED, setup(legacy, native).entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, setup(native, legacy).entry)
        val replacement = """{"mcp":{"servers":{"idea":$remote}}}"""
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, setup(native, replacement).entry)
        val override = setup(legacy, """{"mcp":{"idea":{"enabled":false}}}""")
        assertEquals(OpenCodeHostMcpEntryState.DISABLED, override.forHostVersion("1.18.0").entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, override.forHostVersion("2.6.7").entry)
        val incomplete = OpenCodeHostMcpSetup.evaluate(server, listOf(legacy, null))
        assertEquals(OpenCodeHostMcpEntryState.INVALID, incomplete.forHostVersion("1.19.6").entry)
        assertEquals(OpenCodeHostMcpEntryState.INVALID, incomplete.forHostVersion("2.6.7").entry)
    }

    @Test
    fun onlyOneXReadsConfigJsonAndCarriesForwardFlatEnabledFlags() {
        val legacy = """{"mcp":{"idea":{"type":"remote","url":"$url","enabled":false}}}"""
        val old = OpenCodeHostMcpSetup.evaluate(server, emptyList(), listOf(legacy))
        val flat = listOf("""{"mcp":{"idea":$remote}}""")
        val both = OpenCodeHostMcpSetup.evaluate(server, flat, listOf(legacy))
        val broken = OpenCodeHostMcpSetup.evaluate(server, flat, listOf(null))
        for (version in listOf("1.18.0", "1.19.6")) {
            assertEquals(OpenCodeHostMcpEntryState.DISABLED, old.forHostVersion(version).entry)
            assertEquals(OpenCodeHostMcpEntryState.DISABLED, both.forHostVersion(version).entry)
            assertEquals(OpenCodeHostMcpEntryState.INVALID, broken.forHostVersion(version).entry)
        }
        assertEquals(OpenCodeHostMcpEntryState.MISSING, old.forHostVersion("2.0.17").entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, both.forHostVersion("2.5.1").entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, broken.forHostVersion("2.6.7").entry)
    }

    @Test
    fun laterOneXReadsNestedServersAndStructuredTimeouts() {
        val disabled = """{"type":"remote","url":"$url","disabled":true}"""
        val config = """{"mcp":{"timeout":{"startup":2000},"servers":{"idea":$disabled}}}"""
        val setup = OpenCodeHostMcpSetup.evaluate(server, listOf(config))
        assertEquals(OpenCodeHostMcpEntryState.V2_CONFIG, setup.forHostVersion("1.18.23").entry)
        assertEquals(OpenCodeHostMcpEntryState.DISABLED, setup.forHostVersion("1.18.24").entry)
        assertEquals(OpenCodeHostMcpEntryState.DISABLED, setup.forHostVersion("1.19.6").entry)
        val numeric =
            OpenCodeHostMcpSetup.evaluate(
                server,
                listOf("""{"mcp":{"timeout":2000,"idea":$remote}}"""),
            )
        assertEquals(OpenCodeHostMcpEntryState.V2_CONFIG, numeric.forHostVersion("1.19.6").entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, numeric.forHostVersion("2.6.7").entry)
    }

    @Test
    fun malformedContainersAndEntriesNeverMatchOrExposeConfigText() {
        for (config in
            listOf(
                "not json",
                "[]",
                """{"mcp":false}""",
                """{"mcp":null}""",
                """{"mcp":{"servers":[]}}""",
                """{"mcp":{"servers":null}}""",
                """{"mcp":{"servers":{"idea":{"url":"$url"}}}}""",
                """{"mcp":{"servers":{"idea":{"type":"local","url":"$url"}}}}""",
                """{"mcp":{"servers":{"idea":{"type":"remote","url":123}}}}""",
                """{"mcp":{"servers":{"idea":$remote,"bad":false}}}""",
                """{"mcp":{"servers":{"bad":false,"idea":$remote}}}""",
                """{"mcp":{"servers":{"idea":{"type":"remote","url":"$url","enabled":false}}}}""",
                """{"mcp":{"idea":{"type":"remote","url":"$url","disabled":true}}}""",
                """{"mcp":{"servers":{"idea":{"type":"remote","url":"$url","disabled":"false"}}}}""",
                """{"mcp":{"idea":{"type":"remote","url":"$url","enabled":null}}}""",
            )) {
            val result = OpenCodeHostMcpSetup.evaluate(server, listOf(config))
            assertEquals(config, OpenCodeHostMcpEntryState.INVALID, result.entry)
            assertEquals(url, result.endpoint)
        }
    }

    @Test
    fun rejectLenientJsonEvenWhenTheEndpointLooksCurrent() {
        val valid = """{"mcp":{"idea":$remote}}"""
        val invalid =
            listOf(
                """{mcp:{idea:$remote}}""",
                """{'mcp':{'idea':$remote}}""",
                valid.replace("\"remote\"", "remote"),
                "$valid /* unterminated",
                """{"mcp":{"idea":$remote},"extra":tr/* comment */ue}""",
                """{"mcp":{"idea":$remote},"extra":{,}}""",
                """{"mcp":{"idea":$remote},"extra":[,]}""",
            )
        for (text in invalid) {
            val setup = OpenCodeHostMcpSetup.evaluate(server, listOf(text))
            for (version in listOf("1.18.0", "1.19.6", "2.6.7")) {
                assertEquals(
                    text,
                    OpenCodeHostMcpEntryState.INVALID,
                    setup.forHostVersion(version).entry,
                )
            }
        }
        val commented = """{"mcp":{/* remote */"idea":$remote,},"extra":[true, /* trailing */],}"""
        assertEquals(
            OpenCodeHostMcpEntryState.CURRENT,
            OpenCodeHostMcpSetup.evaluate(server, listOf(commented)).entry,
        )
    }

    @Test
    fun onlyKnownLegacyCliCanUseAnSseOnlyIde() {
        val sse = "http://127.0.0.1:64342/sse"
        val setup =
            OpenCodeHostMcpSetup.evaluate(
                status(),
                listOf("""{"mcp":{"idea":{"type":"remote","url":"$sse"}}}"""),
            )
        for (version in listOf("2.0.17", "2.6.7", null, "unknown", "1.17.9")) {
            assertNull(setup.forHostVersion(version).endpoint)
            assertEquals(OpenCodeHostMcpEntryState.SSE_ONLY, setup.forHostVersion(version).entry)
        }
        assertEquals(sse, setup.forHostVersion("1.18.0").endpoint)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, setup.forHostVersion("1.19.6").entry)
        val native =
            OpenCodeHostMcpSetup.evaluate(
                server,
                listOf("""{"mcp":{"servers":{"idea":$remote}}}"""),
            )
        assertEquals(OpenCodeHostMcpEntryState.V2_CONFIG, native.forHostVersion("1.18.0").entry)
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, native.forHostVersion("1.19.6").entry)
        assertEquals(url, native.forHostVersion("2.0.17").endpoint)
    }

    @Test
    fun existingSseEntriesMatchOnlyAnAdvertisedEndpointAndASupportedOneXClient() {
        val sse = "http://127.0.0.1:61777/sse"
        val dual = status(stream = url, sse = sse)
        val configured =
            """{"mcp":{"idea":{"type":"remote","url":"http://localhost:61777/sse/"}}}"""
        val setup = OpenCodeHostMcpSetup.evaluate(dual, listOf(configured))
        for (version in listOf("1.18.0", "1.18.24", "1.19.6")) {
            val legacy = setup.forHostVersion(version)
            assertEquals(OpenCodeHostMcpEntryState.CURRENT, legacy.entry)
            assertEquals(sse, legacy.endpoint)
            for (other in listOf(null, "unknown", "1.17.9", "2.0.17", "2.6.7")) {
                val changed = legacy.forHostVersion(other)
                assertEquals(OpenCodeHostMcpEntryState.STALE, changed.entry)
                assertEquals(url, changed.endpoint)
                assertEquals(legacy, changed.forHostVersion(version))
            }
        }
        for (unavailable in listOf(null, "$sse?invalid", sse.replace("61777", "64342"))) {
            val missing =
                OpenCodeHostMcpSetup.evaluate(status(url, unavailable), listOf(configured))
                    .forHostVersion("1.19.6")
            assertEquals(OpenCodeHostMcpEntryState.STALE, missing.entry)
            assertEquals(url, missing.endpoint)
        }
        // A host configuration match cannot authorize the other port for a sandbox.
        for (version in SbxOpenCodeVersion.entries) {
            assertEquals(url, dual.endpointFor(version).toString())
        }
    }

    @Test
    fun dualTransportPrefersEnabledEntriesThenStreamRegardlessOfConfigOrder() {
        val sse = "http://127.0.0.1:64342/sse"
        fun entry(name: String, endpoint: String, enabled: Boolean) =
            """"$name":{"type":"remote","url":"$endpoint","enabled":$enabled}"""
        fun check(expected: OpenCodeHostMcpEntryState, endpoint: String, vararg entries: String) {
            for (order in listOf(entries.toList(), entries.reversed())) {
                val json = """{"mcp":{${order.joinToString(",")}}}"""
                val setup = OpenCodeHostMcpSetup.evaluate(server, listOf(json))
                for (version in listOf("1.18.0", "1.19.6")) {
                    val match = setup.forHostVersion(version)
                    assertEquals(json, expected, match.entry)
                    assertEquals(json, endpoint, match.endpoint)
                }
            }
        }
        val streamOn = entry("stream", url, true)
        val streamOff = entry("streamOff", url, false)
        val sseOn = entry("sse", sse, true)
        val sseOff = entry("sseOff", sse, false)
        check(OpenCodeHostMcpEntryState.MISSING, url)
        check(OpenCodeHostMcpEntryState.CURRENT, url, streamOn, sseOn)
        check(OpenCodeHostMcpEntryState.CURRENT, sse, streamOff, sseOn, sseOff)
        check(OpenCodeHostMcpEntryState.CURRENT, url, streamOff, sseOff, streamOn)
        check(OpenCodeHostMcpEntryState.DISABLED, sse, sseOff)
        check(OpenCodeHostMcpEntryState.DISABLED, url, streamOff, sseOff)
    }

    @Test
    fun normalizesLoopbackAliasesDefaultPortsAndTrailingSlashes() {
        assertEquals(
            OpenCodeMcpEndpoint("https", 443, "/mcp"),
            OpenCodeHostMcpSetup.parseEndpoint("https://localhost/mcp/"),
        )
        assertEquals(
            OpenCodeMcpEndpoint("http", 8080, "/stream"),
            OpenCodeHostMcpSetup.parseEndpoint("http://[::1]:8080/stream"),
        )
        assertEquals(
            OpenCodeHostMcpSetup.parseEndpoint(url),
            OpenCodeHostMcpSetup.parseEndpoint("http://LOCALHOST:64342/stream"),
        )
        for (bad in
            listOf(
                "https://example.com/stream",
                "http://127.0.0.1:0/stream",
                "http://localhost:/stream",
                "http://localhost:65536/stream",
                "http://user@localhost:64342/stream",
                "$url?token=example",
                "$url#fragment",
                "http://localhost:64342//stream",
            )) {
            assertNull(bad, OpenCodeHostMcpSetup.parseEndpoint(bad))
            assertNull(
                OpenCodeHostMcpSetup.evaluate(status(stream = bad, sse = null), emptyList())
                    .endpoint,
            )
            val fallback = OpenCodeHostMcpSetup.evaluate(status(stream = bad), emptyList())
            assertNull(fallback.forHostVersion("2.6.7").endpoint)
            assertEquals("http://127.0.0.1:64342/sse", fallback.forHostVersion("1.18.0").endpoint)
        }
    }

    private fun status(stream: String? = null, sse: String? = "http://127.0.0.1:64342/sse") =
        IntellijMcpServerStartupStatus.running(streamUrl = stream, sseUrl = sse)
}
