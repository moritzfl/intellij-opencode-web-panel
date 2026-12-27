package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeHostMcpSetupTest {
    @Test
    fun parsesLegacyAndNativeLoopbackEndpoints() {
        val endpoints =
            OpenCodeHostMcpSetup.parseLoopbackEndpoints(
                """
                {
                  // Legacy and V2 entries can coexist during migration.
                  "mcp": {
                    "legacy": { "type": "remote", "url": "http://localhost:64342/sse" },
                    "servers": {
                      "idea": { "type": "remote", "url": "http://127.0.0.1:64342/stream" },
                      "external": { "type": "remote", "url": "https://example.com/mcp" }
                    },
                  }
                }
                """
                    .trimIndent(),
            )

        assertEquals(
            setOf(
                OpenCodeMcpEndpoint("http", 64342, "/sse"),
                OpenCodeMcpEndpoint("http", 64342, "/stream"),
            ),
            endpoints,
        )
    }

    @Test
    fun evaluatesCurrentStaleAndMissingEntries() {
        val server = status(stream = "http://127.0.0.1:64342/stream")
        val current =
            OpenCodeHostMcpSetup.evaluate(
                server,
                """{"mcp":{"servers":{"idea":{"url":"http://localhost:64342/stream"}}}}""",
            )
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, current.entry)

        val stale =
            OpenCodeHostMcpSetup.evaluate(
                server,
                """{"mcp":{"servers":{"idea":{"url":"http://localhost:9999/stream"}}}}""",
            )
        assertEquals(OpenCodeHostMcpEntryState.STALE, stale.entry)

        val missing =
            OpenCodeHostMcpSetup.evaluate(
                server,
                """{"mcp":{"servers":{"external":{"url":"https://example.com/mcp"}}}}""",
            )
        assertEquals(OpenCodeHostMcpEntryState.MISSING, missing.entry)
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
        assertTrue(OpenCodeHostMcpSetup.parseLoopbackEndpoints("not json").isEmpty())
    }

    private fun status(stream: String? = null, sse: String? = "http://127.0.0.1:64342/sse") =
        IntellijMcpServerStartupStatus(
            IntellijMcpServerStartupState.ENABLED,
            "running",
            sseUrl = sse,
            streamUrl = stream,
        )
}
