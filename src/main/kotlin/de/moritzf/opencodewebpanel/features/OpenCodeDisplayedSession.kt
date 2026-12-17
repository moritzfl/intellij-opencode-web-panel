package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.SystemInfo
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

/**
 * One session.get supplies both OpenCode 2's native permission scope and the opt-in workspace
 * warning. Selection changes and result delivery run on the EDT, REST and file checks off it.
 *
 * Fires on a session change (SPA route, including a restored tab), not on every address flicker of
 * the same `ses_`. Does not block navigation. A missing directory or a failed lookup is not a
 * mismatch. Folders within the same Git worktree count as this workspace; a linked worktree is
 * different even when nested inside the mounted repository. Symlink spellings and sandbox guest
 * paths are resolved before this comparison.
 *
 * [onOutline] receives the foreign session id while that conversation is on screen, and null as
 * soon as it is not. A reload of the same `ses_` reapplies the panel border without posting another
 * notification.
 */
internal class OpenCodeDisplayedSession(
    private val warningEnabled: () -> Boolean,
    private val connection: () -> OpenCodeServerConnection?,
    private val workspaceDirectory: () -> String?,
    private val loadSession: (OpenCodeServerConnection, String) -> OpenCodeSessionInfo?,
    private val guestToHostPrefixes: () -> List<Pair<String, String>> = { emptyList() },
    private val sandboxGuestPath: (workspace: String) -> String? = { null },
    private val executeAsync: (Runnable) -> Unit,
    private val deliver: (Runnable) -> Unit,
    private val retry: (delayMillis: Int, Runnable) -> Unit,
    private val onResolved: (OpenCodeServerConnection, OpenCodeSessionInfo) -> Unit,
    private val notify: (title: String, content: String) -> Unit,
    private val clearWarning: () -> Unit,
    private val onOutline: (sessionID: String?) -> Unit = {},
) {
    private val generation = AtomicLong()

    @Volatile
    var displayedSessionID: String? = null
        private set

    private var outlinedSessionID: String? = null
    private var resolving: OpenCodeServerConnection? = null

    fun onDisplayedSessionChanged(sessionID: String?, force: Boolean = false) {
        val changed = sessionID != displayedSessionID
        if (!force && !changed) return
        displayedSessionID = sessionID
        resolving = null
        val token = generation.incrementAndGet()
        if (changed || !warningEnabled()) suppress()
        if (sessionID == null || !OpenCodeServerProtocol.isSessionId(sessionID)) return
        val server = connection() ?: return
        if (!warningEnabled() && server.wireProtocol != OpenCodeWireProtocol.V2_CLI) return
        resolving = server
        resolve(server, sessionID, token, 0)
    }

    private fun resolve(
        server: OpenCodeServerConnection,
        sessionID: String,
        token: Long,
        attempt: Int,
    ) {
        fun current() =
            token == generation.get() &&
                server.sameProcess(connection()) &&
                (server.wireProtocol == OpenCodeWireProtocol.V2_CLI || warningEnabled())
        if (!current()) return
        executeAsync {
            if (!current()) return@executeAsync
            val info = runCatching {
                loadSession(server, sessionID)
                    ?.takeIf { it.id == sessionID }
                    ?.let { useLocationSpelling(server, it) }
            }
                .onFailure { error ->
                    thisLogger()
                        .debug("Could not load session $sessionID to check its directory", error)
                }
                .getOrNull()
            if (!current()) return@executeAsync
            val workspace =
                if (warningEnabled() && !info?.directory.isNullOrBlank())
                    workspaceDirectory()?.takeIf { it.isNotBlank() }
                else null
            val foreign =
                workspace != null &&
                    try {
                        OpenCodeForeignSessionPolicy.isForeign(
                            info?.directory,
                            workspace,
                            guestToHostPrefixes(),
                            sandboxGuestPath(workspace),
                        )
                    } catch (error: IllegalArgumentException) {
                        // A mount in an edited spec may no longer resolve. The session itself is
                        // valid.
                        thisLogger().debug("Could not resolve workspace mappings", error)
                        false
                    }
            deliver {
                if (!current()) return@deliver
                // The SPA can select a generated ID before session.create has committed it.
                val incomplete =
                    info?.directory.isNullOrBlank() ||
                        (server.projectID != null && info?.projectID.isNullOrBlank())
                if (incomplete && attempt < RETRY_DELAYS.size) {
                    retry(RETRY_DELAYS[attempt]) { resolve(server, sessionID, token, attempt + 1) }
                    return@deliver
                }
                resolving = null
                if (info == null) return@deliver
                onResolved(server, info)
                if (!warningEnabled() || workspace == null || info.directory.isNullOrBlank())
                    return@deliver
                if (!foreign) {
                    if (outlinedSessionID != null) suppress()
                    return@deliver
                }
                if (outlinedSessionID != sessionID) {
                    outlinedSessionID = sessionID
                    notify(
                        OpenCodeForeignSessionPolicy.TITLE,
                        OpenCodeForeignSessionPolicy.message(info.title, info.directory, workspace),
                    )
                }
                onOutline(sessionID)
            }
        }
    }

    // Windows path keys only fold case and separators. Resolve junctions and mapped drives
    // here, off the EDT, and only accept the exact directory (not merely the same worktree).
    private fun useLocationSpelling(
        server: OpenCodeServerConnection,
        info: OpenCodeSessionInfo,
    ): OpenCodeSessionInfo {
        val location = server.locationDirectory ?: return info
        val directory = info.directory ?: return info
        if (
            directory == location ||
                directory.isBlank() ||
                server.projectID == null ||
                server.projectID != info.projectID ||
                server.projectID == "global"
        )
            return info
        val path = if (SystemInfo.isWindows) windowsSessionPath(directory) else directory
        return if (OpenCodeForeignSessionPolicy.sameFolder(path, location))
            info.copy(directory = location)
        else info
    }

    /** A menu refresh must not restart the lookup whose result it is waiting for. */
    fun isResolving(sessionID: String): Boolean =
        displayedSessionID == sessionID && resolving?.sameProcess(connection()) == true

    /** Re-evaluate the session already on screen, for example after the user opts in. */
    fun recheck() {
        onDisplayedSessionChanged(displayedSessionID, force = true)
    }

    /** Disabling the optional warning must not invalidate a pending permission-scope lookup. */
    fun suppress() {
        outlinedSessionID = null
        clearWarning()
        onOutline(null)
    }

    internal companion object {
        // Same drive spellings as OpenCode's FSUtil.windowsPath. Never reinterpret Unix mounts.
        private val WINDOWS_DRIVE = Regex("^/(?:cygdrive/|mnt/)?([a-zA-Z])(?::[\\\\/]|/|$)")

        fun windowsSessionPath(path: String): String {
            val drive = WINDOWS_DRIVE.find(path) ?: return path
            return drive.groupValues[1] + ":/" + path.substring(drive.value.length)
        }

        private val RETRY_DELAYS = intArrayOf(200, 750, 2000)
    }
}

internal object OpenCodeForeignSessionPolicy {
    const val TITLE = "Conversation is outside this workspace"

    fun isForeign(
        sessionDirectory: String?,
        workspaceDirectory: String?,
        guestToHostPrefixes: List<Pair<String, String>> = emptyList(),
        sandboxGuestPath: String? = null,
    ): Boolean {
        val session = sessionDirectory?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val workspace = workspaceDirectory?.trim()?.takeIf { it.isNotBlank() } ?: return false
        // An extra mount can shadow a path that also exists on the host. Translate first.
        val mapped = translateGuestPath(session, guestToHostPrefixes)
        if (mapped == null && sandboxGuestPath != null && sameFolder(session, sandboxGuestPath))
            return false
        val translated = mapped ?: session
        if (sameFolder(translated, workspace)) return false
        val sessionWorktree = gitWorktreeRoot(translated) ?: return true
        val workspaceWorktree = gitWorktreeRoot(workspace) ?: return true
        return !sameFolder(sessionWorktree.toString(), workspaceWorktree.toString())
    }

    fun message(
        sessionTitle: String,
        sessionDirectory: String,
        workspaceDirectory: String,
    ): String {
        val label =
            sessionTitle.trim().takeIf { it.isNotEmpty() }?.let { "\"$it\"" } ?: "This conversation"
        val sessionName = OpenCodeServerProtocol.projectDisplayName(sessionDirectory)
        val workspaceName = OpenCodeServerProtocol.projectDisplayName(workspaceDirectory)
        return "$label belongs to $sessionName ($sessionDirectory), not the current workspace " +
            "$workspaceName ($workspaceDirectory). The agent runs in that directory."
    }

    internal fun translateGuestPath(path: String, prefixes: List<Pair<String, String>>): String? {
        val posix = path.replace('\\', '/').trimEnd('/')
        if (posix.isEmpty()) return null
        val match =
            prefixes
                .filter { (guest, _) ->
                    val prefix = guest.replace('\\', '/').trimEnd('/')
                    prefix.isNotEmpty() && pathHasPrefix(posix, prefix)
                }
                .maxByOrNull { it.first.trimEnd('/', '\\').length } ?: return null
        val guest = match.first.replace('\\', '/').trimEnd('/')
        val host = match.second.replace('\\', '/').trimEnd('/')
        val suffix = if (posix.length == guest.length) "" else posix.substring(guest.length)
        return host + suffix
    }

    internal fun sameFolder(first: String, second: String): Boolean {
        // Resolve current links/junctions on the worker, including Windows paths (the general
        // protocol key folds their case lexically). A symlink can be retargeted between visits.
        return runCatching { Files.isSameFile(Path.of(first), Path.of(second)) }
            .getOrElse { OpenCodeServerProtocol.isSameFilesystemPath(first, second) }
    }

    /** A linked worktree's `.git` is a file; stop there instead of finding the parent's `.git`. */
    private fun gitWorktreeRoot(path: String): Path? {
        var directory =
            runCatching { Path.of(path).toRealPath() }.getOrNull()?.takeIf(Files::isDirectory)
                ?: return null
        while (true) {
            val dotGit = directory.resolve(".git")
            if (Files.isDirectory(dotGit) || Files.isRegularFile(dotGit)) return directory
            directory = directory.parent ?: return null
        }
    }

    private fun pathHasPrefix(path: String, prefix: String): Boolean {
        val ignoreCase = isWindowsGuestPrefix(prefix) || isWindowsHostPrefix(prefix)
        return path.equals(prefix, ignoreCase) || path.startsWith("$prefix/", ignoreCase)
    }

    private fun isWindowsGuestPrefix(prefix: String): Boolean {
        return prefix.length >= 3 && prefix[0] == '/' && prefix[1].isLetter() && prefix[2] == '/'
    }

    private fun isWindowsHostPrefix(prefix: String): Boolean {
        return prefix.length >= 3 && prefix[0].isLetter() && prefix[1] == ':' && prefix[2] == '/'
    }
}
