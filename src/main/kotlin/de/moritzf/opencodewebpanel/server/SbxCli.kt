package de.moritzf.opencodewebpanel.server

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import de.moritzf.opencodewebpanel.configuration.SbxSettingsValues
import de.moritzf.opencodewebpanel.configuration.portablePathSeparators
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

internal data class SbxExtraMount
@JvmOverloads
constructor(
    val hostPath: String,
    val sandboxPath: String,
    val readOnly: Boolean = false,
)

internal data class SbxPortMapping(
    val hostIp: String,
    val hostPort: Int,
    val sandboxPort: Int,
    val protocol: String,
) {
    val acceptsIpv4Tcp: Boolean
        get() =
            protocol.equals("tcp4", ignoreCase = true) || protocol.equals("tcp", ignoreCase = true)
}

internal data class SbxSandboxListEntry(
    val name: String,
    val id: String,
    val agent: String,
    val status: String,
    val ports: List<SbxPortMapping>,
    val workspaces: List<String>,
    /** A partial list is useful in diagnostics but cannot confirm the destination of a probe. */
    val portsComplete: Boolean = true,
) {
    /** A nested kit or second project may also be mounted. Require one writable project bind. */
    fun canRunOpenCode(workspace: String): Boolean =
        agent == SbxCli.AGENT &&
            SbxCli.isValidSandboxName(name) &&
            SbxCli.hasExactWorkspace(workspaces, workspace, readOnly = false)
}

internal data class SbxSandboxRecord(
    val sandboxId: String,
    val name: String,
    val agent: String,
    val workspace: String,
    val kits: String = "",
    val shareHostConfig: Boolean = false,
    val hostPort: Int? = null,
    val createSnapshot: String = "",
    val adopted: Boolean = false,
    /** The `sbx create` agent argument ([SbxCli.agentFor]); blank for records of older releases. */
    val openCodeImage: String = "",
    /** A create argument alone cannot establish that the guest uses this store. */
    val sessionStoreLinked: Boolean = false,
) {
    fun matches(entry: SbxSandboxListEntry): Boolean {
        return sandboxId == entry.id
    }

    /** ID establishes ownership. A command addressed by name also needs a verified destination. */
    fun canAddress(entry: SbxSandboxListEntry) =
        matches(entry) && entry.name == name && entry.canRunOpenCode(workspace)

    /** A stopped VM has no live version. Only a recorded create argument identifies its kit. */
    val kitVersion: SbxOpenCodeVersion?
        get() =
            when {
                openCodeImage.isBlank() -> null
                openCodeImage == SbxCli.V1_KIT -> SbxOpenCodeVersion.V1
                else -> SbxOpenCodeVersion.V2
            }

    fun requiresKitChange(wanted: SbxOpenCodeVersion) = kitVersion?.let { it != wanted } == true
}

/**
 * Argv builders and JSON parsers for the Docker Sandboxes (`sbx`) CLI. Never `shell=true`. Password
 * and config overlay travel as ProcessBuilder env with bare `-e KEY` only.
 */
internal object SbxCli {
    const val DEFAULT_EXECUTABLE = SbxSettingsValues.DEFAULT_EXECUTABLE

    /**
     * Built-in agent name. sbx resolves it to Docker's latest published `docker.io/sbx/opencode`
     * kit (OpenCode 2); `sbx ls` reports it for both kits below.
     */
    const val AGENT = "opencode"

    /**
     * Docker's published OpenCode 1.x kit. The tag is fixed; Upgrade OpenCode updates the binary
     * inside the VM (npm), as with the earlier 1.x template.
     */
    const val V1_KIT = "docker.io/sbx/opencode:1.18.31"

    /** First release with Docker's v3 OpenCode kits; older ones only know the retired template. */
    const val MINIMUM_SBX_VERSION = "0.51.0"

    /** Docker's OpenCode kit repository; the 2.x agent is its `latest` tag. */
    const val OPENCODE_IMAGE_REPOSITORY = "docker.io/sbx/opencode"
    const val LATEST_IMAGE = "latest"

    /**
     * The `sbx create` agent argument for [version]. [image] pins Docker's OpenCode 2 image to a
     * tag or `sha256:` digest, a way out when `latest` breaks; sbx reports either as the `opencode`
     * agent.
     */
    fun agentFor(version: SbxOpenCodeVersion, image: String? = null): String =
        when {
            version != SbxOpenCodeVersion.V2 -> V1_KIT
            image == null -> AGENT
            IMAGE_DIGEST.matches(image) -> "$OPENCODE_IMAGE_REPOSITORY@$image"
            else -> "$OPENCODE_IMAGE_REPOSITORY:$image"
        }

    /** Blank and `latest` follow Docker's latest image (null). */
    fun normalizeOpenCodeImage(raw: String?): String? =
        raw?.trim()?.takeUnless { it.isEmpty() || it == LATEST_IMAGE }

    /** Why [image] cannot pin [version]'s Docker image, or null. */
    fun openCodeImageProblem(image: String?, version: SbxOpenCodeVersion): String? {
        if (image == null) return null
        if (version != SbxOpenCodeVersion.V2) {
            return "openCodeImage applies only to openCodeVersion 2.x"
        }
        if (!IMAGE_TAG.matches(image) && !IMAGE_DIGEST.matches(image)) {
            return "openCodeImage must be a Docker tag such as 2.2.7 or a sha256: digest"
        }
        val major = RELEASE_IMAGE_TAG.matchEntire(image)?.groupValues?.get(1)
        if (major != null && major.toIntOrNull() != 2)
            return "openCodeImage $image is not an OpenCode 2 image"
        return null
    }

    /** Short form for messages: `latest`, the tag, or an abbreviated digest. */
    fun openCodeImageLabel(image: String?): String =
        when {
            image == null -> LATEST_IMAGE
            IMAGE_DIGEST.matches(image) -> image.take("sha256:".length + 12) + "…"
            else -> image
        }

    private val IMAGE_TAG = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
    private val IMAGE_DIGEST = Regex("sha256:[0-9a-f]{64}")
    private val RELEASE_IMAGE_TAG = Regex("""(\d+)\.\d+\.\d+""")

    const val DEFAULT_MEMORY = SbxSettingsValues.DEFAULT_MEMORY
    const val DEFAULT_CPUS = SbxSettingsValues.DEFAULT_CPUS
    const val NAME_PREFIX = "ide-ocwp-"
    const val OPENCODE_CONFIG_CONTENT_ENV = "OPENCODE_CONFIG_CONTENT"
    const val OPENCODE_AUTH_CONTENT_ENV = "OPENCODE_AUTH_CONTENT"

    /** MCP defaults passed to the guest separately from the kit's own inline settings. */
    const val CONFIG_OVERLAY_ENV = "OCWP_CONFIG_OVERLAY"
    const val DATA_DIR_ENV = "OCWP_DATA_DIR"
    const val SANDBOX_HOME = "/home/agent"

    const val PROJECT_CONTROL_DIR = "opencode-sbx"
    const val NETWORK_KIT_DIR = "opencode-network-kit"
    /** Descriptor names sbx accepts in a kit folder, preferred first. */
    val KIT_SPEC_NAMES = listOf("spec.yaml", "spec.yml")

    /** Common provider hosts that Docker's OpenCode kits (1.x and 2.x) do not already allow. */
    val NETWORK_KIT_HOST_PRESETS =
        listOf(
            "Mistral" to "api.mistral.ai",
            "GitHub Models" to "models.github.ai",
            "DeepSeek" to "api.deepseek.com",
            "Together" to "api.together.xyz",
            "Fireworks" to "api.fireworks.ai",
            "Ollama Cloud" to "ollama.com",
        )
    private val SERVE_FLAGS =
        listOf(
            "serve",
            "--hostname",
            OpenCodeServerProtocol.SANDBOX_SERVE_HOST,
            "--port",
            OpenCodeServerProtocol.SANDBOX_SERVE_PORT.toString(),
            "--print-logs",
        )

    /**
     * Both kits read OPENCODE_CONFIG after global files and before the project's own definitions.
     * Leave OPENCODE_CONFIG_CONTENT (including Docker's tool permissions) untouched. Unlink the
     * empty tmpfs file before writing any data. The read descriptor survives exec and lets the CLI
     * reopen the same snapshot on config reload. Its last close frees the anonymous file.
     */
    private val GUEST_SERVE_WITH_OVERLAY =
        $$"""
        set -eu
        if [ -n "${OPENCODE_CONFIG:-}" ]; then
          echo 'The sandbox already sets OPENCODE_CONFIG. Remove it from the kit or turn off IntelliJ MCP and config sharing in This Project.' >&2
          exit 1
        fi
        file=$(mktemp /dev/shm/ocwp.XXXXXXXXXX)
        exec 9<"$file"
        exec 8>"$file"
        rm -- "$file"
        printf '%s\n' "$OCWP_CONFIG_OVERLAY" >&8
        exec 8>&-
        unset OCWP_CONFIG_OVERLAY
        export OPENCODE_CONFIG=/proc/$$/fd/9
        exec opencode "$@"
        """
            .trimIndent()

    /**
     * Docker's 2.x kit installs OpenCode under /opt/opencode, which `opencode upgrade` does not
     * recognize as an install method. OpenCode's own installer (`--method curl`) puts the release
     * in ~/.opencode/bin; a link in ~/.local/bin, first on the kit's PATH, makes serve, the TUI,
     * ACP and the standalone launcher run it. The link is only set when the installer ran (its copy
     * changed) or already set, so a stale copy never replaces the kit's binary.
     */
    private val GUEST_UPGRADE_V2 =
        $$"""
        installed="$HOME/.opencode/bin/opencode"
        link="$HOME/.local/bin/opencode"
        before=$("$installed" --version </dev/null 2>/dev/null || true)
        opencode upgrade --method curl --print-logs </dev/null || exit $?
        after=$("$installed" --version </dev/null 2>/dev/null || true)
        if [ -n "$after" ] && { [ -L "$link" ] || [ "$after" != "$before" ]; }; then
          mkdir -p "${link%/*}" && ln -sfn "$installed" "$link" || exit 1
        fi
        hash -r 2>/dev/null || true
        if [ -L "$link" ] && [ "$(command -v opencode)" != "$link" ]; then
          echo "The upgraded OpenCode in $installed is not first on the sandbox PATH; opencode runs $(command -v opencode)." >&2
          exit 1
        fi
        opencode --version </dev/null
        """
            .trimIndent()

    private const val SERVE_PKILL_PATTERN =
        $$"[o]pencode serve --hostname $${OpenCodeServerProtocol.SANDBOX_SERVE_HOST} " +
            $$"--port $${OpenCodeServerProtocol.SANDBOX_SERVE_PORT} --print-logs"

    fun sandboxIdentityPath(
        canonicalDirectory: String,
        osName: String = System.getProperty("os.name").orEmpty(),
    ): String {
        val posix = posixPath(canonicalDirectory)
        if (!osName.lowercase(java.util.Locale.ROOT).contains("win")) return canonicalDirectory
        val msys = Regex("^/([A-Za-z])(/.*)?$").matchEntire(posix)
        if (msys != null) {
            return msys.groupValues[1].uppercase(java.util.Locale.ROOT) +
                ":" +
                msys.groupValues.getOrElse(2) { "" }
        }
        if (posix.length >= 2 && posix[1] == ':') {
            return posix[0].uppercaseChar() + posix.substring(1)
        }
        return posix
    }

    fun sandboxName(
        canonicalDirectory: String,
        osName: String = System.getProperty("os.name").orEmpty(),
    ): String {
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(
                    sandboxIdentityPath(canonicalDirectory, osName)
                        .toByteArray(StandardCharsets.UTF_8),
                )
        val hex = digest.joinToString("") { byte -> "%02x".format(byte) }.take(12)
        return NAME_PREFIX + hex
    }

    fun parseMemory(value: String?): String? = SbxSettingsValues.parseMemory(value)

    fun parseCpus(value: String?): String? = SbxSettingsValues.parseCpus(value)

    fun sanitizeMemory(value: String?): String = SbxSettingsValues.sanitizeMemory(value)

    fun sanitizeCpus(value: String?): String = SbxSettingsValues.sanitizeCpus(value)

    /**
     * Names are joined into host paths; keep this in sync with the launcher's `valid_sandbox_name`.
     */
    fun isValidSandboxName(name: String): Boolean {
        if (name.equals("default", ignoreCase = true)) return false
        if (name.length !in 2..63) return false
        if (java.io.File.separatorChar == '\\' && WINDOWS_DEVICE.matches(name.substringBefore('.')))
            return false
        return name.split('.').all { label ->
            label.isNotEmpty() &&
                label.first().isAsciiLetterOrDigit() &&
                label.last().isAsciiLetterOrDigit() &&
                label.all { it.isAsciiLetterOrDigit() || it == '-' }
        }
    }

    private val WINDOWS_DEVICE = Regex("con|prn|aux|nul|com[1-9]|lpt[1-9]", RegexOption.IGNORE_CASE)

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    private fun requireValidSandboxName(name: String): String {
        require(isValidSandboxName(name)) { "Invalid sandbox name: $name" }
        return name
    }

    fun buildCreateCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        workspace: String,
        memory: String = DEFAULT_MEMORY,
        cpus: String = DEFAULT_CPUS,
        inVmPort: Int = OpenCodeServerProtocol.SANDBOX_SERVE_PORT,
        hostPort: Int? = null,
        extraWorkspaces: List<String> = emptyList(),
        kits: List<String> = emptyList(),
        agent: String = AGENT,
    ): List<String> {
        val command =
            mutableListOf(
                executable,
                "create",
                "--name",
                name,
                "--memory",
                memory,
                "--cpus",
                cpus,
                "--publish",
                publishSpec(hostPort, inVmPort),
            )
        kits
            .filter { it.isNotBlank() }
            .forEach { ref ->
                // sbx create parses each --kit as CSV. Keep one field per reviewed reference.
                // The positional reference in `kit add` stays literal.
                val field =
                    if (',' in ref || '"' in ref) "\"${ref.replace("\"", "\"\"")}\"" else ref
                command += listOf("--kit", field)
            }
        command += listOf(agent, workspace)
        command += extraWorkspaces.filter { it.isNotBlank() && it != workspace }
        return command
    }

    fun normalizeLineList(text: String?): String = SbxSettingsValues.normalizeLineList(text)

    fun parseKitRefs(
        text: String?,
        home: String = System.getProperty("user.home").orEmpty(),
    ): List<String> {
        return parseLineList(text)
            .map { raw -> posixPath(if (raw.startsWith("~")) expandUserHome(raw, home) else raw) }
            .distinct()
    }

    fun posixPath(path: String): String = portablePathSeparators(path)

    /** Both host cells and project YAML accept sbx's `path:ro` shorthand. */
    fun withoutReadOnlySuffix(path: String): String =
        if (path.length > 3 && path.endsWith(":ro", ignoreCase = true)) path.dropLast(3) else path

    /**
     * In-guest spelling of a host bind. sbx mounts workspaces at the host path; Windows drives
     * become `/c/...`.
     */
    fun guestBindPath(hostPath: String): String {
        val posix = posixPath(hostPath)
        if (posix.length >= 3 && posix[0].isLetter() && posix[1] == ':' && posix[2] == '/') {
            return "/${posix[0].lowercaseChar()}${posix.substring(2)}"
        }
        return posix
    }

    /**
     * Guest path prefix → host path prefix, longest guest first. Extra mounts may alias
     * `/home/agent/docs` onto a different host folder; Windows primary workspaces appear as
     * `/c/Users/...` in the VM.
     */
    fun guestToHostPathMappings(
        primaryWorkspace: String,
        extraMounts: List<SbxExtraMount> = emptyList(),
        persistHostPath: String? = null,
        includeIdentity: Boolean = false,
    ): List<Pair<String, String>> {
        val maps = LinkedHashMap<String, String>()
        fun add(guest: String, host: String) {
            val prefix = posixPath(guest).trimEnd('/')
            val mapped = posixPath(host).trimEnd('/')
            if (prefix.isBlank() || mapped.isBlank() || (!includeIdentity && prefix == mapped))
                return
            maps.putIfAbsent(prefix, mapped)
        }
        add(guestBindPath(primaryWorkspace), primaryWorkspace)
        extraMounts.forEach { mount ->
            add(mount.sandboxPath, mount.hostPath)
            add(guestBindPath(mount.hostPath), mount.hostPath)
        }
        persistHostPath
            ?.takeIf { it.isNotBlank() }
            ?.let { host ->
                add(persistSandboxGuestPath(), host)
                add(guestBindPath(host), host)
            }
        return maps.entries.map { it.key to it.value }.sortedByDescending { it.first.length }
    }

    fun workspaceHostPath(arg: String): String =
        requireNotNull(SbxWorkspaceBind.parse(arg)) { "Invalid sandbox workspace: $arg" }.source

    /**
     * Differences between the running VM and the spec that only a new VM can apply. Start never
     * acts on them by itself: a pulled spec must not silently delete VM-only data.
     *
     * [desiredMounts] are the spec's extra mounts plus the shared config mount; [pluginMounts] are
     * the plugin's own workspaces (protect overlays, persist store). [legacyGuestOpenCodePath]
     * marks a VM that older releases gave a plugin-installed OpenCode 2; with [openCodeVersion] 2.x
     * it must move to Docker's kit, while 1.x never launched that copy.
     */
    fun recreateReasons(
        record: SbxSandboxRecord,
        listedWorkspaces: List<String>,
        workspace: String,
        kitsText: String,
        shareHostConfig: Boolean,
        desiredMounts: List<SbxExtraMount>,
        pluginMounts: List<SbxExtraMount>,
        sharedConfigPath: String?,
        legacyGuestOpenCodePath: String? = null,
        openCodeVersion: SbxOpenCodeVersion = SbxOpenCodeVersion.V2,
    ): List<String> {
        val reasons = ArrayList<String>()
        // Even adopted VMs must satisfy the read-only promise before we use their config.
        if (sharedConfigPath != null && !hasReadOnlyWorkspace(listedWorkspaces, sharedConfigPath))
            reasons += SHARED_CONFIG_REQUIRED
        if (record.adopted) return reasons
        if (record.requiresKitChange(openCodeVersion)) {
            reasons += "OpenCode ${openCodeVersion.yamlValue()} requires a different Docker kit"
        }
        val legacyGuestOpenCode =
            openCodeVersion == SbxOpenCodeVersion.V2 &&
                legacyGuestOpenCodePath != null &&
                listedWorkspaces.any {
                    sameMountHost(workspaceHostPath(it), legacyGuestOpenCodePath)
                }
        if (legacyGuestOpenCode) {
            reasons +=
                "OpenCode 2 now comes from Docker's sandbox kit; this VM still runs the plugin-installed copy"
        }
        val installedKits = parseLineList(record.kits)
        val desiredKits = parseLineList(kitsText)
        if (
            desiredKits.size < installedKits.size ||
                desiredKits.take(installedKits.size) != installedKits
        ) {
            reasons += "kits were removed or reordered"
        }
        if (record.shareHostConfig != shareHostConfig) {
            reasons +=
                if (shareHostConfig) "host OpenCode config sharing was turned on"
                else "host OpenCode config sharing was turned off"
        }
        for (mount in extraMountsForCreate(desiredMounts, workspace)) {
            if (sharedConfigPath != null && mount.hostPath == posixPath(sharedConfigPath)) continue
            val host =
                SbxWorkspaceBind.forPath(mount.hostPath, mount.readOnly, keepGuestPath = false)
                    .source
            val attached = exactWorkspace(listedWorkspaces, host)
            if (attached == null) {
                reasons +=
                    if (listedWorkspaces.any { sameMountHost(workspaceHostPath(it), host) })
                        "mount $host needs one unambiguous bind at that path"
                    else "new mount $host"
                continue
            }
            if (attached.readOnly != mount.readOnly) {
                reasons +=
                    if (mount.readOnly) "mount ${mount.hostPath} should be read-only"
                    else "mount ${mount.hostPath} should be writable"
            }
        }
        val known =
            (desiredMounts + pluginMounts).map { it.hostPath } +
                workspace +
                listOfNotNull(legacyGuestOpenCodePath)
        for (attached in listedWorkspaces) {
            val bind = SbxWorkspaceBind.parse(attached) ?: return listOf("invalid sandbox mount")
            if (bind.readOnly) continue
            val host = bind.source
            if (known.none { sameMountHost(it, host) }) {
                reasons += "mount $host was removed but is still writable in the VM"
            }
        }
        return reasons
    }

    /** Kit v3 mixin: Docker's OpenCode kits are v3, and sbx refuses to mix them with v1/v2 kits. */
    fun networkKitTemplateYaml(): String {
        val out = StringBuilder()
        out.append("schemaVersion: \"3\"\n")
        out.append("kind: mixin\n")
        out.append("displayName: OpenCode extra network\n")
        out.append(
            "description: Uncomment hosts this sandbox should reach, then recreate the sandbox.\n",
        )
        out.append("capabilities:\n")
        out.append("  - type: com.docker.sandbox/network-policy@1\n")
        out.append("    config:\n")
        out.append("      runtime:\n")
        out.append("        allow:\n")
        val comment = "          #"
        out.append("$comment Uncomment what this sandbox should reach, then recreate it.\n")
        out.append(
            "$comment Docker's OpenCode kits already allow OpenAI, Anthropic, Google, xAI, Groq,\n",
        )
        out.append("$comment OpenRouter, GitHub Copilot, opencode.ai and registry.npmjs.org.\n")
        out.append("$comment\n")
        out.append(
            "$comment All outbound TCP: uncomment ALL THREE lines (hostnames, IPv4 and IPv6).\n",
        )
        out.append(
            "$comment This also permits local-network TCP access. UDP and ICMP remain blocked.\n",
        )
        out.append(
            "$comment CIDRs alone do not allow hostname requests such as api.mistral.ai:443.\n",
        )
        out.append("$comment - \"*\"\n")
        out.append("$comment - 0.0.0.0/0\n")
        out.append("$comment - \"::/0\"\n")
        out.append("$comment\n")
        out.append(
            "$comment Local-network additions (loopback + RFC1918), NOT a local-only restriction.\n",
        )
        out.append("$comment Existing global/agent-kit internet allows still apply.\n")
        out.append("$comment - localhost\n")
        out.append("$comment - 127.0.0.1\n")
        out.append("$comment - ::1\n")
        out.append("$comment - 10.0.0.0/8\n")
        out.append("$comment - 172.16.0.0/12\n")
        out.append("$comment - 192.168.0.0/16\n")
        out.append("$comment\n")
        out.append("$comment Individual hosts:\n")
        NETWORK_KIT_HOST_PRESETS.forEach { (label, host) ->
            out.append("$comment - ").append(host).append("  # ").append(label).append('\n')
        }
        return out.toString()
    }

    fun networkKitRef(): String = posixPath("./$PROJECT_CONTROL_DIR/$NETWORK_KIT_DIR")

    fun parseLineList(text: String?): List<String> = SbxSettingsValues.parseLineList(text)

    fun extraMountHostPaths(mounts: List<SbxExtraMount>, primaryWorkspace: String): List<String> {
        return extraMountsForCreate(mounts, primaryWorkspace).map { it.hostPath }
    }

    fun extraMountCreateArgs(
        mounts: List<SbxExtraMount>,
        primaryWorkspace: String,
        fixedGuestPaths: Set<String> = emptySet(),
    ): List<String> =
        extraMountsForCreate(mounts, primaryWorkspace).map { mount ->
            SbxWorkspaceBind.forPath(
                    mount.hostPath,
                    mount.readOnly,
                    mount.hostPath in fixedGuestPaths,
                )
                .argument
        }

    fun isLocalKitRef(ref: String): Boolean {
        val trimmed = posixPath(ref)
        if (trimmed.isBlank()) return false
        if (trimmed.startsWith("git+", ignoreCase = true)) return false
        if ("://" in trimmed) return false
        if (trimmed == "." || trimmed == "..") return true
        if (trimmed.startsWith("./") || trimmed.startsWith("../")) return true
        if (trimmed.startsWith("/") || trimmed.startsWith("~")) return true
        return trimmed.length >= 3 &&
            trimmed[0].isLetter() &&
            trimmed[1] == ':' &&
            trimmed[2] == '/'
    }

    /** Where a kit reference comes from, for the settings table. */
    enum class KitSource {
        LOCAL,
        GIT,
        REGISTRY,
    }

    fun kitSource(ref: String): KitSource =
        when {
            isLocalKitRef(ref) -> KitSource.LOCAL
            posixPath(ref).startsWith("git+", ignoreCase = true) -> KitSource.GIT
            else -> KitSource.REGISTRY
        }

    /** The host path a local kit reference names; null for Git and registry references. */
    fun localKitPath(
        ref: String,
        workspace: String,
        hostHome: String = System.getProperty("user.home").orEmpty(),
    ): Path? {
        if (!isLocalKitRef(ref)) return null
        return runCatching {
            Path.of(workspace).resolve(expandUserHome(posixPath(ref), hostHome)).normalize()
        }
            .getOrNull()
    }

    /** The descriptor of a local kit folder (`spec.yaml`, or sbx's other spelling `spec.yml`). */
    fun localKitSpecFile(kit: Path): Path? =
        KIT_SPEC_NAMES.map { kit.resolve(it) }.firstOrNull { Files.isRegularFile(it) }

    /**
     * Why sbx would refuse a local kit reference, or null. sbx loads a folder that holds a
     * descriptor, or a ZIP file (`sbx kit validate`, verified on 0.53).
     */
    fun localKitProblem(
        ref: String,
        workspace: String,
        hostHome: String = System.getProperty("user.home").orEmpty(),
    ): String? {
        if (!isLocalKitRef(ref)) return null
        val path = localKitPath(ref, workspace, hostHome) ?: return "Not a usable path"
        val shown = posixPath(path.toString())
        return when {
            Files.isDirectory(path) ->
                if (localKitSpecFile(path) != null) null
                else "No ${KIT_SPEC_NAMES.first()} in this folder: $shown"
            Files.isRegularFile(path) ->
                if (isKitArchive(path)) null
                else "Not a kit: choose the kit's folder or a .zip file"
            else -> "Not on this computer: $shown"
        }
    }

    fun isKitArchive(path: Path): Boolean =
        path.fileName?.toString().orEmpty().endsWith(".zip", ignoreCase = true)

    /** A chosen descriptor stands for the kit folder that holds it. */
    fun kitPathForChosenFile(chosen: Path): Path =
        if (chosen.fileName?.toString() in KIT_SPEC_NAMES && Files.isRegularFile(chosen))
            chosen.parent ?: chosen
        else chosen

    /**
     * How to write a chosen host path into the project spec so it also works for a colleague:
     * relative to the project when inside it, `~` when under the home folder. [realPath] is the
     * chosen path with links resolved, since the project root is stored that way.
     */
    fun portableHostPath(
        path: String,
        workspace: String?,
        home: String = System.getProperty("user.home").orEmpty(),
        realPath: String? = null,
    ): String {
        // A root keeps its slash: "D:" alone would be relative to the drive's current folder.
        fun clean(value: String): String {
            val posix = posixPath(value)
            val trimmed = posix.trimEnd('/')
            val root = trimmed.isEmpty() || (trimmed.length == 2 && trimmed[1] == ':')
            return if (root) posix else trimmed
        }
        fun below(parent: String?, child: String): String? {
            val root = parent?.takeIf { it.isNotBlank() }?.let(::clean) ?: return null
            // Windows drive paths differ in case only by spelling.
            val ignoreCase = root.length >= 2 && root[1] == ':'
            if (child.equals(root, ignoreCase)) return ""
            val prefix = if (root.endsWith("/")) root else "$root/"
            // A relative YAML path interprets backslashes as Windows separators.
            if (!child.startsWith(prefix, ignoreCase)) return null
            return child.substring(prefix.length).takeUnless { '\\' in it }
        }
        val raw = clean(path)
        if (raw.isEmpty()) return raw
        for (candidate in listOfNotNull(raw, realPath?.let(::clean)).distinct()) {
            below(workspace, candidate)?.let {
                return "./$it"
            }
        }
        below(home, raw)?.let {
            return if (it.isEmpty()) "~" else "~/$it"
        }
        return raw
    }

    fun sandboxProtectMounts(
        workspace: String,
        kits: List<String>,
        hostHome: String = System.getProperty("user.home").orEmpty(),
        isDirectory: (Path) -> Boolean = { Files.isDirectory(it) },
    ): List<SbxExtraMount> {
        val root = posixPath(workspace)
        val control = Path.of(root, PROJECT_CONTROL_DIR).normalize()
        val mounts = ArrayList<SbxExtraMount>()
        val seen = HashSet<String>()
        fun add(path: Path) {
            if (!isDirectory(path)) return
            // Docker protects the directory behind a kit alias. A link inside the control
            // folder can point outside it; several local references can share one target.
            val resolved = if (Files.exists(path)) path.toRealPath() else path
            if (path != control && resolved.startsWith(control)) return
            val host = posixPath(resolved.toString())
            if (host.isBlank() || sameMountHost(host, root) || !seen.add(host)) return
            mounts += SbxExtraMount(host, host, readOnly = true)
        }
        add(control)
        kits
            .filter { isLocalKitRef(it) }
            .forEach { ref ->
                val expanded = expandUserHome(ref, hostHome)
                add(Path.of(root).resolve(expanded).normalize())
            }
        return mounts
    }

    fun persistDataDir(
        userHome: String = System.getProperty("user.home").orEmpty(),
        xdgDataHome: String? = System.getenv("XDG_DATA_HOME"),
        osName: String = System.getProperty("os.name").orEmpty(),
        override: String? = System.getenv(DATA_DIR_ENV),
        localAppData: String? = System.getenv("LOCALAPPDATA"),
    ): Path {
        val forced = override?.trim()?.ifBlank { null }
        if (forced != null) return Path.of(forced)
        val os = osName.lowercase(java.util.Locale.ROOT)
        return if (os.contains("win")) {
            val local = localAppData?.trim()?.ifBlank { null } ?: userHome
            Path.of(local, "opencode-web-panel")
        } else {
            val base =
                xdgDataHome?.trim()?.ifBlank { null }
                    ?: Path.of(userHome, ".local", "share").toString()
            Path.of(base, "opencode-web-panel")
        }
    }

    fun sandboxPersistDataHome(sandboxName: String, dataRoot: Path = persistDataDir()): String {
        return posixPath(
            dataRoot.resolve("sbx").resolve(requireValidSandboxName(sandboxName)).toString(),
        )
    }

    fun persistSandboxGuestPath(): String = posixPath("$SANDBOX_HOME/.local/share/opencode")

    fun persistSandboxMount(sandboxName: String): SbxExtraMount =
        SbxExtraMount(sandboxPersistDataHome(sandboxName), persistSandboxGuestPath())

    /**
     * Host copy of the OpenCode 2 binary that older releases installed into the sandbox. Docker's
     * kit replaced it; a VM still mounting it must be recreated.
     */
    fun legacyGuestOpenCodeDataHome(
        sandboxName: String,
        dataRoot: Path = persistDataDir(),
    ): String {
        return posixPath(
            dataRoot
                .resolve("sbx-opencode")
                .resolve(requireValidSandboxName(sandboxName))
                .toString(),
        )
    }

    fun deleteLegacyGuestOpenCode(sandboxName: String, dataRoot: Path = persistDataDir()) {
        val path = Path.of(legacyGuestOpenCodeDataHome(sandboxName, dataRoot))
        val bin = path.resolve("bin")
        val executable = bin.resolve("opencode")
        // The guest could write arbitrary files and links here. Only remove the known binary.
        if (
            !dataRoot.isAbsolute ||
                listOf(dataRoot, path.parent, path, bin).any {
                    !Files.isDirectory(it, NOFOLLOW_LINKS)
                } ||
                !Files.isRegularFile(executable, NOFOLLOW_LINKS)
        )
            return
        // Cleanup is best effort. File.delete only removes empty directories.
        if (executable.toFile().delete() && bin.toFile().delete()) path.toFile().delete()
    }

    fun createSnapshot(
        memory: String,
        cpus: String,
        protectSandboxFiles: Boolean,
        extraCreateArgs: List<String>,
    ): String {
        return buildString {
            append(sanitizeMemory(memory))
            append('\n')
            append(sanitizeCpus(cpus))
            append('\n')
            append(if (protectSandboxFiles) "1" else "0")
            extraCreateArgs.forEach { arg ->
                append('\n')
                append(arg)
            }
        }
    }

    fun staleCreateReasons(
        record: SbxSandboxRecord,
        memory: String,
        cpus: String,
        protectSandboxFiles: Boolean,
        extraCreateArgs: List<String>,
        shareHostConfig: Boolean = record.shareHostConfig,
        persistSandboxSessions: Boolean = false,
    ): List<String> {
        val desired = createSnapshot(memory, cpus, protectSandboxFiles, extraCreateArgs)
        if (record.createSnapshot == desired) return emptyList()
        val stored = parseCreateSnapshot(record.createSnapshot)
        val reasons = ArrayList<String>()
        if (stored == null) {
            if (protectSandboxFiles) reasons += "read-only sandbox files"
            if (shareHostConfig) reasons += "read-only host OpenCode config"
            if (persistSandboxSessions) reasons += "persisted sandbox sessions"
            return reasons
        }
        if (stored.memory != sanitizeMemory(memory)) reasons += "memory"
        if (stored.cpus != sanitizeCpus(cpus)) reasons += "CPU count"
        if (stored.protectSandboxFiles != protectSandboxFiles) {
            reasons += "read-only sandbox files"
        }
        if (stored.extraCreateArgs != extraCreateArgs) reasons += "mounts"
        return reasons.distinct()
    }

    /**
     * A changed 2.x image pin; the VM keeps the image it was created from until Reset. Version
     * switches are checked separately against the recorded kit and live server version.
     */
    fun staleOpenCodeImageReason(
        record: SbxSandboxRecord,
        version: SbxOpenCodeVersion,
        image: String?,
    ): String? {
        val created = record.openCodeImage
        val wanted = agentFor(version, image)
        if (created.isBlank() || created == wanted) return null
        if (created == V1_KIT || wanted == V1_KIT) return null
        return "Docker image ${openCodeImageLabel(image)}"
    }

    internal data class ParsedCreateSnapshot(
        val memory: String,
        val cpus: String,
        val protectSandboxFiles: Boolean,
        val extraCreateArgs: List<String>,
    )

    fun parseCreateSnapshot(raw: String): ParsedCreateSnapshot? {
        if (raw.isBlank()) return null
        val lines = raw.split('\n')
        if (lines.size < 3) return null
        return ParsedCreateSnapshot(
            memory = sanitizeMemory(lines[0]),
            cpus = sanitizeCpus(lines[1]),
            protectSandboxFiles = lines[2] == "1",
            extraCreateArgs = lines.drop(3),
        )
    }

    private fun extraMountsForCreate(
        mounts: List<SbxExtraMount>,
        primaryWorkspace: String,
    ): List<SbxExtraMount> {
        val seen = HashSet<String>()
        val selected = ArrayList<SbxExtraMount>()
        for (mount in mounts) {
            val host = posixPath(mount.hostPath)
            if (host.isBlank() || sameMountHost(host, primaryWorkspace)) continue
            if (!seen.add(host)) continue
            selected += mount.copy(hostPath = host)
        }
        return selected
    }

    fun resolveExtraMounts(
        mounts: List<SbxExtraMount>,
        workspace: String,
        hostHome: String = System.getProperty("user.home").orEmpty(),
        environment: Map<String, String> = System.getenv(),
    ): List<SbxExtraMount> = mounts.map { mount ->
        val host =
            posixPath(
                Path.of(workspace)
                    .resolve(expandHostMountPath(mount.hostPath, hostHome, environment))
                    .normalize()
                    .toString(),
            )
        val sandbox =
            if (mount.sandboxPath.isBlank() || mount.sandboxPath == mount.hostPath) {
                host
            } else {
                val expanded = posixPath(expandUserHome(mount.sandboxPath, SANDBOX_HOME))
                normalizedGuestPath(
                    if (isAbsolutePosixPath(expanded)) expanded else "$SANDBOX_HOME/$expanded",
                )
            }
        SbxExtraMount(host, sandbox, mount.readOnly)
    }

    fun needsSandboxLink(mount: SbxExtraMount): Boolean {
        return mount.sandboxPath.isNotBlank() &&
            mount.hostPath != mount.sandboxPath &&
            normalizedGuestPath(mount.hostPath) != normalizedGuestPath(mount.sandboxPath)
    }

    /** Use the standalone launcher's literal here-documents, never a project copy. */
    private val guestLinks by lazy {
        val source =
            checkNotNull(SbxCli::class.java.getResourceAsStream("opencode-sbx.sh"))
                .bufferedReader()
                .use { it.readText().replace("\r\n", "\n") }
        fun block(marker: String): String {
            val script =
                source.substringAfter("<<'$marker'\n", "").substringBefore("\n$marker\n", "")
            check(script.isNotBlank()) { "Missing guest script: $marker" }
            return script
        }
        mapOf(false to block("OCWP_EXTRA_LINK"), true to block("OCWP_SESSION_LINK"))
    }

    fun extraMountLinkScript(replaceExistingDirectory: Boolean): String =
        guestLinks.getValue(replaceExistingDirectory)

    const val SHARED_CONFIG_REQUIRED = "host OpenCode config needs a separate read-only mount"
    const val SESSION_STORE_REQUIRED =
        "sandbox conversations need a separate writable storage folder"

    // Optional mounts can be missing on this machine. Resolve the existing prefix each time;
    // a dangling or unreadable link cannot establish that the grant is project-local.
    fun resolvedMountPath(path: Path): Path {
        var prefix = path
        while (Files.notExists(prefix, NOFOLLOW_LINKS)) {
            prefix = prefix.parent ?: return path
        }
        return prefix.toRealPath().resolve(prefix.relativize(path))
    }

    /** Linux resolves the link inside the VM. Host symlinks and path separators do not apply. */
    internal fun normalizedGuestPath(path: String): String {
        val segments = ArrayList<String>()
        for (segment in guestBindPath(path).split('/')) {
            when (segment) {
                "",
                "." -> Unit
                ".." -> segments.removeLastOrNull()
                else -> segments.add(segment)
            }
        }
        return segments.joinToString("/", prefix = "/")
    }

    /** Also guard case aliases of a Windows host config bind, including its `/c/...` spelling. */
    fun mountsOverlap(first: String, second: String): Boolean {
        fun windows(path: String) =
            path.getOrNull(1) == ':' || path.startsWith("//") || path.startsWith("\\\\")
        val ignoreCase = windows(first) || windows(second)
        val left = normalizedGuestPath(first).trimEnd('/') + "/"
        val right = normalizedGuestPath(second).trimEnd('/') + "/"
        return left == "/" ||
            right == "/" ||
            left.startsWith(right, ignoreCase) ||
            right.startsWith(left, ignoreCase)
    }

    fun hasReadOnlyWorkspace(workspaces: List<String>, path: String): Boolean =
        hasSeparateWorkspace(workspaces, path, readOnly = true)

    /** Provisioning must not reuse a routing decision from before a symlink was retargeted. */
    internal fun sameMountHost(first: String, second: String): Boolean {
        val left = posixPath(first).trimEnd('/')
        val right = posixPath(second).trimEnd('/')
        if (left == right) return true
        if ((left.getOrNull(1) == ':' || left.startsWith("//")) && left.equals(right, true))
            return true
        return runCatching { Files.isSameFile(Path.of(first), Path.of(second)) }.getOrDefault(false)
    }

    fun hasExactWorkspace(workspaces: List<String>, path: String, readOnly: Boolean): Boolean =
        exactWorkspace(workspaces, path)?.readOnly == readOnly

    /**
     * Match both ends. A second source can cover the guest path even with an unrelated host path.
     */
    private fun exactWorkspace(workspaces: List<String>, path: String): SbxWorkspaceBind? {
        val expected = guestBindPath(path)
        if (!isAbsolutePosixPath(expected)) return null
        val key = normalizedGuestPath(expected)
        var exact: SbxWorkspaceBind? = null
        for (arg in workspaces) {
            val bind = SbxWorkspaceBind.parse(arg) ?: return null
            // A nested identity bind (e.g. a protected kit) still exposes the same files.
            // A mapped subtree can silently substitute the working tree or its commands.
            if (bind.guest != guestBindPath(bind.source) && mountsOverlap(path, bind.guest))
                return null
            if (normalizedGuestPath(bind.guest) != key && !sameMountHost(bind.source, path))
                continue
            if (
                exact != null ||
                    bind.source.trimEnd('/') != posixPath(path).trimEnd('/') ||
                    bind.guest.trimEnd('/') != expected.trimEnd('/')
            )
                return null
            exact = bind
        }
        return exact
    }

    fun persistMountIsAttached(workspaces: List<String>, persistMount: SbxExtraMount): Boolean =
        !persistMount.readOnly &&
            hasSeparateWorkspace(workspaces, persistMount.hostPath, readOnly = false)

    /** Require the exact guest path. Neither an alias nor a second overlapping bind is proof. */
    private fun hasSeparateWorkspace(
        workspaces: List<String>,
        path: String,
        readOnly: Boolean,
    ): Boolean = runCatching {
        val expected = SbxWorkspaceBind.forPath(path, readOnly, keepGuestPath = true)
        var found = false
        for (arg in workspaces) {
            val bind = SbxWorkspaceBind.parse(arg) ?: return false
            if (!readOnly && mountsOverlap(persistSandboxGuestPath(), bind.guest)) return false
            if (bind == expected) {
                if (found) return false
                found = true
            } else if (
                mountsOverlap(path, bind.guest) ||
                    mountsOverlap(path, bind.source) ||
                    mountsOverlap(
                        expected.source,
                        resolvedMountPath(Path.of(bind.source)).toString(),
                    )
            )
                return false
        }
        found
    }
        .getOrDefault(false)

    /** Snapshot only: Settings and Reset can ask on the EDT. Never resolve host paths here. */
    fun requestedPersistMount(record: SbxSandboxRecord, persistHostPath: String): Boolean? {
        if (record.adopted) return null
        val stored = parseCreateSnapshot(record.createSnapshot) ?: return null
        val attached =
            stored.extraCreateArgs
                .map { SbxWorkspaceBind.parse(it) ?: return null }
                .singleOrNull {
                    mountsOverlap(it.source, persistHostPath) ||
                        mountsOverlap(it.guest, persistHostPath)
                }
        return attached != null &&
            !attached.readOnly &&
            attached.guest == guestBindPath(persistHostPath) &&
            (attached.source == posixPath(persistHostPath) ||
                attached.source.endsWith("/sbx/${record.name}"))
    }

    /**
     * Old records only tell us what was requested. Do not promise retention before verification.
     */
    fun recordHasPersistMount(record: SbxSandboxRecord, persistHostPath: String): Boolean? =
        requestedPersistMount(record, persistHostPath)?.takeIf { it == record.sessionStoreLinked }

    fun buildLinkExtraMountCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        mount: SbxExtraMount,
        replaceExistingDirectory: Boolean = false,
    ): List<String> {
        if (replaceExistingDirectory) {
            require(mount == persistSandboxMount(name)) {
                "Only the managed OpenCode session store can replace a sandbox directory"
            }
        }
        return listOf(executable, "exec", "-w", "/", name) +
            guestScriptCommand(
                extraMountLinkScript(replaceExistingDirectory),
                listOf(guestBindPath(mount.hostPath), mount.sandboxPath),
            )
    }

    /**
     * sbx on Windows breaks quotes inside an argv script passed by ProcessBuilder. Decode inside
     * the guest instead.
     */
    internal fun guestScriptCommand(
        script: String,
        args: List<String> = emptyList(),
    ): List<String> {
        val body =
            if (args.isEmpty()) script
            else "set -- ${args.joinToString(" ") { shellQuote(it) }}\n$script"
        val encoded = Base64.getEncoder().encodeToString(body.toByteArray(StandardCharsets.UTF_8))
        return listOf("sh", "-c", "printf %s $encoded | base64 -d | sh")
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun normalizeExtraMountText(text: String?): String =
        SbxSettingsValues.normalizeExtraMountText(text)

    fun parseExtraMountRows(text: String?): List<Pair<String, String>> =
        SbxSettingsValues.parseExtraMountRows(text)

    fun isAbsolutePosixPath(path: String): Boolean {
        return path.startsWith("/") && '\u0000' !in path && '\n' !in path && '\r' !in path
    }

    fun expandUserHome(path: String, home: String): String {
        if (home.isBlank()) return path
        if (path == "~") return home
        if (path.startsWith("~/") || path.startsWith("~\\")) return home + path.substring(1)
        return path
    }

    /** A leading host variable is data, never shell code; values are not expanded recursively. */
    fun expandHostMountPath(
        path: String,
        home: String,
        environment: Map<String, String> = System.getenv(),
    ): String {
        if (!path.startsWith("\${")) return expandUserHome(path, home)
        val match =
            HOST_MOUNT_VARIABLE.matchEntire(path)
                ?: throw IllegalArgumentException(
                    "Invalid host mount variable; use \${NAME} or \${NAME:-fallback}",
                )
        val name = match.groupValues[1]
        val value =
            environment[name]?.takeIf { it.isNotEmpty() }
                ?: match.groups[2]?.value
                ?: throw IllegalArgumentException(
                    "Host environment variable $name is not set for a sandbox mount",
                )
        val expanded = value + match.groupValues[3]
        require(expanded.isNotBlank()) { "Host mount path must not be empty" }
        return expandUserHome(expanded, home)
    }

    private val HOST_MOUNT_VARIABLE =
        Regex("""^\$\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^{}]*))?}(.*)$""")

    /**
     * Runs the kit's `opencode` from PATH. With [CONFIG_OVERLAY_ENV] among [extraEnvKeys], the
     * guest script exposes the MCP defaults through OPENCODE_CONFIG before `exec`.
     */
    fun buildExecServeCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        workspace: String,
        extraEnvKeys: List<String> = emptyList(),
    ): List<String> {
        val command = mutableListOf(executable, "exec")
        val envKeys =
            (listOf(OpenCodeProcessLaunch.LEGACY_PASSWORD_ENV, OpenCodeProcessLaunch.PASSWORD_ENV) +
                    extraEnvKeys)
                .filter { it.isNotBlank() }
                .distinct()
        envKeys.forEach { key -> command += listOf("-e", key) }
        command += listOf("-w", guestBindPath(workspace), name)
        if (CONFIG_OVERLAY_ENV in envKeys) {
            command += guestScriptCommand(GUEST_SERVE_WITH_OVERLAY, SERVE_FLAGS)
        } else {
            command += "opencode"
            command += SERVE_FLAGS
        }
        return command
    }

    /**
     * In-VM upgrade to the latest release of [version]'s major. 1.x: Docker's kit installed
     * OpenCode with npm, which `opencode upgrade` detects. 2.x: see [GUEST_UPGRADE_V2]. Reset
     * Sandbox drops either upgrade and returns to Docker's image.
     */
    fun buildExecUpgradeCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        version: SbxOpenCodeVersion = SbxOpenCodeVersion.V1,
    ): List<String> {
        val exec = listOf(executable, "exec", "-w", "/", name)
        return if (version == SbxOpenCodeVersion.V2) {
            exec + guestScriptCommand(GUEST_UPGRADE_V2)
        } else {
            exec + listOf("opencode", "upgrade", "--print-logs")
        }
    }

    /**
     * Why a sandbox serving [serverVersion] cannot run [wanted]: switching versions selects another
     * Docker kit, which only a new VM gets. Null when they match or the version is unknown.
     */
    fun openCodeVersionMismatch(wanted: SbxOpenCodeVersion, serverVersion: String?): String? {
        val match = OPENCODE_VERSION_LINE.find(serverVersion?.trim().orEmpty()) ?: return null
        val major = match.groupValues[2].toIntOrNull() ?: return null
        val runs = if (major >= 2) SbxOpenCodeVersion.V2 else SbxOpenCodeVersion.V1
        if (runs == wanted) return null
        return "this sandbox runs OpenCode ${match.groupValues[1]}, " +
            "but opencode-sbx.yaml selects ${wanted.yamlValue()} (${kitLabel(wanted)})"
    }

    /** `1.18.31` (1.x CLI and API) or `opencode v2.3.0` (2.x CLI); group 1 is the version. */
    private val OPENCODE_VERSION_LINE = Regex("""^(?:opencode\s+)?v?((\d+)\.\d+\.\d+[^\s,"]*)""")

    fun kitLabel(version: SbxOpenCodeVersion, image: String? = null): String =
        when {
            version != SbxOpenCodeVersion.V2 -> "Docker's OpenCode 1.x kit"
            image == null -> "Docker's latest OpenCode 2 kit"
            else -> "Docker's OpenCode 2 kit ${openCodeImageLabel(image)}"
        }

    fun buildNetworkProbeCommand(executable: String, name: String, url: String): List<String> =
        listOf(
            executable,
            "exec",
            "-w",
            "/",
            name,
            "curl",
            "--silent",
            "--show-error",
            "--location",
            "--connect-timeout",
            "5",
            "--max-time",
            "10",
            "--output",
            "/dev/null",
            "--write-out",
            "\n$NETWORK_PROBE_MARKER%{http_code}\n",
            url,
        )

    const val NETWORK_PROBE_MARKER = "OCWP_HTTP="

    fun networkProbeStatus(stdout: String): Int? =
        Regex("${NETWORK_PROBE_MARKER}(\\d{3})").find(stdout)?.groupValues?.get(1)?.toIntOrNull()

    fun buildAddKitCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        ref: String,
    ): List<String> = listOf(executable, "kit", "add", name, ref)

    fun buildRemotePkillCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
    ): List<String> {
        return listOf(executable, "exec", "-w", "/", name) +
            guestScriptCommand(
                $$"""
            pkill -TERM -f '$${SERVE_PKILL_PATTERN}' || true
            i=0
            while [ "$i" -lt 5 ]; do
              pkill -0 -f '$${SERVE_PKILL_PATTERN}' || exit 0
              sleep 0.2
              i=$((i+1))
            done
            pkill -KILL -f '$${SERVE_PKILL_PATTERN}' || true
            """
                    .trimIndent(),
            )
    }

    fun buildPortsCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
    ): List<String> {
        return listOf(executable, "ports", name, "--json")
    }

    fun buildPortsPublishCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        publish: String,
    ): List<String> {
        return listOf(executable, "ports", name, "--publish", publish)
    }

    fun buildPortsUnpublishCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        publish: String,
    ): List<String> {
        return listOf(executable, "ports", name, "--unpublish", publish)
    }

    fun buildLsCommand(executable: String = DEFAULT_EXECUTABLE): List<String> {
        return listOf(executable, "ls", "--json")
    }

    fun buildVersionCommand(executable: String = DEFAULT_EXECUTABLE): List<String> =
        listOf(executable, "version")

    /** `sbx version v0.53.0 <commit>` → `[0, 53, 0]`; null when no version is printed. */
    fun parseSbxVersion(output: String): List<Int>? {
        val match = SBX_VERSION.find(output) ?: return null
        return match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
    }

    /** Null when the CLI is new enough or its version cannot be read; else the reported version. */
    fun unsupportedSbxVersion(output: String): String? {
        val found = parseSbxVersion(output) ?: return null
        val minimum = checkNotNull(parseSbxVersion(MINIMUM_SBX_VERSION))
        val comparison =
            found.zip(minimum).map { (a, b) -> a.compareTo(b) }.firstOrNull { it != 0 } ?: 0
        return if (comparison < 0) found.joinToString(".") else null
    }

    private val SBX_VERSION = Regex("""(?<![\w.])v?(\d+)\.(\d+)\.(\d+)""")

    fun buildStopCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
    ): List<String> {
        return listOf(executable, "stop", name)
    }

    fun buildRmForceCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
    ): List<String> {
        return listOf(executable, "rm", "--force", name)
    }

    fun buildDaemonStartCommand(executable: String = DEFAULT_EXECUTABLE): List<String> {
        return listOf(executable, "daemon", "start", "--detach")
    }

    /**
     * Older sbx versions returned from bare `daemon start`; newer CLIs keep it in the foreground.
     */
    fun buildLegacyDaemonStartCommand(executable: String = DEFAULT_EXECUTABLE): List<String> =
        listOf(executable, "daemon", "start")

    fun daemonDetachUnsupported(output: String): Boolean {
        val message = output.lowercase(Locale.ROOT)
        return "detach" in message &&
            ("unknown flag" in message ||
                "flag provided but not defined" in message ||
                "unrecognized option" in message)
    }

    fun buildDiagnoseJsonCommand(executable: String = DEFAULT_EXECUTABLE): List<String> {
        return listOf(executable, "diagnose", "--format", "json")
    }

    fun buildLegacyDiagnoseJsonCommand(executable: String = DEFAULT_EXECUTABLE): List<String> =
        listOf(executable, "diagnose", "-o", "json")

    fun optionUnsupported(output: String, option: String): Boolean =
        output.contains("unknown flag: $option") ||
            output.contains("flag provided but not defined: $option") ||
            output.contains("unrecognized option '$option'")

    fun buildPolicyInitCommand(
        executable: String = DEFAULT_EXECUTABLE,
        profile: String = "balanced",
    ): List<String> {
        return listOf(executable, "policy", "init", profile)
    }

    fun buildPolicyLsCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String? = null,
    ): List<String> = listOfNotNull(executable, "policy", "ls", name, "--json")

    /**
     * True once a global network policy exists (`sbx policy init`, a terminal setup, or org
     * governance). Kit and per-sandbox rules alone do not count.
     */
    fun policyIsInitialized(json: String): Boolean = policyState(json) == true

    /**
     * True with a global rule, false for a readable rule list without one, null when [json] is not
     * the expected `{"rules": [...]}` answer. Only a definite false may clear stored consent.
     */
    fun policyState(json: String): Boolean? {
        val root =
            runCatching { JsonParser.parseString(json) }
                .getOrNull()
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject ?: return null
        val rules = root.get("rules")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        var readable = true
        for (element in rules) {
            val rule = element.takeIf { it.isJsonObject }?.asJsonObject
            val scope = rule?.stringMember("scope")
            val target = rule?.stringMember("applies_to")
            if (scope == "global" || target == "all") return true
            // sbx reports both "sandbox" and "sandbox:<name>". A new or malformed scope
            // might be global; only recognized local rules prove that setup is needed.
            when ((scope ?: target)?.substringBefore(':')) {
                "sandbox",
                "kit" -> Unit
                else -> readable = false
            }
        }
        return if (readable) false else null
    }

    fun buildPolicyAllowCommand(
        executable: String = DEFAULT_EXECUTABLE,
        name: String,
        target: String,
    ): List<String> {
        return listOf(executable, "policy", "allow", "network", "--sandbox", name, target)
    }

    fun buildPolicyRemoveCommand(executable: String, name: String, ruleId: String): List<String> =
        listOf(executable, "policy", "rm", "network", "--sandbox", name, "--id", ruleId, "--force")

    fun commandContainsBoundEnvAssignment(command: List<String>): Boolean {
        return command.any { token ->
            token.startsWith("${OpenCodeProcessLaunch.LEGACY_PASSWORD_ENV}=") ||
                token.startsWith("${OpenCodeProcessLaunch.PASSWORD_ENV}=") ||
                token.startsWith("$OPENCODE_CONFIG_CONTENT_ENV=") ||
                token.startsWith("$CONFIG_OVERLAY_ENV=") ||
                token.startsWith("$OPENCODE_AUTH_CONTENT_ENV=")
        }
    }

    /**
     * sbx 0.53 asks in a terminal before `kit add` widens an existing sandbox's permissions and has
     * no flag to approve it; creating the sandbox with the kit grants the same without a prompt.
     */
    fun kitAddNeedsTerminalApproval(output: String): Boolean =
        output.contains(
            "requests permissions beyond what this sandbox was granted",
            ignoreCase = true,
        )

    /** sbx refuses Docker's v3 OpenCode kit together with older v1/v2 mixins. */
    fun reportsLegacyKitFormat(output: String): Boolean =
        output.contains("cannot mix v3 kits with v1/v2 kits", ignoreCase = true)

    fun parseLsJson(json: String): List<SbxSandboxListEntry> = parseLsJsonOrNull(json).orEmpty()

    fun parseLsJsonOrNull(
        json: String,
        requireUniqueIdentities: Boolean = false,
    ): List<SbxSandboxListEntry>? {
        val sandboxes = parseListArray(json, "sandboxes") ?: return null
        val entries = sandboxes.mapNotNull { element ->
            element.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseSandboxListEntry)
        }
        // Read-only callers can still use a partial inventory. Lifecycle commands address VMs
        // by name but ownership is by ID; never act on an incomplete or ambiguous mapping.
        if (
            requireUniqueIdentities &&
                (entries.size != sandboxes.size() ||
                    entries.distinctBy { it.name }.size != entries.size ||
                    entries.distinctBy { it.id }.size != entries.size)
        )
            return null
        return entries
    }

    private val inventoryJson = GsonBuilder().setStrictness(Strictness.STRICT).create()

    /** sbx 0.48 removed the envelope from the sandbox list. */
    private fun parseListArray(json: String, legacyKey: String): JsonArray? {
        val root =
            runCatching { inventoryJson.fromJson(json, JsonElement::class.java) }.getOrNull()
                ?: return null
        return when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject ->
                root.asJsonObject.get(legacyKey)?.takeIf { it.isJsonArray }?.asJsonArray
            else -> null
        }
    }

    fun parsePortsJson(json: String): List<SbxPortMapping> =
        parseJsonArray(json)?.let(::parsePortArray).orEmpty()

    fun parseCompletePorts(json: String): List<SbxPortMapping>? {
        val rows =
            runCatching { inventoryJson.fromJson(json, JsonArray::class.java) }.getOrNull()
                ?: return null
        return parsePortArray(rows).takeIf { rows.complete(it) }
    }

    private fun JsonArray.complete(ports: List<SbxPortMapping>) =
        ports.size == size() && ports.all { it.hostIp.isNotBlank() && it.protocol.isNotBlank() }

    fun publishSpec(
        hostPort: Int? = null,
        sandboxPort: Int = OpenCodeServerProtocol.SANDBOX_SERVE_PORT,
    ): String {
        val guest = "$sandboxPort/tcp4"
        val pinned = hostPort?.takeIf { it in 1..65535 }
        return if (pinned == null) guest else "127.0.0.1:$pinned:$guest"
    }

    fun unpublishSpec(mapping: SbxPortMapping): String {
        val protocol = mapping.protocol.ifBlank { "tcp4" }
        return "${mapping.hostIp}:${mapping.hostPort}:${mapping.sandboxPort}/$protocol"
    }

    fun sandboxPortMappings(
        ports: List<SbxPortMapping>,
        sandboxPort: Int = OpenCodeServerProtocol.SANDBOX_SERVE_PORT,
    ): List<SbxPortMapping> {
        return ports.filter { it.sandboxPort == sandboxPort }
    }

    /** A UDP mapping says nothing about the TCP listener on the same host port. */
    fun loopbackPortMappings(
        ports: List<SbxPortMapping>,
        sandboxPort: Int = OpenCodeServerProtocol.SANDBOX_SERVE_PORT,
    ): List<SbxPortMapping> =
        sandboxPortMappings(ports, sandboxPort).filter {
            it.hostIp == "127.0.0.1" && it.hostPort in 1..65535 && it.acceptsIpv4Tcp
        }

    fun publishedHostPorts(
        ports: List<SbxPortMapping>,
        sandboxPort: Int = OpenCodeServerProtocol.SANDBOX_SERVE_PORT,
        desiredHostPort: Int? = null,
    ): List<Int> {
        return loopbackPortMappings(ports, sandboxPort)
            .filter { desiredHostPort == null || it.hostPort == desiredHostPort }
            .sortedByDescending { it.protocol.equals("tcp4", ignoreCase = true) }
            .map { it.hostPort }
            .distinct()
    }

    fun publishedHostPort(
        ports: List<SbxPortMapping>,
        sandboxPort: Int = OpenCodeServerProtocol.SANDBOX_SERVE_PORT,
    ): Int? = publishedHostPorts(ports, sandboxPort).firstOrNull()

    fun findOwnedSandbox(
        entries: List<SbxSandboxListEntry>,
        record: SbxSandboxRecord,
    ): SbxSandboxListEntry? {
        return entries.firstOrNull { record.matches(it) }
    }

    /**
     * A VM that already carries this [name], or mounts [workspace] read-write and is not recorded
     * as another directory's sandbox. Another project may legitimately mount this directory as an
     * extra workspace; that VM is not a candidate to adopt or discard.
     */
    fun conflictingSandbox(
        entries: List<SbxSandboxListEntry>,
        name: String,
        workspace: String,
        ownedElsewhere: (SbxSandboxListEntry) -> Boolean = { false },
    ): SbxSandboxListEntry? {
        return entries.firstOrNull { entry ->
            entry.name == name ||
                !ownedElsewhere(entry) &&
                    entry.workspaces.any {
                        val bind = SbxWorkspaceBind.parse(it) ?: return@any false
                        !bind.readOnly && sameMountHost(bind.source, workspace)
                    }
        }
    }

    fun diagnoseReportsUnsupported(json: String): Boolean {
        val root = runCatching {
            JsonParser.parseString(json)
        }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
        if (root != null) {
            if (root.booleanMember("supported") == false) return true
            val virtualization = root.objectMember("virtualization")
            if (virtualization?.booleanMember("supported") == false) return true
            if (virtualization?.booleanMember("available") == false) return true
            val checks = root.get("checks")?.takeIf { it.isJsonArray }?.asJsonArray
            if (
                checks?.any {
                    val check = it.takeIf { it.isJsonObject }?.asJsonObject
                    check?.stringMember("name").equals("Virtualization", ignoreCase = true) &&
                        check?.stringMember("status") == "fail"
                } == true
            )
                return true
            val errors = root.get("errors")?.takeIf { it.isJsonArray }?.asJsonArray
            if (errors != null) {
                val text =
                    errors.joinToString(" ") { element ->
                        if (element.isJsonPrimitive && element.asJsonPrimitive.isString)
                            element.asString
                        else ""
                    }
                if (looksUnsupportedText(text)) return true
            }
            return false
        }
        return looksUnsupportedText(json)
    }

    fun looksUnsupportedHost(osName: String, arch: String): Boolean {
        val os = osName.lowercase()
        val cpu = arch.lowercase()
        return os.contains("mac") && (cpu == "x86_64" || cpu == "amd64" || cpu == "x64")
    }

    private fun looksUnsupportedText(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("not supported") ||
            lower.contains("unsupported") ||
            lower.contains("apple silicon") ||
            lower.contains("hypervisorplatform") ||
            lower.contains("no kvm")
    }

    private val SANDBOX_ID = Regex("[a-zA-Z0-9_-]+")

    fun isValidSandboxId(id: String): Boolean = SANDBOX_ID.matches(id)

    private fun parseSandboxListEntry(obj: JsonObject): SbxSandboxListEntry? {
        val name = obj.stringMember("name")?.takeIf { it.isNotBlank() } ?: return null
        val id = obj.stringMember("id")?.takeIf(::isValidSandboxId) ?: return null
        val agent = obj.stringMember("agent").orEmpty()
        val status = obj.stringMember("status").orEmpty()
        val rows = obj.get("ports")?.takeIf { it.isJsonArray }?.asJsonArray
        val ports = rows?.let(::parsePortArray).orEmpty()
        // Dropping one malformed item could make a writable/overlapping share look safe.
        val workspaces =
            obj.get("workspaces")
                ?.let { value ->
                    if (!value.isJsonArray) return null
                    value.asJsonArray.map { element ->
                        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString)
                            return null
                        element.asString.takeIf { SbxWorkspaceBind.parse(it) != null }
                            ?: return null
                    }
                }
                .orEmpty()
        return SbxSandboxListEntry(
            name,
            id,
            agent,
            status,
            ports,
            workspaces,
            portsComplete = !obj.has("ports") || rows?.complete(ports) == true,
        )
    }

    private fun parsePortArray(array: JsonArray): List<SbxPortMapping> {
        fun JsonObject.port(key: String) =
            get(key)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asString
                ?.toIntOrNull()
                ?.takeIf { it in 1..65535 }
        return array.mapNotNull { element ->
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val hostIp = obj.stringMember("host_ip") ?: return@mapNotNull null
            val hostPort = obj.port("host_port") ?: return@mapNotNull null
            val sandboxPort = obj.port("sandbox_port") ?: return@mapNotNull null
            val protocol = obj.stringMember("protocol").orEmpty()
            SbxPortMapping(hostIp, hostPort, sandboxPort, protocol)
        }
    }
}
