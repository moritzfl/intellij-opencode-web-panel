package de.moritzf.opencodewebpanel.configuration

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal object OpenCodeCustomCommandContext {
    const val TOOLS = "tools"
    const val EDITOR = "editor"
    const val EDITOR_MARKDOWN = "editor-markdown"
    const val VCS_HISTORY = "vcs-history"

    val all = setOf(TOOLS, EDITOR, EDITOR_MARKDOWN, VCS_HISTORY)
}

internal data class OpenCodeCustomCommandPresentation(
    /** Null means no restriction: the command is offered in every plugin integration. */
    val contexts: Set<String>? = null,
    val hidden: Boolean = false,
) {
    fun visibleIn(context: String): Boolean =
        !hidden &&
            context in OpenCodeCustomCommandContext.all &&
            (contexts == null || "*" in contexts || context in contexts)
}

/** In-memory review location. Only a hash binding the definition to this origin is persisted. */
internal data class OpenCodeCommandOrigin(val path: Path, val global: Boolean) {
    val markdown: Boolean
        get() = path.fileName.toString().endsWith(".md")

    override fun toString(): String = if (global) "Global" else "Project"
}

internal data class OpenCodeCustomCommand(
    val name: String,
    val origin: OpenCodeCommandOrigin,
    val source: String,
    val fingerprint: String,
    val presentation: OpenCodeCustomCommandPresentation = OpenCodeCustomCommandPresentation(),
    val shell: OpenCodeCommandShell,
) {
    val sourcePath: Path
        get() = origin.path

    override fun toString(): String = "OpenCodeCustomCommand(name=$name, origin=$origin)"
}

internal data class OpenCodeCustomCommandPreview(
    val name: String,
    val fingerprint: String,
    val presentation: OpenCodeCustomCommandPresentation,
    val origin: OpenCodeCommandOrigin,
    val shell: OpenCodeCommandShell,
)

internal data class OpenCodeCustomCommandApproval(
    val locationKey: String,
    val name: String,
    val fingerprint: String,
) {
    val key: String = "$locationKey:$name"
}

/** Redacted audit data: never stores source, arguments, paths, session IDs, or server URLs. */
internal data class OpenCodeCustomCommandAuditEvent(
    val timestampMillis: Long,
    val locationKey: String,
    val name: String,
    val fingerprint: String,
    val outcome: String,
)

internal object OpenCodeCustomCommandSource {
    const val MAX_NAME_CHARS = 128
    private const val MAX_SOURCE_BYTES = 64 * 1024
    private const val MAX_PRESENTATION_BYTES = 16 * 1024
    private val SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    fun validName(name: String): Boolean =
        name.length in 1..MAX_NAME_CHARS && name.split('/').all(SEGMENT::matches)

    /** Offline settings only. Connected discovery starts with the Location's command registry. */
    fun discover(projectDirectory: String): List<OpenCodeCustomCommandPreview> {
        val root =
            runCatching { Path.of(projectDirectory).toRealPath() }.getOrNull() ?: return emptyList()
        val commands = root.resolve(".opencode/commands")
        if (
            !Files.isDirectory(commands) ||
                runCatching { commands.toRealPath() }.getOrNull() != commands
        )
            return emptyList()
        return runCatching {
                Files.list(commands).use { files ->
                    files
                        .filter { path ->
                            Files.isRegularFile(path) &&
                                !Files.isSymbolicLink(path) &&
                                path.fileName.toString().endsWith(".md")
                        }
                        .map {
                            read(root.toString(), it.fileName.toString().removeSuffix(".md"))
                                ?.preview()
                        }
                        .toList()
                        .filterNotNull()
                        .sortedBy { it.name }
                }
            }
            .getOrDefault(emptyList())
    }

    fun read(projectDirectory: String, name: String): OpenCodeCustomCommand? {
        if (!validName(name)) return null
        val root = runCatching { Path.of(projectDirectory).toRealPath() }.getOrNull() ?: return null
        val origin = OpenCodeCommandOrigin(root.resolve(".opencode/commands/$name.md"), false)
        return readMarkdown(name, origin)
    }

    fun locationKey(directory: String): String? = runCatching {
        Path.of(directory).toRealPath().toString()
    }
        .map { path -> sha256(path.replace(java.io.File.separatorChar, '/')) }
        .getOrNull()

    fun readMarkdown(name: String, origin: OpenCodeCommandOrigin): OpenCodeCustomCommand? {
        val sourcePath = origin.path
        if (!validName(name) || !sourcePath.endsWith("$name.md")) return null
        // Check the whole path, including .opencode, command(s), and each nested directory.
        val real = runCatching { sourcePath.toRealPath() }.getOrNull() ?: return null
        if (
            real.toString() != sourcePath.toString() ||
                !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)
        )
            return null
        val bytes =
            runCatching {
                Files.newInputStream(real, LinkOption.NOFOLLOW_LINKS).use { stream ->
                    stream.readNBytes(MAX_SOURCE_BYTES + 1)
                }
            }
                .getOrNull() ?: return null
        if (bytes.size > MAX_SOURCE_BYTES) return null
        val source =
            runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() && '\u0000' !in it } ?: return null
        val sibling = real.fileName.toString().removeSuffix(".md") + ".ocwp.json"
        return definition(
            name,
            origin,
            source,
            readPresentation(real.resolveSibling(sibling)),
            markdownTemplate(source),
        )
    }

    // OpenCode expands only the Markdown body. Keep frontmatter in the reviewed revision, but
    // don't ask for shell permission just because the description mentions a shell block.
    private fun markdownTemplate(source: String): String {
        val text = source.removePrefix("\uFEFF")
        if (!text.startsWith("---\n") && !text.startsWith("---\r\n")) return source
        val end = text.indexOf("\n---")
        return if (end < 0) source else text.substring(end + 4)
    }

    fun definition(
        name: String,
        origin: OpenCodeCommandOrigin,
        source: String,
        presentation: OpenCodeCustomCommandPresentation = OpenCodeCustomCommandPresentation(),
        template: String = source,
    ): OpenCodeCustomCommand? {
        if (
            !validName(name) ||
                source.isBlank() ||
                '\u0000' in source ||
                source.toByteArray(StandardCharsets.UTF_8).size > MAX_SOURCE_BYTES
        )
            return null
        // The same text arriving from a project override must never inherit global approval.
        val path = origin.path.toString().replace(java.io.File.separatorChar, '/')
        return OpenCodeCustomCommand(
            name,
            origin,
            source,
            sha256("${origin.global}\u0000$path\u0000$source"),
            presentation,
            OpenCodeCommandShell.inspect(template),
        )
    }

    private fun readPresentation(path: Path): OpenCodeCustomCommandPresentation {
        if (Files.isSymbolicLink(path)) return OpenCodeCustomCommandPresentation(hidden = true)
        if (Files.notExists(path)) return OpenCodeCustomCommandPresentation()
        if (!Files.isRegularFile(path)) return OpenCodeCustomCommandPresentation(hidden = true)
        val bytes =
            runCatching {
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
                    it.readNBytes(MAX_PRESENTATION_BYTES + 1)
                }
            }
                .getOrNull() ?: return OpenCodeCustomCommandPresentation(hidden = true)
        if (bytes.size > MAX_PRESENTATION_BYTES) {
            return OpenCodeCustomCommandPresentation(hidden = true)
        }
        return runCatching {
            JsonReader(bytes.decodeToString(throwOnInvalidSequence = true).reader()).use {
                parsePresentation(it)
            }
        }
            .getOrElse { OpenCodeCustomCommandPresentation(hidden = true) }
    }

    // A misspelled or duplicate restriction must not fall back to the default of all menus.
    private fun parsePresentation(reader: JsonReader): OpenCodeCustomCommandPresentation {
        reader.strictness = Strictness.STRICT
        reader.beginObject()
        var hidden: Boolean? = null
        var contexts: Set<String>? = null
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "hidden" -> {
                    require(hidden == null)
                    hidden = reader.nextBoolean()
                }
                "contexts" -> {
                    require(contexts == null)
                    reader.beginArray()
                    contexts = buildSet {
                        while (reader.hasNext()) {
                            require(reader.peek() == JsonToken.STRING)
                            val context = reader.nextString().trim()
                            require(context == "*" || context in OpenCodeCustomCommandContext.all)
                            require(add(context))
                        }
                    }
                    reader.endArray()
                }
                else -> error("Unknown command menu setting")
            }
        }
        reader.endObject()
        require(reader.peek() == JsonToken.END_DOCUMENT)
        return OpenCodeCustomCommandPresentation(contexts, hidden ?: false)
    }

    private fun sha256(value: String) = sha256(value.toByteArray(StandardCharsets.UTF_8))

    private fun sha256(value: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value))
}

internal fun OpenCodeCustomCommand.approval(
    projectDirectory: String,
): OpenCodeCustomCommandApproval? =
    OpenCodeCustomCommandSource.locationKey(projectDirectory)?.let {
        OpenCodeCustomCommandApproval(it, name, fingerprint)
    }

internal fun OpenCodeCustomCommand.preview() =
    OpenCodeCustomCommandPreview(name, fingerprint, presentation, origin, shell)
