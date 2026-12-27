package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.ApplicationRule
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartup
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerWaitResult
import de.moritzf.opencodewebpanel.server.IntellijMcpTestRuntime
import de.moritzf.opencodewebpanel.server.IntellijMcpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetup
import de.moritzf.opencodewebpanel.server.SbxOpenCodeVersion
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Test

/** Real MCP client handshakes against the isolated IDE runtime, never a user's running IDE. */
class IntellijMcpTransportLiveTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
        private const val MCP_PLUGIN_ID = "com.intellij.mcpServer"
        private const val SETTINGS_CLASS = "com.intellij.mcpserver.settings.McpServerSettings"
        private const val SERVICE_CLASS = "com.intellij.mcpserver.impl.McpServerService"
        private const val MAX_RESPONSE_CHARS = 65_536
    }

    @Test
    fun streamableHttpInitializeAndToolsList() = withMcpServer { status ->
        val url = status.streamUrl
        assumeTrue("Streamable HTTP is unavailable on this IDE", url != null)
        assertEquals(
            IntellijMcpTransport.STREAMABLE_HTTP,
            status.transportFor(SbxOpenCodeVersion.V2),
        )
        val setup =
            OpenCodeHostMcpSetup.evaluate(
                status,
                listOf("""{"mcp":{"servers":{"idea":{"type":"remote","url":"$url"}}}}"""),
            )
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, setup.forHostVersion("2.6.7").entry)
        assertEquals(url, setup.forHostVersion("1.18.0").endpoint)
        verifyStreamableHttp(url!!)
    }

    @Test
    fun legacySseInitializeAndToolsList() = withMcpServer { status ->
        assumeTrue("Legacy SSE is unavailable on this IDE", status.streamUrl == null)
        val url = status.sseUrl
        assumeTrue("SSE endpoint is unavailable on this IDE", url != null)
        assertEquals(IntellijMcpTransport.SSE, status.transportFor(SbxOpenCodeVersion.V1))
        assertEquals(null, status.transportFor(SbxOpenCodeVersion.V2))
        val setup =
            OpenCodeHostMcpSetup.evaluate(
                status,
                listOf("""{"mcp":{"idea":{"type":"remote","url":"$url"}}}"""),
            )
        assertEquals(OpenCodeHostMcpEntryState.CURRENT, setup.forHostVersion("1.18.0").entry)
        assertEquals(null, setup.forHostVersion("2.6.7").endpoint)
        verifyLegacySse(url!!)
    }

    @Test
    fun restorePreservesEnabledButNotRunning() =
        withMcpServer(
            initialEnabled = true,
            initialRunning = false,
            afterRestore = { runtime ->
                assertTrue(
                    runtime.state.javaClass.getMethod("getEnableMcpServer").invoke(runtime.state) ==
                        true,
                )
                assertFalse(
                    runtime.service.javaClass.getMethod("isRunning").invoke(runtime.service) ==
                        true,
                )
            },
            afterEntryRestore = { runtime ->
                assertEquals(
                    runtime.previousEnabled,
                    runtime.state.javaClass.getMethod("getEnableMcpServer").invoke(runtime.state),
                )
                assertEquals(
                    runtime.wasRunning,
                    runtime.service.javaClass.getMethod("isRunning").invoke(runtime.service),
                )
            },
        ) {
            // Restoration is the behavior under test; transport handshakes run in the other tests.
        }

    private fun verifyStreamableHttp(url: String) {
        val initialize = initializeBody("2025-06-18")
        val (response, message) = post(url, initialize, "2025-06-18", null, 1)
        val result = message.result()
        val protocolVersion = result.get("protocolVersion").asString
        assertTrue(result.getAsJsonObject("serverInfo").get("name").asString.isNotBlank())
        assertTrue(result.getAsJsonObject("capabilities").has("tools"))
        val sessionID = response.sessionID

        post(
            url,
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            protocolVersion,
            sessionID,
        )
        val (_, toolsMessage) =
            post(
                url,
                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                protocolVersion,
                sessionID,
                2,
            )
        assertTrue(toolsMessage.result().getAsJsonArray("tools").size() > 0)
    }

    private fun verifyLegacySse(url: String) {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "text/event-stream")
            val reader = connection.inputStream.bufferedReader()
            val endpoint = readEndpoint(reader, url)
            val protocolVersion = "2024-11-05"
            post(endpoint, initializeBody(protocolVersion), protocolVersion, null)
            val initialized = readJsonRpc(reader, 1).result()
            val negotiatedVersion =
                initialized.get("protocolVersion")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: protocolVersion
            assertTrue(initialized.getAsJsonObject("serverInfo").get("name").asString.isNotBlank())

            post(
                endpoint,
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                negotiatedVersion,
                null,
            )
            post(
                endpoint,
                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                negotiatedVersion,
                null,
            )
            val tools = readJsonRpc(reader, 2).result()
            assertTrue(tools.getAsJsonArray("tools").size() > 0)
        } finally {
            connection.disconnect()
        }
    }

    private fun initializeBody(protocolVersion: String) =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$protocolVersion","capabilities":{},"clientInfo":{"name":"ocwp-live-test","version":"1.0"}}}"""

    private data class PostResponse(val status: Int, val sessionID: String?)

    private fun post(
        url: String,
        body: String,
        protocolVersion: String,
        sessionID: String?,
        readID: Int? = null,
    ): Pair<PostResponse, JsonObject> {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            val bytes = body.toByteArray()
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json, text/event-stream")
            connection.setRequestProperty("MCP-Protocol-Version", protocolVersion)
            if (sessionID != null) connection.setRequestProperty("mcp-session-id", sessionID)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            assertTrue("MCP POST returned HTTP $status", status in 200..299)
            val response = PostResponse(status, connection.header("mcp-session-id"))
            if (readID == null) return response to JsonObject()
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            return response to readJsonRpc(stream.bufferedReader(), readID)
        } finally {
            connection.disconnect()
        }
    }

    private fun HttpURLConnection.header(name: String): String? =
        headerFields.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()

    private fun readEndpoint(reader: BufferedReader, sseUrl: String): String {
        val text = StringBuilder()
        while (text.length < MAX_RESPONSE_CHARS) {
            val line = reader.readLine() ?: break
            text.append(line).append('\n')
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.startsWith("{")) continue
            return URI(sseUrl).resolve(data).toString()
        }
        throw AssertionError("MCP SSE endpoint was not published")
    }

    private fun readJsonRpc(reader: BufferedReader, id: Int): JsonObject {
        val text = StringBuilder()
        while (text.length < MAX_RESPONSE_CHARS) {
            val line = reader.readLine() ?: break
            text.append(line).append('\n')
            val message = jsonRpcMessages(text.toString()).firstOrNull { it.id() == id }
            if (message != null) {
                assertFalse("MCP returned an error: $message", message.has("error"))
                return message
            }
        }
        throw AssertionError("MCP response id=$id was not received: $text")
    }

    private fun jsonRpcMessages(text: String): List<JsonObject> {
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            try {
                return listOf(JsonParser.parseString(trimmed).asJsonObject)
            } catch (_: Exception) {
                // A direct JSON response may be incomplete until EOF; SSE data lines are parsed
                // below.
            }
        }
        return trimmed
            .lineSequence()
            .mapNotNull { line ->
                val data = line.trim().removePrefix("data:").trim()
                if (!data.startsWith("{")) return@mapNotNull null
                try {
                    JsonParser.parseString(data).asJsonObject
                } catch (_: Exception) {
                    null
                }
            }
            .toList()
    }

    private fun JsonObject.id(): Int? = get("id")?.takeIf { it.isJsonPrimitive }?.asInt

    private fun JsonObject.result(): JsonObject {
        val result = getAsJsonObject("result")
        assertNotNull("MCP result is missing: $this", result)
        return result!!
    }

    internal fun withMcpServer(
        initialEnabled: Boolean? = null,
        initialRunning: Boolean? = null,
        afterRestore: (IntellijMcpTestRuntime) -> Unit = {},
        afterEntryRestore: (IntellijMcpTestRuntime) -> Unit = {},
        test: (de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus) -> Unit,
    ) {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val loader = mcpClassLoader()
        val settingsClass = Class.forName(SETTINGS_CLASS, true, loader)
        val settings = settingsClass.getMethod("getInstance").invoke(null)
        val state =
            runCatching { settingsClass.getMethod("getState").invoke(settings) }.getOrNull()
                ?: settings
        val serviceClass = Class.forName(SERVICE_CLASS, true, loader)
        val companion = serviceClass.getField("Companion").get(null)
        val service = companion.javaClass.getMethod("getInstance").invoke(companion)
        val entryEnabled = state.javaClass.getMethod("getEnableMcpServer").invoke(state) as Boolean
        val entryRunning = service.javaClass.getMethod("isRunning").invoke(service) as Boolean
        val entryRuntime = IntellijMcpTestRuntime(state, service, entryEnabled, entryRunning)
        try {
            ApplicationManager.getApplication().invokeAndWait {
                if (
                    initialRunning != null &&
                        service.javaClass.getMethod("isRunning").invoke(service) != initialRunning
                ) {
                    invokeServiceOffEdt(service, if (initialRunning) "start" else "stop")
                }
                if (initialEnabled != null) {
                    state.javaClass
                        .getMethod("setEnableMcpServer", Boolean::class.java)
                        .invoke(state, initialEnabled)
                }
            }
            val previousEnabled =
                state.javaClass.getMethod("getEnableMcpServer").invoke(state) as Boolean
            val wasRunning = service.javaClass.getMethod("isRunning").invoke(service) as Boolean
            if (initialEnabled != null) check(previousEnabled == initialEnabled)
            if (initialRunning != null) check(wasRunning == initialRunning)
            val arrangedRuntime =
                IntellijMcpTestRuntime(state, service, previousEnabled, wasRunning)
            try {
                ApplicationManager.getApplication().invokeAndWait {
                    state.javaClass
                        .getMethod("setEnableMcpServer", Boolean::class.java)
                        .invoke(state, true)
                    if (service.javaClass.getMethod("isRunning").invoke(service) == false) {
                        invokeServiceOffEdt(service, "start")
                    }
                }
                val ready =
                    IntellijMcpServerStartup.waitUntilReady(
                        stillWaiting = {
                            IntellijMcpServerStartup.currentStatus().state !=
                                IntellijMcpServerStartupState.ENABLED
                        },
                        timeoutMillis = 15_000,
                    )
                assertEquals(IntellijMcpServerWaitResult.READY, ready)
                val status = IntellijMcpServerStartup.currentStatus()
                assertTrue(
                    "MCP is running but exposes no SSE or Streamable HTTP endpoint",
                    status.sseUrl != null || status.streamUrl != null,
                )
                test(status)
            } finally {
                arrangedRuntime.restore()
                afterRestore(arrangedRuntime)
            }
        } finally {
            entryRuntime.restore()
            afterEntryRestore(entryRuntime)
        }
    }

    private fun invokeServiceOffEdt(service: Any, method: String) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            app.executeOnPooledThread { service.javaClass.getMethod(method).invoke(service) }.get()
        } else {
            service.javaClass.getMethod(method).invoke(service)
        }
    }

    private fun mcpClassLoader(): ClassLoader {
        val manager = Class.forName("com.intellij.ide.plugins.PluginManager")
        val plugins = manager.getMethod("getLoadedPlugins").invoke(null) as Iterable<*>
        return plugins.firstNotNullOf { descriptor ->
            val current = descriptor ?: return@firstNotNullOf null
            if (
                current.javaClass.getMethod("getPluginId").invoke(current).toString() !=
                    MCP_PLUGIN_ID
            ) {
                null
            } else {
                current.javaClass.getMethod("getPluginClassLoader").invoke(current) as ClassLoader
            }
        }
    }
}
