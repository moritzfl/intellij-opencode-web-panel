package de.moritzf.opencodewebpanel.server

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.progress.ProgressManager
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale

/** Resolve without Git network operations, then verify anonymously on the supported forge only. */
internal object OpenCodePublicRepository {
    private val scpRemote = Regex("""^(?:[^/@:\s]+@)?([A-Za-z0-9.-]+):([^?#\s]+)$""")
    private val segment = Regex("""[A-Za-z0-9_.-]+""")
    private const val TIMEOUT_MILLIS = 3_000

    internal data class Remote(val host: String, val path: String) {
        val url: String
            get() = "https://$host/$path"

        val api: String
            get() =
                when (host) {
                    "github.com" -> "https://api.github.com/repos/$path"
                    "gitlab.com" ->
                        "https://gitlab.com/api/v4/projects/" +
                            URLEncoder.encode(path, StandardCharsets.UTF_8)
                    else -> error("Unsupported forge")
                }

        fun isPublic(json: String): Boolean {
            val body = parseJsonObject(json) ?: return false
            return when (host) {
                "github.com" ->
                    body.stringMember("full_name").equals(path, ignoreCase = true) &&
                        body.booleanMember("private") == false &&
                        body.stringMember("visibility") == "public"
                "gitlab.com" ->
                    body.stringMember("path_with_namespace").equals(path, ignoreCase = true) &&
                        body.stringMember("visibility") == "public"
                else -> false
            }
        }
    }

    fun verify(
        workspace: String,
        referenceBase: String,
        paths: List<Path>,
        loadPublicMetadata: (String) -> String? = { url ->
            OpenCodeHttpTransport.httpGet(
                url,
                null,
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
                maxResponseChars = 128 * 1024,
                followRedirects = false,
            )
        },
    ): String? {
        if (paths.isEmpty()) return null
        val cwd = realDirectory(workspace) ?: return null
        val base = realDirectory(referenceBase) ?: return null
        val root = gitRoot(cwd) ?: return null
        if (gitRoot(base) != root || paths.any { !withinWorktree(base.resolve(it), root) })
            return null
        val remote =
            parseRemote(
                readGit(root, "config", "--local", "--no-includes", "--get", "remote.origin.url"),
            ) ?: return null
        ProgressManager.checkCanceled()
        return remote.url.takeIf { loadPublicMetadata(remote.api)?.let(remote::isPublic) == true }
    }

    internal fun parseRemote(remote: String?): Remote? {
        val raw = remote?.trim()?.takeIf { it.length in 1..1024 } ?: return null
        val (host, path) =
            if ("://" in raw) {
                val uri = runCatching { URI(raw) }.getOrNull() ?: return null
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                val defaultPort =
                    when (scheme) {
                        "https" -> 443
                        "http" -> 80
                        "ssh" -> 22
                        "git" -> 9418
                        else -> return null
                    }
                if (
                    uri.rawQuery != null ||
                        uri.rawFragment != null ||
                        (uri.port != -1 && uri.port != defaultPort)
                )
                    return null
                (uri.host ?: return null) to uri.rawPath.orEmpty().removePrefix("/")
            } else {
                val match = scpRemote.matchEntire(raw) ?: return null
                match.groupValues[1] to match.groupValues[2]
            }
        val forge = host.lowercase(Locale.ROOT)
        val repo = path.trimEnd('/').removeSuffix(".git")
        val parts = repo.split('/')
        if (
            forge !in setOf("github.com", "gitlab.com") ||
                parts.size < 2 ||
                (forge == "github.com" && parts.size != 2) ||
                parts.any { it == "." || it == ".." || !segment.matches(it) }
        )
            return null
        return Remote(forge, repo)
    }

    private fun withinWorktree(path: Path, root: Path): Boolean {
        val target = path.normalize()
        if (!target.isAbsolute || !target.startsWith(root)) return false
        val ancestor =
            generateSequence(target) { it.parent }
                .firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } ?: return false
        val real = runCatching { ancestor.toRealPath() }.getOrNull() ?: return false
        return real.startsWith(root) &&
            gitRoot(if (Files.isDirectory(real)) real else real.parent) == root
    }

    private fun gitRoot(directory: Path): Path? =
        generateSequence(directory) { it.parent }
            .firstOrNull { Files.exists(it.resolve(".git"), LinkOption.NOFOLLOW_LINKS) }

    private fun realDirectory(path: String): Path? = runCatching {
        Path.of(path).takeIf(Path::isAbsolute)?.toRealPath()
    }
        .getOrNull()
        ?.takeIf(Files::isDirectory)

    private fun readGit(directory: Path, vararg args: String): String? {
        ProgressManager.checkCanceled()
        return try {
            val git = OpenCodeProcessLaunch.detectExecutablePath("git") ?: return null
            val handler =
                CapturingProcessHandler(
                    GeneralCommandLine(listOf(git) + args).withWorkDirectory(directory.toFile()),
                )
            val indicator = ProgressManager.getGlobalProgressIndicator()
            val output =
                if (indicator == null) handler.runProcess(TIMEOUT_MILLIS, true)
                else handler.runProcessWithProgressIndicator(indicator, TIMEOUT_MILLIS, true)
            output.stdout.trim().takeIf {
                !output.isTimeout &&
                    !output.isCancelled &&
                    output.exitCode == 0 &&
                    it.length in 1..1024
            }
        } catch (_: ExecutionException) {
            null
        }
    }
}
