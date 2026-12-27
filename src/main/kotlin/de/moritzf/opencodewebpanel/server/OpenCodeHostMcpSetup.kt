package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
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
            server.transportFor(cli) == null ->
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
        fun documents(root: Path) =
            SbxOpencodeConfigOverlay.readHostConfigFiles(
                root.resolve("opencode.json"),
                root.resolve("opencode.jsonc"),
            )
        // OPENCODE_CONFIG_DIR replaces XDG on 2.x. On 1.x it adds a final layer after
        // config.json and the usual XDG documents; it never supplies its own config.json.
        val legacy = SbxOpencodeConfigOverlay.readHostConfigFiles(xdg.resolve("config.json"))
        val prefix = if (global == xdg) legacy else legacy + documents(xdg)
        return evaluate(server, documents(global), prefix)
    }

    fun evaluate(
        server: IntellijMcpServerStartupStatus,
        files: List<String?>,
        legacyFiles: List<String?> = emptyList(),
    ): OpenCodeHostMcpSetupStatus {
        val endpoint = server.streamUrl ?: server.sseUrl
        val expected = endpoint?.let(::parseEndpoint)
        if (server.state != IntellijMcpServerStartupState.ENABLED || expected == null) {
            return OpenCodeHostMcpSetupStatus(server, OpenCodeHostMcpEntryState.MISSING, null)
        }
        val current = sections(files)
        // Only 1.x reads config.json. Never retain configuration, headers or URLs in settings.
        val legacy = current?.let { sections(legacyFiles)?.plus(it) }
        return OpenCodeHostMcpSetupStatus(
            server,
            match(current, expected, Layout.V2),
            endpoint,
            match(legacy, expected, Layout.V1),
            match(legacy, expected, Layout.V1_COMPAT),
        )
    }

    private fun sections(files: List<String?>): List<JsonObject>? = buildList {
        for (text in files) {
            val root =
                parseJsonObject(SbxOpencodeConfigOverlay.stripJsonc(text ?: return null))
                    ?: return null
            if (!root.has("mcp")) continue
            add(root.objectMember("mcp") ?: return null)
        }
    }

    private enum class Layout {
        V1,
        V1_COMPAT,
        V2,
    }

    private data class Entry(val endpoint: OpenCodeMcpEndpoint?, val enabled: Boolean)

    private fun match(
        sections: List<JsonObject>?,
        expected: OpenCodeMcpEndpoint,
        layout: Layout,
    ): OpenCodeHostMcpEntryState {
        val invalid = OpenCodeHostMcpEntryState.INVALID
        val servers = mutableMapOf<String, Entry>()
        val v2 = layout == Layout.V2
        for (mcp in sections ?: return invalid) {
            var nested: JsonObject? = null
            for (name in mcp.keySet()) {
                val entry = mcp.objectMember(name)
                val enabled = entry?.booleanMember("enabled")
                if (enabled != null && !entry.has("type")) {
                    // 1.x merges enabled-only overrides. 2.x omits them during migration.
                    if (!v2)
                        servers[name] =
                            servers[name]?.copy(enabled = enabled) ?: Entry(null, enabled)
                    continue
                }
                // A legacy server can itself be named "servers" or "timeout".
                if (entry?.stringMember("type") == null) {
                    if (name == "servers") {
                        nested = entry ?: return invalid
                        if (layout == Layout.V1) return OpenCodeHostMcpEntryState.V2_CONFIG
                        continue
                    }
                    if (name == "timeout" && (entry != null || mcp.longMember(name) != null)) {
                        if (!v2 && (layout == Layout.V1 || entry == null))
                            return OpenCodeHostMcpEntryState.V2_CONFIG
                        continue
                    }
                }
                servers[name] =
                    parseEntry(entry ?: return invalid, layout, nested = false, servers[name])
                        ?: return invalid
            }
            // 1.x prefers a flat name in the same file. 2.x prefers the nested name.
            for ((name, value) in nested?.entrySet().orEmpty()) {
                if (!v2 && mcp.has(name) && name != "servers" && name != "timeout") continue
                if (!value.isJsonObject) return invalid
                servers[name] =
                    parseEntry(value.asJsonObject, layout, nested = true, servers[name])
                        ?: return invalid
            }
        }
        var state = OpenCodeHostMcpEntryState.MISSING
        for (entry in servers.values) {
            val configured = entry.endpoint ?: continue
            if (configured == expected) {
                if (entry.enabled) return OpenCodeHostMcpEntryState.CURRENT
                state = OpenCodeHostMcpEntryState.DISABLED
            } else if (state == OpenCodeHostMcpEntryState.MISSING) {
                state = OpenCodeHostMcpEntryState.STALE
            }
        }
        return state
    }

    private fun parseEntry(
        entry: JsonObject,
        layout: Layout,
        nested: Boolean,
        previous: Entry?,
    ): Entry? {
        // A flag in the wrong schema can be silently ignored. Never show a green match for it.
        if (layout != Layout.V1_COMPAT && entry.has(if (nested) "enabled" else "disabled"))
            return null
        for (flag in listOf("enabled", "disabled")) {
            if (entry.has(flag) && entry.booleanMember(flag) == null) return null
        }
        val enabled =
            entry.booleanMember("enabled")
                ?: entry.booleanMember("disabled")?.not()
                ?: if (layout == Layout.V2 || nested) true else previous?.enabled ?: true
        return when (entry.stringMember("type")) {
            "local" ->
                if (entry.get("command")?.isJsonArray == true && !entry.has("url"))
                    Entry(null, enabled)
                else null
            "remote" -> {
                val url = entry.stringMember("url")?.takeIf { it.isNotBlank() } ?: return null
                Entry(parseEndpoint(url), enabled)
            }
            else -> null
        }
    }

    fun parseEndpoint(raw: String): OpenCodeMcpEndpoint? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (
            uri.host?.lowercase() !in LOOPBACK ||
                uri.rawUserInfo != null ||
                uri.rawQuery != null ||
                uri.rawFragment != null ||
                uri.rawPath.startsWith("//")
        )
            return null
        val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
        if (port !in 1..65535) return null
        return OpenCodeMcpEndpoint(scheme, port, uri.rawPath.removeSuffix("/"))
    }

    private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1", "[::1]")
}
