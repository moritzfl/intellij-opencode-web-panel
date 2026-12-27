package de.moritzf.opencodewebpanel.server

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandOrigin
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandPreview
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.preview
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** Match the CLI's spelling while binding approval and cached menus to the real config root. */
internal data class OpenCodeCommandConfig(
    val path: Path,
    val resolved: Path = runCatching { path.toRealPath() }.getOrDefault(path),
) {
    fun isCurrent() = this == OpenCodeCommandConfig(path)
}

/**
 * OpenCode supplies the names and source order. The IDE only reads a named Markdown file under a
 * known root. A server path, particularly a guest path, is never itself a host read target.
 */
internal data class OpenCodeCommandSources(
    val backendId: String,
    val connection: OpenCodeServerConnection,
    val directory: Path,
    val sandboxWorkspace: Path? = null,
    val globalConfig: OpenCodeCommandConfig? = null,
    private val shadowed: List<Path> = emptyList(),
) {
    /** Safe to retain in menu and settings snapshots. Never retain a client token there. */
    data class Key(
        val backendId: String,
        val generation: Long,
        val startedAt: Long,
        val directory: String?,
        val projectID: String?,
        val sandboxWorkspace: Path?,
        val globalConfig: OpenCodeCommandConfig?,
        val shadowed: List<Path>,
    )

    val key =
        Key(
            backendId,
            connection.generation,
            connection.startedAtMillis,
            connection.locationDirectory,
            connection.projectID,
            sandboxWorkspace,
            globalConfig,
            shadowed,
        )

    private data class Root(val path: Path, val global: Boolean, val markdown: Boolean)

    private fun serverPath(path: Path): String =
        if (sandboxWorkspace == null) path.toString() else SbxCli.guestBindPath(path.toString())

    private val roots by lazy {
        buildMap {
            // An ancestor .opencode directory can override a global command. In a sandbox, stop at
            // the actual workspace mount even if the configured working directory is nested.
            for (parent in generateSequence(directory, Path::getParent)) {
                if (sandboxWorkspace != null && !parent.startsWith(sandboxWorkspace)) break
                put(serverPath(parent), Root(parent, false, false))
                val config = parent.resolve(".opencode")
                put(serverPath(config), Root(config, false, true))
            }
            globalConfig?.let { (configured, real) ->
                // A host alias does not prove which directory was mounted in the guest.
                if (sandboxWorkspace != null && configured != real) return@let
                val global = Root(real, true, true)
                put(serverPath(configured), global)
                put(serverPath(real), global)
                val id = connection.projectID
                if (id != null && id != "global" && PROJECT_ID.matches(id)) {
                    val overlay = Root(real.resolve("project/$id"), false, true)
                    put(serverPath(configured.resolve("project/$id")), overlay)
                    put(serverPath(overlay.path), overlay)
                }
            }
        }
    }

    private sealed interface Layer {
        class File(val origin: OpenCodeCommandOrigin?, val commands: JsonObject) : Layer

        class Directory(val root: Root?) : Layer
    }

    fun discover(
        only: Set<String>? = null,
        stillCurrent: () -> Boolean = { true },
    ): Map<String, OpenCodeCustomCommandPreview>? {
        val registered = OpenCodeCommandApi.registered(connection) ?: return null
        val names = if (only == null) registered.keys else registered.keys.intersect(only)
        if (names.isEmpty()) return emptyMap()
        val layers = layers() ?: return null
        // A mount or sharing change can arrive while either registry request is in flight.
        if (!stillCurrent() || globalConfig?.isCurrent() == false) return null
        return buildMap {
            for (name in names) resolve(name, registered[name], layers)?.let {
                put(name, it.preview())
            }
        }
    }

    fun read(name: String, stillCurrent: () -> Boolean = { true }): OpenCodeCustomCommand? {
        val registry = OpenCodeCommandApi.registered(connection) ?: return null
        if (name !in registry) return null
        val resolve = prepareRegistered(name, registry[name]) ?: return null
        return if (stillCurrent()) resolve() else null
    }

    /** A menu or confirmation may still refer to a root the current workspace cannot read. */
    fun rereadMarkdown(name: String, origin: OpenCodeCommandOrigin): OpenCodeCustomCommand? {
        if (!OpenCodeCustomCommandSource.validName(name)) return null
        if (
            globalConfig != null &&
                origin.path.startsWith(globalConfig.resolved) &&
                !globalConfig.isCurrent()
        )
            return null
        if (shadowed.any { origin.path.startsWith(it) || origin.presentationPath.startsWith(it) })
            return null
        if (
            roots.values.none { root ->
                root.markdown &&
                    root.global == origin.global &&
                    OpenCodeCustomCommandSource.markdownFolders.any {
                        root.path.resolve("$it/$name.md") == origin.path
                    }
            }
        )
            return null
        return OpenCodeCustomCommandSource.readMarkdown(name, origin)
    }

    /**
     * Fetch the layer order now; defer local overrides and sidecar reads until after session.get.
     */
    fun prepareRegistered(name: String, description: String?): (() -> OpenCodeCustomCommand?)? {
        val layers = layers() ?: return null
        return {
            if (globalConfig?.isCurrent() == false) null else resolve(name, description, layers)
        }
    }

    private fun layers(): List<Layer>? {
        if (serverPath(directory) != connection.locationDirectory) return null
        return parseLayers(OpenCodeCommandApi.configuration(connection) ?: return null)
    }

    private fun parseLayers(entries: JsonArray): List<Layer>? = buildList {
        if (entries.size() > 256) return null
        for (value in entries.reversed()) {
            val entry = value.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val path = entry.stringMember("path")
            when (entry.stringMember("type")) {
                "directory" -> {
                    if (path == null) return null
                    add(Layer.Directory(roots[path]?.takeIf { it.markdown }))
                }
                "document" -> {
                    val info = entry.objectMember("info") ?: return null
                    if (!info.has("commands")) continue
                    val commands = info.objectMember("commands") ?: return null
                    val origin = path?.let(::documentOrigin)
                    add(Layer.File(origin, commands))
                }
                else -> return null
            }
        }
    }

    private fun documentOrigin(path: String): OpenCodeCommandOrigin? {
        val separator = if (sandboxWorkspace == null) java.io.File.separatorChar else '/'
        if (separator !in path) return null
        val name = path.substringAfterLast(separator)
        if (name != "opencode.json" && name != "opencode.jsonc") return null
        val root = roots[path.substringBeforeLast(separator)] ?: return null
        val file = root.path.resolve(name)
        if (shadowed.any(file::startsWith)) return null
        return OpenCodeCommandOrigin(file, root.global)
    }

    private fun resolve(
        name: String,
        description: String?,
        layers: List<Layer>,
    ): OpenCodeCustomCommand? {
        if (!OpenCodeCustomCommandSource.validName(name)) return null
        for (layer in layers) {
            when (layer) {
                is Layer.File -> {
                    if (!layer.commands.has(name)) continue
                    val origin = layer.origin ?: return null
                    val definition = layer.commands.objectMember(name) ?: return null
                    val template = definition.stringMember("template") ?: return null
                    if (
                        template.isBlank() ||
                            definition.has("description") &&
                                definition.stringMember("description") == null ||
                            definition.stringMember("description") != description
                    )
                        return null
                    return OpenCodeCustomCommandSource.definition(
                        name,
                        origin,
                        json.toJson(definition),
                        template = template,
                    )
                }
                is Layer.Directory -> {
                    // A higher-priority source we cannot inspect must never expose a lower one.
                    val root = layer.root ?: return null
                    for (folder in OpenCodeCustomCommandSource.markdownFolders) {
                        val file = root.path.resolve("$folder/$name.md")
                        if (shadowed.any(file::startsWith)) return null
                        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) continue
                        return rereadMarkdown(name, OpenCodeCommandOrigin(file, root.global))
                            ?.takeIf { matchesRegistration(it.source, description) }
                    }
                }
            }
        }
        // Includes built-in and plugin commands without a reviewable definition.
        return null
    }

    // Detect stale registrations and skipped definitions (e.g. invalid frontmatter shadowing a
    // built-in). The registry offers no template hash. Never infer a different winner on mismatch.
    private fun matchesRegistration(markdown: String, description: String?): Boolean {
        val lines = markdown.removePrefix("\uFEFF").lineSequence().iterator()
        if (!lines.hasNext() || lines.next().trimEnd() != "---") return description == null
        val header = StringBuilder()
        for (line in lines) {
            if (line.trimEnd() == "---") break
            header.appendLine(line)
        }
        if (!lines.asSequence().any(String::isNotBlank)) return false
        if (header.isBlank()) return description == null
        // Use the platform's safe YAML loader for quoted strings, comments and folded blocks.
        // Never construct Java objects from frontmatter or include parse errors in diagnostics.
        val options =
            LoaderOptions().apply {
                isAllowDuplicateKeys = false
                maxAliasesForCollections = 0
                nestingDepthLimit = 12
            }
        fun parse(text: String) = runCatching {
            Yaml(SafeConstructor(options)).load<Any?>(text) as? Map<*, *>
        }
            .getOrNull()
        val fields =
            parse(header.toString())
                ?: run {
                    // OpenCode retries an unquoted colon or leading [tag] as literal text. Only
                    // accept that form when the registry confirms this exact single-line value.
                    if (
                        description == null ||
                            '\n' in description ||
                            !(description.contains(": ") || description.startsWith('['))
                    )
                        return false
                    val literal = "description: $description"
                    if (header.lineSequence().count { it == literal } != 1) return false
                    parse(
                        header.lineSequence().joinToString("\n") {
                            if (it == literal) "description: |-\n  $description" else it
                        },
                    ) ?: return false
                }
        if (
            fields["description"] != description || ("description" in fields && description == null)
        )
            return false
        if ("agent" in fields && fields["agent"] !is String) return false
        if ("subtask" in fields && fields["subtask"] !is Boolean) return false
        if ("subagent" in fields && fields["subagent"] !is Boolean) return false
        if ("model" !in fields) return true
        return when (val model = fields["model"]) {
            is String -> MODEL.matches(model)
            is Map<*, *> ->
                model["providerID"] is String &&
                    model["model"] is String &&
                    ("variant" !in model || model["variant"] is String)
            else -> false
        }
    }

    private companion object {
        val PROJECT_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val MODEL = Regex("[^/#]+/[^#]+(?:#[^#]+)?")
        val json = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    }
}
