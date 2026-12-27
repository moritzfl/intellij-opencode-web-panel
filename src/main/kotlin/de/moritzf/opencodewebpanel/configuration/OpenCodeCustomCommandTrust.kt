package de.moritzf.opencodewebpanel.configuration

import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal object OpenCodeCustomCommandContext {
    const val TOOLS = "tools"
    const val EDITOR = "editor"
    const val EDITOR_MARKDOWN = "editor-markdown"
    const val VCS_HISTORY = "vcs-history"
}

internal data class OpenCodeCustomCommandPresentation(
    /** Null means no restriction: the command is offered in every plugin integration. */
    val contexts: Set<String>? = null,
    val hidden: Boolean = false,
) {
    fun visibleIn(context: String): Boolean =
        !hidden && (contexts == null || "*" in contexts || context in contexts)
}

internal data class OpenCodeCustomCommand(
    val name: String,
    val sourcePath: Path,
    val source: String,
    val fingerprint: String,
    val presentation: OpenCodeCustomCommandPresentation = OpenCodeCustomCommandPresentation(),
)

internal data class OpenCodeCustomCommandPreview(
    val name: String,
    val fingerprint: String,
    val approved: Boolean,
    val presentation: OpenCodeCustomCommandPresentation,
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
    private const val MAX_SOURCE_BYTES = 64 * 1024
    private const val MAX_PRESENTATION_BYTES = 16 * 1024
    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    fun discover(projectDirectory: String): List<OpenCodeCustomCommand> {
        val root =
            runCatching { Path.of(projectDirectory).toRealPath() }.getOrNull() ?: return emptyList()
        val commands = root.resolve(".opencode/commands")
        if (!Files.isDirectory(commands)) return emptyList()
        return runCatching {
                Files.list(commands).use { files ->
                    files
                        .filter { path ->
                            Files.isRegularFile(path) &&
                                !Files.isSymbolicLink(path) &&
                                path.fileName.toString().endsWith(".md")
                        }
                        .map { read(root, commands, it) }
                        .toList()
                        .filterNotNull()
                        .sortedBy { it.name }
                }
            }
            .getOrDefault(emptyList())
    }

    fun read(projectDirectory: String, name: String): OpenCodeCustomCommand? {
        if (!NAME.matches(name)) return null
        val root = runCatching { Path.of(projectDirectory).toRealPath() }.getOrNull() ?: return null
        val commands = root.resolve(".opencode/commands")
        return read(root, commands, commands.resolve("$name.md"))
    }

    fun fingerprint(source: String): String = sha256(source.toByteArray(StandardCharsets.UTF_8))

    fun locationKey(directory: String): String? = runCatching {
        Path.of(directory).toRealPath().toString()
    }
        .map { path -> sha256(path.replace('\\', '/')) }
        .getOrNull()

    private fun read(root: Path, commands: Path, sourcePath: Path): OpenCodeCustomCommand? {
        val realRoot = runCatching { root.toRealPath() }.getOrNull() ?: return null
        val realCommands = runCatching { commands.toRealPath() }.getOrNull() ?: return null
        if (commands != realCommands || realCommands.parent?.parent != realRoot) return null
        val name = sourcePath.fileName.toString().removeSuffix(".md")
        if (
            !NAME.matches(name) ||
                !Files.isRegularFile(sourcePath) ||
                Files.isSymbolicLink(sourcePath)
        ) {
            return null
        }
        val real = runCatching { sourcePath.toRealPath() }.getOrNull() ?: return null
        if (!real.startsWith(realCommands)) return null
        val bytes =
            runCatching {
                Files.newInputStream(real).use { stream -> stream.readNBytes(MAX_SOURCE_BYTES + 1) }
            }
                .getOrNull() ?: return null
        if (bytes.size > MAX_SOURCE_BYTES) return null
        val source = String(bytes, StandardCharsets.UTF_8)
        return OpenCodeCustomCommand(
            name,
            real,
            source,
            sha256(bytes),
            readPresentation(sourcePath.resolveSibling("$name.ocwp.json")),
        )
    }

    private fun readPresentation(path: Path): OpenCodeCustomCommandPresentation {
        if (Files.isSymbolicLink(path)) return OpenCodeCustomCommandPresentation(hidden = true)
        if (Files.notExists(path)) return OpenCodeCustomCommandPresentation()
        if (!Files.isRegularFile(path)) return OpenCodeCustomCommandPresentation(hidden = true)
        val bytes =
            runCatching {
                Files.newInputStream(path).use { it.readNBytes(MAX_PRESENTATION_BYTES + 1) }
            }
                .getOrNull() ?: return OpenCodeCustomCommandPresentation(hidden = true)
        if (bytes.size > MAX_PRESENTATION_BYTES) {
            return OpenCodeCustomCommandPresentation(hidden = true)
        }
        val root =
            runCatching { JsonParser.parseString(String(bytes, StandardCharsets.UTF_8)) }
                .getOrNull()
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject ?: return OpenCodeCustomCommandPresentation(hidden = true)
        val hidden =
            root.get("hidden")?.let {
                if (!it.isJsonPrimitive || !it.asJsonPrimitive.isBoolean) {
                    return OpenCodeCustomCommandPresentation(hidden = true)
                }
                it.asBoolean
            } ?: false
        val contexts =
            root.get("contexts")?.let { value ->
                if (!value.isJsonArray || value.asJsonArray.size() > 32) {
                    return OpenCodeCustomCommandPresentation(hidden = true)
                }
                value.asJsonArray.mapTo(linkedSetOf()) {
                    if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) {
                        return OpenCodeCustomCommandPresentation(hidden = true)
                    }
                    it.asString.trim().takeIf { text -> text.isNotEmpty() && text.length <= 64 }
                        ?: return OpenCodeCustomCommandPresentation(hidden = true)
                }
            }
        return OpenCodeCustomCommandPresentation(contexts, hidden)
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

internal fun OpenCodeCustomCommand.preview(
    projectDirectory: String,
    approved: (OpenCodeCustomCommandApproval) -> Boolean,
): OpenCodeCustomCommandPreview? {
    val approval = approval(projectDirectory) ?: return null
    return OpenCodeCustomCommandPreview(name, fingerprint, approved(approval), presentation)
}
