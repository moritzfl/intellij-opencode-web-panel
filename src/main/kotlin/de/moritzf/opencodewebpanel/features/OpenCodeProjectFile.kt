package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** A literal project-relative reference and the file it named when the IDE prepared it. */
internal class OpenCodeProjectFile
private constructor(
    val reference: String,
    private val realPath: Path,
    private val fileKey: Any?,
) {
    /** Recheck after startup, a dialog, or a session lookup. File contents may still be edited. */
    fun isCurrent(directory: Path?, shadowed: List<Path>): Boolean {
        if (directory == null) return false
        val file = directory.resolve(reference.removePrefix("file:")).toFile()
        val current = capture(file, directory.toString(), shadowed) ?: return false
        return reference == current.reference &&
            realPath == current.realPath &&
            fileKey == current.fileKey
    }

    companion object {
        fun capture(
            file: File,
            directory: String?,
            shadowed: List<Path> = emptyList(),
        ): OpenCodeProjectFile? {
            if (directory.isNullOrBlank()) return null
            return runCatching {
                val reference =
                    OpenCodeServerProtocol.localFileDropText(file, directory) ?: return null
                if ('\r' in reference || '\n' in reference) return null
                val root = Path.of(directory).toRealPath()
                val path = root.resolve(reference.removePrefix("file:"))
                if (OpenCodeHostPaths.isShadowed(path, shadowed)) return null
                val real = path.toRealPath()
                if (!real.startsWith(root)) return null
                val attributes =
                    Files.readAttributes(
                        real,
                        BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    )
                if (!attributes.isRegularFile) return null
                OpenCodeProjectFile(reference, real, attributes.fileKey())
            }
                .getOrNull()
        }
    }
}
