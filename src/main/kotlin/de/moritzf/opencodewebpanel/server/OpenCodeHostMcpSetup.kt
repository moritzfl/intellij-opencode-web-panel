package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.server.OpenCodeMcpConfig.Layout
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
    private val legacyEntry: OpenCodeHostMcpEntryState = entry,
    private val compatibleEntry: OpenCodeHostMcpEntryState = legacyEntry,
) {
    /** The executable and config probes can complete in either order. Never offer SSE to 2.x. */
    fun forHostVersion(version: String?): OpenCodeHostMcpSetupStatus {
        if (endpoint == null) return this
        val parsed = OpenCodeServerProtocol.parseOpenCodeVersion(version)
        val legacy =
            parsed?.major == 1 && !OpenCodeServerProtocol.isOpenCodeVersionUnsupported(version)
        val cli = if (legacy) SbxOpenCodeVersion.V1 else SbxOpenCodeVersion.V2
        return when {
            server.endpointFor(cli) == null ->
                copy(entry = OpenCodeHostMcpEntryState.SSE_ONLY, endpoint = null)
            // 1.18.24 introduced ConfigV2Compat.lower before the 1.x config merge.
            legacy && parsed >= v2Compatibility -> copy(entry = compatibleEntry)
            legacy -> copy(entry = legacyEntry)
            else -> this
        }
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
        val expected =
            OpenCodeMcpEndpoint(endpoint.scheme.lowercase(), endpoint.port, endpoint.rawPath)
        val current = OpenCodeMcpConfig.sections(files)
        // Only 1.x reads config.json. Never retain configuration, headers or URLs in settings.
        val legacy = current?.let { OpenCodeMcpConfig.sections(legacyFiles)?.plus(it) }
        return OpenCodeHostMcpSetupStatus(
            server,
            match(current, expected, Layout.V2),
            endpoint.toString(),
            match(legacy, expected, Layout.V1),
            match(legacy, expected, Layout.V1_COMPAT),
        )
    }

    private fun match(
        sections: List<JsonObject>?,
        expected: OpenCodeMcpEndpoint,
        layout: Layout,
    ): OpenCodeHostMcpEntryState {
        val servers =
            when (val result = OpenCodeMcpConfig.resolve(sections, layout)) {
                OpenCodeMcpConfig.Invalid -> return OpenCodeHostMcpEntryState.INVALID
                OpenCodeMcpConfig.RequiresV2 -> return OpenCodeHostMcpEntryState.V2_CONFIG
                is OpenCodeMcpConfig.Servers -> result.entries
            }
        var state = OpenCodeHostMcpEntryState.MISSING
        for (entry in servers.values) {
            if (entry.source.stringMember("type") != "remote") continue
            val configured = entry.source.stringMember("url")?.let(::parseEndpoint) ?: continue
            if (configured == expected) {
                if (entry.enabled) return OpenCodeHostMcpEntryState.CURRENT
                state = OpenCodeHostMcpEntryState.DISABLED
            } else if (state == OpenCodeHostMcpEntryState.MISSING) {
                state = OpenCodeHostMcpEntryState.STALE
            }
        }
        return state
    }

    fun parseEndpoint(raw: String): OpenCodeMcpEndpoint? {
        val uri = OpenCodeServerProtocol.loopbackHttpUri(raw) ?: return null
        val scheme = uri.scheme.lowercase()
        val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
        return OpenCodeMcpEndpoint(scheme, port, uri.rawPath.removeSuffix("/"))
    }
}
