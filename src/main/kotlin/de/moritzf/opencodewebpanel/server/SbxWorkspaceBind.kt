package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import java.nio.file.Path

/**
 * sbx reports each workspace as source[:/guest/path][:ro]. The drive colon belongs to the source.
 */
internal data class SbxWorkspaceBind(
    val source: String,
    val guest: String,
    val readOnly: Boolean,
) {
    val argument: String
        get() = buildString {
            append(source)
            if (guest != SbxCli.guestBindPath(source)) append(":$guest")
            if (readOnly) append(":ro")
        }

    companion object {
        fun parse(argument: String): SbxWorkspaceBind? {
            val value = SbxCli.posixPath(argument)
            val readOnly = value.endsWith(":ro", ignoreCase = true)
            val paths = if (readOnly) value.dropLast(3) else value
            val separator = paths.indexOf(':', if (paths.startsWith('/')) 0 else 2)
            val source = if (separator < 0) paths else paths.substring(0, separator)
            val guest =
                if (separator < 0) SbxCli.guestBindPath(source) else paths.substring(separator + 1)
            if (!validPath(source) || !guest.startsWith('/') || !validPath(guest)) return null
            return SbxWorkspaceBind(source, guest, readOnly)
        }

        private fun validPath(path: String): Boolean {
            val guest = SbxCli.guestBindPath(path)
            return SbxCli.isAbsolutePosixPath(guest) &&
                ':' !in guest &&
                "/../" !in "$guest/" &&
                "/./" !in "$guest/" &&
                "//" !in guest.drop(1)
        }

        fun checkPath(path: String) {
            require(validPath(path)) {
                "Use an absolute, normalized sandbox mount path without a colon or line break: $path"
            }
        }

        /**
         * Docker keeps the original target when a symlink moves, even after a VM restart. Bind the
         * actual source so that subsequent inventory reads can prove its identity. XDG and the
         * generated session link also need their original guest spelling.
         */
        fun forPath(path: String, readOnly: Boolean, keepGuestPath: Boolean): SbxWorkspaceBind {
            val host = SbxCli.posixPath(path)
            val file = Path.of(host)
            val source =
                when {
                    // Only the managed session folder may be created after planning the binds.
                    keepGuestPath && !readOnly ->
                        SbxCli.posixPath(SbxCli.resolvedMountPath(file).toString())
                    Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> host
                    else -> SbxCli.posixPath(file.toRealPath().toString())
                }
            val guest = SbxCli.guestBindPath(if (keepGuestPath) host else source)
            checkPath(source)
            checkPath(guest)
            return SbxWorkspaceBind(source, guest, readOnly)
        }
    }
}

/** Only explicit guest destinations need a link. The default is the physical workspace bind. */
internal fun SbxExtraMount.atSource(source: String): SbxExtraMount =
    copy(
        hostPath = source,
        sandboxPath = if (sandboxPath == hostPath) source else sandboxPath,
    )
