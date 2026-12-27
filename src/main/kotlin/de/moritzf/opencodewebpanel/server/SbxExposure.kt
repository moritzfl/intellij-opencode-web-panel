package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.progress.ProgressManager
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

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
            val shared =
                if (spec.shareHostOpencodeConfig) SbxCli.resolvedMountPath(hostConfigDir) else null
            fun requireSeparate(path: String) {
                if (shared == null) return
                require(
                    !SbxCli.mountsOverlap(shared.toString(), path) &&
                        !SbxCli.mountsOverlap(hostConfigDir.toString(), path),
                ) {
                    "$path overlaps the shared OpenCode config. Change the mount or turn off sharing."
                }
            }
            fun checkHost(path: String): Path {
                requireSeparate(path)
                val resolved = SbxCli.resolvedMountPath(Path.of(path))
                if (resolved.toString() != path) requireSeparate(resolved.toString())
                return resolved
            }
            // Validate before Apply or Reset can remove the old VM. Check guest links as well
            // as real host paths; both can cover the shared directory or one of its files.
            if (shared != null) {
                requireSeparate(root.toString())
                if (spec.persistSandboxSessions) {
                    checkHost(SbxCli.sandboxPersistDataHome(spec.name))
                    requireSeparate(SbxCli.persistSandboxGuestPath())
                }
                if (spec.protectSandboxFiles) {
                    SbxCli.sandboxProtectMounts(workspace, spec.kits, hostHome).forEach {
                        checkHost(it.hostPath)
                    }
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
                if (host.startsWith(root)) return@forEach
                val path = SbxCli.posixPath(host.toString())
                add(
                    if (mount.readOnly) "Host path mounted read-only: $path"
                    else "Host path mounted read-write: $path",
                )
            }
            if (shared != null)
                add("Host OpenCode config shared read-only: ${SbxCli.posixPath(shared.toString())}")
            spec.kits.forEach { ref ->
                // Kit YAML can grant network access and run setup in the VM. A local kit's
                // content is part of the grant, so editing it asks again before it is applied.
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
