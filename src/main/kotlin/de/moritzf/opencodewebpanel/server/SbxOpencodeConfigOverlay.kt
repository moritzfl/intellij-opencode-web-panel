package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal object SbxOpencodeConfigOverlay {
    const val XDG_CONFIG_HOME_ENV = "XDG_CONFIG_HOME"

    fun hostConfigDir(): Path {
        val base =
            System.getenv(XDG_CONFIG_HOME_ENV)?.takeIf { it.isNotBlank() }
                ?: Path.of(System.getProperty("user.home"), ".config").toString()
        return Path.of(base, "opencode").toAbsolutePath().normalize()
    }

    fun hostConfigShareMount(host: Path): SbxExtraMount? {
        if (!Files.isDirectory(host)) return null
        val hostStr = host.toAbsolutePath().normalize().toString()
        // Keep XDG's guest path even when a host symlink requires a different bind source.
        return SbxExtraMount(hostStr, hostStr, readOnly = true)
    }

    fun withHostConfigShare(
        mounts: List<SbxExtraMount>,
        shared: SbxExtraMount?,
    ): List<SbxExtraMount> {
        if (shared == null) return mounts
        val others = mounts.filterNot {
            Path.of(it.hostPath) == Path.of(shared.hostPath) && it.hostPath == it.sandboxPath
        }
        return others + shared
    }

    /** One verified bind supplies both the guest XDG path and the loopback overrides. */
    fun environment(
        shared: Path?,
        ideaMcp: URI?,
        idePort: Int?,
        version: SbxOpenCodeVersion,
        mountedSource: Path? = shared,
        warn: (String) -> Unit = {},
    ): Map<String, String> = buildMap {
        val mcp = JsonObject()
        fun JsonObject.servers(nested: Boolean): JsonObject {
            if (!nested) return this
            return objectMember("servers") ?: JsonObject().also { add("servers", it) }
        }

        var nativeIdea = false
        if (shared != null) {
            put(XDG_CONFIG_HOME_ENV, SbxCli.guestBindPath(shared.parent.toString()))
            // Read only the pinned source. Keep guest file substitutions relative to XDG.
            val config = sharedServers(checkNotNull(mountedSource), version)
            if (config == null) {
                warn(
                    "Cannot verify shared MCP entries. Check the OpenCode config files (up to 4 MiB each). Loopback URLs were left unchanged.",
                )
            } else {
                nativeIdea = config.hasNested
                for ((name, entry) in config.entries) {
                    // Sharing a config does not opt in to IDE tools, including under an alias.
                    if (name.equals("idea", ignoreCase = true)) continue
                    if (entry.source.stringMember("type") != "remote") continue
                    val url = entry.source.stringMember("url") ?: continue
                    val rewritten = rewriteLoopbackUrl(url, idePort) ?: continue
                    // A legacy server named "servers" cannot also be a native container.
                    if (config.hasNested && !entry.nested && name == "servers") continue
                    val server = entry.source.deepCopy()
                    server.addProperty("url", rewritten)
                    // Docker's 1.x kit lowers nested servers before merging enabled-only overrides.
                    if (version == SbxOpenCodeVersion.V1) {
                        if (server.has("enabled") || (!entry.nested && !server.has("disabled")))
                            server.addProperty("enabled", entry.enabled)
                        else server.addProperty("disabled", !entry.enabled)
                    }
                    mcp.servers(entry.nested).add(name, server)
                }
            }
        }
        if (mcp.size() == 0 && ideaMcp == null) return@buildMap
        fun document(entries: JsonObject): String {
            if (ideaMcp != null)
                entries.servers(nativeIdea).add("idea", ideaMcpObject(ideaMcp, nativeIdea))
            return JsonObject()
                .apply {
                    // 1.x tries to write a missing schema back to each config file.
                    if (version == SbxOpenCodeVersion.V1)
                        addProperty("\$schema", "https://opencode.ai/config.json")
                    add("mcp", entries)
                }
                .toString()
        }
        val content = document(mcp)
        val overlay = if (shared == null) content else sharedOverlay(content, shared)
        if (overlay != null) {
            put(SbxCli.CONFIG_OVERLAY_ENV, overlay)
        } else {
            warn(
                "Shared MCP settings exceed the sandbox environment limit. Loopback URLs were left unchanged.",
            )
            if (ideaMcp != null) put(SbxCli.CONFIG_OVERLAY_ENV, document(JsonObject()))
        }
    }

    // Both CLIs expand {file:...} in the raw JSON relative to the document's parent. Keep
    // relative references anchored at the guest bind. Only OpenCode in the guest reads the file.
    private val relativeFile = Regex("""\{file:(?!/|~/)""")

    private fun sharedOverlay(content: String, shared: Path): String? {
        // Linux execve limits each NAME=value\0 string to 32 pages (128 KiB with 4 KiB pages).
        val limit = 128 * 1024 - SbxCli.CONFIG_OVERLAY_ENV.length - 2
        if (content.length > limit) return null
        val available = limit - content.toByteArray().size
        if (available < 0) return null
        if ("{file:" !in content) return content
        val directory =
            JsonPrimitive(SbxCli.guestBindPath(shared.toString()))
                .toString()
                .removeSurrounding("\"")
        // Check before expanding a long path once for every reference in the document.
        if (relativeFile.findAll(content).count() > available / (directory.toByteArray().size + 1))
            return null
        return relativeFile.replace(content) { "{file:$directory/" }
    }

    private fun sharedServers(root: Path, version: SbxOpenCodeVersion): OpenCodeMcpConfig.Servers? {
        val legacy = version == SbxOpenCodeVersion.V1
        val prefix =
            if (legacy) OpenCodeMcpConfig.legacyDocument(root, shared = true) else emptyList()
        val files = prefix + OpenCodeMcpConfig.documents(root, shared = true)
        val layout = if (legacy) OpenCodeMcpConfig.Layout.V1_COMPAT else OpenCodeMcpConfig.Layout.V2
        return OpenCodeMcpConfig.resolve(OpenCodeMcpConfig.sections(files), layout)
            as? OpenCodeMcpConfig.Servers
    }

    fun rewriteLoopbackUrl(url: String, idePort: Int? = null): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https" && scheme != "ws" && scheme != "wss") return null
        val host = uri.host?.lowercase()?.removeSurrounding("[", "]") ?: return null
        if (host != "127.0.0.1" && host != "localhost" && host != "::1") return null
        val defaultPort = if (scheme == "https" || scheme == "wss") 443 else 80
        if (uri.port != -1 && uri.port !in 1..65535) return null
        if (idePort == (if (uri.port == -1) defaultPort else uri.port)) return null
        val userInfo = uri.rawUserInfo?.let { "$it@" }.orEmpty()
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
        return "$scheme://${userInfo}host.docker.internal$port$path$query$fragment"
    }

    private fun ideaMcpObject(endpoint: URI, nativeV2: Boolean): JsonObject {
        return JsonObject().apply {
            addProperty("type", "remote")
            addProperty(
                "url",
                "${endpoint.scheme}://host.docker.internal:${endpoint.port}${endpoint.rawPath}",
            )
            if (nativeV2) addProperty("disabled", false) else addProperty("enabled", true)
        }
    }
}
