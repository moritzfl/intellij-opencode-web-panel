package de.moritzf.opencodewebpanel.server

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Global MCP documents in CLI order. Never log or cache definitions: they may contain credentials.
 */
internal object OpenCodeMcpConfig {
    private const val MAX_DOCUMENT_BYTES = 4 * 1024 * 1024

    enum class Layout {
        V1,
        V1_COMPAT,
        V2,
    }

    sealed interface Result

    data object Invalid : Result

    data object RequiresV2 : Result

    class Servers(val entries: Map<String, Entry>, val hasNested: Boolean) : Result

    class Entry(val source: JsonObject, val nested: Boolean, val enabled: Boolean)

    // Both CLIs accept comments and trailing commas, but reject unquoted keys and values.
    private val json = GsonBuilder().setStrictness(Strictness.STRICT).create()

    fun legacyDocument(root: Path, shared: Boolean = false): List<String?> = buildList {
        addDocument(root.resolve("config.json"), shared)
    }

    fun documents(root: Path, shared: Boolean = false): List<String?> = buildList {
        addDocument(root.resolve("opencode.json"), shared)
        addDocument(root.resolve("opencode.jsonc"), shared)
    }

    private fun MutableList<String?>.addDocument(path: Path, shared: Boolean) {
        // A symlink in the shared folder must never copy an unmounted target into guest env.
        val options = if (shared) arrayOf(NOFOLLOW_LINKS) else emptyArray()
        if (Files.notExists(path, *options)) return
        val text =
            if (Files.isRegularFile(path, *options)) {
                runCatching {
                    Files.newInputStream(path, *options)
                        .use { it.readNBytes(MAX_DOCUMENT_BYTES + 1) }
                        .takeIf { it.size <= MAX_DOCUMENT_BYTES }
                        ?.decodeToString(throwOnInvalidSequence = true)
                }
                    .getOrNull()
            } else null
        // An unreadable layer could override any earlier entry. Keep it distinguishable from
        // absence.
        if (text == null || text.isNotBlank()) add(text)
    }

    fun sections(files: List<String?>): List<JsonObject>? = buildList {
        for (text in files) {
            val cleaned = stripJsonc(text ?: return null)
            val root =
                runCatching { json.fromJson(cleaned, JsonObject::class.java) }.getOrNull()
                    ?: return null
            if (root.has("mcp")) add(root.objectMember("mcp") ?: return null)
        }
    }

    fun resolve(sections: List<JsonObject>?, layout: Layout): Result {
        val servers = mutableMapOf<String, Entry>()
        var hasNested = false
        val v2 = layout == Layout.V2
        for (mcp in sections ?: return Invalid) {
            var nested: JsonObject? = null
            for (name in mcp.keySet()) {
                val entry = mcp.objectMember(name)
                val enabled = entry?.booleanMember("enabled")
                if (enabled != null && !entry.has("type")) {
                    // 1.x merges enabled-only overrides. 2.x omits them during migration.
                    if (!v2) {
                        val previous = servers[name]
                        servers[name] =
                            Entry(previous?.source ?: entry, previous?.nested == true, enabled)
                    }
                    continue
                }
                // A legacy server can itself be named "servers" or "timeout".
                if (entry?.stringMember("type") == null) {
                    if (name == "servers") {
                        nested = entry ?: return Invalid
                        if (layout == Layout.V1) return RequiresV2
                        hasNested = true
                        continue
                    }
                    if (name == "timeout" && (entry != null || mcp.longMember(name) != null)) {
                        if (!v2 && (layout == Layout.V1 || entry == null)) return RequiresV2
                        continue
                    }
                }
                servers[name] =
                    parseEntry(entry ?: return Invalid, layout, nested = false, servers[name])
                        ?: return Invalid
            }
            // Same document: 1.x prefers a flat name; 2.x prefers the nested name. Across
            // documents 2.x replaces the whole server, including its headers and OAuth settings.
            for ((name, value) in nested?.entrySet().orEmpty()) {
                if (!v2 && mcp.has(name) && name != "servers" && name != "timeout") continue
                if (!value.isJsonObject) return Invalid
                servers[name] =
                    parseEntry(value.asJsonObject, layout, nested = true, servers[name])
                        ?: return Invalid
            }
        }
        return Servers(servers, hasNested)
    }

    private fun parseEntry(
        entry: JsonObject,
        layout: Layout,
        nested: Boolean,
        previous: Entry?,
    ): Entry? {
        // A flag in the wrong schema can be silently ignored.
        if (layout != Layout.V1_COMPAT && entry.has(if (nested) "enabled" else "disabled"))
            return null
        for (flag in listOf("enabled", "disabled")) {
            if (entry.has(flag) && entry.booleanMember(flag) == null) return null
        }
        when (entry.stringMember("type")) {
            "local" ->
                if (entry.get("command")?.isJsonArray != true || entry.has("url")) return null
            "remote" -> if (entry.stringMember("url").isNullOrBlank()) return null
            else -> return null
        }
        val enabled =
            entry.booleanMember("enabled")
                ?: entry.booleanMember("disabled")?.not()
                ?: if (layout == Layout.V2 || nested) true else previous?.enabled ?: true
        return Entry(entry, nested, enabled)
    }

    private fun stripJsonc(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        var inString = false
        var escaped = false
        while (index < text.length) {
            val char = text[index]
            if (inString) {
                out.append(char)
                if (escaped) {
                    escaped = false
                } else if (char == '\\') {
                    escaped = true
                } else if (char == '"') {
                    inString = false
                }
                index++
                continue
            }
            if (char == '"') {
                inString = true
                out.append(char)
                index++
                continue
            }
            if (char == '/' && index + 1 < text.length) {
                when (text[index + 1]) {
                    '/' -> {
                        index += 2
                        while (
                            index < text.length && text[index] != '\n' && text[index] != '\r'
                        ) index++
                        continue
                    }
                    '*' -> {
                        val end = text.indexOf("*/", index + 2)
                        if (end < 0) return text
                        // Keep adjacent tokens separate, even in malformed input like tr/**/ue.
                        out.append(' ')
                        index = end + 2
                        continue
                    }
                }
            }
            out.append(char)
            index++
        }
        return stripTrailingCommas(out.toString())
    }

    private fun stripTrailingCommas(text: String): String {
        val out = StringBuilder(text.length)
        var index = 0
        var inString = false
        var escaped = false
        while (index < text.length) {
            val char = text[index]
            if (inString) {
                out.append(char)
                if (escaped) {
                    escaped = false
                } else if (char == '\\') {
                    escaped = true
                } else if (char == '"') {
                    inString = false
                }
                index++
                continue
            }
            if (char == '"') {
                inString = true
                out.append(char)
                index++
                continue
            }
            if (char == ',') {
                var look = index + 1
                while (look < text.length && text[look].isWhitespace()) look++
                if (
                    look < text.length &&
                        (text[look] == '}' || text[look] == ']') &&
                        out.lastOrNull { !it.isWhitespace() } !in listOf('[', '{')
                ) {
                    index++
                    continue
                }
            }
            out.append(char)
            index++
        }
        return out.toString()
    }
}
