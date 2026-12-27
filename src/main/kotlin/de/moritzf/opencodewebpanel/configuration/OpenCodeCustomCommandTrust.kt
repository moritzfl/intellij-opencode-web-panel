package de.moritzf.opencodewebpanel.configuration

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.File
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

    val presentationPath: Path
        get() = path.resolveSibling(path.fileName.toString().removeSuffix(".md") + ".ocwp.json")

    override fun toString(): String = if (global) "Global" else "Project"
}

internal data class OpenCodeCustomCommand(
    val name: String,
    val origin: OpenCodeCommandOrigin,
    val source: String,
    val fingerprint: String,
    val presentation: OpenCodeCustomCommandPresentation = OpenCodeCustomCommandPresentation(),
    val shell: OpenCodeCommandShell,
    val description: String?,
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
    const val MAX_COMMANDS = 2_048
    const val MAX_NAME_CHARS = 128
    // OpenCode sorts both directories together. The plural spelling wins a duplicate name.
    val markdownFolders = listOf("commands", "command")
    private const val MAX_DIRECTORY_ENTRIES = 10_000
    private const val MAX_SOURCE_BYTES = 64 * 1024
    private const val MAX_PRESENTATION_BYTES = 16 * 1024
    private val SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    fun validName(name: String): Boolean =
        name.length in 1..MAX_NAME_CHARS && name.split('/').all(SEGMENT::matches)

    /**
     * Offline Settings only. Null means the scan failed or was abandoned; never return a partial
     * list.
     */
    fun discover(
        projectDirectory: String,
        stillCurrent: () -> Boolean = { true },
    ): List<OpenCodeCustomCommandPreview>? = runCatching {
        val root = Path.of(projectDirectory).toRealPath()
        val names = sortedSetOf<String>()
        var visited = 0
        for (folder in markdownFolders) {
            val commands = root.resolve(".opencode/$folder")
            if (
                !Files.isDirectory(commands, LinkOption.NOFOLLOW_LINKS) ||
                    commands.toRealPath() != commands
            )
                continue
            // A valid segment needs at least one character and a separator. Never follow
            // links, and resolve each name again before showing it or accepting approval.
            Files.walk(commands, (MAX_NAME_CHARS + 1) / 2).use { files ->
                for (file in files.iterator()) {
                    if (++visited > MAX_DIRECTORY_ENTRIES || !stillCurrent()) return null
                    if (
                        !file.fileName.toString().endsWith(".md") ||
                            !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    )
                        continue
                    val name =
                        commands
                            .relativize(file)
                            .toString()
                            .replace(File.separatorChar, '/')
                            .removeSuffix(".md")
                    if (validName(name)) names.add(name)
                    if (names.size > MAX_COMMANDS) return null
                }
            }
        }
        names.mapNotNull {
            if (!stillCurrent()) return null
            read(root, it)?.preview()
        }
    }
        .getOrNull()

    fun read(projectDirectory: String, name: String): OpenCodeCustomCommand? {
        if (!validName(name)) return null
        val root = runCatching { Path.of(projectDirectory).toRealPath() }.getOrNull() ?: return null
        return read(root, name)
    }

    private fun read(root: Path, name: String): OpenCodeCustomCommand? {
        for (folder in markdownFolders) {
            val path = markdownPath(root.resolve(".opencode/$folder"), name) ?: return null
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue
            // A present but unreadable override cannot authorize the other file.
            return readMarkdown(name, OpenCodeCommandOrigin(path, false))
        }
        return null
    }

    /** A missing file allows fallback. An ambiguous spelling or inaccessible parent does not. */
    fun markdownPath(folder: Path, name: String, shadowed: List<Path> = emptyList()): Path? {
        val file = folder.resolve("$name.md")
        // A case-insensitive glob can match .MD, but the CLI strips only a lowercase .md suffix.
        val mixed = name.endsWith(".md", ignoreCase = true) && !name.endsWith(".md")
        for (mount in shadowed) {
            if (file.startsWith(mount)) return null
            if (!mount.startsWith(folder)) continue
            val alias = folder.relativize(mount).toString().replace('\\', '/')
            if (alias == "$name.md" || name.startsWith("$alias/") || mixed && name == alias)
                return null
        }
        if (Files.isSymbolicLink(folder.parent)) return null
        val parts = name.split('/')
        var parent = folder
        for (i in parts.indices) {
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
                return file.takeIf { Files.notExists(parent, LinkOption.NOFOLLOW_LINKS) }
            // OpenCode turns literal POSIX backslashes into '/'. Probe only the first such
            // component at each level, never the tree or every combination of separators.
            if (File.separatorChar != '\\') {
                fun present(part: String) =
                    !Files.notExists(parent.resolve(part), LinkOption.NOFOLLOW_LINKS)
                var part = parts[i]
                for (j in i + 1..parts.lastIndex) {
                    part += "\\${parts[j]}"
                    if ((j < parts.lastIndex || mixed) && present(part)) return null
                    if (j == parts.lastIndex && present("$part.md")) return null
                }
            }
            parent = parent.resolve(parts[i])
        }
        if (mixed && !Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) return null
        return file
    }

    fun locationKey(directory: String): String? = runCatching {
        Path.of(directory).toRealPath().toString()
    }
        .map { path -> sha256(path.replace(File.separatorChar, '/')) }
        .getOrNull()

    private fun markdownFile(name: String, origin: OpenCodeCommandOrigin): Path? {
        val sourcePath = origin.path
        if (!validName(name) || !sourcePath.endsWith("$name.md")) return null
        // Check the whole path, including .opencode, command(s), and each nested directory.
        val real = runCatching { sourcePath.toRealPath() }.getOrNull() ?: return null
        if (
            real.toString() != sourcePath.toString() ||
                !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)
        )
            return null
        return real
    }

    private fun markdownText(real: Path): String? {
        val bytes =
            runCatching {
                Files.newInputStream(real, LinkOption.NOFOLLOW_LINKS).use { stream ->
                    stream.readNBytes(MAX_SOURCE_BYTES + 1)
                }
            }
                .getOrNull() ?: return null
        if (bytes.size > MAX_SOURCE_BYTES) return null
        return runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && '\u0000' !in it }
    }

    /** Check placement before reading and hashing a potentially large, inapplicable prompt. */
    fun markdownPresentation(
        preview: OpenCodeCustomCommandPreview,
        contexts: Set<String>?,
    ): OpenCodeCustomCommandPresentation? {
        val file = markdownFile(preview.name, preview.origin) ?: return null
        val presentation = readPresentation(preview.origin.presentationPath)
        if (contexts != null && contexts.none(presentation::visibleIn)) return null
        val source = markdownText(file) ?: return null
        if (fingerprint(preview.origin, source) != preview.fingerprint) return null
        return presentation
    }

    fun readMarkdown(name: String, origin: OpenCodeCommandOrigin): OpenCodeCustomCommand? {
        val source = markdownText(markdownFile(name, origin) ?: return null) ?: return null
        val markdown = OpenCodeCommandMarkdown.parse(source) ?: return null
        return definition(
            name,
            origin,
            source,
            readPresentation(origin.presentationPath),
            markdown.template,
            markdown.description,
        )
    }

    fun definition(
        name: String,
        origin: OpenCodeCommandOrigin,
        source: String,
        presentation: OpenCodeCustomCommandPresentation = OpenCodeCustomCommandPresentation(),
        template: String,
        description: String?,
    ): OpenCodeCustomCommand? {
        if (
            !validName(name) ||
                source.isBlank() ||
                '\u0000' in source ||
                source.toByteArray(StandardCharsets.UTF_8).size > MAX_SOURCE_BYTES
        )
            return null
        return OpenCodeCustomCommand(
            name,
            origin,
            source,
            fingerprint(origin, source),
            presentation,
            OpenCodeCommandShell.inspect(template),
            description,
        )
    }

    // The same text arriving from a project override must never inherit global approval.
    private fun fingerprint(origin: OpenCodeCommandOrigin, source: String): String {
        val path = origin.path.toString().replace(File.separatorChar, '/')
        return sha256("${origin.global}\u0000$path\u0000$source")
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
