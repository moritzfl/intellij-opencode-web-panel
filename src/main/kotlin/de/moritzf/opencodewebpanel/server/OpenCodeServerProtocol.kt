package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.text.SemVer
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.isAbsoluteDirectory
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpGetResult
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpPostResult
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import org.jetbrains.annotations.TestOnly

internal object OpenCodeServerProtocol {
    private const val HOST = "127.0.0.1"
    const val SANDBOX_SERVE_HOST = "0.0.0.0"
    const val SANDBOX_SERVE_PORT = 4096
    const val DYNAMIC_PORT = OpenCodeSettingsState.DYNAMIC_PORT
    const val CHECK_INTERVAL_SECONDS = 30L
    const val HEALTH_CHECK_CONFIRMATION_ATTEMPTS = 2
    const val HEALTH_CHECK_CONFIRMATION_DELAY_MILLIS = 3_000L
    const val HEALTH_CHECK_CONFIRMATION_TIMEOUT_MILLIS = 5_000

    private const val START_FAILURE_BACKOFF_BASE_MILLIS = 5_000L
    private const val START_FAILURE_BACKOFF_MAX_MILLIS = 60_000L
    const val HEALTH_PATH = OpenCodeApiContract.HEALTH_PATH
    const val GLOBAL_HEALTH_PATH = OpenCodeApiContract.GLOBAL_HEALTH_PATH
    const val STATUS_PATH = OpenCodeApiContract.STATUS_PATH
    /** CLI 2.0.8+ renamed [STATUS_PATH] to this. Same `{version,pid,urls}` identity JSON. */
    const val INFO_PATH = OpenCodeApiContract.INFO_PATH

    fun eventPath(protocol: OpenCodeWireProtocol): String? = OpenCodeApiContract.eventPath(protocol)

    const val DISPOSE_PATH = OpenCodeApiContract.DISPOSE_PATH
    const val BASIC_AUTH_USERNAME = "opencode"
    const val DEFAULT_EXECUTABLE = OpenCodeSettingsState.DEFAULT_EXECUTABLE
    /** Bump this when the plugin requires a newer OpenCode release. */
    const val MINIMUM_SUPPORTED_OPENCODE_VERSION = "1.18.0"
    const val OPEN_FILE_LINK_SCHEME = "opencode-web-panel"
    const val OPEN_FILE_LINK_HOST = "open-file"
    const val OPEN_CODE_THEME_ID_STORAGE_KEY = "opencode-theme-id"
    const val OPEN_CODE_COLOR_SCHEME_STORAGE_KEY = "opencode-color-scheme"
    const val NOTIFICATION_GROUP_ID = "OpenCode Web Panel"
    const val RECENT_SESSION_WINDOW_MILLIS = OpenCodeSessionApi.RECENT_SESSION_WINDOW_MILLIS
    private val minimumSupportedOpenCodeVersion =
        requireNotNull(SemVer.parseFromText(MINIMUM_SUPPORTED_OPENCODE_VERSION))
    private val runeWebUiVersion = requireNotNull(SemVer.parseFromText("2.6.0"))
    private val runeGroupedWaitVersion = requireNotNull(SemVer.parseFromText("2.6.7"))

    /** Rune 2.6 replaced Solid's path router with query-based browser history. */
    fun isRuneWebUi(version: String?): Boolean = runCatching {
        parseOpenCodeVersion(version)?.let { it >= runeWebUiVersion } == true
    }
        .getOrDefault(false)

    /**
     * Rune 2.6.7 folds `wait` and `request_secret` calls into activity groups like any other tool.
     * An unreported version gets the newest rules.
     */
    fun runeGroupsWaitCalls(version: String?): Boolean =
        runCatching { parseOpenCodeVersion(version)?.let { it >= runeGroupedWaitVersion } }
            .getOrNull() != false

    fun buildServerRootUrl(serverUrl: String): String =
        OpenCodeApiContract.buildServerRootUrl(serverUrl)

    fun buildProjectUrl(serverUrl: String, projectBasePath: String? = null): String {
        val root = serverUrl.trimEnd('/')
        if (projectBasePath.isNullOrBlank()) return root
        return "$root/${encodeDirectory(projectBasePath)}/session"
    }

    /**
     * The opencode 1.18 web UI routes sessions under `/server/<serverKey>/session[/<id>]`, where
     * `serverKey` is the base64url (no padding) of the server origin — the SPA computes it exactly
     * like [encodeDirectory]. This is the route the plugin boots and navigates to; the older
     * `/<encodedDir>/session` project route is only kept as a redirect by the SPA and, without a
     * session id, crashes its error boundary, so the plugin no longer uses it.
     */
    fun buildServerSessionUrl(serverUrl: String, sessionId: String? = null): String =
        buildServerSessionUrl(serverUrl, sessionId, version = null, directory = null)

    fun buildServerSessionUrl(
        serverUrl: String,
        sessionId: String?,
        version: String?,
        directory: String? = null,
    ): String {
        if (isRuneWebUi(version)) {
            val parameters = buildList {
                if (!sessionId.isNullOrBlank()) {
                    add("session=" + java.net.URLEncoder.encode(sessionId, StandardCharsets.UTF_8))
                }
                if (!directory.isNullOrBlank()) {
                    add(
                        "directory=" +
                            java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8),
                    )
                }
            }
            if (parameters.isEmpty()) return buildServerRootUrl(serverUrl) + "/"
            return buildServerRootUrl(serverUrl) + "/?" + parameters.joinToString("&")
        }
        // The id-less /server/<key>/session shell has no page content in OpenCode 1.18.29.
        // Home is a real landing page and lets OpenCode restore its own tabs/session selection.
        if (sessionId.isNullOrBlank()) return buildServerRootUrl(serverUrl) + "/"
        val base =
            "${buildServerRootUrl(serverUrl)}/server/${encodeDirectory(buildOrigin(serverUrl))}/session"
        return "$base/$sessionId"
    }

    fun localFileDropText(file: File, projectBasePath: String?): String? {
        val projectRoot =
            projectBasePath
                ?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it).toAbsolutePath().normalize() } ?: return null
        val filePath = file.toPath().toAbsolutePath().normalize()
        if (!filePath.startsWith(projectRoot) || filePath == projectRoot) return null
        if (!Files.isRegularFile(filePath)) return null
        val relativePath = projectRoot.relativize(filePath).joinToString("/") { it.toString() }
        if (relativePath.isBlank() || relativePath.startsWith("..")) return null
        return "file:$relativePath"
    }

    // A null serverUrl treats every http(s) target as external: with no server to stay on,
    // the embedded panel has no legitimate http destination of its own.
    fun externalHttpUrl(href: String?, serverUrl: String?): String? {
        val text = href?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val uri = URI(text)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            if (uri.host.isNullOrBlank()) return null
            if (shouldSendBasicAuthHeader(serverUrl, text)) return null
            uri.toString()
        } catch (_: Exception) {
            null
        }
    }

    fun isOpenFileLinkRequest(requestUrl: String?): Boolean {
        if (requestUrl == null) return false
        return try {
            val uri = URI(requestUrl)
            uri.scheme == OPEN_FILE_LINK_SCHEME && uri.host == OPEN_FILE_LINK_HOST
        } catch (_: Exception) {
            false
        }
    }

    fun openFileLinkHref(requestUrl: String?): String? {
        if (!isOpenFileLinkRequest(requestUrl)) return null
        return openFileLinkQueryParameter(requestUrl, "href")
    }

    fun openFileLinkBase(requestUrl: String?): String? {
        if (!isOpenFileLinkRequest(requestUrl)) return null
        return openFileLinkQueryParameter(requestUrl, "base")
    }

    fun parseOpenFileLinkPayload(payload: String?): OpenFileLinkPayload? {
        val text = payload?.takeIf { it.isNotBlank() } ?: return null
        if (text.trimStart().startsWith("{")) {
            val json = parseJsonObject(text) ?: return null
            if (json.has("markdown") && json.booleanMember("markdown") == null) return null
            for (key in listOf("basePath", "partID")) {
                if (json.has(key) && !json.get(key).isJsonNull && json.stringMember(key) == null)
                    return null
            }
            val partID = json.stringMember("partID")?.takeIf { it.isNotEmpty() }
            val literal = json.booleanMember("literal") ?: return null
            val markdown = json.booleanMember("markdown") == true
            val tool =
                if (partID != null) {
                    if (!literal || markdown) return null
                    OpenCodeToolSelection.parse(json, partID) ?: return null
                } else {
                    if (json.has("messageByPart") || json.has("scriptFiles")) return null
                    null
                }
            return OpenFileLinkPayload(
                json.stringMember("href")?.takeIf { it.isNotEmpty() && '\u0000' !in it }
                    ?: return null,
                json.stringMember("basePath")?.takeIf { it.isNotEmpty() },
                partID,
                literal = literal,
                markdown = markdown,
                tool = tool,
            )
        }
        val parts = text.split('\n', limit = 3)
        val href = parts.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return OpenFileLinkPayload(
            href,
            parts.getOrNull(1)?.takeIf { it.isNotBlank() },
            parts.getOrNull(2)?.takeIf { it.isNotBlank() },
        )
    }

    private fun openFileLinkQueryParameter(requestUrl: String?, name: String): String? {
        val url = requestUrl ?: return null
        return URI(url)
            .rawQuery
            ?.split('&')
            ?.firstOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', "")
            ?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
    }

    private fun URI.rawPathWithQuery(): String {
        // Trailing slashes are insignificant in the path but meaningful in a query value,
        // so normalize the path before appending the query.
        val path = (rawPath?.takeIf { it.isNotBlank() } ?: "/").trimEnd('/').ifBlank { "/" }
        val query = rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
        return path + query
    }

    /** Preserve duplicate keys so route consumers can reject ambiguous session or directory IDs. */
    internal fun queryParameters(uri: URI): List<Pair<String, String>> =
        uri.rawQuery
            ?.split('&')
            ?.map { parameter ->
                URLDecoder.decode(parameter.substringBefore('='), StandardCharsets.UTF_8) to
                    URLDecoder.decode(parameter.substringAfter('=', ""), StandardCharsets.UTF_8)
            }
            .orEmpty()

    internal data class NavigationRoute(val sessionID: String?, val directory: String?)

    internal data class PromptRoute(val route: NavigationRoute, val draftID: String? = null)

    internal fun validDraftId(id: String) =
        id.length in 1..128 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    /**
     * Only the frontend's own Home, draft and conversation routes are eligible for IDE context.
     * Compare parsed destinations: Rune normalizes query order, and Solid can report the same newly
     * opened draft twice. Neither should count as a second navigation.
     */
    internal fun promptRoute(
        connection: OpenCodeServerConnection?,
        url: String?,
    ): PromptRoute? {
        if (connection == null || !isOpenCodeServerPage(connection.browserUrl, url)) return null
        val uri = URI(url)
        if (uri.rawFragment != null || uri.rawUserInfo != null) return null
        val parameters = queryParameters(uri)
        val route = navigationRoute(uri, parameters) ?: return null
        val path = uri.rawPath.removeSuffix("/")
        if (path.isEmpty() && uri.rawQuery == null) return PromptRoute(route)
        if (isRuneWebUi(connection.version)) {
            if (
                uri.rawPath != "/" ||
                    parameters.any { (key, _) -> key != "session" && key != "directory" }
            )
                return null
            // Keep the address stable while the server registers the project. Pending drafts
            // bind to this literal route; neither insertion nor a direct prompt is allowed yet.
            if (
                route.directory != null &&
                    !connection.needsLocation &&
                    route.directory != connection.locationDirectory
            )
                return null
            return PromptRoute(route)
        }
        if (path == "/new-session") {
            val (key, id) = parameters.singleOrNull() ?: return null
            if (key != "draftId" || !validDraftId(id)) return null
            return PromptRoute(route, id)
        }
        // Classic project routes only redirect. Wait for the displayed session's server route.
        if (!path.startsWith("/server/") || route.sessionID == null || uri.rawQuery != null)
            return null
        return PromptRoute(route)
    }

    internal fun promptSessionId(connection: OpenCodeServerConnection, url: String?): String? =
        if (connection.needsLocation) null else promptRoute(connection, url)?.route?.sessionID

    private val SERVER_SESSION = Regex("/server/([\\w-]+)/session(?:/([\\w-]+))?")
    private val CLASSIC_PROJECT = Regex("/([\\w-]+)(?:/session(?:/([\\w-]+))?)?")

    /** A malformed session route must never be treated as a draft in the IDE's project. */
    internal fun navigationRoute(url: String): NavigationRoute? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val parameters = runCatching { queryParameters(uri) }.getOrNull() ?: return null
        return navigationRoute(uri, parameters)
    }

    internal fun navigationRoute(
        uri: URI,
        parameters: List<Pair<String, String>>,
    ): NavigationRoute? {
        val sessions = parameters.filter { it.first == "session" }
        val directories = parameters.filter {
            it.first == "directory" || it.first == "location[directory]"
        }
        if (
            sessions.size > 1 ||
                directories.size > 1 ||
                directories.any { !isAbsoluteDirectory(it.second) }
        )
            return null
        // Match raw segments. An encoded separator or an extra prefix must not manufacture a
        // session, and a query session is only meaningful at the Rune root.
        val path = uri.rawPath?.removeSuffix("/") ?: return null
        if (path.isEmpty()) {
            val id = sessions.singleOrNull()?.second
            if (id != null && !isSessionId(id)) return null
            return NavigationRoute(id, directories.singleOrNull()?.second)
        }
        if (sessions.isNotEmpty()) return null
        if (path == "/new-session") return NavigationRoute(null, null)
        val server = SERVER_SESSION.matchEntire(path)
        val match = server ?: CLASSIC_PROJECT.matchEntire(path) ?: return null
        val key = match.groupValues[1]
        val id = match.groups[2]?.value
        if (id != null && !isSessionId(id)) return null
        if (server != null) {
            // A Solid tab can refer to a different server on this same SPA origin. The
            // encoded key must name the browser origin (including per-project localhost).
            if (
                uri.host == null ||
                    defaultPort(uri.scheme) < 0 ||
                    key != encodeDirectory(origin(uri))
            )
                return null
            return NavigationRoute(id, null)
        }
        val directory = decodeDirectory(key)?.takeIf(::isAbsoluteDirectory) ?: return null
        if (encodeDirectory(directory) != key) return null
        return NavigationRoute(id, directory)
    }

    fun routeDirectoryFromUrl(frameUrl: String?): String? {
        val uri = runCatching { URI(frameUrl) }.getOrNull() ?: return null
        // A classic route names the project in its first segment independently of the view.
        if (uri.rawPath.orEmpty().trimEnd('/').isNotEmpty()) return pathDirectory(uri)
        return navigationRoute(uri, queryParameters(uri))?.directory
    }

    private fun pathDirectory(uri: URI): String? {
        val path = uri.path?.takeIf { it.isNotBlank() } ?: return null
        // Directoryless 1.18 routes never encode a project directory.
        if (
            path == "/new-session" ||
                path.startsWith("/new-session/") ||
                path.startsWith("/server/")
        )
            return null
        val encoded =
            path.trimStart('/').substringBefore('/').takeIf { it.isNotBlank() } ?: return null
        return decodeDirectory(encoded)?.takeIf(::isAbsoluteDirectory)
    }

    fun isOpenCodeRouteAlreadyOpen(
        serverUrl: String?,
        currentUrl: String?,
        route: String?,
    ): Boolean {
        if (serverUrl == null || route == null || !isOpenCodeServerPage(serverUrl, currentUrl))
            return false
        val targetUrl = if (route.startsWith('/')) buildServerRootUrl(serverUrl) + route else route
        if (!isOpenCodeServerPage(serverUrl, targetUrl)) return false
        val current = URI(currentUrl)
        val target = URI(targetUrl)
        val currentParams = queryParameters(current)
        val targetParams = queryParameters(target)
        // Check ownership before exact equality, including malformed but identical routes.
        val from = navigationRoute(current, currentParams) ?: return false
        val to = navigationRoute(target, targetParams) ?: return false
        if (current.rawPathWithQuery() == target.rawPathWithQuery()) return true
        if (to.sessionID == null || from.sessionID != to.sessionID) return false
        if (current.rawPath.length <= 1 && target.rawPath.length <= 1) {
            // Rune normalizes only its session and optional directory. Views require exact URLs.
            return from.directory == to.directory &&
                (currentParams + targetParams).all { (name, _) ->
                    name == "session" || name == "directory" || name == "location[directory]"
                }
        }
        // A notification can name the same session through a legacy directory route. A
        // view-pinned target (e.g. ?tab=review) still requires the exact match above.
        return targetParams.all { it.first == "session" }
    }

    fun resolveFileLink(href: String?, projectBasePath: String?): FileLinkTarget? {
        return resolveFileLink(href, projectBasePath, routeBasePath = null)
    }

    fun resolveFileLink(
        href: String?,
        projectBasePath: String?,
        routeBasePath: String?,
        guestToHostPrefixes: List<Pair<String, String>> = emptyList(),
        home: String? = null,
    ): FileLinkTarget? {
        val basePaths =
            listOfNotNull(
                    routeBasePath?.takeIf { it.isNotBlank() },
                    projectBasePath?.takeIf { it.isNotBlank() },
                )
                .distinct()
        return resolveFileLinkWithBases(
            href,
            basePaths,
            guestToHostPrefixes = guestToHostPrefixes,
            home = home,
        )
    }

    internal fun resolveFileLinkWithBases(
        href: String?,
        basePaths: List<String>,
        caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        guestToHostPrefixes: List<Pair<String, String>> = emptyList(),
        home: String? = null,
        guessIncomplete: Boolean = true,
        environment: Map<String, String> = System.getenv(),
        allowDirectory: Boolean = false,
        includeMountRoots: Boolean = true,
    ): FileLinkTarget? {
        if (href.isNullOrBlank()) return null
        val cleanedHref =
            cleanFileLinkHref(href).ifBlank {
                return null
            }
        // Check the route exclusion on the cleaned spelling too: a decorated SPA route must not
        // slip past it and get preventDefault-ed as a file.
        if (isOpenCodeSessionRouteHref(href) || isOpenCodeSessionRouteHref(cleanedHref)) return null
        if (
            !allowDirectory &&
                isUnixRootRelativeHref(cleanedHref) &&
                !lastPathSegmentLooksLikeFile(cleanedHref)
        )
            return null
        val parsed = parseFileLink(cleanedHref, environment) ?: return null
        return resolveFilePaths(
            parsed,
            basePaths,
            guestToHostPrefixes,
            home,
            allowDirectory,
            includeMountRoots,
            guessIncomplete,
            caseSensitive,
        )
    }

    /**
     * Resolves a file-browser row literally, without href, locator, or percent reinterpretation.
     */
    internal fun resolveLiteralFileLinkWithBases(
        path: String?,
        basePaths: List<String>,
        guestToHostPrefixes: List<Pair<String, String>> = emptyList(),
        home: String? = null,
        allowDirectory: Boolean = false,
    ): FileLinkTarget? {
        val literal =
            path?.takeIf { it.isNotEmpty() }?.let { spellingOf(it, null, null) } ?: return null
        return resolveFilePaths(
            ParsedFileLink(listOf(literal), fallbackToProjectFileName = false),
            basePaths,
            guestToHostPrefixes,
            home,
            allowDirectory,
            includeMountRoots = basePaths.none { it.isNotEmpty() },
            guessIncomplete = false,
        )
    }

    private fun resolveFilePaths(
        parsed: ParsedFileLink,
        basePaths: List<String>,
        guestToHostPrefixes: List<Pair<String, String>>,
        home: String?,
        allowDirectory: Boolean,
        includeMountRoots: Boolean,
        guessIncomplete: Boolean,
        caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
    ): FileLinkTarget? {
        // Inspect the decoded path before Path.normalize() discards a trailing slash.
        val directoryOnly = parsed.paths.first().text.endsWith('/')
        fun accepts(path: Path) =
            (!directoryOnly && Files.isRegularFile(path)) ||
                (allowDirectory && Files.isDirectory(path))
        val hidden = OpenCodeHostPaths.shadowedRoots(guestToHostPrefixes)
        // An explicitly mounted path has exactly one host destination per spelling. A miss there
        // must not fall through to a shadowed file, sandbox: basename or suffix search.
        val mounted =
            parsed.paths.mapNotNull { spelling ->
                OpenCodeHostPaths.explicitMountPath(
                        spelling.text,
                        basePaths.firstOrNull(),
                        guestToHostPrefixes,
                        home,
                    )
                    ?.let { spelling to it }
            }
        if (mounted.isNotEmpty()) {
            for ((spelling, host) in mounted) {
                val path = runCatching { Path.of(host) }.getOrNull() ?: continue
                if (
                    accepts(path) &&
                        !OpenCodeHostPaths.isShadowed(path, hidden, explicitMount = true)
                )
                    return spelling.target(path)
            }
            return null
        }
        val aliased =
            parsed.copy(paths = aliasedFileLinkSpellings(parsed, guestToHostPrefixes, home))
        val bases = buildList {
            for (base in basePaths) {
                if (base.isNotBlank()) add(applyGuestToHostPrefixes(base, guestToHostPrefixes))
            }
            if (includeMountRoots) {
                for ((_, host) in guestToHostPrefixes) if (host.isNotBlank()) add(host)
            }
        }
            .distinct()
        if (bases.isEmpty()) return null
        val hit =
            candidateFileLinkPaths(aliased, bases).firstOrNull { (_, path) ->
                accepts(path) && !OpenCodeHostPaths.isShadowed(path, hidden)
            }
                ?: (if (guessIncomplete && !directoryOnly)
                    bestGuessFileLinkPath(aliased, bases, caseSensitive, hidden)
                else null)
                ?: return null
        return hit.first.target(hit.second)
    }

    fun isOpenCodeSessionRouteHref(href: String?): Boolean {
        val text = href?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val routePath =
            when {
                text.startsWith('/') -> text
                text.startsWith("http://", ignoreCase = true) ||
                    text.startsWith("https://", ignoreCase = true) -> {
                    runCatching { URI(text).path }.getOrNull() ?: return false
                }
                else -> return false
            }
        val path = routePath.substringBefore('?').substringBefore('#')
        // Keep in sync with isOpenCodeAppRoute in OpenCodeBrowserSnippets (file-link exclusions).
        if (path == "/" || path.isEmpty()) return true
        if (path == "/new-session" || path.startsWith("/new-session/")) return true
        if (path == "/server" || path.startsWith("/server/")) return true
        if (path == "/settings" || path.startsWith("/settings/")) return true
        if (path == "/chat" || path.startsWith("/chat/")) return true
        // Legacy directory-encoded project root or session: first segment decodes to an abs path.
        val match = Regex("""^/([^/]+)(?:/session(?:/|$)|$)""").find(path) ?: return false
        val directory = decodeDirectory(match.groupValues[1]) ?: return false
        return isAbsoluteDirectory(directory)
    }

    fun isSameFilesystemPath(first: String?, second: String?): Boolean {
        val left = filesystemPathKey(first) ?: return false
        val right = filesystemPathKey(second) ?: return false
        return left == right
    }

    /**
     * The directory string OpenCode persists on sessions (`FSUtil.resolve` / `realpath`). The SPA's
     * `session.get` uses exact `===` against this, so the panel must seed `lastProject` /
     * `lastProjectSession.directory` with this spelling — not IntelliJ's raw `basePath` (`/var` vs
     * `/private/var`, symlink aliases, Windows real casing).
     */
    fun canonicalOpenCodeDirectory(path: String?): String? {
        val raw = path?.takeIf { it.isNotBlank() } ?: return null
        val resolved =
            lookupOrCompute(canonicalDirectoryCache, raw) {
                runCatching { Path.of(raw).toRealPath().toString() }
                    .recoverCatching { Path.of(raw).toAbsolutePath().normalize().toString() }
                    .getOrDefault(raw)
            }
        if (resolved != raw) canonicalDirectoryCache.putIfAbsent(resolved, resolved)
        return resolved
    }

    private val canonicalDirectoryCache = ConcurrentHashMap<String, String>()
    private val canonicalPathCache = ConcurrentHashMap<String, String>()

    fun filesystemPathKey(path: String?): String? {
        val raw = path?.takeIf { it.isNotBlank() } ?: return null
        return lookupOrCompute(canonicalPathCache, raw) {
            // Directory identity is also used to route service events and select a backend.
            // Only Windows drive and UNC paths allow backslashes in place of separators.
            if (
                Regex("""^[A-Za-z]:[\\/]""").containsMatchIn(raw) ||
                    raw.startsWith("//") ||
                    raw.startsWith("\\\\")
            ) {
                raw.replace('\\', '/').trimEnd('/').lowercase(Locale.ROOT)
            } else {
                val resolved = runCatching {
                    Path.of(raw).toRealPath().toString()
                }
                    .getOrDefault(raw)
                resolved.replace(File.separatorChar, '/').trimEnd('/')
            }
        }
    }

    private fun <K : Any, V : Any> lookupOrCompute(
        cache: ConcurrentHashMap<K, V>,
        key: K,
        compute: () -> V,
    ): V {
        cache[key]?.let {
            return it
        }
        val value = compute()
        return cache.putIfAbsent(key, value) ?: value
    }

    private val QUALIFIED_CLASS = Regex("^(?:[a-zA-Z_][a-zA-Z0-9_]*\\.)+[A-Z][a-zA-Z0-9_]*$")
    private val TYPE_MEMBER_CALL =
        Regex(
            """^((?:[a-zA-Z_][a-zA-Z0-9_]*\.)*[A-Z][a-zA-Z0-9_]*)(?:[.#]([a-z_][a-zA-Z0-9_]*))?\s*\(.*\)$""",
        )
    private val TYPE_MEMBER_BARE =
        Regex("""^((?:[a-zA-Z_][a-zA-Z0-9_]*\.)*[A-Z][a-zA-Z0-9_]*)[.#]([a-z_][a-zA-Z0-9_]*)$""")
    private val FILE_EXTENSIONS =
        setOf(
            "kt",
            "kts",
            "java",
            "ts",
            "tsx",
            "js",
            "jsx",
            "mjs",
            "cjs",
            "py",
            "rb",
            "go",
            "rs",
            "c",
            "h",
            "cc",
            "cpp",
            "hpp",
            "cs",
            "swift",
            "m",
            "mm",
            "scala",
            "groovy",
            "gradle",
            "xml",
            "json",
            "yml",
            "yaml",
            "md",
            "txt",
            "toml",
            "properties",
            "sql",
            "sh",
            "bash",
            "zsh",
            "xsd",
            "xsl",
            "xslt",
            "wsdl",
            "html",
            "css",
            "scss",
            "vue",
            "svelte",
            "proto",
        )
    private val SOURCE_FILE_EXTENSIONS =
        setOf(
            "kt",
            "kts",
            "java",
            "ts",
            "tsx",
            "js",
            "jsx",
            "mjs",
            "cjs",
            "py",
            "rb",
            "go",
            "rs",
            "c",
            "h",
            "cc",
            "cpp",
            "hpp",
            "cs",
            "swift",
            "m",
            "mm",
            "scala",
            "groovy",
        )
    private val CLASS_FILE_EXTENSIONS = listOf("kt", "kts", "java", "ts", "tsx", "js", "jsx")

    /**
     * Chat, grep, glob, and stack traces decorate paths. Strip bidi marks, a trailing colon
     * (`Foo.kt:` from grep headers), Python `File "…", line N`, and `(Foo.kt:12)` wrappers.
     */
    internal fun normalizeNavigablePath(text: String): String {
        var value = stripBidiMarks(text.trim())
        val python =
            Regex("""^File\s+"([^"\n]+)"\s*,\s*line\s+(\d+)$""", RegexOption.IGNORE_CASE)
                .matchEntire(value)
        if (python != null) return "${python.groupValues[1]}:${python.groupValues[2]}"
        val parenFile =
            Regex(
                    """\(([^()\s]+?\.[A-Za-z][A-Za-z0-9]{0,8}(?::L?\d+(?::\d+)?(?:[-\u2013\u2014]L?\d+)?)?)\)$""",
                )
                .find(value)
        if (parenFile != null) {
            val inner = parenFile.groupValues[1]
            val ext = inner.substringBefore(':').substringAfterLast('.').lowercase(Locale.ROOT)
            if (ext in FILE_EXTENSIONS) value = inner
        }
        if (value.endsWith(':') && !(value.length == 2 && value[0].isLetter())) {
            value = value.replace(Regex(":+$"), "")
        }
        return value
    }

    fun parseCodeReference(ref: String): ParsedCodeReference? {
        val text =
            normalizeNavigablePath(ref).ifBlank {
                return null
            }
        val location = splitPathAndLocationWithRange(text)
        val pathPart = location.path
        val line = location.line
        val endLine = location.endLine
        val column = location.column
        if (pathPart.isBlank()) return null
        val call = TYPE_MEMBER_CALL.matchEntire(pathPart)
        val bare = if (call == null) TYPE_MEMBER_BARE.matchEntire(pathPart) else null
        val memberFromCall = call?.groupValues?.get(2)?.takeIf { it.isNotBlank() }
        val memberFromBare =
            bare?.groupValues?.get(2)?.takeIf { member ->
                member.isNotBlank() && member.lowercase(Locale.ROOT) !in FILE_EXTENSIONS
            }
        val resolved =
            when {
                call != null -> call.groupValues[1]
                bare != null && memberFromBare != null -> bare.groupValues[1]
                else -> pathPart
            }
        val hasPath = resolved.contains('/') || resolved.contains('\\')
        val qualifiedName =
            if (!hasPath && QUALIFIED_CLASS.matches(resolved)) {
                resolved
            } else {
                null
            }
        val fileName =
            (qualifiedName?.substringAfterLast('.')
                    ?: resolved.substringAfterLast('/').substringAfterLast('\\'))
                .ifBlank {
                    return null
                }
        val extension =
            if (qualifiedName == null) fileName.substringAfterLast('.', "").ifBlank { null }
            else null
        return ParsedCodeReference(
            path = resolved,
            qualifiedName = qualifiedName,
            fileName = fileName,
            extension = extension,
            line = line,
            endLine = endLine,
            column = column,
            hasPath = hasPath,
            memberName = memberFromCall ?: memberFromBare,
        )
    }

    data class ParsedCodeReference(
        val path: String,
        val qualifiedName: String?,
        val fileName: String,
        val extension: String?,
        val line: Int?,
        val column: Int? = null,
        val hasPath: Boolean,
        val memberName: String? = null,
        /** 0-based last line of a `path:12-34` range, when the reference names one. */
        val endLine: Int? = null,
    )

    internal fun findMemberLineIndex(source: String, member: String): Int? {
        val name =
            member.trim().ifBlank {
                return null
            }
        val escaped = Regex.escape(name)
        val definitions =
            listOf(
                Regex("""\bfun\s+(?:<[^>\n]*>\s*)?(?:[A-Za-z_][\w.]+\.)?`?$escaped`?\b"""),
                Regex("""\b(?:func|fn|def|function)\s+$escaped\b"""),
                Regex("""\b(?:val|var|let|const)\s+$escaped\b"""),
            )
        val call = Regex("""\b$escaped\s*\(""")
        val declarationHint =
            Regex(
                """\b(?:fun|func|fn|def|function|void|public|protected|private|internal|static|override|open|suspend|async|final|abstract|class|object)\b""",
            )
        val lines =
            source
                .lineSequence()
                .withIndex()
                .map { indexed -> indexed.copy(value = indexed.value.trimEnd('\r')) }
                .filterNot { isIgnorableSourceLine(it.value) }
                .toList()
        lines
            .firstOrNull { (_, line) -> definitions.any { it.containsMatchIn(line) } }
            ?.index
            ?.let {
                return it
            }
        val calls = lines.filter { (_, line) -> call.containsMatchIn(line) }
        return calls.firstOrNull { (_, line) -> declarationHint.containsMatchIn(line) }?.index
            ?: calls.firstOrNull()?.index
    }

    private fun isIgnorableSourceLine(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.isEmpty() ||
            trimmed.startsWith("//") ||
            trimmed.startsWith('#') ||
            trimmed.startsWith('*') ||
            trimmed.startsWith("/*")
    }

    /**
     * Filenames the project index should probe for [parsed]. Class names try common source
     * suffixes; `Foo.Bar` / `Foo.Companion` also try the outer type's file.
     */
    internal fun codeReferenceFileNames(parsed: ParsedCodeReference): List<String> {
        val names = LinkedHashSet<String>()
        fun addBase(base: String) {
            val trimmed =
                base.trim().ifBlank {
                    return
                }
            names += trimmed
            val ext = trimmed.substringAfterLast('.', "")
            if (ext.isNotEmpty() && ext.lowercase(Locale.ROOT) in FILE_EXTENSIONS) return
            CLASS_FILE_EXTENSIONS.forEach { names += "$trimmed.$it" }
        }
        addBase(parsed.fileName)
        val parts = parsed.qualifiedName?.split('.').orEmpty()
        if (parts.size >= 2) {
            val outer = parts[parts.size - 2]
            if (outer.firstOrNull()?.isUpperCase() == true) addBase(outer)
        }
        return names.toList()
    }

    /**
     * Among [candidatePaths], keep a unique hit for [referencePath]. One path always wins; several
     * win only when a single candidate has a strictly better trailing-segment score.
     */
    internal fun pickDistinctPath(candidatePaths: List<String>, referencePath: String): String? {
        val unique = candidatePaths.distinct()
        if (unique.isEmpty()) return null
        if (unique.size == 1) return unique[0]
        val ranked = unique.map { it to scoreFilePathSuffix(it, referencePath) }
        val best = ranked.maxOf { it.second }
        if (best <= 0) return null
        val winners = ranked.filter { it.second == best }
        if (winners.size == 1) return winners[0].first
        val byTestPenalty = winners.map { it.first to testPathPenalty(it.first) }
        val lightest = byTestPenalty.minOf { it.second }
        return byTestPenalty.singleOrNull { it.second == lightest }?.first
    }

    private fun testPathPenalty(path: String): Int {
        val normalized = path.replace('\\', '/').lowercase(Locale.ROOT)
        var penalty = 0
        if ("/src/test/" in normalized || "/src/tests/" in normalized) penalty += 2
        if ("/test/" in normalized || "/tests/" in normalized || "/__tests__/" in normalized)
            penalty += 1
        return penalty
    }

    data class SystemNotificationPayload(
        val id: String,
        val directory: String,
        val route: String,
        val title: String,
        val body: String,
        val kind: String = "",
        val sessionID: String = "",
        val requestID: String = "",
    )

    /**
     * Keys under which a shown notification can be auto-dismissed. Permission and question
     * notifications are dismissed when their request is answered (a `request` scope key); plain
     * session notifications (response ready, session error) when the user views the notified
     * session (`session` scope). Deliberately not both for permissions: merely viewing the session
     * must not remove a still-unanswered request.
     */
    fun notificationDismissKeys(payload: SystemNotificationPayload): List<String> {
        return when (payload.kind) {
            "permission",
            "question" ->
                listOfNotNull(payload.requestID.takeIf(::isOpenCodeRecordId)?.let { "request:$it" })
            else ->
                listOfNotNull(payload.sessionID.takeIf(::isOpenCodeRecordId)?.let { "session:$it" })
        }
    }

    fun isPermissionNotification(payload: SystemNotificationPayload): Boolean {
        return payload.kind == "permission" &&
            isOpenCodeRecordId(payload.sessionID) &&
            isOpenCodeRecordId(payload.requestID)
    }

    /**
     * Answers a pending permission request via the non-deprecated endpoint `POST
     * /permission/{requestID}/reply?directory=...` with `{"reply":"once"|"always"|"reject"}`.
     *
     * This replaces the deprecated `POST /session/{sessionID}/permissions/{permissionID}` +
     * `{"response":...}` form (op `permission.respond`, marked `deprecated` in the 1.17.x OpenAPI
     * spec) with its successor `permission.reply`. The `permissionID` is the `per_...` request id
     * carried by the `permission.asked`/`permission.replied` events. Returns true when the server
     * accepted the reply.
     */
    fun replyToPermission(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        permissionID: String,
        response: OpenCodePermissionResponse,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): Boolean =
        OpenCodeSessionApi.replyToPermission(
            serverUrl,
            basicAuthHeader,
            directory,
            sessionID,
            permissionID,
            response,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    /**
     * OpenCode record IDs are URL-safe by construction; endpoint-specific helpers validate kind.
     */
    fun isOpenCodeRecordId(value: String): Boolean = OpenCodeApiContract.isOpenCodeRecordId(value)

    fun isSessionId(value: String): Boolean = OpenCodeApiContract.isSessionId(value)

    internal fun startNavigationAnalysis(
        connection: OpenCodeServerConnection,
        directory: String,
        prompt: String,
        stillCurrent: () -> Boolean,
    ): OpenCodeNavigationAnalysisResult =
        OpenCodeNavigationAnalysis.start(
            connection,
            buildBasicAuthHeader(connection.password),
            directory,
            prompt,
            stillCurrent,
            ::isSameFilesystemPath,
        )

    internal fun sendPromptToVerifiedSession(
        connection: OpenCodeServerConnection,
        sessionID: String,
        directory: String,
        prompt: String,
        stillCurrent: () -> Boolean,
        sameDirectory: (String, String) -> Boolean = ::isSameFilesystemPath,
    ): OpenCodeSessionPromptResult =
        OpenCodeSessionPrompt.send(
            connection,
            buildBasicAuthHeader(connection.password),
            sessionID,
            directory,
            prompt,
            stillCurrent,
            sameDirectory,
        )

    fun isPermissionId(value: String): Boolean = OpenCodeApiContract.isPermissionId(value)

    private fun parseFileLink(
        href: String,
        environment: Map<String, String> = System.getenv(),
    ): ParsedFileLink? {
        val withoutFragment = href.substringBefore('#')
        val fragment = href.substringAfter('#', missingDelimiterValue = "")
        val pathPart = withoutFragment.substringBefore('?')
        val query = withoutFragment.substringAfter('?', missingDelimiterValue = "")
        val decodedPaths =
            decodeFileLinkPaths(pathPart, environment).takeIf { it.isNotEmpty() } ?: return null
        val fragmentLocation = CODE_REF_LOCATOR.matchEntire("#$fragment")?.location(pathPart)
        val queryLine = parseQueryLine(query)
        val explicitLine = fragmentLocation?.line ?: queryLine
        val explicitColumn = fragmentLocation?.column
        val explicitEndLine = fragmentLocation?.endLine
        // Each spelling carries the position that applies when *it* is the one found on disk, so
        // a `src/Main.kt:42` reference can be probed both stripped (a line reference, by far the
        // common case) and whole (a file whose name really ends in `:42`) without the line number
        // leaking onto the wrong reading.
        // Split before decoding: `%3A42` belongs to the name even in `line.md%3A42:7`.
        val trailing = if (explicitLine == null) parseTrailingLineColumn(pathPart) else null
        val located =
            trailing
                ?.let {
                    decodeFileLinkPaths(it.path, environment).mapNotNull { path ->
                        spellingOf(path, it.line, it.column, it.endLine)
                    }
                }
                .orEmpty()
        val whole = decodedPaths.mapNotNull {
            spellingOf(it, explicitLine, explicitColumn, explicitEndLine)
        }
        val spellings = (located + whole).distinctBy { it.text }
        if (spellings.isEmpty()) return null
        return ParsedFileLink(
            spellings,
            fallbackToProjectFileName = pathPart.startsWith("sandbox:", ignoreCase = true),
        )
    }

    /** Path spellings for privacy checks, with no environment expansion or filesystem guesses. */
    internal fun navigationDiagnosticLinkPaths(href: String): List<Path> =
        parseFileLink(cleanFileLinkHref(href), environment = emptyMap())
            ?.paths
            ?.map { it.path }
            .orEmpty()

    /** Parses one path text; returns null for text that is not a legal path on this platform. */
    private fun spellingOf(
        text: String,
        line: Int?,
        column: Int?,
        endLine: Int? = null,
    ): PathSpelling? {
        val path = runCatching { Path.of(text).normalize() }.getOrNull() ?: return null
        return PathSpelling(text, path, line, column, endLine)
    }

    /**
     * A root-relative link (`/src/Main.kt`) is absolute on Unix but on Windows `Path.isAbsolute` is
     * false for it — and `Path.of("C:/proj").resolve("/src/Main.kt")` keeps only the drive root,
     * silently dropping the project directory. Decide on the href text, which is the same on every
     * platform, and strip the separator before resolving under a base.
     */
    private fun isRootRelative(text: String): Boolean =
        text.startsWith('/') || text.startsWith('\\')

    internal fun isUnixRootRelativeHref(href: String): Boolean {
        val path = href.substringBefore('?').substringBefore('#')
        return path.startsWith('/') && !path.startsWith("//")
    }

    internal fun lastPathSegmentLooksLikeFile(path: String): Boolean {
        val last =
            path
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/', '\\')
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(CODE_REF_LOCATOR, "")
        return Regex("\\.[A-Za-z0-9]{1,8}$").containsMatchIn(last)
    }

    internal fun expandLeadingTilde(path: String, home: String?): String {
        val root = home?.takeIf { it.isNotBlank() } ?: return path
        if (path == "~") return root
        if (path.startsWith("~/") || path.startsWith("~\\")) return root + path.substring(1)
        return path
    }

    private val ENVIRONMENT_PLACEHOLDER = Regex("""%([A-Za-z_][A-Za-z0-9_]{0,63})%""")

    /**
     * Expands Windows-style `%NAME%` placeholders (`%LOCALAPPDATA%\Temp\x.md`) from [environment],
     * looked up case-insensitively as Windows does. Unknown names stay literal: they may be part of
     * a file name, and the caller keeps the unexpanded spelling as well.
     */
    internal fun expandEnvironmentPlaceholders(
        path: String,
        environment: Map<String, String> = System.getenv(),
    ): String {
        if (!path.contains('%') || environment.isEmpty()) return path
        return ENVIRONMENT_PLACEHOLDER.replace(path) { match ->
            val name = match.groupValues[1]
            environment.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() } ?: match.value
        }
    }

    /**
     * Decodes `%XX` escape runs, unlike [java.net.URLDecoder] which rejects the entire string when
     * one escape is malformed. Anything that is not a complete escape stays literal, so a Windows
     * placeholder and a percent-encoded segment can share one path.
     */
    internal fun decodePercentEscapes(value: String): String {
        if (!value.contains('%')) return value
        fun isHex(ch: Char) = ch.isDigit() || ch in 'a'..'f' || ch in 'A'..'F'
        fun isEscapeAt(text: String, index: Int) =
            index + 2 < text.length &&
                text[index] == '%' &&
                isHex(text[index + 1]) &&
                isHex(text[index + 2])

        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            if (!isEscapeAt(value, index)) {
                out.append(value[index])
                index++
                continue
            }
            val bytes = ArrayList<Byte>()
            while (isEscapeAt(value, index)) {
                bytes += value.substring(index + 1, index + 3).toInt(16).toByte()
                index += 3
            }
            out.append(String(bytes.toByteArray(), StandardCharsets.UTF_8))
        }
        return out.toString()
    }

    /**
     * Git-Bash / sbx Windows bind: `/c/Users/foo` → `C:/Users/foo`. Requires a slash after the
     * drive letter so `/home/agent` is not treated as `H:`.
     */
    internal fun windowsDriveGuestToHost(path: String): String? {
        val posix = path.replace('\\', '/')
        val match = Regex("^/([A-Za-z])(?:/(.*))?$").matchEntire(posix) ?: return null
        val drive = match.groupValues[1][0].uppercaseChar()
        val rest = match.groupValues[2]
        return if (rest.isEmpty()) "$drive:/" else "$drive:/$rest"
    }

    internal fun applyGuestToHostPrefixes(
        path: String,
        prefixes: List<Pair<String, String>>,
    ): String = OpenCodeHostPaths.translateGuestPath(path, prefixes) ?: path

    internal fun fileLinkPathAliases(
        path: String,
        guestToHostPrefixes: List<Pair<String, String>> = emptyList(),
        home: String? = null,
    ): List<String> = fileLinkPathAliases(path, guestToHostPrefixes, home, includeBlank = false)

    private fun fileLinkPathAliases(
        path: String,
        guestToHostPrefixes: List<Pair<String, String>>,
        home: String?,
        includeBlank: Boolean,
    ): List<String> {
        val seen = LinkedHashSet<String>()
        fun add(value: String) {
            if (if (includeBlank) value.isNotEmpty() else value.isNotBlank()) seen += value
        }
        add(path)
        add(path.replace('\\', '/'))
        val tilde = expandLeadingTilde(path, home)
        add(tilde)
        add(tilde.replace('\\', '/'))
        windowsDriveGuestToHost(path)?.let(::add)
        windowsDriveGuestToHost(tilde)?.let(::add)
        for (candidate in seen.toList()) {
            val mapped = applyGuestToHostPrefixes(candidate, guestToHostPrefixes)
            add(mapped)
            windowsDriveGuestToHost(mapped)?.let(::add)
        }
        return seen.toList()
    }

    private fun aliasedFileLinkSpellings(
        parsed: ParsedFileLink,
        guestToHostPrefixes: List<Pair<String, String>>,
        home: String?,
    ): List<PathSpelling> {
        return parsed.paths
            .flatMap { spelling ->
                fileLinkPathAliases(spelling.text, guestToHostPrefixes, home, includeBlank = true)
                    .mapNotNull { alias ->
                        spellingOf(alias, spelling.line, spelling.column, spelling.endLine)
                    }
            }
            .distinctBy { it.text }
    }

    private fun candidateFileLinkPaths(
        parsed: ParsedFileLink,
        basePaths: List<String>,
    ): List<Pair<PathSpelling, Path>> {
        val paths =
            parsed.paths.flatMap { spelling ->
                candidatesFor(spelling, basePaths).map { spelling to it }
            }
        val fallbacks =
            if (parsed.fallbackToProjectFileName) {
                parsed.paths.flatMap { spelling ->
                    val fileName = spelling.path.fileName ?: return@flatMap emptyList()
                    basePaths.mapNotNull { base ->
                        runCatching { Path.of(base).resolve(fileName).normalize() }
                            .getOrNull()
                            ?.let { spelling to it }
                    }
                }
            } else {
                emptyList()
            }
        return (paths + fallbacks).distinctBy { it.second }
    }

    private fun candidatesFor(spelling: PathSpelling, basePaths: List<String>): List<Path> {
        val underBases = { relative: String ->
            basePaths.mapNotNull { base ->
                runCatching { Path.of(base).resolve(relative).normalize() }.getOrNull()
            }
        }
        return when {
            // Real absolute path (Unix `/x` or Windows `C:\x`): the literal target wins, but a
            // project-relative reading is still tried so `/src/Main.kt` works in both worlds.
            spelling.path.isAbsolute ->
                listOf(spelling.path) + underBases(spelling.text.trimStart('/', '\\'))
            isRootRelative(spelling.text) -> underBases(spelling.text.trimStart('/', '\\'))
            else -> underBases(spelling.text)
        }
    }

    /** Strips surrounding whitespace a chat link can pick up before it reaches the resolver. */
    private fun cleanFileLinkHref(href: String): String = normalizeNavigablePath(href)

    /** Bidi marks survive percent-decoding, so they are stripped from the decoded spelling. */
    private fun stripBidiMarks(value: String): String =
        value.replace(Regex("[\\u202A-\\u202E\\u2066-\\u2069]"), "")

    /**
     * Turns one href into the path spellings worth probing on disk, most specific first.
     *
     * OpenCode renders markdown links through marked, which runs `encodeURI` on every href, so a
     * relative link to a path containing a space or any non-ASCII character arrives percent-encoded
     * (`docs/My%20File.md`). Plain ASCII paths are untouched, which is why only some relative links
     * used to fail. Both spellings are returned because a file name may also legitimately contain a
     * literal `%`.
     */
    private fun decodeFileLinkPaths(
        value: String,
        environment: Map<String, String> = System.getenv(),
    ): List<String> {
        if (value.startsWith("sandbox:", ignoreCase = true)) {
            return withPercentDecoded(value.substringAfter(':'), environment)
        }
        if (!value.startsWith("file:", ignoreCase = true)) {
            return withPercentDecoded(value, environment)
        }
        val uri =
            runCatching { URI(value) }.getOrNull()
                ?: return withPercentDecoded(value.removePrefix("file:"), environment)
        val host = uri.host.orEmpty()
        // `file:src/Main.kt` (no authority) is an opaque URI: `path` is null and the payload sits
        // in the scheme-specific part. That is the form the panel itself writes for dropped files.
        // Take the *raw* form so the single decode below is not applied twice.
        val path = uri.rawPath ?: uri.rawSchemeSpecificPart.orEmpty()
        val decoded =
            when {
                host.isNotEmpty() &&
                    !host.equals("localhost", ignoreCase = true) &&
                    path.trimStart('/').contains('/') -> "//$host/${path.trimStart('/')}"
                host.isNotEmpty() && !host.equals("localhost", ignoreCase = true) ->
                    "$host/${path.trimStart('/')}"
                else -> path
            }
        return withPercentDecoded(
            decoded.replace(Regex("^/([A-Za-z]:/)"), "$1"),
            environment,
        )
    }

    private fun withPercentDecoded(
        value: String,
        environment: Map<String, String> = System.getenv(),
    ): List<String> {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return emptyList()
        // Models print Windows environment placeholders verbatim (`%LOCALAPPDATA%\Temp\x.md`),
        // which no filesystem can resolve. Expand the ones this machine defines first, so their
        // `%` is not read as the start of a percent escape either.
        val expanded = expandEnvironmentPlaceholders(trimmed, environment)
        // `+` is a literal in a path segment, so decode percent escapes only. A malformed escape
        // (`%zz`, a trailing `%`, an unexpanded `%NAME%`) stays literal instead of aborting the
        // whole decode, so `%LOCALAPPDATA%\Temp\My%20File.md` still resolves.
        val decoded = stripBidiMarks(decodePercentEscapes(expanded)).takeIf { it != expanded }
        return listOfNotNull(decoded, stripBidiMarks(expanded), stripBidiMarks(trimmed))
            .flatMap { path ->
                // Markdown can render a Windows absolute path as `/C:/...`. Normalize it before
                // Path.of rejects the colon; keep ordinary `/src/...` and Unix paths unchanged.
                val drivePath =
                    if (
                        SystemInfo.isWindows &&
                            path.length >= 4 &&
                            path[0] == '/' &&
                            path[1].isLetter() &&
                            path[2] == ':' &&
                            (path[3] == '/' || path[3] == '\\')
                    ) {
                        path.drop(1)
                    } else {
                        null
                    }
                listOfNotNull(drivePath, path)
            }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun parseQueryLine(query: String): Int? {
        if (query.isBlank()) return null
        return query
            .split('&')
            .firstOrNull { it.substringBefore('=') == "start" }
            ?.substringAfter('=', "")
            ?.toIntOrNull()
            ?.minus(1)
    }

    /**
     * Trailing location on a path or code ref. Start line/column are 0-based. Anchored at the end
     * so `C:\proj\Foo.java:L10` keeps the drive letter.
     *
     * `path:line` / `path:line:column` / `path:Lline[-Lend]` / `path#Lline[-Lend]` / `path(line)` /
     * `path(Lline)` / `path(line,column)`.
     */
    private val CODE_REF_LOCATOR =
        Regex(
            // A range separator may be a hyphen, en dash or em dash: models and review tools write
            // `Foo.java:99-109`, `Foo.java:99–109` and `Foo.java:99—109` interchangeably.
            """(?:[:#]L?(\d+)(?::(\d+))?(?:[-\u2013\u2014]L?(\d+))?|\(L?(\d+)(?:\s*,\s*L?(\d+))?\))$""",
            RegexOption.IGNORE_CASE,
        )

    /** A trailing `path:line[-end]` locator. Start [line] and [endLine] are 0-based. */
    internal data class PathLocation(
        val path: String,
        val line: Int?,
        val endLine: Int? = null,
        val column: Int? = null,
    )

    internal fun splitPathAndLocationWithRange(text: String): PathLocation {
        val match = CODE_REF_LOCATOR.find(text) ?: return PathLocation(text, null)
        val path = text.take(match.range.first)
        if (path.isBlank()) return PathLocation(text, null)
        return match.location(path.trimEnd())
    }

    private fun MatchResult.location(path: String): PathLocation {
        fun index(group: Int) = groups[group]?.value?.toIntOrNull()?.minus(1)
        return PathLocation(
            path,
            line = index(1) ?: index(4),
            endLine = index(3),
            column = index(2) ?: index(5),
        )
    }

    private fun parseTrailingLineColumn(path: String): PathLocation? {
        val split = splitPathAndLocationWithRange(path)
        if (split.path == path) return null
        return split
    }

    /**
     * Last-resort resolution for a reference whose path is incomplete or anchored at a different
     * level than the panel's project directory — a model writing `src/Main.kt` for
     * `packages/app/src/Main.kt`, or `packages/app/src/Main.kt` while the panel is already inside
     * `packages/app`. Both readings are guesses, so this only runs after every exact candidate
     * missed, and it prefers the most specific match it can prove.
     *
     * Order: drop leading segments of the reference (cheap, no directory walk), then a bounded
     * search under each base for a file whose trailing segments match the reference.
     */
    private data class SuffixMatch(val path: Path, val score: Int, val depth: Int)

    private fun bestGuessFileLinkPath(
        parsed: ParsedFileLink,
        basePaths: List<String>,
        caseSensitive: Boolean,
        hidden: List<Path>,
    ): Pair<PathSpelling, Path>? {
        val references = parsed.paths.filter { it.path.nameCount > 0 }
        if (references.isEmpty()) return null
        data class Candidate(
            val spelling: PathSpelling,
            val path: Path,
            val score: Int,
            val depth: Int,
        )
        val candidates = mutableListOf<Candidate>()
        // 1. The base may already sit inside the referenced path: try `a/b/c` → `b/c` → `c`.
        for (spelling in references) {
            val reference = spelling.path
            for (start in 1 until reference.nameCount) {
                val suffix = reference.subpath(start, reference.nameCount)
                for (base in basePaths) {
                    val hit =
                        runCatching { Path.of(base).resolve(suffix).normalize() }
                            .getOrNull()
                            ?.takeIf {
                                Files.isRegularFile(it) && !OpenCodeHostPaths.isShadowed(it, hidden)
                            } ?: continue
                    candidates += Candidate(spelling, hit, suffix.nameCount, hit.nameCount)
                }
            }
        }
        // 2. The reference may be missing leading segments: search every base and rank globally.
        for (spelling in references) {
            for (base in basePaths) {
                for (match in searchBySuffix(base, spelling.path, caseSensitive, hidden)) {
                    candidates += Candidate(spelling, match.path, match.score, match.depth)
                }
            }
        }
        val bestScore = candidates.maxOfOrNull { it.score } ?: return null
        val bestDepth = candidates.filter { it.score == bestScore }.minOf { it.depth }
        val best = candidates.filter { it.score == bestScore && it.depth == bestDepth }
        val first = best.first()
        // Aliases of one resolved file are safe; equal evidence for distinct files is not.
        if (best.any { !sameResolvedFile(first.path, it.path) }) return null
        return first.spelling to first.path
    }

    private fun sameResolvedFile(left: Path, right: Path): Boolean =
        left.toAbsolutePath().normalize() == right.toAbsolutePath().normalize() ||
            runCatching { Files.isSameFile(left, right) }.getOrDefault(false)

    /** Directories that never hold sources but dominate a naive walk. */
    private val SEARCH_PRUNED_DIRECTORIES =
        setOf(
            ".git",
            ".hg",
            ".svn",
            ".idea",
            ".gradle",
            ".venv",
            "venv",
            "node_modules",
            "build",
            "out",
            "dist",
            "target",
            "bin",
            "obj",
            ".next",
            ".cache",
            "__pycache__",
        )
    private const val SEARCH_MAX_VISITED_ENTRIES = 20_000
    private const val SEARCH_MAX_DEPTH = 12

    /**
     * Finds files under [base] whose paths end with the segments of [reference], with their
     * matched-segment score and depth. The caller ranks all bases together and rejects equal-best
     * distinct files. Bounded in depth and visited files so a click cannot hang on a huge tree.
     */
    private fun searchBySuffix(
        base: String,
        reference: Path,
        caseSensitive: Boolean,
        hidden: List<Path>,
    ): List<SuffixMatch> {
        val root =
            runCatching { Path.of(base) }
                .getOrNull()
                ?.takeIf { Files.isDirectory(it) && !OpenCodeHostPaths.isShadowed(it, hidden) }
                ?: return emptyList()
        val segments = (0 until reference.nameCount).map { reference.getName(it).toString() }
        val fileName = segments.lastOrNull()?.takeIf { it.isNotBlank() } ?: return emptyList()
        var visited = 0
        val matches = mutableListOf<SuffixMatch>()
        val stack = ArrayDeque(listOf(root to 0))
        while (stack.isNotEmpty()) {
            val (directory, depth) = stack.removeLast()
            if (depth > SEARCH_MAX_DEPTH) continue
            val entries =
                runCatching { Files.newDirectoryStream(directory) }.getOrNull() ?: continue
            entries.use { directoryEntries ->
                for (entry in directoryEntries) {
                    if (++visited > SEARCH_MAX_VISITED_ENTRIES) return matches
                    if (entry in hidden) continue
                    val name = entry.fileName?.toString() ?: continue
                    if (Files.isDirectory(entry)) {
                        val prunedName = if (caseSensitive) name else name.lowercase(Locale.ROOT)
                        if (name.startsWith('.') || prunedName in SEARCH_PRUNED_DIRECTORIES)
                            continue
                        if (
                            hidden.isNotEmpty() &&
                                Files.isSymbolicLink(entry) &&
                                OpenCodeHostPaths.isShadowed(entry, hidden)
                        )
                            continue
                        stack.addLast(entry to depth + 1)
                        continue
                    }
                    if (
                        !fileNameMatches(name, fileName, caseSensitive) ||
                            !Files.isRegularFile(entry) ||
                            OpenCodeHostPaths.isShadowed(entry, hidden)
                    )
                        continue
                    matches +=
                        SuffixMatch(
                            entry,
                            matchedSuffixSegments(entry, segments, caseSensitive),
                            entry.nameCount,
                        )
                }
            }
        }
        return matches
    }

    /** How many trailing segments of [candidate] match [segments]; at least 1 (the file name). */
    private fun matchedSuffixSegments(
        candidate: Path,
        segments: List<String>,
        caseSensitive: Boolean,
    ): Int {
        var matched = 0
        var candidateIndex = candidate.nameCount - 1
        var segmentIndex = segments.size - 1
        while (candidateIndex >= 0 && segmentIndex >= 0) {
            val candidateName = candidate.getName(candidateIndex).toString()
            val segment = segments[segmentIndex]
            val matches =
                if (segmentIndex == segments.lastIndex) {
                    fileNameMatches(candidateName, segment, caseSensitive)
                } else {
                    candidateName.equals(segment, ignoreCase = !caseSensitive)
                }
            if (!matches) break
            matched++
            candidateIndex--
            segmentIndex--
        }
        return matched
    }

    /** Higher is better. Exact trailing-segment match outranks a filename-only hit. */
    internal fun scoreFilePathSuffix(candidatePath: String, referencePath: String): Int {
        val segments = referencePathSegments(referencePath)
        if (segments.isEmpty()) return 0
        val parts = candidatePath.replace('\\', '/').split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return 0
        var matched = 0
        var pathIndex = parts.lastIndex
        var segmentIndex = segments.lastIndex
        while (pathIndex >= 0 && segmentIndex >= 0) {
            val matches =
                if (segmentIndex == segments.lastIndex) {
                    fileNameMatches(parts[pathIndex], segments[segmentIndex], caseSensitive = false)
                } else {
                    parts[pathIndex].equals(segments[segmentIndex], ignoreCase = true)
                }
            if (!matches) break
            matched++
            pathIndex--
            segmentIndex--
        }
        if (matched == 0) return 0
        return if (matched == segments.size) matched + 1 else matched
    }

    private fun referencePathSegments(referencePath: String): List<String> {
        val slash = referencePath.replace('\\', '/').trimStart('/')
        if (slash.isBlank()) return emptyList()
        if (slash.contains('/')) return slash.split('/').filter { it.isNotBlank() }
        val ext = slash.substringAfterLast('.', "")
        if (ext.isNotEmpty() && ext.lowercase(Locale.ROOT) in FILE_EXTENSIONS) return listOf(slash)
        if (
            QUALIFIED_CLASS.matches(slash) ||
                (slash.contains('.') && ext.lowercase(Locale.ROOT) !in FILE_EXTENSIONS)
        ) {
            val dotted = slash.split('.').filter { it.isNotBlank() }
            if (dotted.size > 1) return dotted
        }
        return listOf(slash)
    }

    private fun fileNameMatches(
        actual: String,
        referenced: String,
        caseSensitive: Boolean,
    ): Boolean {
        if (actual.equals(referenced, ignoreCase = !caseSensitive)) return true
        if (referenced.contains('.')) return false
        val ext = actual.substringAfterLast('.', "")
        if (ext.isEmpty() || ext.lowercase(Locale.ROOT) !in SOURCE_FILE_EXTENSIONS) return false
        val base = actual.substring(0, actual.length - ext.length - 1)
        return base.equals(referenced, ignoreCase = !caseSensitive)
    }

    data class FileLinkTarget(
        val path: Path,
        val line: Int?,
        val column: Int?,
        /** 0-based last line of a `path#L12-L34` range, when the link names one. */
        val endLine: Int? = null,
    )

    data class OpenFileLinkPayload(
        val href: String,
        val basePath: String?,
        val partID: String? = null,
        val literal: Boolean = false,
        /** A source link may name a directory without a slash; structural file rows cannot. */
        val markdown: Boolean = false,
        val tool: OpenCodeToolSelection? = null,
    )

    data class DroppedFilePayload(
        val name: String,
        val mime: String,
        val lastModified: Long,
        val base64: String,
    )

    /**
     * One spelling of a linked path: the text, its parsed form, and the position that applies when
     * this spelling is the one found on disk.
     */
    private data class PathSpelling(
        val text: String,
        val path: Path,
        val line: Int?,
        val column: Int?,
        val endLine: Int? = null,
    ) {
        fun target(resolved: Path) =
            FileLinkTarget(
                resolved,
                line?.coerceAtLeast(0),
                column?.coerceAtLeast(0),
                endLine?.coerceAtLeast(0),
            )
    }

    private data class ParsedFileLink(
        /** Path spellings to probe, most specific first (see [decodeFileLinkPaths]). */
        val paths: List<PathSpelling>,
        val fallbackToProjectFileName: Boolean,
    )

    fun isOpenCodeServerPage(serverUrl: String?, frameUrl: String?): Boolean {
        return shouldSendBasicAuthHeader(serverUrl, frameUrl)
    }

    fun buildAuthToken(password: String): String {
        val credentials = "$BASIC_AUTH_USERNAME:$password"
        return Base64.getEncoder().encodeToString(credentials.toByteArray(StandardCharsets.UTF_8))
    }

    fun buildBasicAuthHeader(password: String): String {
        return "Basic ${buildAuthToken(password)}"
    }

    fun shouldSendBasicAuthHeader(serverUrl: String?, requestUrl: String?): Boolean {
        if (serverUrl == null || requestUrl == null) return false
        return try {
            val server = URI(buildServerRootUrl(serverUrl))
            val request = URI(requestUrl)
            server.host != null &&
                defaultPort(server.scheme) >= 0 &&
                server.scheme.equals(request.scheme, ignoreCase = true) &&
                server.host.equals(request.host, ignoreCase = true) &&
                effectivePort(server) == effectivePort(request)
        } catch (_: Exception) {
            false
        }
    }

    fun shouldHandleBasicAuthChallenge(
        serverUrl: String?,
        isProxy: Boolean,
        host: String?,
        port: Int,
    ): Boolean {
        if (isProxy || serverUrl == null || host == null) return false
        val uri = runCatching { URI(buildProjectUrl(serverUrl)) }.getOrNull() ?: return false
        val expectedPort = if (uri.port >= 0) uri.port else defaultPort(uri.scheme)
        return port == expectedPort && hostsMatchForAuth(host, uri.host)
    }

    /**
     * Chromium may challenge `localhost` or `[::1]` for a server bound to `127.0.0.1`. Those
     * loopback aliases are the same machine; any other host still has to match exactly.
     */
    internal fun hostsMatchForAuth(challengeHost: String, serverHost: String?): Boolean {
        if (serverHost == null) return false
        if (challengeHost.equals(serverHost, ignoreCase = true)) return true
        return isLoopbackHost(challengeHost) && isLoopbackHost(serverHost)
    }

    /** This JCEF is OpenCode-only. Unanswered challenges become Chromium's login dialog. */
    fun replyToBasicAuthChallenge(
        isProxy: Boolean,
        host: String?,
        port: Int,
        serverUrl: String?,
        password: String?,
        ready: Boolean,
    ): BasicAuthChallengeReply {
        if (isProxy) return BasicAuthChallengeReply.IGNORE
        if (
            !password.isNullOrBlank() &&
                ready &&
                shouldHandleBasicAuthChallenge(serverUrl, false, host, port)
        ) {
            return BasicAuthChallengeReply.CONTINUE
        }
        return BasicAuthChallengeReply.CANCEL
    }

    enum class BasicAuthChallengeReply {
        CONTINUE,
        CANCEL,
        IGNORE,
    }

    private val SERVER_LISTEN_URL =
        Regex(
            """(?:opencode\s+)?server\s+listening\s+on\s+(https?://\S+)""",
            RegexOption.IGNORE_CASE,
        )

    fun parseServerUrl(line: String): String? {
        val match = SERVER_LISTEN_URL.matchEntire(sanitizeCliOutputLine(line)) ?: return null
        val candidate = match.groupValues[1]
        return candidate.takeIf { isLoopbackServerUrl(it) }?.removeSuffix("/")
    }

    fun publishedSandboxUrl(hostPort: Int): String {
        return "http://$HOST:$hostPort"
    }

    /** Accept only loopback URLs so a misbehaving binary cannot redirect auth traffic. */
    fun isLoopbackServerUrl(serverUrl: String): Boolean {
        val uri = loopbackHttpUri(serverUrl) ?: return false
        return uri.port in 1..65535 && (uri.rawPath.isEmpty() || uri.rawPath == "/")
    }

    /** MCP config can use a default port; listeners must additionally require an explicit one. */
    internal fun loopbackHttpUri(raw: String): URI? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!isLoopbackHost(uri.host ?: return null)) return null
        return uri.takeIf {
            it.rawUserInfo == null &&
                it.rawQuery == null &&
                it.rawFragment == null &&
                !it.rawPath.startsWith("//") &&
                !it.rawAuthority.endsWith(':') &&
                (it.port == -1 || it.port in 1..65535)
        }
    }

    private fun isLoopbackHost(host: String): Boolean {
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
    }

    fun buildOpenCodeCommand(
        port: String = DYNAMIC_PORT,
        executable: String = DEFAULT_EXECUTABLE,
    ): List<String> = OpenCodeProcessLaunch.buildOpenCodeCommand(port, executable)

    internal fun sharedServiceProcessBuilder(executable: String): ProcessBuilder =
        OpenCodeProcessLaunch.sharedServiceProcessBuilder(executable)

    fun createProcessBuilder(
        projectBasePath: String?,
        password: String,
        port: String = DYNAMIC_PORT,
        executable: String = DEFAULT_EXECUTABLE,
        path: String? = null,
        command: List<String> =
            buildOpenCodeCommand(port, resolveExecutableForLaunch(executable, path)),
        httpProxy: IdeHttpProxy? = null,
        stripInheritedProxy: Boolean = false,
    ): ProcessBuilder =
        OpenCodeProcessLaunch.createProcessBuilder(
            projectBasePath,
            password,
            path,
            command,
            httpProxy,
            stripInheritedProxy,
        )

    fun checkServerResponding(
        serverUrl: String,
        basicAuthHeader: String? = null,
        connectTimeoutMillis: Int = 2000,
        readTimeoutMillis: Int = 2000,
    ): Boolean {
        val root = buildServerRootUrl(serverUrl)
        val health =
            httpGetResult(
                root + HEALTH_PATH,
                basicAuthHeader,
                connectTimeoutMillis,
                readTimeoutMillis,
            )
        if (isHealthyJson(health)) return true
        if (health is OpenCodeProtocolResult.Success) return false
        return isCliStatusJson(
            fetchCliIdentityResult(root, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis),
        )
    }

    /**
     * 1.18: `/global/health` `{version}`. CLI 2.x: `/api/info`, `/api/status`, then `/api/health`
     * `{version}` for early releases without identity routes. HTML is ignored. Returns null when no
     * JSON body has a string version; that never blocks startup.
     */
    fun fetchServerVersion(
        serverUrl: String,
        basicAuthHeader: String?,
        connectTimeoutMillis: Int = 2000,
        readTimeoutMillis: Int = 2000,
    ): String? {
        val root = buildServerRootUrl(serverUrl)
        val global =
            httpGetResult(
                root + GLOBAL_HEALTH_PATH,
                basicAuthHeader,
                connectTimeoutMillis,
                readTimeoutMillis,
            )
        jsonObject(global)
            ?.stringMember("version")
            ?.takeIf { it.isNotBlank() }
            ?.let {
                return it
            }
        jsonObject(
                fetchCliIdentityResult(
                    root,
                    basicAuthHeader,
                    connectTimeoutMillis,
                    readTimeoutMillis,
                ),
            )
            ?.stringMember("version")
            ?.takeIf { it.isNotBlank() }
            ?.let {
                return it
            }
        return jsonObject(
                httpGetResult(
                    root + HEALTH_PATH,
                    basicAuthHeader,
                    connectTimeoutMillis,
                    readTimeoutMillis,
                ),
            )
            ?.stringMember("version")
    }

    /**
     * Read the serve process's default location once off the EDT; this also registers the project.
     */
    fun probeServerConnection(connection: OpenCodeServerConnection): OpenCodeServerConnection {
        val auth = buildBasicAuthHeader(connection.password)
        val version = fetchServerVersion(connection.url, auth)
        val protocol = detectWireProtocol(connection.url, auth)
        val location =
            if (protocol == OpenCodeWireProtocol.V2_CLI) fetchLocation(connection.url, auth)
            else null
        return connection.copy(
            version = version,
            wireProtocol = protocol,
            locationDirectory = location?.directory,
            projectID = location?.projectID,
            projectRoot = location?.projectRoot,
        )
    }

    internal data class ServerLocation(
        val directory: String,
        val projectID: String?,
        val projectRoot: String?,
    )

    internal fun fetchLocation(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String? = null,
    ): ServerLocation? {
        val query = directory?.let { "?" + OpenCodeApiContract.locationQuery(it) }.orEmpty()
        val result =
            httpGetResult(
                buildServerRootUrl(serverUrl) + OpenCodeApiContract.LOCATION_PATH + query,
                basicAuthHeader,
                connectTimeoutMillis = 1_000,
                // Both owned and shared servers may still be loading the project's configuration
                // and MCP tools after the much cheaper health request has succeeded.
                readTimeoutMillis = 15_000,
                maxResponseChars = 64 * 1024,
                followRedirects = false,
            )
        val location = jsonObject(result) ?: return null
        val resolved =
            location.stringMember("directory")?.takeIf(::isAbsoluteDirectory) ?: return null
        if (directory != null && !isSameFilesystemPath(resolved, directory)) return null
        val project = location.objectMember("project")
        return ServerLocation(
            resolved,
            project?.stringMember("id"),
            project?.stringMember("canonical"),
        )
    }

    /**
     * JSON-only wire detect. HTML 200 is not v1 and not CLI 2.x. Explicit CLI `version` + numeric
     * `pid` evidence wins over a generic `healthy` flag, including early CLI 2.0.x health bodies.
     * 1. `/global/health` CLI `version` + `pid` → [OpenCodeWireProtocol.V2_CLI], else
     *    `{healthy:true}` → [OpenCodeWireProtocol.V1_18]
     * 2. `/api/info` numeric `pid` + string `version` → [OpenCodeWireProtocol.V2_CLI] (CLI 2.0.8+)
     * 3. `/api/status` same shape → [OpenCodeWireProtocol.V2_CLI] (CLI 2.0.5)
     * 4. `/api/health` CLI `version` + `pid` → [OpenCodeWireProtocol.V2_CLI], else `{healthy:true}`
     *    → [OpenCodeWireProtocol.V1_18]
     * 5. `/api/health` numeric `pid` without `healthy` → [OpenCodeWireProtocol.V1_18_EMBEDDED_V2]
     * 6. else [OpenCodeWireProtocol.UNKNOWN]
     */
    fun detectWireProtocol(
        serverUrl: String,
        basicAuthHeader: String?,
        connectTimeoutMillis: Int = 2000,
        readTimeoutMillis: Int = 2000,
    ): OpenCodeWireProtocol {
        val root = buildServerRootUrl(serverUrl)
        val global =
            httpGetResult(
                root + GLOBAL_HEALTH_PATH,
                basicAuthHeader,
                connectTimeoutMillis,
                readTimeoutMillis,
            )
        if (isCliHealthJson(global)) return OpenCodeWireProtocol.V2_CLI
        if (isHealthyJson(global)) return OpenCodeWireProtocol.V1_18
        val cliIdentity =
            fetchCliIdentityResult(root, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
        if (isCliStatusJson(cliIdentity, requireVersion = true)) return OpenCodeWireProtocol.V2_CLI
        val api =
            httpGetResult(
                root + HEALTH_PATH,
                basicAuthHeader,
                connectTimeoutMillis,
                readTimeoutMillis,
            )
        return classifyWireProtocol(global, cliIdentity, api)
    }

    @TestOnly
    fun classifyWireProtocolForTest(
        global: OpenCodeProtocolResult<String>?,
        status: OpenCodeProtocolResult<String>?,
        api: OpenCodeProtocolResult<String>?,
    ): OpenCodeWireProtocol = classifyWireProtocol(global, status, api)

    private fun classifyWireProtocol(
        global: OpenCodeProtocolResult<String>?,
        status: OpenCodeProtocolResult<String>?,
        api: OpenCodeProtocolResult<String>?,
    ): OpenCodeWireProtocol {
        if (isCliHealthJson(global)) return OpenCodeWireProtocol.V2_CLI
        if (isHealthyJson(global)) return OpenCodeWireProtocol.V1_18
        if (isCliStatusJson(status, requireVersion = true)) return OpenCodeWireProtocol.V2_CLI
        if (isCliHealthJson(api)) return OpenCodeWireProtocol.V2_CLI
        if (isHealthyJson(api)) return OpenCodeWireProtocol.V1_18
        if (isEmbeddedV2HealthJson(api)) return OpenCodeWireProtocol.V1_18_EMBEDDED_V2
        return OpenCodeWireProtocol.UNKNOWN
    }

    private fun jsonObject(result: OpenCodeProtocolResult<String>?): JsonObject? {
        val body = (result as? OpenCodeProtocolResult.Success)?.value ?: return null
        return parseJsonObject(body)
    }

    private fun isHealthyJson(result: OpenCodeProtocolResult<String>?): Boolean {
        return jsonObject(result)?.booleanMember("healthy") == true
    }

    /** Early CLI 2.x health includes version and pid alongside healthy; 1.18 does not. */
    private fun isCliHealthJson(result: OpenCodeProtocolResult<String>?): Boolean {
        if (!isCliStatusJson(result, requireVersion = true)) return false
        val version = jsonObject(result)?.stringMember("version") ?: return false
        return parseOpenCodeVersion(version)?.let { it.major >= 2 } == true
    }

    /** CLI 2.0.8+ serves identity at [INFO_PATH]; 2.0.5 used [STATUS_PATH]. Same JSON shape. */
    private fun fetchCliIdentityResult(
        root: String,
        basicAuthHeader: String?,
        connectTimeoutMillis: Int,
        readTimeoutMillis: Int,
    ): OpenCodeProtocolResult<String> {
        var last: OpenCodeProtocolResult<String>? = null
        for (path in arrayOf(INFO_PATH, STATUS_PATH)) {
            val result =
                httpGetResult(root + path, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
            last = result
            if (isCliStatusJson(result, requireVersion = true)) return result
        }
        return last ?: OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.IO)
    }

    private fun isCliStatusJson(
        result: OpenCodeProtocolResult<String>?,
        requireVersion: Boolean = false,
    ): Boolean {
        val obj = jsonObject(result) ?: return false
        val pid = obj.get("pid") ?: return false
        if (!pid.isJsonPrimitive || !pid.asJsonPrimitive.isNumber) return false
        if (obj.has("urls") && !obj.get("urls").isJsonArray) return false
        if (requireVersion && obj.stringMember("version").isNullOrBlank()) return false
        return true
    }

    private fun isEmbeddedV2HealthJson(result: OpenCodeProtocolResult<String>?): Boolean {
        val obj = jsonObject(result) ?: return false
        if (obj.booleanMember("healthy") == true) return false
        val pid = obj.get("pid") ?: return false
        return pid.isJsonPrimitive && pid.asJsonPrimitive.isNumber
    }

    /**
     * Unknown version formats are not treated as unsupported, avoiding a false update warning when
     * the health endpoint cannot report a normal semantic version.
     */
    fun isOpenCodeVersionUnsupported(version: String?): Boolean {
        val parsedVersion = parseOpenCodeVersion(version) ?: return false
        return parsedVersion < minimumSupportedOpenCodeVersion
    }

    fun parseOpenCodeVersion(version: String?): SemVer? =
        version?.trim()?.removePrefix("v")?.removePrefix("V")?.let(SemVer::parseFromText)

    fun disposeServer(
        serverUrl: String,
        basicAuthHeader: String,
        connectTimeoutMillis: Int = 2_000,
        readTimeoutMillis: Int = 5_000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): Boolean {
        if (
            wireProtocol != OpenCodeWireProtocol.V1_18 &&
                wireProtocol != OpenCodeWireProtocol.V1_18_EMBEDDED_V2
        ) {
            return true
        }
        return httpPostResult(
            buildServerRootUrl(serverUrl) + DISPOSE_PATH,
            basicAuthHeader,
            body = null,
            connectTimeoutMillis,
            readTimeoutMillis,
        ) is
            OpenCodeProtocolResult.Success
    }

    /** Only inspect the failed process's output, on its worker, before publishing FAILED. */
    fun logIndicatesPortConflict(logLines: List<String>, port: Int): Boolean {
        if (port !in 1..65535) return false
        if (
            logLines.any { line ->
                line.contains("Is port $port in use", ignoreCase = true) || addressInUse(line, port)
            }
        )
            return true
        // 1.18/1.19 print just "ServeError". Verify that the actual port is unavailable
        // without connecting to the other process or opening a listener.
        if (logLines.none { it.trim() == "ServeError" }) return false
        return try {
            Socket().use { it.bind(InetSocketAddress(HOST, port)) }
            false
        } catch (_: BindException) {
            true
        } catch (_: IOException) {
            false
        }
    }

    fun addressInUse(line: String, port: Int): Boolean =
        (line.contains("EADDRINUSE", ignoreCase = true) ||
            line.contains("address already in use", ignoreCase = true) ||
            line.contains("port is already allocated", ignoreCase = true) ||
            line.contains("host 127.0.0.1:$port is already in use", ignoreCase = true)) &&
            Regex("""\b127\.0\.0\.1:$port\b""").containsMatchIn(line)

    fun startFailureBackoffMillis(consecutiveFailures: Int): Long {
        val exponent = (consecutiveFailures - 1).coerceIn(0, 4)
        return (START_FAILURE_BACKOFF_BASE_MILLIS shl exponent).coerceAtMost(
            START_FAILURE_BACKOFF_MAX_MILLIS,
        )
    }

    fun resolvePath(
        currentPath: String = System.getenv("PATH").orEmpty(),
        additionalPaths: List<String>? = null,
        environment: Map<String, String> = System.getenv(),
    ): String = OpenCodeProcessLaunch.resolvePath(currentPath, additionalPaths, environment)

    fun detectExecutablePath(
        executable: String = DEFAULT_EXECUTABLE,
        path: String? = null,
        pathSeparator: String = File.pathSeparator,
        osName: String = System.getProperty("os.name").orEmpty(),
    ): String? = OpenCodeProcessLaunch.detectExecutablePath(executable, path, pathSeparator, osName)

    fun resolveExecutableForLaunch(
        executable: String = DEFAULT_EXECUTABLE,
        path: String? = null,
    ): String = OpenCodeProcessLaunch.resolveExecutableForLaunch(executable, path)

    fun toCefZoomLevel(percent: Int): Double {
        val scale = percent.coerceAtLeast(1) / 100.0
        return ln(scale) / ln(1.2)
    }

    fun encodeDirectory(directory: String): String {
        return Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(directory.toByteArray(StandardCharsets.UTF_8))
    }

    private fun decodeDirectory(directory: String): String? {
        // The JDK URL decoder accepts unpadded base64url input.
        return runCatching {
            String(Base64.getUrlDecoder().decode(directory), StandardCharsets.UTF_8)
        }
            .getOrNull()
    }

    internal fun buildOrigin(serverUrl: String): String = origin(URI(buildServerRootUrl(serverUrl)))

    /** Match Chromium's location.origin, which omits default ports. */
    private fun origin(uri: URI): String {
        val port = if (uri.port >= 0 && uri.port != defaultPort(uri.scheme)) ":${uri.port}" else ""
        return "${uri.scheme.lowercase()}://${uri.host.lowercase()}$port"
    }

    private fun defaultPort(scheme: String?): Int {
        return when (scheme?.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
    }

    private fun effectivePort(uri: URI): Int {
        return if (uri.port >= 0) uri.port else defaultPort(uri.scheme)
    }

    // ─── Interrupted-session recovery ───────────────────────────────────────────

    fun detectSuspendGapMillis(
        previousRunMillis: Long,
        nowMillis: Long,
        intervalMillis: Long,
    ): Long? =
        OpenCodeRecoveryClassifier.detectSuspendGapMillis(
            previousRunMillis,
            nowMillis,
            intervalMillis,
        )

    fun isSuspendSeveredLastMessage(
        messageJson: String,
        createdBeforeMillis: Long,
        completedAfterMillis: Long,
    ): Boolean =
        OpenCodeRecoveryClassifier.isSuspendSeveredLastMessage(
            messageJson,
            createdBeforeMillis,
            completedAfterMillis,
        )

    fun isUnsettledTurnFromBefore(messageJson: String, createdBeforeMillis: Long): Boolean =
        OpenCodeRecoveryClassifier.isUnsettledTurnFromBefore(messageJson, createdBeforeMillis)

    // ─── Session lookup for notifications ───────────────────────────────────────

    /**
     * Reads one session by ID. CLI 2.x supplies its own Location; only 1.x takes a directory
     * parameter. Accept a bare session or a `{"data": {...}}` envelope with the requested ID.
     */
    fun fetchSessionInfo(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeSessionInfo? =
        OpenCodeSessionApi.fetchSessionInfo(
            serverUrl,
            basicAuthHeader,
            directory,
            sessionID,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    /**
     * Direct children of [sessionID] (`GET /session/{sessionID}/children?directory=...`). Bare
     * array or `{"data":[...]}`. Empty on any error.
     */
    fun fetchSessionChildren(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): List<OpenCodeSessionInfo> =
        OpenCodeSessionApi.fetchSessionChildren(
            serverUrl,
            basicAuthHeader,
            directory,
            sessionID,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    fun parseSessionInfo(json: String): OpenCodeSessionInfo? =
        OpenCodeSessionApi.parseSessionInfo(json)

    fun parseSessionChildren(json: String): List<OpenCodeSessionInfo> =
        OpenCodeSessionApi.parseSessionChildren(json)

    // ─── Session diffs (for the "open diff in IDE" feature) ─────────────────────

    /**
     * Fetches the diff for a session (`GET /session/{sessionID}/diff?directory=...`). With a
     * [messageID] (`msg_...`) it returns that user turn's snapshot diff. Keep failures distinct
     * from a successful empty diff.
     */
    fun fetchSessionDiffResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        messageID: String? = null,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<List<OpenCodeSnapshotFileDiff>> =
        OpenCodeSessionApi.fetchSessionDiffResult(
            serverUrl,
            basicAuthHeader,
            directory,
            sessionID,
            messageID,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    /**
     * Review uses `/vcs/diff?mode=git|branch` with a directory and an array on 1.x. CLI 2.x uses
     * `/api/vcs/diff?mode=working|branch` with a Location and a data envelope.
     */
    fun fetchVcsDiffResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        mode: String,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<List<OpenCodeSnapshotFileDiff>> =
        OpenCodeSessionApi.fetchVcsDiffResult(
            serverUrl,
            basicAuthHeader,
            directory,
            mode,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    @TestOnly
    fun parseSessionDiff(
        json: String,
        wireProtocol: OpenCodeWireProtocol,
    ): List<OpenCodeSnapshotFileDiff> = OpenCodeSessionApi.parseSessionDiff(json, wireProtocol)

    /** Loads tool parts in the clicked order, each from its identified assistant message. */
    fun fetchToolPartChanges(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        selection: OpenCodeToolSelection,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<List<OpenCodeToolPartChange>> =
        OpenCodeSessionApi.fetchToolPartChanges(
            serverUrl,
            basicAuthHeader,
            directory,
            sessionID,
            selection,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    @TestOnly
    fun parseToolPartChange(json: String): OpenCodeToolPartChange =
        OpenCodeSessionApi.parseToolPartChange(json)

    /**
     * Path-only SPA route for opening a session from a notification. Prefer the 1.18
     * `/server/<key>/session/<id>` form when [serverUrl] is known; fall back to the legacy
     * directory-encoded route only when the origin cannot be derived.
     */
    fun buildSessionRoute(serverUrl: String?, directory: String, sessionID: String?): String {
        if (!serverUrl.isNullOrBlank()) {
            val path = runCatching {
                URI(buildServerSessionUrl(serverUrl, sessionID?.takeIf(::isSessionId))).rawPath
            }
                .getOrNull()
            if (!path.isNullOrBlank()) return path
        }
        val root = "/" + encodeDirectory(directory)
        if (sessionID.isNullOrBlank() || !isSessionId(sessionID)) return root
        return root + "/session/" + java.net.URLEncoder.encode(sessionID, StandardCharsets.UTF_8)
    }

    fun buildSessionRoute(directory: String, sessionID: String?): String {
        return buildSessionRoute(serverUrl = null, directory = directory, sessionID = sessionID)
    }

    /** All route consumers must agree on the displayed session, including permission shortcuts. */
    fun sessionIdFromUrl(url: String?): String? = url?.let(::navigationRoute)?.sessionID

    /** A well-formed session route can still belong to a different panel or server. */
    fun sessionIdForPage(serverUrl: String?, pageUrl: String?): String? =
        if (isOpenCodeServerPage(serverUrl, pageUrl)) sessionIdFromUrl(pageUrl) else null

    /** The last path segment of a project directory, for human-readable notification texts. */
    fun projectDisplayName(directory: String): String {
        return directory.trimEnd('/', '\\').split('/', '\\').lastOrNull { it.isNotBlank() }
            ?: directory
    }

    // ─── Agent-status seeding ───────────────────────────────────────────────────

    const val PERMISSION_LIST_PATH = OpenCodeApiContract.PERMISSION_LIST_PATH
    const val QUESTION_LIST_PATH = OpenCodeApiContract.QUESTION_LIST_PATH
    const val CLI_FORM_LIST_PATH = OpenCodeApiContract.CLI_FORM_LIST_PATH
    const val CLI_FORM_REQUEST_LIST_PATH = OpenCodeApiContract.CLI_FORM_REQUEST_LIST_PATH

    fun cliFormListPath(version: String?): String = OpenCodeApiContract.cliFormListPath(version)

    /**
     * Fetches the current session statuses for a project directory (`GET
     * /session/status?directory=...`, shape `{"ses_...": {"type": "busy"|...}, ...}`) and returns
     * the IDs of sessions that are busy or retrying. Returns null on any error so callers can tell
     * "no busy sessions" from "seed unavailable".
     */
    fun fetchBusySessionIds(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        scopeToLocation: Boolean = false,
    ): Set<String>? {
        val active =
            OpenCodeSessionApi.fetchBusySessionIds(
                serverUrl,
                basicAuthHeader,
                directory,
                connectTimeoutMillis,
                readTimeoutMillis,
                wireProtocol,
            ) ?: return null
        if (!scopeToLocation || wireProtocol != OpenCodeWireProtocol.V2_CLI) return active
        // session.active is server-wide. Never light up a project's badge for another Location.
        return active.filterTo(mutableSetOf()) { id ->
            val info =
                fetchSessionInfo(
                    serverUrl,
                    basicAuthHeader,
                    directory,
                    id,
                    connectTimeoutMillis,
                    readTimeoutMillis,
                    wireProtocol,
                )
            // An unverified active session could belong here. Keep the prior snapshot.
            isSameFilesystemPath(directory, info?.directory ?: return null)
        }
    }

    fun parseBusySessionIds(json: String): Set<String> =
        OpenCodeSessionApi.parseBusySessionIds(json)

    /**
     * Fetches the pending permission or question requests for a project directory (`GET
     * /permission?directory=...` or `GET /question?directory=...`, a JSON array of request objects)
     * and returns their IDs. Returns null on any error.
     */
    fun fetchPendingRequestIds(
        serverUrl: String,
        basicAuthHeader: String,
        listPath: String,
        directory: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        version: String? = null,
    ): List<String>? =
        OpenCodeSessionApi.fetchPendingRequestIds(
            serverUrl,
            basicAuthHeader,
            listPath,
            directory,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
            version,
        )

    fun parsePendingRequestIds(json: String): List<String> =
        OpenCodeSessionApi.parsePendingRequestIds(json)

    fun fetchPendingRequestsResult(
        serverUrl: String,
        basicAuthHeader: String,
        listPath: String,
        directory: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        version: String? = null,
    ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> =
        OpenCodeSessionApi.fetchPendingRequestsResult(
            serverUrl,
            basicAuthHeader,
            listPath,
            directory,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
            version,
        )

    @TestOnly
    fun parsePendingRequests(json: String): List<OpenCodePendingRequestSummary> =
        OpenCodeSessionApi.parsePendingRequests(json)

    fun parsePendingRequestsResult(
        json: String,
        allowGlobalForms: Boolean = false,
    ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> =
        OpenCodeSessionApi.parsePendingRequestsResult(json, allowGlobalForms)

    /**
     * Fetches recent sessions for a project directory from the v2 API (`GET
     * /api/session?directory=...&order=desc&limit=N`). Returns session IDs with their
     * `time.updated` timestamp and parent ID, filtered to those updated within [maxAgeMillis] of
     * [nowMillis]. Note (verified against opencode 1.17.13): the listing is ordered by creation,
     * not by `time.updated`, and includes subagent child sessions — callers that want "most recent
     * activity" must select by [OpenCodeSessionSummary.updatedMillis] themselves.
     */
    fun fetchRecentSessionsResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        maxAgeMillis: Long = RECENT_SESSION_WINDOW_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
        limit: Int = 20,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        maxPages: Int = 10,
    ): OpenCodeProtocolResult<List<OpenCodeSessionSummary>> =
        OpenCodeSessionApi.fetchRecentSessionsResult(
            serverUrl,
            basicAuthHeader,
            directory,
            maxAgeMillis,
            nowMillis,
            limit,
            connectTimeoutMillis,
            readTimeoutMillis,
            maxPages,
        )

    @TestOnly
    fun parseSessionList(
        json: String,
        maxAgeMillis: Long,
        nowMillis: Long,
    ): List<OpenCodeSessionSummary> =
        OpenCodeSessionApi.parseSessionList(json, maxAgeMillis, nowMillis)

    @TestOnly
    fun parseSessionDirectory(json: String): String? =
        OpenCodeSessionApi.parseSessionDirectory(json)

    /**
     * Fetches the most recent message of a session and returns it in the classifier shape used by
     * [isInterruptedLastMessage] / [isSuspendSeveredLastMessage] / [isUnsettledTurnFromBefore], or
     * null when the session has no messages. Transport and malformed-body failures stay distinct so
     * a recovery pass can retry them.
     *
     * The embedded web app writes sessions through the **v1** API (`POST /session` +
     * `/session/{id}/prompt_async`), so its turns live in `GET
     * /session/{id}/message?directory=…&limit=1` (bare array of `{info, parts}`). The v2 store at
     * `GET /api/session/{id}/message` stays empty for those sessions. This helper reads v1 first
     * and falls back to v2 only when the v1 list is empty or missing, so both SPA sessions and any
     * remaining v2-native ones recover.
     */
    fun fetchLastMessageJsonResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<String?> =
        OpenCodeSessionApi.fetchLastMessageJsonResult(
            serverUrl,
            basicAuthHeader,
            directory,
            sessionID,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    /**
     * Pulls the most-recent message object out of either list shape the two message stores return:
     * v1 bare array (newest first with `limit=1`) or v2 `{"data":[…],"cursor":…}`.
     */
    @TestOnly
    fun extractLastMessageRaw(body: String): String? =
        OpenCodeSessionApi.extractLastMessageRaw(body)

    /** @deprecated Prefer [extractLastMessageRaw]; kept for existing call sites. */
    @TestOnly fun extractFirstDataObject(body: String): String? = extractLastMessageRaw(body)

    @TestOnly
    fun normalizeLastMessageForClassification(messageJson: String): String? =
        OpenCodeRecoveryClassifier.normalizeLastMessageForClassification(messageJson)

    fun isInterruptedLastMessage(
        messageJson: String,
        createdBeforeMillis: Long = Long.MAX_VALUE,
    ): Boolean =
        OpenCodeRecoveryClassifier.isInterruptedLastMessage(messageJson, createdBeforeMillis)

    /**
     * Sends a continuation prompt to a session via the v2 API (`POST
     * /api/session/{sessionID}/prompt`). CLI 2.x uses a flat text body; 1.18 uses the prompt
     * wrapper.
     */
    fun sendContinuePromptResult(
        serverUrl: String,
        basicAuthHeader: String,
        sessionID: String,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<Unit> =
        OpenCodeSessionApi.sendContinuePromptResult(
            serverUrl,
            basicAuthHeader,
            sessionID,
            connectTimeoutMillis,
            readTimeoutMillis,
            wireProtocol,
        )

    @TestOnly
    fun readBoundedForTest(text: String, maxChars: Int): String? =
        OpenCodeHttpTransport.readBounded(text.reader().buffered(), maxChars)
}
