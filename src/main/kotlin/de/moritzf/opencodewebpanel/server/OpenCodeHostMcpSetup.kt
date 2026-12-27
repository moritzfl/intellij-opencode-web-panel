package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.server.OpenCodeMcpConfig.Layout
import java.net.URI
import java.nio.file.Path

internal data class OpenCodeMcpEndpoint(val scheme: String, val port: Int, val path: String)

internal enum class OpenCodeHostMcpEntryState {
    CURRENT,
    DISABLED,
    STALE,
    MISSING,
    INVALID,
    SSE_ONLY,
    V2_CONFIG,
}

internal data class OpenCodeHostMcpSetupStatus(
    val server: IntellijMcpServerStartupStatus,
    val entry: OpenCodeHostMcpEntryState,
    val endpoint: String?,
    private val matches: Map<Layout, Match> = emptyMap(),
) {
    internal data class Match(val entry: OpenCodeHostMcpEntryState, val endpoint: String)

    /** The executable and config probes can complete in either order. Never offer SSE to 2.x. */
    fun forHostVersion(version: String?): OpenCodeHostMcpSetupStatus {
        if (server.endpoint == null) return this
        val parsed = OpenCodeServerProtocol.parseOpenCodeVersion(version)
        val legacy =
            parsed?.major == 1 && !OpenCodeServerProtocol.isOpenCodeVersionUnsupported(version)
        if (!legacy && server.endpointFor(SbxOpenCodeVersion.V2) == null) {
            return copy(entry = OpenCodeHostMcpEntryState.SSE_ONLY, endpoint = null)
        }
        val layout =
            when {
                !legacy -> Layout.V2
                // 1.18.24 introduced ConfigV2Compat.lower before the 1.x config merge.
                parsed >= v2Compatibility -> Layout.V1_COMPAT
                else -> Layout.V1
            }
        val match = matches[layout] ?: return this
        return copy(entry = match.entry, endpoint = match.endpoint)
    }

    private companion object {
        val v2Compatibility = requireNotNull(OpenCodeServerProtocol.parseOpenCodeVersion("1.18.24"))
    }
}

/**
 * Read-only host setup inspection. Only loopback URLs are returned; config contents are never
 * logged.
 */
internal object OpenCodeHostMcpSetup {
    fun load(): OpenCodeHostMcpSetupStatus {
        val server = IntellijMcpServerStartup.currentStatus()
        if (server.state != IntellijMcpServerStartupState.ENABLED)
            return evaluate(server, emptyList())
        return load(
            server,
            SbxOpencodeConfigOverlay.hostConfigDir(),
            OpenCodeHostPaths.globalConfigDir(),
        )
    }

    internal fun load(
        server: IntellijMcpServerStartupStatus,
        xdg: Path,
        global: Path,
    ): OpenCodeHostMcpSetupStatus {
        // OPENCODE_CONFIG_DIR replaces XDG on 2.x. On 1.x it adds a final layer after
        // config.json and the usual XDG documents; it never supplies its own config.json.
        val legacy = OpenCodeMcpConfig.legacyDocument(xdg)
        val prefix = if (global == xdg) legacy else legacy + OpenCodeMcpConfig.documents(xdg)
        return evaluate(server, OpenCodeMcpConfig.documents(global), prefix)
    }

    fun evaluate(
        server: IntellijMcpServerStartupStatus,
        files: List<String?>,
        legacyFiles: List<String?> = emptyList(),
    ): OpenCodeHostMcpSetupStatus {
        val endpoint = server.endpoint
        if (server.state != IntellijMcpServerStartupState.ENABLED || endpoint == null)
            return OpenCodeHostMcpSetupStatus(server, OpenCodeHostMcpEntryState.MISSING, null)
        val current = OpenCodeMcpConfig.sections(files)
        // Only 1.x reads config.json. Retain only the match and the IDE's own advertised URL.
        val legacy = current?.let { OpenCodeMcpConfig.sections(legacyFiles)?.plus(it) }
        val matches =
            Layout.entries.associateWith { layout ->
                if (layout == Layout.V2) match(current, layout, endpoint)
                else match(legacy, layout, endpoint, server.sseEndpoint)
            }
        val default = matches.getValue(Layout.V2)
        return OpenCodeHostMcpSetupStatus(server, default.entry, default.endpoint, matches)
    }

    private fun match(
        sections: List<JsonObject>?,
        layout: Layout,
        preferred: URI,
        sse: URI? = null,
    ): OpenCodeHostMcpSetupStatus.Match {
        fun result(entry: OpenCodeHostMcpEntryState, url: URI = preferred) =
            OpenCodeHostMcpSetupStatus.Match(entry, url.toString())

        val servers =
            when (val resolved = OpenCodeMcpConfig.resolve(sections, layout)) {
                OpenCodeMcpConfig.Invalid -> return result(OpenCodeHostMcpEntryState.INVALID)
                OpenCodeMcpConfig.RequiresV2 -> return result(OpenCodeHostMcpEntryState.V2_CONFIG)
                is OpenCodeMcpConfig.Servers -> resolved.entries
            }
        // Prefer an enabled entry, then /stream within the same state. Never infer an SSE
        // listener from a stream port or use a configured URL as the copy target.
        val candidates =
            listOfNotNull(preferred, sse).associateBy {
                OpenCodeMcpEndpoint(it.scheme.lowercase(), it.port, it.rawPath)
            }
        val matches = mutableMapOf<URI, Boolean>()
        var unmatched = OpenCodeHostMcpEntryState.MISSING
        for (entry in servers.values) {
            if (entry.source.stringMember("type") != "remote") continue
            val configured = entry.source.stringMember("url")?.let(::parseEndpoint) ?: continue
            unmatched = OpenCodeHostMcpEntryState.STALE
            val url = candidates[configured] ?: continue
            matches[url] = entry.enabled || matches[url] == true
        }
        candidates.values
            .firstOrNull { matches[it] == true }
            ?.let {
                return result(OpenCodeHostMcpEntryState.CURRENT, it)
            }
        candidates.values
            .firstOrNull { matches[it] == false }
            ?.let {
                return result(OpenCodeHostMcpEntryState.DISABLED, it)
            }
        return result(unmatched)
    }

    fun parseEndpoint(raw: String): OpenCodeMcpEndpoint? {
        val uri = OpenCodeServerProtocol.loopbackHttpUri(raw) ?: return null
        val scheme = uri.scheme.lowercase()
        val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
        return OpenCodeMcpEndpoint(scheme, port, uri.rawPath.removeSuffix("/"))
    }
}
