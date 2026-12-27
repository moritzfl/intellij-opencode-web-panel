package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Only a verified external file can supply bytes for an attachment. */
internal sealed interface OpenCodeChatFile {
    class Attachment(
        val file: File,
        private val selected: File,
        private val attributes: BasicFileAttributes,
    ) : OpenCodeChatFile {
        val size: Long
            get() = attributes.size()

        /**
         * NOFOLLOW_LINKS protects the last component. Also check the parents and original alias.
         */
        fun isCurrent(): Boolean = runCatching {
            val path = file.toPath()
            path.toRealPath() == path &&
                selected.toPath().toRealPath() == path &&
                path.attributes().let { it.isRegularFile && it.fileKey() == attributes.fileKey() }
        }
            .getOrDefault(false)

        /** The batch reserves [size] bytes for this file. Never exceed that budget if it grows. */
        fun readBytes(limit: Long): ByteArray? {
            if (size > limit || size >= Int.MAX_VALUE || !isCurrent()) return null
            return runCatching {
                Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use {
                    it.readNBytes(size.toInt() + 1)
                }
            }
                .getOrNull()
                ?.takeIf { it.size.toLong() == size && isCurrent() }
        }
    }
}

private fun Path.attributes() =
    Files.readAttributes(this, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

// Use the outermost match: an in-project link back to the root is part of the literal path.
private fun Path.workspacePrefix(root: Path): Path? =
    if (startsWith(root)) root
    else generateSequence(parent) { it.parent }.lastOrNull { Files.isSameFile(it, root) }

/** A literal project-relative reference and the file it named when the IDE prepared it. */
internal class OpenCodeProjectFile
private constructor(
    val reference: String,
    private val selected: File,
    private val realPath: Path,
    private val fileKey: Any?,
) : OpenCodeChatFile {
    /** Recheck after startup, a dialog, or a session lookup. File contents may still be edited. */
    fun isCurrent(directory: Path?, shadowed: List<Path>): Boolean {
        if (directory == null) return false
        val current = capture(selected, directory.toString(), shadowed) ?: return false
        return reference == current.reference &&
            realPath == current.realPath &&
            fileKey == current.fileKey
    }

    companion object {
        fun capture(
            file: File,
            directory: String?,
            shadowed: List<Path> = emptyList(),
        ): OpenCodeProjectFile? = classify(file, directory, shadowed) as? OpenCodeProjectFile

        fun classify(
            file: File,
            directory: String?,
            shadowed: List<Path>,
            workspaceRoot: Path? = null,
        ): OpenCodeChatFile? {
            if (directory.isNullOrBlank()) return null
            return runCatching {
                val root = Path.of(directory).toRealPath()
                if (!Files.isDirectory(root)) return null
                val path = file.toPath().toAbsolutePath()
                if (path.normalize() != path || shadowed.any(path::startsWith)) return null
                val real = path.toRealPath()
                if (shadowed.any(real::startsWith)) return null
                val attributes = real.attributes()
                if (!attributes.isRegularFile) return null
                // The IDE and OpenCode can spell the workspace differently (e.g. /var and
                // /private/var). Resolve only the workspace prefix, preserving in-project links.
                val base = path.workspacePrefix(root)
                if (base == null) {
                    // A sandbox can serve a subdirectory. Siblings inside the workspace still
                    // belong to the project, even though no relative reference can name them.
                    val workspace = workspaceRoot ?: root
                    if (
                        !root.startsWith(workspace) ||
                            real.startsWith(workspace) ||
                            (workspace != root && path.workspacePrefix(workspace) != null) ||
                            Files.isSymbolicLink(path)
                    )
                        return null
                    return OpenCodeChatFile.Attachment(real.toFile(), file, attributes)
                }
                if (!real.startsWith(root)) return null
                val reference =
                    OpenCodeServerProtocol.localFileDropText(file, base.toString()) ?: return null
                if ('\r' in reference || '\n' in reference) return null
                val target = root.resolve(reference.removePrefix("file:"))
                if (target != path && target.toRealPath() != real) return null
                if (OpenCodeHostPaths.isShadowed(target, shadowed)) return null
                OpenCodeProjectFile(reference, file, real, attributes.fileKey())
            }
                .getOrNull()
        }
    }
}
