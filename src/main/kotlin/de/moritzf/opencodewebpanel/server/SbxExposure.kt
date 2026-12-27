package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.TreeMap

/**
 * What a project spec lets its sandbox reach beyond the project tree. A committed
 * `opencode-sbx.yaml` comes from whoever last pushed it, so creating (or extending) a VM from a
 * spec with such grants needs one explicit acknowledgement per distinct set of grants.
 */
internal data class SbxExposure(
    val items: List<String>,
    val fingerprint: String,
    private val includesKits: Boolean = false,
    private val includesMcp: Boolean = false,
    private val sharesConfig: Boolean = false,
) {
    val isEmpty: Boolean
        get() = items.isEmpty()

    fun reviewMessage(): String = buildString {
        append("The sandbox gets access beyond the project:\n")
        append(items.joinToString("\n") { "• $it" })
        if (sharesConfig) {
            append(
                "\n\nThe sandbox can read the entire config folder, including any credentials in its files.",
            )
        }
        if (includesMcp) {
            append("\n\nAny process in the sandbox can connect to this IDE port. ")
            append("Exposed tools can change open projects and run commands. ")
            append("Docker may keep the network rule after OpenCode stops.")
        }
        if (includesKits) append("\n\nKits can grant network access and run setup inside the VM.")
    }

    companion object {
        fun of(
            spec: SbxLaunchSpec,
            workspace: String,
            hostHome: String = System.getProperty("user.home").orEmpty(),
            hostConfigDir: Path = SbxOpencodeConfigOverlay.hostConfigDir(),
            activeStore: SbxExtraMount? = null,
            mcpStatus: () -> IntellijMcpServerStartupStatus =
                IntellijMcpServerStartup::currentStatus,
        ): SbxExposure {
            val items = ArrayList<String>()
            val digest = MessageDigest.getInstance("SHA-256")
            fun add(item: String, extra: String = "", key: String = item) {
                items += item
                digest.update(key.toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
                digest.update(extra.toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
            }
            // Docker grants TCP access to the whole VM. An unavailable transport grants nothing;
            // the first start with a usable endpoint must review its actual port.
            val port =
                if (spec.enableIntellijMcp) mcpStatus().endpointFor(spec.openCodeVersion)?.port
                else null
            if (port != null) {
                add(
                    "IntelliJ MCP: localhost:$port on this computer",
                    key = "intellij-mcp:tcp:localhost:$port",
                )
            }
            val root by lazy { Path.of(workspace).toRealPath() }
            SbxWorkspaceBind.checkPath(workspace)
            // A legacy spec may live outside the launcher directory until the next start.
            val control = SbxLaunchSpec.projectControlDir(workspace)
            require(
                Files.notExists(control, NOFOLLOW_LINKS) ||
                    Files.isDirectory(control, NOFOLLOW_LINKS),
            ) {
                "The sandbox launcher needs a project folder without symbolic links at $control."
            }
            val shared =
                if (spec.shareHostOpencodeConfig) SbxCli.resolvedMountPath(hostConfigDir) else null
            if (shared != null) {
                SbxWorkspaceBind.checkPath(hostConfigDir.toString())
                SbxWorkspaceBind.checkPath(shared.toString())
            }
            fun separateFromConfig(path: String) {
                if (shared == null) return
                require(
                    !SbxCli.mountsOverlap(shared.toString(), path) &&
                        !SbxCli.mountsOverlap(hostConfigDir.toString(), path),
                ) {
                    "$path overlaps the shared OpenCode config. Change the mount or turn off sharing."
                }
            }
            val requested = SbxSessionStore.requested(spec)
            // A hand-written name can select a folder containing another project's sign-ins.
            val storePaths = mutableSetOf<String>()
            for (mount in listOfNotNull(requested, activeStore).distinct()) {
                val store = SbxSessionStore.checkDirectory(mount, mustExist = mount == activeStore)
                val resolved = SbxCli.resolvedMountPath(store).toString()
                SbxWorkspaceBind.checkPath(resolved)
                SbxWorkspaceBind.checkPath(mount.hostPath)
                if (mount == requested && spec.name != SbxCli.sandboxName(workspace)) {
                    add(
                        "Sandbox conversations and sign-ins (read-write): ${SbxCli.posixPath(resolved)}",
                    )
                }
                storePaths += store.toString()
                storePaths += resolved
                storePaths += mount.sandboxPath
            }
            storePaths.forEach(::separateFromConfig)
            fun requireSeparate(path: String) {
                separateFromConfig(path)
                require(storePaths.none { SbxCli.mountsOverlap(it, path) }) {
                    "$path overlaps the sandbox conversation storage. Choose a different mount."
                }
            }
            fun checkHost(path: String): Path {
                requireSeparate(path)
                val resolved = SbxCli.resolvedMountPath(Path.of(path))
                if (resolved.toString() != path) requireSeparate(resolved.toString())
                return resolved
            }
            // Validate the replacement before Apply or Reset can remove the old VM.
            val layout = MountLayout()
            layout.add(SbxExtraMount(workspace, workspace), checkHost(workspace))
            if (spec.protectSandboxFiles) {
                SbxCli.sandboxProtectMounts(workspace, spec.kits, hostHome).forEach {
                    val host = checkHost(it.hostPath)
                    layout.add(it, host)
                    // A kit alias can move to another folder with the same contents.
                    if (!host.startsWith(root))
                        add("Kit folder mounted read-only: ${SbxCli.posixPath(host.toString())}")
                }
            }
            SbxCli.resolveExtraMounts(spec.extraMounts, workspace, hostHome).forEach { mount ->
                // A redundant entry at this exact path is replaced by the one read-only bind.
                if (
                    shared != null &&
                        Path.of(mount.hostPath) == hostConfigDir &&
                        mount.hostPath == mount.sandboxPath
                )
                    return@forEach
                val host = checkHost(mount.hostPath)
                if (mount.hostPath != mount.sandboxPath) requireSeparate(mount.sandboxPath)
                if (Files.exists(host)) layout.add(mount, host)
                if (host.startsWith(root)) return@forEach
                val path = SbxCli.posixPath(host.toString())
                add(
                    if (mount.readOnly) "Host path mounted read-only: $path"
                    else "Host path mounted read-write: $path",
                )
            }
            layout.checkLinks(spec)
            if (shared != null)
                add("Host OpenCode config shared read-only: ${SbxCli.posixPath(shared.toString())}")
            spec.kits.forEach { ref ->
                // Kit YAML can grant network access and run setup in the VM. A local kit's
                // content is part of the grant, so editing it asks again before it is applied.
                SbxCli.localKitProblem(ref, workspace, hostHome)?.let { problem ->
                    throw IllegalArgumentException("Kit $ref: $problem")
                }
                add("Kit: $ref", localKitDigest(ref, workspace, hostHome))
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            return SbxExposure(
                items,
                if (items.isEmpty()) "" else hex,
                includesKits = spec.kits.isNotEmpty(),
                includesMcp = port != null,
                sharesConfig = shared != null,
            )
        }

        /** One Docker bind per host. Several guest links may share the same bind and mode. */
        private class MountLayout {
            private val hosts = HashMap<Path, String>()
            private val guests = TreeMap<String, Pair<String, Boolean>>()
            private val links = HashSet<String>()

            fun add(mount: SbxExtraMount, resolved: Path) {
                val host = SbxCli.posixPath(mount.hostPath)
                val previous = hosts.putIfAbsent(resolved, host)
                require(previous == null || previous == host) {
                    "Conflicting mounts at $previous and $host. Use one path for the same host folder."
                }
                val physical = SbxCli.posixPath(resolved.toString())
                SbxWorkspaceBind.checkPath(physical)
                val bind = SbxCli.normalizedGuestPath(physical)
                val link = SbxCli.normalizedGuestPath(mount.atSource(physical).sandboxPath)
                val source = host to mount.readOnly
                for (key in listOf(bind, link)) {
                    val existing = guests.putIfAbsent(key, source)
                    require(existing == null || existing == source) {
                        "Conflicting mounts at $key. Use one host path and access mode."
                    }
                }
                if (bind != link) links.add(link)
            }

            fun checkLinks(spec: SbxLaunchSpec) {
                if (links.isEmpty()) return
                val selected = spec.workingDirectoryPath().normalize()
                val directories =
                    listOf(selected, SbxCli.resolvedMountPath(selected)).map {
                        SbxCli.normalizedGuestPath(it.toString())
                    }
                for (link in links) {
                    val prefix = "$link/"
                    // The first sorted key at or after the prefix catches any descendant.
                    require(
                        link != "/" &&
                            guests.ceilingKey(prefix)?.startsWith(prefix) != true &&
                            directories.none { it == link || it.startsWith(prefix) },
                    ) {
                        "The mount at $link would hide another mount or the working directory. Choose a different sandbox path."
                    }
                }
            }
        }

        internal fun localKitDigest(
            ref: String,
            workspace: String,
            hostHome: String,
            maxEntries: Int = 10_000,
            maxBytes: Long = 64L * 1024 * 1024,
        ): String {
            if (!SbxCli.isLocalKitRef(ref)) return ""
            val base = Path.of(workspace).resolve(SbxCli.expandUserHome(ref, hostHome)).normalize()
            val files = ArrayList<Path>()
            // Follow links because sbx can consume their targets. Cycles, missing targets and
            // unreadable inputs must fail, never produce a reusable partial consent digest.
            Files.walk(base, FileVisitOption.FOLLOW_LINKS).use { stream ->
                val iterator = stream.iterator()
                var entries = 0
                while (iterator.hasNext()) {
                    ProgressManager.checkCanceled()
                    if (++entries > maxEntries)
                        throw IOException(
                            "Kit $ref exceeds $maxEntries entries; cannot verify consent.",
                        )
                    val path = iterator.next()
                    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
                    when {
                        attributes.isRegularFile -> files.add(path)
                        attributes.isDirectory -> Unit
                        else -> throw IOException("Unsupported kit input: $path")
                    }
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            var bytes = 0L
            files.sorted().forEach { file ->
                digest.update(base.relativize(file).toString().toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
                // Hash each file separately so embedded delimiters cannot alias file boundaries.
                val content = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(file).use { input ->
                    while (true) {
                        ProgressManager.checkCanceled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        if (bytes > maxBytes)
                            throw IOException(
                                "Kit $ref exceeds $maxBytes bytes; cannot verify consent.",
                            )
                        content.update(buffer, 0, count)
                    }
                }
                digest.update(content.digest())
                digest.update(0)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
