package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.vfs.newvfs.RefreshQueue
import de.moritzf.opencodewebpanel.configuration.SbxSettingsValues
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

internal sealed class SbxLaunchSpecInspection {
    data object Missing : SbxLaunchSpecInspection()

    data class Valid(
        val spec: SbxLaunchSpec,
        val path: Path,
        val workingDirectory: Path,
        val revision: String,
    ) : SbxLaunchSpecInspection()

    data class Invalid(val path: Path, val reason: String, val revision: String? = null) :
        SbxLaunchSpecInspection()
}

/** A missing file still belongs to one particular project directory. Read on a worker. */
internal data class SbxLaunchSpecSnapshot(
    val directory: String,
    val inspection: SbxLaunchSpecInspection,
) {
    val spec: SbxLaunchSpec?
        get() = (inspection as? SbxLaunchSpecInspection.Valid)?.spec

    companion object {
        fun read(directory: String?): SbxLaunchSpecSnapshot? {
            if (directory.isNullOrBlank()) return null
            val root = runCatching { Path.of(directory).toRealPath() }.getOrNull() ?: return null
            if (!Files.isDirectory(root)) return null
            val canonical = root.toString()
            return SbxLaunchSpecSnapshot(
                canonical,
                SbxLaunchSpec.inspect(canonical, allowCached = false),
            )
        }
    }
}

/** Which of Docker's published OpenCode kits a sandbox is created from. */
internal enum class SbxOpenCodeVersion {
    V1,
    V2;

    fun yamlValue(): String = if (this == V2) "2.x" else "1.x"

    companion object {
        fun parse(value: String?): SbxOpenCodeVersion? =
            when (value?.trim()?.lowercase(Locale.ROOT)) {
                "2",
                "2.x",
                "v2" -> V2
                "1",
                "1.x",
                "v1" -> V1
                else -> null
            }

        fun fromYaml(values: Map<String, String>): SbxOpenCodeVersion {
            parse(values["openCodeVersion"])?.let {
                return it
            }
            return if (values["installOpenCodeV2"]?.trim()?.lowercase(Locale.ROOT) == "true") V2
            else V1
        }
    }
}

internal data class SbxLaunchSpec(
    val schemaVersion: Int = SCHEMA_VERSION,
    val canonicalDirectory: String,
    val name: String,
    val memory: String,
    val cpus: String,
    val kits: List<String>,
    val extraMounts: List<SbxExtraMount>,
    val shareHostOpencodeConfig: Boolean,
    val openCodeVersion: SbxOpenCodeVersion = SbxOpenCodeVersion.V1,
    val enableIntellijMcp: Boolean,
    val useSandbox: Boolean = true,
    val hostPort: Int? = null,
    val protectSandboxFiles: Boolean = true,
    val persistSandboxSessions: Boolean = true,
    val workingDirectory: String = "./",
    /** 2.x only: Docker image tag or `sha256:` digest; null follows `latest`. */
    val openCodeImage: String? = null,
) {
    fun workingDirectoryPath(): Path =
        Path.of(canonicalDirectory).resolve(SbxCli.posixPath(workingDirectory))

    fun toYaml(): String {
        val out = StringBuilder()
        out.append("schemaVersion: ").append(schemaVersion).append('\n')
        out.append("useSandbox: ").append(useSandbox).append('\n')
        out.append("canonicalDirectory: ").append(yamlScalar(canonicalDirectory)).append('\n')
        out.append("workingDirectory: ").append(yamlScalar(workingDirectory)).append('\n')
        out.append("name: ").append(yamlScalar(name)).append('\n')
        out.append("memory: ").append(yamlScalar(memory)).append('\n')
        out.append("cpus: ").append(yamlScalar(cpus)).append('\n')
        appendStringList(out, "kits", kits)
        if (extraMounts.isEmpty()) {
            out.append("extraMounts: []\n")
        } else {
            out.append("extraMounts:\n")
            extraMounts.forEach { mount ->
                out.append("  - host: ").append(yamlScalar(mount.hostPath)).append('\n')
                out.append("    sandbox: ").append(yamlScalar(mount.sandboxPath)).append('\n')
                if (mount.readOnly) out.append("    readOnly: true\n")
            }
        }
        out.append("shareHostOpencodeConfig: ").append(shareHostOpencodeConfig).append('\n')
        out.append("openCodeVersion: ").append(openCodeVersion.yamlValue()).append('\n')
        if (openCodeImage != null) {
            out.append("openCodeImage: ").append(yamlScalar(openCodeImage)).append('\n')
        }
        out.append("enableIntellijMcp: ").append(enableIntellijMcp).append('\n')
        out.append("protectSandboxFiles: ").append(protectSandboxFiles).append('\n')
        out.append("persistSandboxSessions: ").append(persistSandboxSessions).append('\n')
        val pinned = hostPort?.takeIf { it in 1..65535 }
        if (pinned != null) {
            out.append("hostPort: ").append(pinned).append('\n')
        }
        return out.toString()
    }

    /**
     * The sandbox `name` is derived from the directory and has no settings-UI field. Comparisons
     * against a stored spec (isModified, stop-decisions) must not flag or overwrite a hand-written
     * name: keep the stored one when it belongs to this directory.
     */
    fun adoptStoredName(stored: SbxLaunchSpec): SbxLaunchSpec {
        if (stored.canonicalDirectory != canonicalDirectory) return this
        return if (name == stored.name) this else copy(name = stored.name)
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val CONFIG_DIR_ENV = "OCWP_CONFIG_DIR"
        private const val MAX_SPEC_BYTES = 1024 * 1024
        private const val SPEC_SIZE_ERROR = "The sandbox spec exceeds 1 MiB."

        /**
         * Defaults for a directory without a project spec. The application-level sandbox fields of
         * older releases have no settings UI any more, so they no longer decide a project's runtime
         * or seed its spec: a project without `opencode-sbx.yaml` runs the Host CLI.
         */
        fun defaults(
            canonicalDirectory: String,
            hostPort: Int? = null,
        ): SbxLaunchSpec {
            return SbxLaunchSpec(
                canonicalDirectory = canonicalDirectory,
                name = SbxCli.sandboxName(canonicalDirectory),
                memory = SbxCli.DEFAULT_MEMORY,
                cpus = SbxCli.DEFAULT_CPUS,
                kits = emptyList(),
                extraMounts = emptyList(),
                shareHostOpencodeConfig = false,
                openCodeVersion = SbxOpenCodeVersion.V1,
                enableIntellijMcp = false,
                useSandbox = false,
                hostPort = hostPort?.takeIf { it in 1..65535 },
            )
        }

        fun parseYaml(text: String): SbxLaunchSpec? = parseYamlResult(text).spec

        internal data class ParseResult(
            val spec: SbxLaunchSpec?,
            val error: String?,
            val explicitName: String? = null,
        )

        /**
         * Strict reader for the small YAML subset this plugin writes. Anything outside that subset
         * (merge markers, tabs, nested maps, unknown mount keys, non-boolean flags) makes the spec
         * invalid instead of being skipped; `opencode-sbx.sh` mirrors these rules.
         */
        internal fun parseYamlResult(text: String): ParseResult {
            if ('\u0000' in text) return ParseResult(null, "The sandbox spec contains a NUL byte.")
            fun invalid(line: Int, reason: String) = ParseResult(null, "line $line: $reason")
            val values = LinkedHashMap<String, String>()
            val seenKeys = HashSet<String>()
            val kits = ArrayList<String>()
            val mounts = ArrayList<LinkedHashMap<String, String>>()
            var section: String? = null
            var lineNumber = 0
            for (raw in text.splitToSequence('\n')) {
                lineNumber++
                val source = raw.removeSuffix("\r")
                if ('\r' in source) return invalid(lineNumber, "use LF or CRLF line endings")
                val line = stripYamlComment(source).trimEnd()
                if (line.isBlank()) continue
                if ('\t' in line.takeWhile { it == ' ' || it == '\t' })
                    return invalid(lineNumber, "tabs are not allowed for indentation")
                val indent = line.length - line.trimStart().length
                val content = line.trimStart()
                if (indent == 0) {
                    val keyValue =
                        TOP_LEVEL_KEY.matchEntire(content)
                            ?: return invalid(lineNumber, "expected \"key: value\"")
                    val key = keyValue.groupValues[1]
                    val value = keyValue.groupValues[2].trim()
                    if (!seenKeys.add(key)) return invalid(lineNumber, "duplicate key $key")
                    // A flow list is already complete. Never append a second, indented list.
                    section =
                        if (value.isNotEmpty() && (key == "kits" || key == "extraMounts")) null
                        else key
                    when (key) {
                        "kits" ->
                            when {
                                value.isEmpty() -> Unit
                                value.startsWith("[") ->
                                    kits +=
                                        parseFlowSequence(value)?.map { SbxCli.posixPath(it) }
                                            ?: return invalid(lineNumber, "invalid kits list")
                                else -> return invalid(lineNumber, "kits must be a list")
                            }
                        "extraMounts" ->
                            if (value.isNotEmpty() && value != "[]") {
                                return invalid(
                                    lineNumber,
                                    "extraMounts must be a block list of host/sandbox entries",
                                )
                            }
                        in LEGACY_LIST_KEYS -> Unit
                        else ->
                            values[key] =
                                unquote(value)
                                    ?: return invalid(lineNumber, "invalid value for $key")
                    }
                    continue
                }
                when (section) {
                    null -> return invalid(lineNumber, "indented line outside a list")
                    "kits" -> {
                        val item =
                            LIST_ITEM.matchEntire(content)
                                ?: return invalid(lineNumber, "expected \"- kit\"")
                        val ref =
                            unquote(item.groupValues[1].trim())
                                ?: return invalid(lineNumber, "invalid kit reference")
                        if (!validKit(ref)) return invalid(lineNumber, "invalid kit reference")
                        kits += SbxCli.posixPath(ref)
                    }
                    "extraMounts" -> {
                        val start = MOUNT_ITEM_START.matchEntire(content)
                        val entry =
                            start
                                ?: MOUNT_ITEM_KEY.matchEntire(content)
                                ?: return invalid(lineNumber, "expected host, sandbox or readOnly")
                        if (start != null) {
                            mounts += LinkedHashMap()
                        } else if (mounts.isEmpty()) {
                            return invalid(lineNumber, "mount entries start with \"- host:\"")
                        }
                        val current = mounts.last()
                        val key = entry.groupValues[1]
                        if (key in current) return invalid(lineNumber, "duplicate $key in mount")
                        current[key] =
                            unquote(entry.groupValues[2].trim())
                                ?: return invalid(lineNumber, "invalid value for $key")
                    }
                    in LEGACY_LIST_KEYS -> Unit
                    else ->
                        if (section in KNOWN_SCALAR_KEYS) {
                            return invalid(lineNumber, "$section must be a plain value")
                        }
                }
            }
            // Whitespace inside quotes belongs to the path. YAML padding was removed before
            // unquote.
            val directory = values["canonicalDirectory"].orEmpty()
            if (directory.isBlank()) return ParseResult(null, "canonicalDirectory is required")
            val workingDirectory = values["workingDirectory"] ?: "./"
            if (workingDirectory.isBlank()) {
                return ParseResult(
                    null,
                    "workingDirectory must be a relative path inside the workspace",
                )
            }
            val relativeWorkdir =
                runCatching { Path.of(SbxCli.posixPath(workingDirectory)).normalize() }.getOrNull()
                    ?: return ParseResult(
                        null,
                        "workingDirectory must be a relative path inside the workspace",
                    )
            if (
                relativeWorkdir.isAbsolute ||
                    workingDirectory.replace('\\', '/').startsWith('/') ||
                    relativeWorkdir.startsWith("..") ||
                    Regex("^[A-Za-z]:").containsMatchIn(workingDirectory) ||
                    workingDirectory.startsWith("~")
            ) {
                return ParseResult(
                    null,
                    "workingDirectory must be a relative path inside the workspace",
                )
            }
            val schema =
                values["schemaVersion"]?.let { SbxSettingsValues.positiveDecimal(it) ?: -1 }
                    ?: SCHEMA_VERSION
            if (schema != SCHEMA_VERSION)
                return ParseResult(null, "unsupported schemaVersion ${values["schemaVersion"]}")
            val explicitName = values["name"]?.trim()?.ifBlank { null }
            val name = explicitName ?: SbxCli.sandboxName(directory)
            // The name is joined into host paths (machine spec, persist store). Never trust it.
            if (!SbxCli.isValidSandboxName(name))
                return ParseResult(null, "invalid sandbox name $name")
            fun flag(key: String, default: Boolean): Boolean? {
                val raw = values[key]?.trim() ?: return default
                return when (raw.lowercase(Locale.ROOT)) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            }
            val flags =
                BOOLEAN_KEYS.associateWith { (key, default) ->
                        flag(key, default) ?: return ParseResult(null, "$key must be true or false")
                    }
                    .mapKeys { it.key.first }
            val memory =
                values["memory"]?.let {
                    SbxCli.parseMemory(it)
                        ?: return ParseResult(null, "memory must be at least 512m, for example 4g")
                } ?: SbxCli.DEFAULT_MEMORY
            val cpus =
                values["cpus"]?.let {
                    SbxCli.parseCpus(it) ?: return ParseResult(null, "cpus must be 1 to 32")
                } ?: SbxCli.DEFAULT_CPUS
            val version =
                when {
                    values["openCodeVersion"] != null ->
                        SbxOpenCodeVersion.parse(values["openCodeVersion"])
                            ?: return ParseResult(null, "openCodeVersion must be 1.x or 2.x")
                    else -> SbxOpenCodeVersion.fromYaml(values)
                }
            val openCodeImage = SbxCli.normalizeOpenCodeImage(values["openCodeImage"])
            SbxCli.openCodeImageProblem(openCodeImage, version)?.let {
                return ParseResult(null, it)
            }
            val hostPort =
                values["hostPort"]
                    ?.trim()
                    ?.ifBlank { null }
                    ?.let { raw ->
                        SbxSettingsValues.positiveDecimal(raw)?.takeIf { it <= 65535 }
                            ?: return ParseResult(null, "hostPort must be 1 to 65535")
                    }
            val extraMounts = ArrayList<SbxExtraMount>()
            for (mount in mounts) {
                val rawHost = mount["host"].orEmpty()
                if (rawHost.isBlank())
                    return ParseResult(null, "every extraMounts entry needs a host")
                val suffixReadOnly =
                    rawHost.endsWith(":ro", ignoreCase = true) && rawHost.length > 3
                val host = SbxCli.posixPath(if (suffixReadOnly) rawHost.dropLast(3) else rawHost)
                if (host.isBlank()) return ParseResult(null, "every extraMounts entry needs a host")
                val readOnly =
                    when (mount["readOnly"]?.trim()?.lowercase(Locale.ROOT)) {
                        null -> suffixReadOnly
                        "true" -> true
                        "false" -> suffixReadOnly
                        else -> return ParseResult(null, "readOnly must be true or false")
                    }
                val sandbox = SbxCli.posixPath(mount["sandbox"]?.ifBlank { null } ?: host)
                extraMounts += SbxExtraMount(host, sandbox, readOnly)
            }
            return ParseResult(
                SbxLaunchSpec(
                    schemaVersion = schema,
                    canonicalDirectory = directory,
                    name = name,
                    memory = memory,
                    cpus = cpus,
                    kits = kits.distinct(),
                    extraMounts = extraMounts,
                    shareHostOpencodeConfig = flags.getValue("shareHostOpencodeConfig"),
                    openCodeVersion = version,
                    enableIntellijMcp = flags.getValue("enableIntellijMcp"),
                    useSandbox = flags.getValue("useSandbox"),
                    hostPort = hostPort,
                    protectSandboxFiles = flags.getValue("protectSandboxFiles"),
                    persistSandboxSessions = flags.getValue("persistSandboxSessions"),
                    workingDirectory = workingDirectory,
                    openCodeImage = openCodeImage,
                ),
                null,
                explicitName,
            )
        }

        private val TOP_LEVEL_KEY = Regex("^([A-Za-z][A-Za-z0-9_]*):(?:\\s+(.*)|)$")
        private val LIST_ITEM = Regex("^-\\s+(.*)$")
        private val MOUNT_ITEM_START = Regex("^-\\s+(host|sandbox|readOnly):(?:\\s+(.*)|)$")
        private val MOUNT_ITEM_KEY = Regex("^(host|sandbox|readOnly):(?:\\s+(.*)|)$")
        private val LEGACY_LIST_KEYS =
            setOf("setupCommands", "networkAllows", "networkAllowPresets", "extraNetworkAllows")
        private val BOOLEAN_KEYS =
            listOf(
                "shareHostOpencodeConfig" to false,
                "enableIntellijMcp" to false,
                "useSandbox" to true,
                "protectSandboxFiles" to true,
                "persistSandboxSessions" to true,
                "installOpenCodeV2" to false,
            )
        private val KNOWN_SCALAR_KEYS =
            setOf(
                "schemaVersion",
                "canonicalDirectory",
                "workingDirectory",
                "name",
                "memory",
                "cpus",
                "openCodeVersion",
                "openCodeImage",
                "hostPort",
            ) + BOOLEAN_KEYS.map { it.first }

        /**
         * Keys [toYaml] owns; any other top-level block in a hand-edited spec is kept as written.
         */
        private val WRITTEN_KEYS = KNOWN_SCALAR_KEYS + setOf("kits", "extraMounts")

        private data class YamlBlock(val key: String?, val lines: List<String>)

        private fun yamlBlocks(text: String): List<YamlBlock> {
            val blocks = ArrayList<YamlBlock>()
            var key: String? = null
            var lines = ArrayList<String>()
            for (line in text.removeSuffix("\n").split('\n').map { it.removeSuffix("\r") }) {
                val top = TOP_LEVEL_KEY.matchEntire(stripYamlComment(line).trimEnd())
                if (top != null && !line.startsWith(" ") && !line.startsWith("-")) {
                    if (key != null || lines.isNotEmpty()) blocks += YamlBlock(key, lines)
                    key = top.groupValues[1]
                    lines = arrayListOf(line)
                } else {
                    lines += line
                }
            }
            if (key != null || lines.isNotEmpty()) blocks += YamlBlock(key, lines)
            return blocks
        }

        private fun normalizedBlock(lines: List<String>): List<String> =
            lines
                .map { stripYamlComment(it).trimEnd() }
                .filter { it.isNotBlank() }
                .map { line ->
                    val scalar = TOP_LEVEL_KEY.matchEntire(line)
                    if (scalar != null && scalar.groupValues[2].isNotBlank()) {
                        val value = scalar.groupValues[2].trim()
                        "${scalar.groupValues[1]}: ${unquote(value) ?: value}"
                    } else {
                        val item = LIST_ITEM.matchEntire(line.trim())
                        if (item != null)
                            "- ${unquote(item.groupValues[1].trim()) ?: item.groupValues[1]}"
                        else line.trim()
                    }
                }

        /**
         * Applies [generated] (from [toYaml]) to a spec someone may have edited by hand: comments,
         * key order, unknown keys and unchanged values keep their original text; changed keys are
         * replaced in place, removed ones dropped, new ones appended.
         */
        internal fun mergeYaml(existing: String, generated: String): String {
            val next = yamlBlocks(generated).filter { it.key != null }.associateBy { it.key!! }
            val out = ArrayList<String>()
            val written = HashSet<String>()
            for (block in yamlBlocks(existing)) {
                val key = block.key
                if (key == null || key !in WRITTEN_KEYS) {
                    out += block.lines
                    continue
                }
                val replacement = next[key]
                // Trailing comment or blank lines usually introduce the next key; keep them.
                val trailing =
                    block.lines.takeLastWhile { it.isBlank() || it.trimStart().startsWith("#") }
                val body = block.lines.dropLast(trailing.size)
                if (replacement != null && written.add(key)) {
                    out +=
                        if (normalizedBlock(body) == normalizedBlock(replacement.lines)) body
                        else replacement.lines
                }
                out += trailing
            }
            next.values.filter { it.key !in written }.forEach { out += it.lines }
            return out.joinToString("\n").trimEnd('\n') + "\n"
        }

        /** UI polling can reuse a preview. Workers must see edits even with unchanged metadata. */
        fun inspect(
            canonicalDirectory: String?,
            allowCached: Boolean = ApplicationManager.getApplication()?.isDispatchThread == true,
        ): SbxLaunchSpecInspection {
            val directory =
                OpenCodeServerProtocol.canonicalOpenCodeDirectory(canonicalDirectory)
                    ?: return SbxLaunchSpecInspection.Missing
            val path =
                projectSpecCandidates(directory).firstOrNull {
                    !Files.notExists(it, LinkOption.NOFOLLOW_LINKS)
                } ?: return SbxLaunchSpecInspection.Missing
            val attributes = runCatching {
                Files.readAttributes(
                    path,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }
                .getOrNull()
            if (attributes?.isRegularFile != true || Files.isSymbolicLink(path.parent))
                return SbxLaunchSpecInspection.Invalid(
                    path,
                    "Expected a readable project file without symbolic links.",
                )
            if (attributes.size() > MAX_SPEC_BYTES)
                return SbxLaunchSpecInspection.Invalid(path, SPEC_SIZE_ERROR)
            val stamp =
                Stamp(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size())
            if (allowCached) {
                inspectionCache[path]
                    ?.takeIf { it.directory == directory && it.stamp == stamp }
                    ?.let {
                        return it.result
                    }
            }
            val result = inspectUncached(directory, path)
            inspectionCache[path] = CachedInspection(directory, stamp, result)
            return result
        }

        private data class Stamp(val key: Any?, val modified: FileTime, val size: Long)

        private data class CachedInspection(
            val directory: String,
            val stamp: Stamp,
            val result: SbxLaunchSpecInspection,
        )

        private val inspectionCache =
            java.util.concurrent.ConcurrentHashMap<Path, CachedInspection>()

        // Include comments and unknown fields. Different malformed files can have the same error.
        private fun revision(text: String): String =
            HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

        // The file can grow or be replaced between inspection, merge and migration cleanup.
        private fun readSpec(path: Path): String? =
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
                .use { it.readNBytes(MAX_SPEC_BYTES + 1) }
                .takeIf { it.size <= MAX_SPEC_BYTES }
                ?.decodeToString(throwOnInvalidSequence = true)

        private fun inspectUncached(directory: String, path: Path): SbxLaunchSpecInspection {
            val text = runCatching {
                readSpec(path) ?: return SbxLaunchSpecInspection.Invalid(path, SPEC_SIZE_ERROR)
            }
                .getOrElse {
                    return SbxLaunchSpecInspection.Invalid(path, "Could not read sandbox spec.")
                }
            val stamp = revision(text)
            return runCatching {
                val parsed = parseYamlResult(text)
                val spec =
                    parsed.spec
                        ?: return SbxLaunchSpecInspection.Invalid(
                            path,
                            parsed.error ?: "Unsupported or incomplete sandbox spec.",
                            stamp,
                        )
                val stored = Path.of(SbxCli.posixPath(spec.canonicalDirectory))
                // A project spec may use an alias, but must never redirect launcher installation
                // or provisioning to a different repository. Resolve the link on every fresh read.
                val root = workspaceBaseForSpec(path).resolve(stored).toRealPath()
                if (root != Path.of(directory))
                    return SbxLaunchSpecInspection.Invalid(
                        path,
                        "canonicalDirectory must resolve to the OpenCode project directory.",
                        stamp,
                    )
                val resolved =
                    spec.copy(
                        canonicalDirectory = directory,
                        name =
                            parsed.explicitName?.takeIf { stored.isAbsolute }
                                ?: SbxCli.sandboxName(directory),
                    )
                val workdir = runCatching {
                    OpenCodeHostPaths.workingDirectory(root, resolved, emptyList())
                }
                    .getOrNull()
                if (workdir == null) {
                    return SbxLaunchSpecInspection.Invalid(
                        path,
                        "workingDirectory must resolve to one directory inside the workspace.",
                        stamp,
                    )
                }
                SbxLaunchSpecInspection.Valid(resolved, path, workdir, stamp)
            }
                .getOrElse { error ->
                    SbxLaunchSpecInspection.Invalid(
                        path,
                        error.message ?: "Could not read sandbox spec.",
                        stamp,
                    )
                }
        }

        fun load(canonicalDirectory: String?): SbxLaunchSpec? {
            return (inspect(canonicalDirectory) as? SbxLaunchSpecInspection.Valid)?.spec
        }

        fun usesSandbox(canonicalDirectory: String?): Boolean {
            return when (val result = inspect(canonicalDirectory)) {
                is SbxLaunchSpecInspection.Valid -> result.spec.useSandbox
                is SbxLaunchSpecInspection.Invalid -> true
                SbxLaunchSpecInspection.Missing -> false
            }
        }

        /** Read the port and runtime from the same project spec immediately before launch. */
        fun hostPortArgument(canonicalDirectory: String?, fallback: String): String? {
            return when (val result = inspect(canonicalDirectory, allowCached = false)) {
                is SbxLaunchSpecInspection.Valid ->
                    if (result.spec.useSandbox) null
                    else result.spec.hostPort?.toString() ?: OpenCodeServerProtocol.DYNAMIC_PORT
                is SbxLaunchSpecInspection.Invalid -> null
                SbxLaunchSpecInspection.Missing -> fallback
            }
        }

        fun configDir(): Path {
            val override = System.getenv(CONFIG_DIR_ENV)?.trim()?.ifBlank { null }
            if (override != null) return Path.of(override)
            val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            return if (os.contains("win")) {
                val appData =
                    System.getenv("APPDATA")?.trim()?.ifBlank { null }
                        ?: System.getProperty("user.home")
                Path.of(appData, "opencode-web-panel")
            } else {
                Path.of(System.getProperty("user.home"), ".config", "opencode-web-panel")
            }
        }

        const val PROJECT_SPEC_NAME = "opencode-sbx.yaml"
        const val LEGACY_PROJECT_SPEC_NAME = "opencode-web-panel.sbx.yaml"
        val LEGACY_PROJECT_SPEC_NAMES = listOf("opencode.sbx.yaml", LEGACY_PROJECT_SPEC_NAME)
        const val PROJECT_LAUNCHER_UNIX = "opencode-sbx.sh"
        const val PROJECT_LAUNCHER_WINDOWS = "opencode-sbx.cmd"

        fun specPath(name: String): Path {
            require(SbxCli.isValidSandboxName(name)) { "Invalid sandbox name: $name" }
            return configDir().resolve("sbx").resolve("$name.yaml")
        }

        fun projectControlDir(canonicalDirectory: String): Path =
            Path.of(canonicalDirectory, SbxCli.PROJECT_CONTROL_DIR)

        fun projectSpecPath(canonicalDirectory: String): Path =
            projectControlDir(canonicalDirectory).resolve(PROJECT_SPEC_NAME)

        fun projectSpecCandidates(canonicalDirectory: String): List<Path> {
            val root = Path.of(canonicalDirectory)
            return listOf(projectSpecPath(canonicalDirectory)) +
                (listOf(PROJECT_SPEC_NAME) + LEGACY_PROJECT_SPEC_NAMES).map { root.resolve(it) }
        }

        fun workspaceBaseForSpec(specPath: Path): Path {
            val parent = specPath.toAbsolutePath().normalize().parent ?: return specPath
            val nested =
                parent.fileName?.toString() == SbxCli.PROJECT_CONTROL_DIR &&
                    specPath.fileName.toString() == PROJECT_SPEC_NAME
            return if (nested) parent.parent ?: parent else parent
        }

        /** Startup may migrate an existing spec. Only Settings can create a new one. */
        fun refreshLaunchers(expected: SbxLaunchSpec): Path? {
            val directory = expected.canonicalDirectory
            val saved =
                inspect(directory, allowCached = false) as? SbxLaunchSpecInspection.Valid
                    ?: return null
            if (saved.spec != expected) return null
            return persist(
                expected,
                saved,
                writeProjectSpec = saved.path != projectSpecPath(directory),
            )
        }

        fun persist(
            spec: SbxLaunchSpec,
            expected: SbxLaunchSpecInspection =
                inspect(spec.canonicalDirectory, allowCached = false),
            stillCurrent: () -> Boolean = { true },
        ): Path? = persist(spec, expected, writeProjectSpec = true, stillCurrent = stillCurrent)

        private fun persist(
            spec: SbxLaunchSpec,
            expected: SbxLaunchSpecInspection,
            writeProjectSpec: Boolean,
            stillCurrent: () -> Boolean = { true },
        ): Path? {
            val directory =
                OpenCodeServerProtocol.canonicalOpenCodeDirectory(spec.canonicalDirectory)
                    ?: return null
            if (expected is SbxLaunchSpecInspection.Invalid && expected.revision == null)
                return null
            val named =
                spec.copy(
                    canonicalDirectory = directory,
                    name = spec.name.ifBlank { SbxCli.sandboxName(directory) },
                )
            return runCatching {
                val projectPath = projectSpecPath(directory)
                fun unchanged() =
                    Path.of(spec.canonicalDirectory).toRealPath() == Path.of(directory) &&
                        !Files.isSymbolicLink(projectPath.parent) &&
                        inspect(directory, allowCached = false) == expected &&
                        stillCurrent()

                // Settings, port recovery and Start can run on different workers.
                synchronized(writeLock) {
                    if (!unchanged()) return null
                    val yaml =
                        if (writeProjectSpec) projectYaml(named, expected) ?: return null else null
                    Files.createDirectories(projectPath.parent)
                    if (projectPath.parent.toRealPath() != projectPath.parent) return null
                    installLaunchers(projectPath.parent)
                    if (yaml != null) {
                        replaceFile(projectPath, yaml) { if (!unchanged()) return null }
                        inspectionCache.remove(projectPath)
                    } else if (!unchanged()) return null
                    // The project file is committed. A leftover legacy file must not make Apply
                    // report a failed save and leave the runtime on the old settings.
                    runCatching {
                        if (writeProjectSpec) removeMigratedSpec(expected, projectPath)
                        removeLegacyLaunchers(Path.of(directory))
                    }
                        .onFailure { error ->
                            logger<SbxLaunchSpec>()
                                .warn("Could not remove legacy sandbox files: ${error.message}")
                        }
                    persistMachineCopy(named)
                }
                refreshIdeFiles(directory)
                projectPath
            }
                .onFailure { error ->
                    logger<SbxLaunchSpec>()
                        .warn("Could not persist SBX launch spec: ${error.message}")
                }
                .getOrNull()
        }

        private val writeLock = Any()

        /** Preview and persistence must validate the same edit, including retained comments. */
        internal fun projectYaml(spec: SbxLaunchSpec, expected: SbxLaunchSpecInspection): String? {
            fun checkSize(yaml: String) {
                require(yaml.toByteArray().size <= MAX_SPEC_BYTES) {
                    "These changes would make $PROJECT_SPEC_NAME larger than 1 MiB. " +
                        "Shorten the kit or mount lists, or trim comments in the file and reset this page."
                }
            }
            // A relative spec always derives the VM name from its checkout. Converting a
            // machine-specific name to that layout would silently switch conversation stores.
            val generated =
                if (spec.name == SbxCli.sandboxName(spec.canonicalDirectory))
                    spec.copy(canonicalDirectory = "./").toYaml()
                else spec.toYaml()
            checkSize(generated)
            val result = parseYamlResult(generated)
            val parsed =
                requireNotNull(result.spec) {
                    "Check $PROJECT_SPEC_NAME: ${result.error ?: "Incomplete sandbox settings."}"
                }
            if (expected !is SbxLaunchSpecInspection.Valid) return generated
            val previous = readSpec(expected.path) ?: return null
            if (revision(previous) != expected.revision) return null
            val merged = mergeYaml(previous, generated)
            // Refuse the edit instead of dropping comments and unknown keys to make it fit.
            checkSize(merged)
            return if (parseYaml(merged) == parsed) merged else generated
        }

        private fun persistMachineCopy(spec: SbxLaunchSpec) {
            val app = ApplicationManager.getApplication() ?: return
            if (app.isDisposed || app.isUnitTestMode) return
            runCatching {
                // Before reading YAML, the standalone launcher only knows the checkout directory.
                val machinePath = specPath(SbxCli.sandboxName(spec.canonicalDirectory))
                Files.createDirectories(machinePath.parent)
                val yaml = spec.toYaml()
                require(yaml.toByteArray().size <= MAX_SPEC_BYTES) { SPEC_SIZE_ERROR }
                replaceFile(machinePath, yaml)
                installLaunchers(configDir().resolve("bin"))
            }
                .onFailure { error ->
                    logger<SbxLaunchSpec>()
                        .warn("Could not persist machine SBX launch copy: ${error.message}")
                }
        }

        private inline fun replaceFile(path: Path, text: String, beforeMove: () -> Unit = {}) {
            val tmp = Files.createTempFile(path.parent, ".${path.fileName}-", ".tmp")
            try {
                Files.writeString(tmp, text, StandardCharsets.UTF_8)
                beforeMove()
                try {
                    Files.move(
                        tmp,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
        }

        /** Path of the extra-network kit's descriptor, whether or not it exists yet. */
        fun networkKitSpecPath(canonicalDirectory: String): Path =
            projectControlDir(canonicalDirectory)
                .resolve(SbxCli.NETWORK_KIT_DIR)
                .resolve(SbxCli.KIT_SPEC_NAMES.first())

        /**
         * The files here are written with java.nio, which the IDE only notices at its next refresh.
         * Without this the Project view and the IDE's file chooser keep showing the project without
         * `opencode-sbx/` until the window regains focus.
         */
        fun refreshIdeFiles(canonicalDirectory: String) {
            // The project folder itself lists the new control directory and drops the legacy
            // root files; everything below the control directory is ours.
            refreshIdePaths(listOf(Path.of(canonicalDirectory)), recursive = false)
            refreshIdePaths(listOf(projectControlDir(canonicalDirectory)), recursive = true)
        }

        fun refreshIdePaths(paths: List<Path>, recursive: Boolean) {
            val app = ApplicationManager.getApplication()
            if (app == null || app.isDisposed) return
            try {
                val files = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                if (app.isDispatchThread) {
                    files.refreshNioFiles(paths, true, recursive, null)
                    return
                }
                // refreshNioFiles first looks each path up synchronously, and creating an entry
                // the IDE has not seen waits for the EDT: a sandbox start would stall behind an
                // open Settings dialog. A worker only asks for a refresh of what is known.
                for (path in paths) {
                    var known: Path? = path
                    while (known != null) {
                        val file = files.findFileByNioFile(known)
                        if (file != null) {
                            // A worker can inherit the temporary modality of a progress dialog.
                            // Publish VFS changes independently, when model writes are safe.
                            RefreshQueue.getInstance()
                                .refresh(
                                    true,
                                    recursive && known == path,
                                    null,
                                    ModalityState.nonModal(),
                                    file,
                                )
                            break
                        }
                        known = known.parent
                    }
                }
            } catch (cancelled: com.intellij.openapi.progress.ProcessCanceledException) {
                throw cancelled
            } catch (error: Exception) {
                logger<SbxLaunchSpec>()
                    .warn("Could not refresh the IDE's view of $paths: ${error.message}")
            }
        }

        fun yamlScalar(value: String): String {
            if (value.isEmpty()) return "\"\""
            val needsQuotes =
                value.any { it.isWhitespace() || it in ":#{}[]&*?|>!%@`'\"," } ||
                    value.startsWith("-") ||
                    value == "true" ||
                    value == "false" ||
                    value == "null"
            if (!needsQuotes) return value
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }

        /** Index just after the closing quote. Only the quoting style of this scalar applies. */
        private fun quotedEnd(value: String, start: Int): Int? {
            val quote = value[start]
            var i = start + 1
            while (i < value.length) {
                val char = value[i++]
                when {
                    quote == '"' && char == '\\' -> i++
                    char != quote -> Unit
                    quote == '\'' && value.getOrNull(i) == '\'' -> i++
                    else -> return i
                }
            }
            return null
        }

        fun unquote(value: String): String? {
            val trimmed = value.trim()
            val first = trimmed.firstOrNull() ?: return ""
            if (first != '"' && first != '\'') {
                return trimmed.takeUnless { first == '[' || first == '{' || it == "|" || it == ">" }
            }
            if (quotedEnd(trimmed, 0) != trimmed.length) return null
            if (first == '"') {
                return trimmed
                    .substring(1, trimmed.length - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
            }
            return trimmed.substring(1, trimmed.length - 1).replace("''", "'")
        }

        private val VALUE_PREFIX = Regex("""^[ \t]*(?:-[ \t]+)?(?:[A-Za-z][A-Za-z0-9_]*:[ \t]+)?""")

        private fun stripYamlComment(line: String): String {
            if ('#' !in line) return line
            var index = VALUE_PREFIX.find(line)!!.value.length
            val flow = line.getOrNull(index) == '['
            if (flow) index++
            var start = true
            while (index < line.length) {
                val char = line[index]
                if (start && (char == '\'' || char == '"')) {
                    index = quotedEnd(line, index) ?: return line
                    start = false
                    continue
                }
                if (char == '#' && (index == 0 || line[index - 1].isWhitespace())) {
                    return line.take(index)
                }
                if (!char.isWhitespace()) start = flow && char == ','
                index++
            }
            return line
        }

        // The line-based kit list trims entries and skips comments. `kit add` also parses
        // option-like arguments as flags. Local paths starting with '-' must use './'.
        private fun validKit(ref: String): Boolean =
            ref.isNotEmpty() && ref == ref.trim() && !ref.startsWith('#') && !ref.startsWith('-')

        private fun parseFlowSequence(value: String): List<String>? {
            if (!value.startsWith("[") || !value.endsWith("]")) return null
            val items = ArrayList<String>()
            val end = value.lastIndex
            var i = 1
            while (i < end) {
                while (i < end && value[i].isWhitespace()) i++
                if (i == end) break
                val start = i
                if (value[i] == '"' || value[i] == '\'') {
                    i = quotedEnd(value, i) ?: return null
                } else {
                    while (i < end && value[i] != ',') {
                        if (value[i] == '[' || value[i] == ']') return null
                        i++
                    }
                }
                val item = unquote(value.substring(start, i)) ?: return null
                if (!validKit(item)) return null
                items += item
                while (i < end && value[i].isWhitespace()) i++
                if (i < end && value[i++] != ',') return null
            }
            return items
        }

        private fun appendStringList(out: StringBuilder, key: String, values: List<String>) {
            if (values.isEmpty()) {
                out.append(key).append(": []\n")
                return
            }
            out.append(key).append(":\n")
            values.forEach { value -> out.append("  - ").append(yamlScalar(value)).append('\n') }
        }

        // Only remove the legacy file actually migrated. Another checkout or editor may have
        // supplied a different root file while the settings dialog was open.
        private fun removeMigratedSpec(expected: SbxLaunchSpecInspection, projectPath: Path) {
            val (path, stamp) =
                when (expected) {
                    SbxLaunchSpecInspection.Missing -> return
                    is SbxLaunchSpecInspection.Invalid -> expected.path to expected.revision
                    is SbxLaunchSpecInspection.Valid -> expected.path to expected.revision
                }
            if (path == projectPath || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return
            val current = readSpec(path) ?: return
            if (revision(current) == stamp) Files.deleteIfExists(path)
        }

        private fun removeLegacyLaunchers(directory: Path) {
            listOf(PROJECT_LAUNCHER_UNIX, PROJECT_LAUNCHER_WINDOWS).forEach { name ->
                val path = directory.resolve(name)
                if (Files.isRegularFile(path)) Files.deleteIfExists(path)
            }
        }

        private fun installLaunchers(directory: Path) {
            Files.createDirectories(directory)
            copyResource(
                "opencode-sbx.sh",
                directory.resolve(PROJECT_LAUNCHER_UNIX),
                executable = true,
            )
            // Git for Windows checks out CRLF by default; Git Bash then fails on `set -o
            // pipefail\r`.
            replaceFile(directory.resolve(".gitattributes"), "*.sh text eol=lf\n")
            Files.deleteIfExists(directory.resolve(PROJECT_LAUNCHER_WINDOWS))
            // Older releases shipped these guest scripts beside the launcher.
            Files.deleteIfExists(directory.resolve("opencode-sbx-install-v2.sh"))
            Files.deleteIfExists(directory.resolve("opencode-sbx-version-v2.sh"))
            Files.deleteIfExists(directory.resolve("opencode-sbx-config-v2.json"))
        }

        private fun copyResource(name: String, target: Path, executable: Boolean) {
            val stream =
                checkNotNull(SbxLaunchSpec::class.java.getResourceAsStream(name)) {
                    "Missing sandbox script: $name"
                }
            stream.use { input ->
                Files.copy(input, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            if (executable) {
                runCatching { target.toFile().setExecutable(true, false) }
            }
        }
    }
}
