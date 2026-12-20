package de.moritzf.opencodewebpanel.features

import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.requests.DiffRequest
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSnapshotFileDiff
import de.moritzf.opencodewebpanel.server.OpenCodeToolPartChange
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.objectMember
import de.moritzf.opencodewebpanel.server.parseJsonObject
import de.moritzf.opencodewebpanel.server.stringMember

/**
 * Opens the IDE's native diff viewer for a diff target the user clicked without Alt/Ctrl/Cmd in the
 * OpenCode page (see `OpenCodeFrontend.buildDiffNavigationScript`). Modified clicks stay with
 * OpenCode's native UI. JSON preserves file names containing whitespace and newlines. Chat
 * edit/write/patch uses `partID` (a single ID or a comma-joined group) and the tool parts' own
 * patches. Review uses the selected VCS comparison or a turn snapshot. Session ID and directory
 * come from the panel's current connection and page.
 */
internal class OpenCodeDiffNavigation(
    private val project: Project,
    private val navigation: OpenCodeNavigationRequests,
    private val serverManager: OpenCodeServerBackend,
    private val projectDirectory: () -> String?,
    private val serverDirectory: () -> String? = projectDirectory,
) {
    fun openDiff(payload: String?) {
        val request = navigation.begin() ?: return
        val connection = request.connection ?: return
        val target = parseTarget(payload, connection.wireProtocol) ?: return
        val sessionID = request.sessionID
        if (target.vcsMode == null && sessionID == null) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val directory =
                request.resolveBases(serverDirectory())?.firstOrNull()
                    ?: return@executeOnPooledThread
            // The browser used this exact Location to read the session's persisted Review mode.
            // A move between that read and the IDE callback invalidates the whole target.
            if (!target.matchesLocation(sessionID, directory)) return@executeOnPooledThread
            val diffs =
                loadDiffs(connection, directory, sessionID, target)
                    ?: run {
                        ApplicationManager.getApplication().invokeLater {
                            if (request.isCurrent()) notifyDiffLoadFailed()
                        }
                        return@executeOnPooledThread
                    }
            if (!request.isCurrent()) return@executeOnPooledThread
            // All sources in one diff chain must use the same snapshot of the sandbox mounts.
            val prefixes =
                OpenCodeHostPaths.guestToHostPrefixes(
                    serverManager.backendId,
                    projectDirectory(),
                    OpenCodeProjectSettingsState.getInstance(project)
                        .effectiveProjectDirectory(project.basePath),
                )
            val requests = diffs.mapNotNull { diff ->
                createOpenCodeDiffRequest(
                    project,
                    diff,
                    resolveHighlightFile(diff.file, directory, prefixes),
                )
            }
            // Git status lists untracked files, but `git diff` omits them. Open the workspace
            // file instead of reporting that a visible Git change has no diff. A returned patch
            // that cannot be reconstructed is still a diff failure, not an untracked file.
            val untrackedFile =
                workspaceFileFallback(target.vcsMode, target.filePath, diffs)
                    ?.let { resolveHighlightFile(it, directory, prefixes) }
                    ?.takeIf { it.isValid && !it.isDirectory }
            ApplicationManager.getApplication().invokeLater {
                if (!request.isCurrent()) return@invokeLater
                when {
                    requests.isNotEmpty() -> showDiffRequests(requests)
                    untrackedFile != null ->
                        OpenCodeEditorNavigation.navigateInTextEditor(
                            project,
                            untrackedFile,
                            OpenFileDescriptor(project, untrackedFile),
                        )
                    else -> notifyNoDiff()
                }
            }
        }
    }

    private fun loadDiffs(
        connection: OpenCodeServerConnection,
        directory: String,
        sessionID: String?,
        target: Target,
    ): List<OpenCodeSnapshotFileDiff>? {
        val (messageID, filePath, partID, vcsMode) = target
        val serverUrl = connection.url
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        if (vcsMode != null) {
            if (filePath == null) return emptyList()
            val result =
                OpenCodeServerProtocol.fetchVcsDiffResult(
                    serverUrl,
                    auth,
                    directory,
                    vcsMode,
                    wireProtocol = connection.wireProtocol,
                )
            if (result is OpenCodeProtocolResult.Failure) return null
            return selectDiffs(
                (result as OpenCodeProtocolResult.Success).value,
                filePath,
                directory = directory,
            )
        }
        if (sessionID == null) return emptyList()
        fun snapshot(): List<OpenCodeSnapshotFileDiff>? {
            val result =
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    serverUrl,
                    auth,
                    directory,
                    sessionID,
                    messageID,
                    wireProtocol = connection.wireProtocol,
                )
            return (result as? OpenCodeProtocolResult.Success)?.value
        }
        if (partID == null) {
            return selectDiffs(snapshot() ?: return null, filePath, directory = directory)
        }
        val parts =
            OpenCodeServerProtocol.fetchToolPartChanges(
                serverUrl,
                auth,
                directory,
                sessionID,
                partIds(partID),
                wireProtocol = connection.wireProtocol,
                messageByPart = target.messageByPart,
                scriptFiles = target.scriptFiles,
            )
        val changes = (parts as? OpenCodeProtocolResult.Success)?.value ?: return null
        // A missing user ID must never make an older write borrow the latest turn's snapshot.
        return resolveToolDiffs(changes, filePath, directory) {
            if (messageID == null) emptyList() else snapshot()
        }
    }

    internal data class Target(
        val messageID: String?,
        val filePath: String?,
        val partID: String?,
        val vcsMode: String?,
        val messageByPart: Map<String, String>,
        val scriptFiles: Map<String, List<String>>,
        val reviewLocation: OpenCodeServerProtocol.NavigationRoute?,
    ) {
        fun matchesLocation(sessionID: String?, directory: String): Boolean =
            reviewLocation == null ||
                (sessionID == reviewLocation.sessionID && directory == reviewLocation.directory)
    }

    companion object {
        internal fun parseTarget(
            payload: String?,
            wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V2_CLI,
        ): Target? {
            if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) return null
            val data = parseJsonObject(payload ?: return null) ?: return null
            val message = data.stringMember("messageID") ?: return null
            val file = data.stringMember("filePath") ?: return null
            val part = data.stringMember("partID") ?: return null
            val mode = data.stringMember("vcsMode") ?: return null
            val frontend = data.stringMember("frontend") ?: return null
            if (message.isNotEmpty() && !OpenCodeApiContract.isMessageId(message)) return null
            if (mode !in setOf("", "working", "branch")) return null
            if (mode.isNotEmpty() && (file.isEmpty() || message.isNotEmpty() || part.isNotEmpty()))
                return null
            val ids = partIds(part)
            if (part.isNotEmpty()) {
                if (
                    ids.distinct().joinToString(",") != part ||
                        ids.any { id -> id.any { it.isISOControl() || it.isWhitespace() } }
                )
                    return null
            }
            if (message.isEmpty() && file.isEmpty() && part.isEmpty()) return null
            if ('\u0000' in file) return null
            val reviewLocation =
                if (frontend == "rune-review" || frontend == "solid-review") {
                    val location = data.objectMember("reviewLocation") ?: return null
                    val session =
                        location.stringMember("sessionID")?.takeIf(OpenCodeApiContract::isSessionId)
                            ?: return null
                    val directory =
                        location
                            .stringMember("directory")
                            ?.takeIf(OpenCodeApiContract::isAbsoluteDirectory) ?: return null
                    OpenCodeServerProtocol.NavigationRoute(session, directory)
                } else {
                    if (data.has("reviewLocation")) return null
                    null
                }
            when (frontend) {
                "rune-summary" ->
                    if (message.isEmpty() || file.isNotEmpty() || part.isEmpty()) return null
                "rune" -> if (message.isEmpty() || file.isEmpty() || part.isEmpty()) return null
                "rune-turn" ->
                    if (message.isEmpty() || file.isEmpty() || part.isNotEmpty()) return null
                "rune-review",
                "solid-review" -> {
                    if (file.isEmpty() || part.isNotEmpty()) return null
                    // CLI 2.x resolves Last turn without `from`; 1.x requires the visible
                    // user's ID. A VCS comparison never accepts a message ID.
                    val classic = !OpenCodeApiContract.usesCliHttpApi(wireProtocol)
                    if (classic && frontend != "solid-review") return null
                    if (message.isNotEmpty() != (classic && mode.isEmpty())) return null
                }
                "" -> if (mode.isNotEmpty()) return null // Solid timeline
                else -> return null
            }
            val owners =
                if (frontend == "rune-summary" || frontend == "rune") {
                    val messages = data.objectMember("messageByPart") ?: return null
                    if (messages.size() != ids.size) return null
                    ids.associateWith { id ->
                        messages.stringMember(id)?.takeIf(OpenCodeApiContract::isMessageId)
                            ?: return null
                    }
                } else {
                    if (data.has("messageByPart")) return null
                    emptyMap()
                }
            val scripts = mutableMapOf<String, List<String>>()
            if (data.has("scriptFiles")) {
                val files = data.objectMember("scriptFiles") ?: return null
                if (files.size() == 0) return null
                for ((id, paths) in files.entrySet()) {
                    if (id !in owners || !paths.isJsonArray || paths.asJsonArray.isEmpty)
                        return null
                    scripts[id] =
                        paths.asJsonArray.map { path ->
                            if (!path.isJsonPrimitive || !path.asJsonPrimitive.isString) return null
                            path.asString.takeIf { it.isNotEmpty() && '\u0000' !in it }
                                ?: return null
                        }
                }
            }
            // Only a merged script card can have multiple calls behind an individual file.
            if (frontend == "rune" && ids.size > 1 && scripts.keys != owners.keys) return null
            return Target(
                message.ifEmpty { null },
                file.ifEmpty { null },
                part.ifEmpty { null },
                mode.ifEmpty { null },
                owners,
                scripts,
                reviewLocation,
            )
        }

        /** Singular and comma-joined timeline part IDs share the existing payload field. */
        internal fun partIds(value: String?): List<String> =
            value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** Keep tool order. Only a recorded path can claim a patch from its turn snapshot. */
        internal fun resolveToolDiffs(
            changes: List<OpenCodeToolPartChange>,
            filePath: String?,
            directory: String,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
            loadSnapshot: () -> List<OpenCodeSnapshotFileDiff>? = { emptyList() },
        ): List<OpenCodeSnapshotFileDiff>? {
            val snapshot by lazy(LazyThreadSafetyMode.NONE, loadSnapshot)
            val diffs = mutableListOf<OpenCodeSnapshotFileDiff>()
            fun addSnapshot(hint: String): Boolean {
                if (filePath != null && !pathsEqual(hint, filePath, directory, caseSensitive))
                    return true
                val files = snapshot ?: return false
                diffs.addAll(selectDiffs(files, hint, caseSensitive, directory) ?: return false)
                return true
            }
            for (change in changes) {
                if (change.diffs.isEmpty()) {
                    if (change.fileHint != null && !addSnapshot(change.fileHint)) return null
                    continue
                }
                for (diff in change.diffs) {
                    if (change.recordedScript && diff.patch == null) {
                        if (!addSnapshot(diff.file ?: return null)) return null
                    } else diffs.add(diff)
                }
            }
            return selectDiffs(diffs.distinct(), filePath, caseSensitive, directory)
        }

        /** Working-tree clicks whose file Git status lists but `git diff` omits. */
        internal fun workspaceFileFallback(
            vcsMode: String?,
            filePath: String?,
            diffs: List<OpenCodeSnapshotFileDiff>,
        ): String? = filePath?.takeIf { vcsMode == "working" && diffs.isEmpty() }

        /**
         * Empty means the requested file was absent. Ambiguous aliases are a failure: accepting
         * them as empty would open the working-tree editor for an unverified destination.
         */
        internal fun selectDiffs(
            diffs: List<OpenCodeSnapshotFileDiff>,
            filePath: String?,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
            directory: String = "",
        ): List<OpenCodeSnapshotFileDiff>? {
            if (filePath == null) return diffs
            val literal = diffs.filter { it.file == filePath }
            if (literal.isNotEmpty()) return literal
            val exact = diffs.filter { pathsEqual(it.file, filePath, directory, caseSensitive) }
            if (exact.map { it.file }.distinct().size > 1) return null
            return exact
        }

        /** A tool can report an absolute path for a relative row. Never match by suffix alone. */
        private fun pathsEqual(
            first: String?,
            second: String,
            directory: String,
            caseSensitive: Boolean,
        ): Boolean {
            if (first.isNullOrEmpty() || second.isEmpty()) return false
            fun path(value: String): String {
                val normalized = if (SystemInfo.isWindows) value.replace('\\', '/') else value
                val base = directory.replace('\\', '/').trimEnd('/')
                if (
                    base.isNotEmpty() &&
                        normalized.startsWith("$base/", ignoreCase = !caseSensitive)
                )
                    return normalized.substring(base.length + 1)
                return normalized.removePrefix("./")
            }
            return path(first).equals(path(second), ignoreCase = !caseSensitive)
        }
    }

    private fun resolveHighlightFile(
        filePath: String?,
        directory: String,
        prefixes: List<Pair<String, String>>,
    ): VirtualFile? {
        val target =
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                filePath,
                listOf(directory),
                guestToHostPrefixes = prefixes,
                home = OpenCodeHostPaths.pathHome(serverManager.backendId),
            ) ?: return null
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target.path)
    }

    private fun showDiffRequests(requests: List<DiffRequest>) {
        val manager = DiffManager.getInstance()
        if (requests.size == 1) {
            manager.showDiff(project, requests.first())
        } else {
            manager.showDiff(project, SimpleDiffRequestChain(requests), DiffDialogHints.DEFAULT)
        }
    }

    private fun notifyNoDiff() {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
            ?.createNotification("No diff to show for this change", NotificationType.INFORMATION)
            ?.notify(project)
    }

    private fun notifyDiffLoadFailed() {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
            ?.createNotification("Could not load this diff from OpenCode", NotificationType.WARNING)
            ?.notify(project)
    }
}
