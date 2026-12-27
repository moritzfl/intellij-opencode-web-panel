package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI

internal data class OpenCodeMcpEndpoint(val scheme: String, val port: Int, val path: String)

internal enum class OpenCodeHostMcpEntryState {
    CURRENT,
    STALE,
    MISSING,
}

internal data class OpenCodeHostMcpSetupStatus(
    val server: IntellijMcpServerStartupStatus,
    val entry: OpenCodeHostMcpEntryState,
    val endpoint: String?,
)

/**
 * Read-only host setup inspection. Only loopback URLs are returned; config contents are never
 * logged.
 */
internal object OpenCodeHostMcpSetup {
    fun load(): OpenCodeHostMcpSetupStatus =
        evaluate(
            IntellijMcpServerStartup.currentStatus(),
            SbxOpencodeConfigOverlay.readHostConfig(),
        )

    fun evaluate(
        server: IntellijMcpServerStartupStatus,
        configJson: String?,
    ): OpenCodeHostMcpSetupStatus {
        val endpoint = server.streamUrl ?: server.sseUrl
        if (server.state != IntellijMcpServerStartupState.ENABLED || endpoint == null) {
            return OpenCodeHostMcpSetupStatus(server, OpenCodeHostMcpEntryState.MISSING, null)
        }
        val expected = parseEndpoint(endpoint)
        val configured = parseLoopbackEndpoints(configJson)
        val entry =
            when {
                expected != null && configured.contains(expected) ->
                    OpenCodeHostMcpEntryState.CURRENT
                configured.isEmpty() -> OpenCodeHostMcpEntryState.MISSING
                else -> OpenCodeHostMcpEntryState.STALE
            }
        return OpenCodeHostMcpSetupStatus(server, entry, endpoint)
    }

    fun parseLoopbackEndpoints(configJson: String?): Set<OpenCodeMcpEndpoint> {
        if (configJson.isNullOrBlank()) return emptySet()
        val root =
            runCatching {
                JsonParser.parseString(SbxOpencodeConfigOverlay.stripJsonc(configJson)).asJsonObject
            }
                .getOrNull() ?: return emptySet()
        val mcp = root.getAsJsonObject("mcp") ?: return emptySet()
        val endpoints = mutableSetOf<OpenCodeMcpEndpoint>()
        for (container in listOfNotNull(mcp.getAsJsonObject("servers"), mcp)) {
            collectEndpoints(container, endpoints)
        }
        return endpoints
    }

    fun parseEndpoint(raw: String): OpenCodeMcpEndpoint? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!isLoopback(uri.host)) return null
        val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
        val path = uri.rawPath.orEmpty().trim('/').let { if (it.isEmpty()) "" else "/$it" }
        return OpenCodeMcpEndpoint(scheme, port, path)
    }

    private fun collectEndpoints(container: JsonObject, output: MutableSet<OpenCodeMcpEndpoint>) {
        for ((_, value) in container.entrySet()) {
            if (!value.isJsonObject) continue
            val url =
                value.asJsonObject.get("url")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            parseEndpoint(url)?.let(output::add)
        }
    }

    private fun isLoopback(host: String?): Boolean =
        host == "localhost" ||
            host == "::1" ||
            host == "[::1]" ||
            host == "127.0.0.1" ||
            host?.matches(Regex("^127(?:\\.\\d{1,3}){3}$")) == true
}
