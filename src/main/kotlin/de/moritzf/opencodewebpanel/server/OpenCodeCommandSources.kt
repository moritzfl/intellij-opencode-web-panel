package de.moritzf.opencodewebpanel.server

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandOrigin
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandPresentation
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandPreview
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.preview
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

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

    // Docker can bind a resolved source at the configured XDG path. Never infer the
    // source of an existing bind by following today's host symlink alone.
    private val verifiedConfig = globalConfig?.takeIf { (path, real) ->
        sandboxWorkspace == null ||
            (connection.sandboxSharedConfig == path.toString() &&
                connection.sandboxMounts?.singleOrNull { it.first == serverPath(path) }?.second ==
                    SbxCli.posixPath(real.toString()) &&
                Files.isDirectory(real))
    }

    val key =
        Key(
            backendId,
            connection.generation,
            connection.startedAtMillis,
            connection.locationDirectory,
            connection.projectID,
            sandboxWorkspace,
            verifiedConfig,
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
            verifiedConfig?.let { (configured, real) ->
                val global = Root(real, true, true)
                put(serverPath(configured), global)
                if (sandboxWorkspace == null) put(serverPath(real), global)
                val id = connection.projectID
                if (id != null && id != "global" && PROJECT_ID.matches(id)) {
                    val overlay = Root(real.resolve("project/$id"), false, true)
                    put(serverPath(configured.resolve("project/$id")), overlay)
                    if (sandboxWorkspace == null) put(serverPath(overlay.path), overlay)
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
        if (!stillCurrent()) return null
        val names = if (only == null) registered.keys else registered.keys.intersect(only)
        if (names.isEmpty()) return emptyMap()
        val layers = layers() ?: return null
        // A mount or sharing change can arrive while either registry request is in flight.
        if (!stillCurrent() || globalConfig?.isCurrent() == false) return null
        return buildMap {
            for ((index, name) in names.withIndex()) {
                // Checking the current workspace can reparse sandbox YAML. Check in small batches.
                if (index > 0 && index % 16 == 0 && !stillCurrent()) return null
                resolve(name, registered[name], layers)?.let { put(name, it.preview()) }
            }
        }
    }

    fun read(name: String, stillCurrent: () -> Boolean = { true }): OpenCodeCustomCommand? {
        val registry = OpenCodeCommandApi.registered(connection) ?: return null
        if (name !in registry || !stillCurrent()) return null
        val resolve = prepareRegistered(name, registry[name]) ?: return null
        return if (stillCurrent()) resolve() else null
    }

    fun menuPresentation(
        preview: OpenCodeCustomCommandPreview,
        contexts: Set<String>? = null,
    ): OpenCodeCustomCommandPresentation? {
        if (!preview.origin.markdown) return preview.presentation
        if (!allowsMarkdown(preview.name, preview.origin)) return null
        return OpenCodeCustomCommandSource.markdownPresentation(preview, contexts)
    }

    fun rereadMarkdown(name: String, origin: OpenCodeCommandOrigin): OpenCodeCustomCommand? {
        if (!allowsMarkdown(name, origin)) return null
        return OpenCodeCustomCommandSource.readMarkdown(name, origin)
    }

    /** A menu or confirmation may still refer to a root the current workspace cannot read. */
    private fun allowsMarkdown(name: String, origin: OpenCodeCommandOrigin): Boolean {
        if (!OpenCodeCustomCommandSource.validName(name)) return false
        if (
            globalConfig != null &&
                origin.path.startsWith(globalConfig.resolved) &&
                !globalConfig.isCurrent()
        )
            return false
        if (shadowed.any(origin.presentationPath::startsWith)) return false
        return roots.values.any { root ->
            root.markdown &&
                root.global == origin.global &&
                OpenCodeCustomCommandSource.markdownFolders.any {
                    val folder = root.path.resolve(it)
                    folder.resolve("$name.md") == origin.path &&
                        OpenCodeCustomCommandSource.markdownPath(folder, name, shadowed) != null
                }
        }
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
                        description = description,
                    )
                }
                is Layer.Directory -> {
                    // A higher-priority source we cannot inspect must never expose a lower one.
                    val root = layer.root ?: return null
                    for (folder in OpenCodeCustomCommandSource.markdownFolders) {
                        val file =
                            OpenCodeCustomCommandSource.markdownPath(
                                root.path.resolve(folder),
                                name,
                                shadowed,
                            ) ?: return null
                        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) continue
                        val origin = OpenCodeCommandOrigin(file, root.global)
                        if (shadowed.any(origin.presentationPath::startsWith)) return null
                        return OpenCodeCustomCommandSource.readMarkdown(name, origin)?.takeIf {
                            it.description == description
                        }
                    }
                }
            }
        }
        // Includes built-in and plugin commands without a reviewable definition.
        return null
    }

    private companion object {
        val PROJECT_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val json = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    }
}
