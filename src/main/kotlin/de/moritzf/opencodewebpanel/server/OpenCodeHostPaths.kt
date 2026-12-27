package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import java.nio.file.Path

internal object OpenCodeHostPaths {
    /** The host CLI can override its config directory independently of sandbox sharing. */
    fun globalConfigDir(): Path =
        System.getenv("OPENCODE_CONFIG_DIR")?.takeIf(String::isNotBlank)?.let {
            Path.of(it).toAbsolutePath().normalize()
        } ?: SbxOpencodeConfigOverlay.hostConfigDir()

    fun pathHome(backendId: String): String? {
        return if (OpenCodeServerBackend.isNative(backendId)) {
            System.getProperty("user.home")
        } else {
            SbxCli.SANDBOX_HOME
        }
    }

    fun serverDirectory(
        backendId: String,
        hostDirectory: String?,
        locationDirectory: String? = null,
    ): String? {
        val directory = hostDirectory?.takeIf { it.isNotBlank() } ?: return null
        val mapped =
            if (OpenCodeServerBackend.isNative(backendId)) directory
            else SbxCli.guestBindPath(directory)
        // Use the server's spelling only for the configured working directory. The project root
        // can differ, e.g. when serve runs in a subdirectory or linked worktree.
        return locationDirectory?.takeIf { OpenCodeServerProtocol.isSameFilesystemPath(mapped, it) }
            ?: mapped
    }

    fun guestToHostPrefixes(
        backendId: String,
        projectDirectory: String?,
        mountedWorkspace: String? = projectDirectory,
    ): List<Pair<String, String>> {
        val dir = mountedWorkspace?.takeIf { it.isNotBlank() } ?: return emptyList()
        if (OpenCodeServerBackend.isNative(backendId)) return emptyList()
        val spec = (SbxLaunchSpec.inspect(dir) as? SbxLaunchSpecInspection.Valid)?.spec
        val extra = spec?.let { SbxCli.resolveExtraMounts(it.extraMounts, dir) }.orEmpty()
        val persist =
            spec
                ?.takeIf { it.persistSandboxSessions }
                ?.let { SbxCli.sandboxPersistDataHome(it.name) }
        return SbxCli.guestToHostPathMappings(dir, extra, persist)
    }

    /** Match a complete guest path segment. A more specific mount hides its parent's contents. */
    fun translateGuestPath(path: String, prefixes: List<Pair<String, String>>): String? {
        if (prefixes.isEmpty()) return null
        val posix = path.replace('\\', '/').trimEnd('/')
        var length = 0
        var result: String? = null
        for ((guest, host) in prefixes) {
            val prefix = guest.replace('\\', '/').trimEnd('/')
            if (prefix.length <= length || host.isBlank()) continue
            val drive =
                WINDOWS_HOST.containsMatchIn(prefix) ||
                    (WINDOWS_GUEST.containsMatchIn(prefix) && WINDOWS_HOST.containsMatchIn(host))
            if (!posix.equals(prefix, drive) && !posix.startsWith("$prefix/", drive)) continue
            length = prefix.length
            val suffix = posix.substring(length)
            val root = host.replace('\\', '/').trimEnd('/')
            result =
                if (suffix.isEmpty() && (root.isEmpty() || WINDOWS_HOST.matches(root))) "$root/"
                else root + suffix
        }
        return result
    }

    private val WINDOWS_HOST = Regex("^[A-Za-z]:(?:[\\\\/]|$)")
    private val WINDOWS_GUEST = Regex("^/[A-Za-z](?:/|$)")

    /** Host trees hidden from a guest by nested mounts cannot supply guessed files or classes. */
    fun shadowedRoots(prefixes: List<Pair<String, String>>): List<Path> = buildList {
        for ((guest, host) in prefixes) {
            val parent =
                translateGuestPath(guest, prefixes.filter { it.first.length < guest.length })
            val drive =
                if (WINDOWS_HOST.containsMatchIn(host))
                    OpenCodeServerProtocol.windowsDriveGuestToHost(guest)
                else null
            val path =
                runCatching {
                    Path.of(parent ?: drive ?: guest).normalize().takeUnless {
                        it == Path.of(host).normalize()
                    }
                }
                    .getOrNull() ?: continue
            add(path)
            // A symlink at the mount point hides only the link, never its target.
            if (!Files.isSymbolicLink(path)) {
                runCatching { path.toRealPath() }.getOrNull()?.takeIf { it != path }?.let(::add)
            }
        }
    }

    /** A mount can explicitly expose a host subtree; a symlink into a hidden tree cannot. */
    fun isShadowed(path: Path, hidden: List<Path>, explicitMount: Boolean = false): Boolean {
        if (hidden.isEmpty()) return false
        if (hidden.any(path::startsWith)) return !explicitMount
        val real = runCatching { path.toRealPath() }.getOrNull() ?: return true
        return hidden.any(real::startsWith)
    }

    /**
     * Resolve in the guest namespace before probing the host. Translating just the base misses a
     * nested mount. A relative name inside the base's own mount uses ordinary scoped resolution.
     */
    fun explicitMountPath(
        path: String,
        base: String?,
        prefixes: List<Pair<String, String>>,
        home: String?,
    ): String? {
        if (prefixes.isEmpty()) return null
        val name = OpenCodeServerProtocol.expandLeadingTilde(path, home).replace('\\', '/')
        val absolute = OpenCodeApiContract.isAbsoluteDirectory(name)
        val guest = if (absolute) name else "${base ?: return null}/$name"
        val normalized = runCatching { Path.of(guest).normalize() }.getOrNull() ?: return null
        val mapped =
            translateGuestPath(normalized.toString(), prefixes)
                ?: translateGuestPath(SbxCli.guestBindPath(normalized.toString()), prefixes)
        if (mapped == null) {
            // `..` can leave a nested mount for the unchanged primary workspace. Its parent
            // in the guest is unrelated to the parent of the host folder backing that mount.
            if (normalized.isAbsolute && translateGuestPath(guest, prefixes) != null)
                return normalized.toString()
            // `/src/X` can be project-relative. Keep an existing absolute target ahead of this
            // reading, but still apply nested mounts before considering suffix or index matches.
            if (
                absolute &&
                    path.startsWith('/') &&
                    !path.startsWith("//") &&
                    base != null &&
                    (!normalized.isAbsolute || !Files.exists(normalized))
            ) {
                return explicitMountPath(path.drop(1), base, prefixes, null)
            }
            return null
        }
        if (!absolute && base != null) {
            val hostBase = translateGuestPath(base, prefixes) ?: base
            val ordinary = runCatching { Path.of(hostBase).resolve(name).normalize() }.getOrNull()
            if (ordinary != null && ordinary == runCatching { Path.of(mapped) }.getOrNull())
                return null
        }
        return mapped
    }
}
