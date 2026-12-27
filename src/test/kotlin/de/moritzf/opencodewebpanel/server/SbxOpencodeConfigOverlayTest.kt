package de.moritzf.opencodewebpanel.server

import java.net.URI
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SbxOpencodeConfigOverlayTest {
    @get:Rule val temp = TemporaryFolder()
    private val sse = URI("http://127.0.0.1:64342/sse")
    private val stream = URI("http://[::1]:64342/stream")

    private fun overlay(
        ideaMcp: URI?,
        hostConfigJson: String? = null,
        idePort: Int? = ideaMcp?.port,
    ): String? {
        val shared = hostConfigJson?.let {
            temp.newFolder().toPath().also { path ->
                Files.writeString(path.resolve("opencode.jsonc"), it)
            }
        }
        return SbxOpencodeConfigOverlay.environment(
                shared,
                ideaMcp,
                idePort,
                SbxOpenCodeVersion.V2,
            )[SbxCli.CONFIG_OVERLAY_ENV]
    }

    @Test
    fun legacyOverlayUsesFlatMcpWithoutProviderOverrides() {
        val overlay =
            com.google.gson.JsonParser.parseString(
                    overlay(
                        ideaMcp = sse,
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
    }

    @Test
    fun overlayMergesIdeaMcpAndRewritesLoopbackUrls() {
        val overlay =
            overlay(
                ideaMcp = sse,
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
                    overlay(
                        ideaMcp = sse,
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
                    overlay(
                        ideaMcp = sse,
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
    fun sharingConfigDoesNotForwardTheIdeThroughAnAliasOrDuplicateItsConnection() {
        val entries =
            """
            "idea":{"type":"remote","url":"http://localhost:61333/stream"},
            "alias":{"type":"remote","url":"http://[::1]:64342/sse"},
            "other":{"type":"remote","url":"http://127.0.0.1:9999/mcp"}
            """
                .trimIndent()
        for (host in listOf("""{"mcp":{$entries}}""", """{"mcp":{"servers":{$entries}}}""")) {
            for (endpoint in listOf(null, stream)) {
                val overlay =
                    checkNotNull(
                        overlay(
                            endpoint,
                            host,
                            idePort = stream.port,
                        ),
                    )
                assertTrue(overlay.contains("host.docker.internal:9999/mcp"))
                assertFalse(overlay.contains("61333"))
                assertFalse(overlay.contains("alias"))
                assertEquals(
                    endpoint != null,
                    overlay.contains("host.docker.internal:64342/stream"),
                )
                assertEquals(endpoint != null, overlay.contains("\"idea\""))
            }
        }
    }

    @Test
    fun nativeMcpUsesStreamableHttpWhenSelected() {
        val overlay =
            com.google.gson.JsonParser.parseString(
                    overlay(
                        ideaMcp = stream,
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
                    overlay(ideaMcp = stream),
                )
                .asJsonObject
                .getAsJsonObject("mcp")
        assertFalse(overlay.has("servers"))
        val idea = overlay.getAsJsonObject("idea")
        assertEquals("remote", idea.get("type").asString)
        assertEquals("http://host.docker.internal:64342/stream", idea.get("url").asString)
        assertTrue(idea.get("enabled").asBoolean)
        assertFalse(idea.has("disabled"))
    }

    @Test
    fun withoutMcpNeedsNoOverlay() {
        assertNull(overlay(ideaMcp = null))
    }

    @Test
    fun hostConfigShareMountsTheConfigDirectory() {
        val extra = SbxExtraMount("/tmp/docs", "/home/agent/docs")
        assertEquals(
            listOf(extra),
            SbxOpencodeConfigOverlay.withHostConfigShare(listOf(extra), null),
        )
        val config = temp.root.toPath().toRealPath().resolve("opencode")
        assertNull(SbxOpencodeConfigOverlay.hostConfigShareMount(config))
        val shared = SbxOpencodeConfigOverlay.hostConfigShareMount(Files.createDirectory(config))!!
        assertEquals(config.toString(), shared.hostPath)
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
                null,
            ),
        )
        assertEquals(
            listOf(extra, shared),
            SbxOpencodeConfigOverlay.withHostConfigShare(
                listOf(extra, writableSamePath),
                shared,
            ),
        )
    }

    @Test
    fun sharedOverlayReadsTheMountedSourceAndRebasesFilesAtTheGuestPath() {
        val mounted = temp.newFolder("actual").toPath().toRealPath()
        val configured = temp.newFolder("xdg", "opencode").toPath().toRealPath()
        Files.writeString(
            mounted.resolve("opencode.json"),
            """{"mcp":{"local":{"type":"remote","url":"http://localhost:9001/mcp","headers":{"X-Test":"{file:header.txt}"}}}}""",
        )
        Files.writeString(
            configured.resolve("opencode.json"),
            """{"mcp":{"changed":{"type":"remote","url":"http://localhost:9002/mcp"}}}""",
        )
        val env =
            SbxOpencodeConfigOverlay.environment(
                configured,
                null,
                null,
                SbxOpenCodeVersion.V2,
                mountedSource = mounted,
            )
        val guest = SbxCli.guestBindPath(configured.toString())
        assertEquals(guest.substringBeforeLast('/'), env["XDG_CONFIG_HOME"])
        val overlay = env.getValue(SbxCli.CONFIG_OVERLAY_ENV)
        assertTrue(overlay.contains("host.docker.internal:9001/mcp"))
        assertTrue(overlay.contains("{file:$guest/header.txt}"))
        assertFalse(overlay.contains("9002"))
    }

    @Test
    fun sharedOverlayNeverFollowsConfigFilesOutsideTheMount() {
        val config = temp.newFolder("opencode").toPath()
        val outside =
            Files.writeString(
                temp.root.toPath().resolve("unshared.json"),
                """{"mcp":{"outside":{"type":"remote","url":"http://localhost:9222/mcp"}}}""",
            )
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(config.resolve("opencode.json"), outside) }
                .isSuccess,
        )
        val env = SbxOpencodeConfigOverlay.environment(config, null, null, SbxOpenCodeVersion.V2)
        assertNull(env[SbxCli.CONFIG_OVERLAY_ENV])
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
        val overlay = overlay(ideaMcp = null, hostConfigJson = jsonc)
        assertTrue(overlay!!.contains("https://host.docker.internal:9443/mcp"))
    }

    @Test
    fun rewriteLoopbackUrlKeepsHttps() {
        assertNull(SbxOpencodeConfigOverlay.rewriteLoopbackUrl("https://localhost/stream", 443))
        assertNull(SbxOpencodeConfigOverlay.rewriteLoopbackUrl("http://localhost/sse", 80))
        assertNull(SbxOpencodeConfigOverlay.rewriteLoopbackUrl("http://localhost:0/mcp"))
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
    fun oneXIncludesLegacyDocumentPrefersFlatNamesAndRespectsLaterToggles() {
        val root = temp.newFolder("opencode").toPath()
        fun remote(port: Int) = """{"type":"remote","url":"http://localhost:$port/mcp"}"""
        Files.writeString(
            root.resolve("config.json"),
            """{"mcp":{"legacy":${remote(1000)},"other":${remote(2000)}}}""",
        )
        Files.writeString(
            root.resolve("opencode.json"),
            """{"mcp":{"other":${remote(3000)},"servers":{"nested":${remote(4000)},"other":${remote(5000)}}}}""",
        )
        Files.writeString(
            root.resolve("opencode.jsonc"),
            """{"mcp":{"nested":{"enabled":false},"other":{"enabled":false}}}""",
        )
        val env = SbxOpencodeConfigOverlay.environment(root, null, null, SbxOpenCodeVersion.V1)
        val mcp =
            com.google.gson.JsonParser.parseString(env.getValue(SbxCli.CONFIG_OVERLAY_ENV))
                .asJsonObject
                .getAsJsonObject("mcp")
        assertEquals(
            "http://host.docker.internal:1000/mcp",
            mcp.getAsJsonObject("legacy").get("url").asString,
        )
        val other = mcp.getAsJsonObject("other")
        assertEquals("http://host.docker.internal:3000/mcp", other.get("url").asString)
        assertFalse(other.get("enabled").asBoolean)
        val nested = mcp.getAsJsonObject("servers").getAsJsonObject("nested")
        assertTrue(nested.get("disabled").asBoolean)
        assertEquals("http://host.docker.internal:4000/mcp", nested.get("url").asString)
    }

    @Test
    fun incompleteGlobalConfigCannotRestoreAnEarlierLayerInEitherSetupOrSandbox() {
        val root = temp.newFolder("opencode").toPath()
        val valid = """{"mcp":{"other":{"type":"remote","url":"http://localhost:1234/stream"}}}"""
        Files.writeString(root.resolve("opencode.json"), valid)
        Files.writeString(root.resolve("opencode.jsonc"), """{"mcp":""")
        val warnings = mutableListOf<String>()
        val env =
            SbxOpencodeConfigOverlay.environment(
                root,
                null,
                null,
                SbxOpenCodeVersion.V2,
                warn = warnings::add,
            )
        assertNull(env[SbxCli.CONFIG_OVERLAY_ENV])
        assertTrue(warnings.single().contains("MCP"))
        assertFalse(warnings.single().contains("1234"))
        val status =
            IntellijMcpServerStartupStatus.running(streamUrl = "http://localhost:1234/stream")
        assertEquals(
            OpenCodeHostMcpEntryState.INVALID,
            OpenCodeHostMcpSetup.load(status, root, root).entry,
        )
    }

    @Test
    fun oversizedConfigCannotRestoreEarlierMcpEntriesOrDropTheExplicitIdeEndpoint() {
        val root = temp.newFolder("opencode").toPath()
        val valid = """{"mcp":{"other":{"type":"remote","url":"http://localhost:1234/stream"}}}"""
        Files.writeString(root.resolve("opencode.json"), valid)
        val path = root.resolve("opencode.jsonc")
        val status =
            IntellijMcpServerStartupStatus.running(streamUrl = "http://localhost:1234/stream")
        val atLimit = "{}".padEnd(4 * 1024 * 1024)
        Files.writeString(path, atLimit)
        assertEquals(
            OpenCodeHostMcpEntryState.CURRENT,
            OpenCodeHostMcpSetup.load(status, root, root).entry,
        )
        Files.writeString(path, "$atLimit ")
        val setup = OpenCodeHostMcpSetup.load(status, root, root)
        for (version in SbxOpenCodeVersion.entries) {
            val cli = if (version == SbxOpenCodeVersion.V1) "1.18.31" else "2.6.7"
            assertEquals(OpenCodeHostMcpEntryState.INVALID, setup.forHostVersion(cli).entry)
            val warnings = mutableListOf<String>()
            val env =
                SbxOpencodeConfigOverlay.environment(
                    root,
                    stream,
                    stream.port,
                    version,
                    warn = warnings::add,
                )
            assertTrue(warnings.single().contains("MCP"))
            assertEquals(SbxCli.guestBindPath(root.parent.toString()), env["XDG_CONFIG_HOME"])
            val content = env.getValue(SbxCli.CONFIG_OVERLAY_ENV)
            assertTrue(content.contains("host.docker.internal:64342/stream"))
            assertFalse(content.contains("1234"))
        }
    }

    @Test
    fun loopbackOverridesMustFitTheGuestEnvironmentAfterUtf8EncodingAndFileRebasing() {
        val root = temp.newFolder("opencode").toPath()
        for (value in listOf("ü".repeat(65536), "{file:relative}".repeat(4096))) {
            Files.writeString(
                root.resolve("opencode.json"),
                """{"mcp":{"servers":{"other":{"type":"remote","url":"http://localhost:1234/mcp","headers":{"X-Test":"$value"}}}}}""",
            )
            for (endpoint in listOf(null, stream)) {
                val warnings = mutableListOf<String>()
                val env =
                    SbxOpencodeConfigOverlay.environment(
                        root,
                        endpoint,
                        stream.port,
                        SbxOpenCodeVersion.V2,
                        warn = warnings::add,
                    )
                val content = env[SbxCli.CONFIG_OVERLAY_ENV]
                assertTrue(content == null || content.toByteArray().size < 128 * 1024)
                assertTrue(warnings.single().contains("MCP"))
                assertFalse(warnings.single().contains("X-Test"))
                assertEquals(SbxCli.guestBindPath(root.parent.toString()), env["XDG_CONFIG_HOME"])
                if (endpoint == null) assertNull(content)
                else {
                    val mcp =
                        com.google.gson.JsonParser.parseString(content)
                            .asJsonObject
                            .getAsJsonObject("mcp")
                    assertEquals(setOf("idea"), mcp.getAsJsonObject("servers").keySet())
                }
            }
        }
    }

    @Test
    fun fileBasedConfigIsNotReplayedAsInlineOverrides() {
        val overlay =
            overlay(
                ideaMcp = null,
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
    fun relativeFileReferencesStayRelativeToTheSharedConfigWithoutReadingThemOnTheHost() {
        val config = temp.newFolder("config files", "opencode").toPath()
        val guest = SbxCli.guestBindPath(config.toString())
        Files.writeString(config.resolve("fixture.txt"), "not copied")
        Files.writeString(
            config.resolve("opencode.json"),
            """
            {"mcp":{"docs":{"type":"remote","url":"http://localhost:9000/mcp",
              "headers":{"One":"prefix {file:fixture.txt} {file:./nested/fixture.txt}",
                         "Two":"{file:~/home.txt} {file:/etc/other.txt} {env:OTHER}"}
            }}}
            """
                .trimIndent(),
        )
        for (version in SbxOpenCodeVersion.entries) {
            val env = SbxOpencodeConfigOverlay.environment(config, null, null, version)
            val overlay = env.getValue(SbxCli.CONFIG_OVERLAY_ENV)
            assertFalse(overlay.contains("not copied"))
            val headers =
                com.google.gson.JsonParser.parseString(overlay)
                    .asJsonObject
                    .getAsJsonObject("mcp")
                    .getAsJsonObject("docs")
                    .getAsJsonObject("headers")
            assertEquals(
                "prefix {file:$guest/fixture.txt} {file:$guest/./nested/fixture.txt}",
                headers.get("One").asString,
            )
            assertEquals(
                "{file:~/home.txt} {file:/etc/other.txt} {env:OTHER}",
                headers.get("Two").asString,
            )
        }
    }

    @Test
    fun reservedNamesCanBeOrdinaryServersAndLaterNonLoopbackDefinitionsStayInTheirFiles() {
        val config = temp.newFolder("opencode").toPath()
        val remote = """{"type":"remote","url":"http://localhost:9000/mcp"}"""
        Files.writeString(
            config.resolve("opencode.json"),
            """{"mcp":{"servers":$remote,"timeout":$remote,"external":$remote,"tool":$remote}}""",
        )
        Files.writeString(
            config.resolve("opencode.jsonc"),
            """{"mcp":{"external":{"type":"remote","url":"https://example.invalid/mcp"},"tool":{"type":"local","command":["example"]}}}""",
        )
        for (version in SbxOpenCodeVersion.entries) {
            val env = SbxOpencodeConfigOverlay.environment(config, null, null, version)
            val mcp =
                com.google.gson.JsonParser.parseString(env.getValue(SbxCli.CONFIG_OVERLAY_ENV))
                    .asJsonObject
                    .getAsJsonObject("mcp")
            assertEquals(setOf("servers", "timeout"), mcp.keySet())
            for (name in mcp.keySet()) {
                assertEquals(
                    "http://host.docker.internal:9000/mcp",
                    mcp.getAsJsonObject(name).get("url").asString,
                )
            }
        }
    }

    @Test
    fun twoXReplacesServersWithoutCopyingHeadersOrFlagsFromThePreviousAddress() {
        val config = temp.newFolder("opencode").toPath()
        Files.writeString(
            config.resolve("opencode.json"),
            """{"mcp":{"servers":{"docs":{"type":"remote","url":"https://example.org/mcp","disabled":true,"headers":{"X-Old":"old-value"},"oauth":false}}}}""",
        )
        Files.writeString(
            config.resolve("opencode.jsonc"),
            """{"mcp":{"servers":{"docs":{"type":"remote","url":"http://localhost:9000/mcp",},},}}""",
        )
        val env = SbxOpencodeConfigOverlay.environment(config, null, null, SbxOpenCodeVersion.V2)
        val docs =
            com.google.gson.JsonParser.parseString(env.getValue(SbxCli.CONFIG_OVERLAY_ENV))
                .asJsonObject
                .getAsJsonObject("mcp")
                .getAsJsonObject("servers")
                .getAsJsonObject("docs")
        assertEquals(setOf("type", "url"), docs.keySet())
        assertEquals("http://host.docker.internal:9000/mcp", docs.get("url").asString)
    }

    @Test
    fun twoXResolvesEachNameAcrossMixedLayoutsAndIgnoresLegacyConfigJson() {
        val config = temp.newFolder("opencode").toPath()
        fun remote(port: Int) = """{"type":"remote","url":"http://localhost:$port/mcp"}"""
        Files.writeString(config.resolve("config.json"), """{"mcp":{"ignored":${remote(1000)}}}""")
        Files.writeString(
            config.resolve("opencode.json"),
            """{"mcp":{"flat":${remote(2000)},"servers":{"overridden":${remote(3000)},"winner":${remote(4000)}},"winner":${remote(5000)}}}""",
        )
        Files.writeString(
            config.resolve("opencode.jsonc"),
            """{"mcp":{"overridden":${remote(6000)},"flat":{"enabled":false}}}""",
        )
        val env = SbxOpencodeConfigOverlay.environment(config, null, null, SbxOpenCodeVersion.V2)
        val mcp =
            com.google.gson.JsonParser.parseString(env.getValue(SbxCli.CONFIG_OVERLAY_ENV))
                .asJsonObject
                .getAsJsonObject("mcp")
        assertEquals(setOf("flat", "servers", "overridden"), mcp.keySet())
        assertEquals(
            "http://host.docker.internal:2000/mcp",
            mcp.getAsJsonObject("flat").get("url").asString,
        )
        assertFalse(mcp.getAsJsonObject("flat").has("enabled"))
        assertEquals(
            "http://host.docker.internal:6000/mcp",
            mcp.getAsJsonObject("overridden").get("url").asString,
        )
        val nested = mcp.getAsJsonObject("servers")
        assertEquals(setOf("winner"), nested.keySet())
        assertEquals(
            "http://host.docker.internal:4000/mcp",
            nested.getAsJsonObject("winner").get("url").asString,
        )
    }

    @Test
    fun malformedOrUnreviewableConfigNeverSuppliesAnInlineOverride() {
        val config = temp.newFolder("opencode").toPath()
        val json = config.resolve("opencode.json")
        for (invalid in
            listOf(
                """{mcp:{"other":{"type":"remote","url":"http://localhost:9000/mcp"}}}""",
                """{"mcp":{"other":{"url":"http://localhost:9000/mcp"}}}""",
                """{"mcp":{"other":{"type":"local","command":["server"],"url":"http://localhost:9000/mcp"}}}""",
                """{"mcp":{"servers":{"other":{"type":"remote","url":"http://localhost:9000/mcp","enabled":false}}}}""",
            )) {
            Files.writeString(json, invalid)
            val env =
                SbxOpencodeConfigOverlay.environment(
                    config,
                    stream,
                    stream.port,
                    SbxOpenCodeVersion.V2,
                )
            val content = env.getValue(SbxCli.CONFIG_OVERLAY_ENV)
            assertTrue(content.contains(":64342/stream"))
            assertFalse(invalid, content.contains("9000"))
        }
    }

    @Test
    fun providerSettingsDoNotGenerateAnOverlay() {
        val overlay =
            overlay(
                ideaMcp = null,
                hostConfigJson =
                    """{"providers":{"xai":{"settings":{"transport":"websocket"},"models":{"future-model":{}}}}}""",
            )
        assertNull(overlay)
    }
}
