package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SbxOpencodeConfigOverlayTest {
    @Test
    fun legacyOverlayUsesFlatMcpWithoutProviderOverrides() {
        val overlay =
            com.google.gson.JsonParser.parseString(
                    SbxOpencodeConfigOverlay.buildContent(
                        shareHostConfig = true,
                        ideaMcpPort = 64342,
                        ideaMcpTransport = IntellijMcpTransport.SSE,
                        hostConfigJson =
                            """{"mcp":{"other":{"type":"remote","url":"http://[::1]:9999/sse"}}}""",
                    ),
                )
                .asJsonObject
        assertFalse(overlay.has("providers"))
        val mcp = overlay.getAsJsonObject("mcp")
        assertFalse(mcp.has("servers"))
        assertEquals(
            "http://host.docker.internal:64342/sse",
            mcp.getAsJsonObject("idea").get("url").asString,
        )
        assertEquals(
            "http://host.docker.internal:9999/sse",
            mcp.getAsJsonObject("other").get("url").asString,
        )
        assertFalse(overlay.has("provider"))
        assertNull(
            SbxOpencodeConfigOverlay.buildContent(
                shareHostConfig = false,
                ideaMcpPort = null,
            ),
        )
    }

    @Test
    fun overlayMergesIdeaMcpAndRewritesLoopbackUrls() {
        val overlay =
            SbxOpencodeConfigOverlay.buildContent(
                shareHostConfig = true,
                ideaMcpPort = 64342,
                ideaMcpTransport = IntellijMcpTransport.SSE,
                hostConfigJson =
                    """
                    {
                      "provider": { "groq": { "apiKey": "file-secret", "options": { "timeout": 1 } } },
                      "mcp": { "other": { "type": "remote", "url": "http://127.0.0.1:9999/sse" } }
                    }
                    """
                        .trimIndent(),
            )
        assertTrue(overlay!!.contains("host.docker.internal:64342"))
        assertTrue(overlay.contains("host.docker.internal:9999"))
        assertFalse(
            "Legacy MCP documents must remain legacy for OpenCode's migration",
            overlay.contains("\"servers\""),
        )
        assertFalse(
            "Host settings must load from their file, not a higher-precedence inline copy",
            overlay.contains("file-secret"),
        )
        assertFalse(overlay.contains("\"provider\":"))
        assertFalse(overlay.contains("\"providers\":"))
    }

    @Test
    fun legacyMcpKeepsTimeoutEnabledAndOAuthTogether() {
        val overlay =
            com.google.gson.JsonParser.parseString(
                    SbxOpencodeConfigOverlay.buildContent(
                        shareHostConfig = true,
                        ideaMcpPort = 64342,
                        ideaMcpTransport = IntellijMcpTransport.SSE,
                        hostConfigJson =
                            """{"mcp":{"other":{"type":"remote","url":"http://localhost:9999/sse","enabled":false,"timeout":1000,"oauth":{"clientId":"example"}}}}""",
                    ),
                )
                .asJsonObject
                .getAsJsonObject("mcp")
        assertFalse(overlay.has("servers"))
        val other = overlay.getAsJsonObject("other")
        assertFalse(other.get("enabled").asBoolean)
        assertEquals(1000, other.get("timeout").asInt)
        assertEquals("example", other.getAsJsonObject("oauth").get("clientId").asString)
        assertTrue(overlay.getAsJsonObject("idea").get("enabled").asBoolean)
    }

    @Test
    fun nativeMcpKeepsFieldsAndGeneratesNativeIdeaEntry() {
        val overlay =
            com.google.gson.JsonParser.parseString(
                    SbxOpencodeConfigOverlay.buildContent(
                        shareHostConfig = true,
                        ideaMcpPort = 64342,
                        ideaMcpTransport = IntellijMcpTransport.SSE,
                        hostConfigJson =
                            """{"mcp":{"servers":{"other":{"type":"remote","url":"http://localhost:9999/mcp","disabled":true,"timeout":{"startup":1000},"oauth":{"client_id":"example"}}}}}""",
                    ),
                )
                .asJsonObject
                .getAsJsonObject("mcp")
                .getAsJsonObject("servers")
        val other = overlay.getAsJsonObject("other")
        assertEquals("http://host.docker.internal:9999/mcp", other.get("url").asString)
        assertTrue(other.get("disabled").asBoolean)
        assertEquals(1000, other.getAsJsonObject("timeout").get("startup").asInt)
        assertEquals("example", other.getAsJsonObject("oauth").get("client_id").asString)
        assertFalse(overlay.getAsJsonObject("idea").has("enabled"))
        assertFalse(overlay.getAsJsonObject("idea").get("disabled").asBoolean)
    }

    @Test
    fun nativeMcpUsesStreamableHttpWhenSelected() {
        val overlay =
            com.google.gson.JsonParser.parseString(
                    SbxOpencodeConfigOverlay.buildContent(
                        shareHostConfig = true,
                        ideaMcpPort = 64342,
                        ideaMcpTransport = IntellijMcpTransport.STREAMABLE_HTTP,
                        hostConfigJson = """{"mcp":{"servers":{}}}""",
                    ),
                )
                .asJsonObject
                .getAsJsonObject("mcp")
                .getAsJsonObject("servers")
                .getAsJsonObject("idea")

        assertEquals("http://host.docker.internal:64342/stream", overlay.get("url").asString)
        assertFalse(overlay.get("disabled").asBoolean)
    }

    @Test
    fun ideaOnlyOverlayUsesTheLegacySchemaThatOpenCode2Migrates() {
        // Verified with Docker's OpenCode kit (2.2.7): migrated to mcp.servers.idea,
        // disabled=false.
        val overlay =
            com.google.gson.JsonParser.parseString(
                    SbxOpencodeConfigOverlay.buildContent(
                        shareHostConfig = false,
                        ideaMcpPort = 64342,
                        ideaMcpTransport = IntellijMcpTransport.SSE,
                    ),
                )
                .asJsonObject
                .getAsJsonObject("mcp")
        assertFalse(overlay.has("servers"))
        val idea = overlay.getAsJsonObject("idea")
        assertEquals("remote", idea.get("type").asString)
        assertTrue(idea.get("enabled").asBoolean)
        assertFalse(idea.has("disabled"))
    }

    @Test
    fun withoutMcpNeedsNoOverlay() {
        assertNull(
            SbxOpencodeConfigOverlay.buildContent(
                shareHostConfig = false,
                ideaMcpPort = null,
            ),
        )
    }

    @Test
    fun hostConfigShareMountsTheConfigDirectory() {
        val extra = SbxExtraMount("/tmp/docs", "/home/agent/docs")
        assertEquals(
            listOf(extra),
            SbxOpencodeConfigOverlay.withHostConfigShare(listOf(extra), share = false),
        )
        val shared = SbxOpencodeConfigOverlay.hostConfigShareMount { true }!!
        assertEquals(SbxOpencodeConfigOverlay.hostConfigDir().toString(), shared.hostPath)
        assertEquals(
            "Do not replace the sandbox agent's managed config directory",
            shared.hostPath,
            shared.sandboxPath,
        )
        assertTrue("Host OpenCode config must be a read-only extra workspace", shared.readOnly)
        assertFalse(SbxCli.needsSandboxLink(shared))
        val writableSamePath = SbxExtraMount(shared.hostPath, shared.sandboxPath)
        assertEquals(
            listOf(extra, writableSamePath),
            SbxOpencodeConfigOverlay.withHostConfigShare(
                listOf(extra, writableSamePath),
                share = true,
                exists = { false },
            ),
        )
        assertEquals(
            listOf(extra, shared),
            SbxOpencodeConfigOverlay.withHostConfigShare(
                listOf(extra, writableSamePath),
                share = true,
                exists = { true },
            ),
        )
    }

    @Test
    fun stripJsoncRemovesTrailingCommas() {
        val jsonc =
            """
            {
              // loopback MCP
              "mcp": { "other": { "type": "remote", "url": "https://127.0.0.1:9443/mcp", }, },
            }
            """
                .trimIndent()
        val overlay =
            SbxOpencodeConfigOverlay.buildContent(
                shareHostConfig = true,
                ideaMcpPort = null,
                hostConfigJson = SbxOpencodeConfigOverlay.stripJsonc(jsonc),
            )
        assertTrue(overlay!!.contains("https://host.docker.internal:9443/mcp"))
    }

    @Test
    fun rewriteLoopbackUrlKeepsHttps() {
        assertEquals(
            "https://host.docker.internal:9443/mcp",
            SbxOpencodeConfigOverlay.rewriteLoopbackUrl("https://localhost:9443/mcp"),
        )
        assertEquals(
            "http://host.docker.internal:9999/sse",
            SbxOpencodeConfigOverlay.rewriteLoopbackUrl("http://127.0.0.1:9999/sse"),
        )
        assertNull(SbxOpencodeConfigOverlay.rewriteLoopbackUrl("ftp://localhost/mcp"))
        assertEquals(
            "http://user:tok@host.docker.internal:8080/mcp?a=1#frag",
            SbxOpencodeConfigOverlay.rewriteLoopbackUrl(
                "http://user:tok@localhost:8080/mcp?a=1#frag",
            ),
        )
    }

    @Test
    fun readHostConfigPrefersJsonThenJsonc() {
        val root = java.nio.file.Files.createTempDirectory("opencode-overlay-config")
        try {
            val jsonc = root.resolve("opencode.jsonc")
            java.nio.file.Files.writeString(
                jsonc,
                """
                {
                  // loopback MCP
                  "mcp": { "other": { "type": "remote", "url": "http://127.0.0.1:9999/sse" } }
                }
                """
                    .trimIndent(),
            )
            val overlay =
                SbxOpencodeConfigOverlay.buildContent(
                    shareHostConfig = true,
                    ideaMcpPort = null,
                    hostConfigJson =
                        SbxOpencodeConfigOverlay.readHostConfig(
                            jsonPath = root.resolve("missing.json"),
                            jsoncPath = jsonc,
                        ),
                )
            assertTrue(overlay!!.contains("host.docker.internal:9999"))
            java.nio.file.Files.writeString(
                root.resolve("opencode.json"),
                """{"${'$'}schema":"https://opencode.ai/config.json","mcp":{"other":{"type":"remote","url":"http://127.0.0.1:1111/sse"}}}""",
            )
            java.nio.file.Files.writeString(
                root.resolve("config.json"),
                """{"mcp":{"legacy":{"type":"remote","url":"http://localhost:2222/mcp"}}}""",
            )
            // The sandbox overlay merges all three files; later files win.
            val merged =
                SbxOpencodeConfigOverlay.buildContent(
                    shareHostConfig = true,
                    ideaMcpPort = null,
                    hostConfigJson =
                        SbxOpencodeConfigOverlay.readHostConfig(
                            jsonPath = root.resolve("opencode.json"),
                            jsoncPath = jsonc,
                            legacyPath = root.resolve("config.json"),
                        ),
                )
            assertTrue(merged!!.contains("host.docker.internal:9999"))
            assertTrue(merged.contains("host.docker.internal:2222"))
            assertFalse(merged.contains(":1111"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun setupCanDetectAnIncompleteGlobalConfigWithoutChangingTheSandboxOverlay() {
        val root = java.nio.file.Files.createTempDirectory("opencode-overlay-partial")
        try {
            val valid =
                """{"mcp":{"idea":{"type":"remote","url":"http://localhost:1234/stream"}}}"""
            val json = java.nio.file.Files.writeString(root.resolve("opencode.json"), valid)
            val jsonc =
                java.nio.file.Files.writeString(root.resolve("opencode.jsonc"), """{"mcp":""")
            val missing = root.resolve("missing")
            val merged = SbxOpencodeConfigOverlay.readHostConfig(json, jsonc, missing)
            assertEquals(valid, merged)
            val files = SbxOpencodeConfigOverlay.readHostConfigFiles(missing, json, jsonc)
            assertEquals(listOf(valid, """{"mcp":"""), files)
            val status =
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.ENABLED,
                    "running",
                    streamUrl = "http://localhost:1234/stream",
                )
            assertEquals(
                OpenCodeHostMcpEntryState.INVALID,
                OpenCodeHostMcpSetup.evaluate(status, files).entry,
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun fileBasedConfigIsNotReplayedAsInlineOverrides() {
        val overlay =
            SbxOpencodeConfigOverlay.buildContent(
                shareHostConfig = true,
                ideaMcpPort = null,
                hostConfigJson =
                    """{
                "model": "openai/model",
                "plugin": ["./plugin.ts"],
                "instructions": ["./instructions.md"],
                "mcp": { "local": { "type": "local", "command": ["./server"] } }
            }""",
            )
        assertNull(overlay)
    }

    @Test
    fun providerSettingsDoNotGenerateAnOverlay() {
        val overlay =
            SbxOpencodeConfigOverlay.buildContent(
                shareHostConfig = true,
                ideaMcpPort = null,
                hostConfigJson =
                    """{"providers":{"xai":{"settings":{"transport":"websocket"},"models":{"future-model":{}}}}}""",
            )
        assertNull(overlay)
    }
}
