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
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSnapshotFileDiff
import de.moritzf.opencodewebpanel.server.OpenCodeToolPartChange
import de.moritzf.opencodewebpanel.server.OpenCodeToolSelection
import de.moritzf.opencodewebpanel.server.OpenCodeUnifiedDiff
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
            // All sources in one diff chain must use the same snapshot of the sandbox mounts.
            val prefixes =
                OpenCodeHostPaths.guestToHostPrefixes(
                    serverManager.backendId,
                    projectDirectory(),
                    OpenCodeProjectSettingsState.getInstance(project)
                        .effectiveProjectDirectory(project.basePath),
                )
            val loaded = loadDiffs(request, directory, target)
            if (loaded.diffs == null) {
                val fallback =
                    if (loaded.allowFileFallback)
                        verifiedFileFallback(directory, target, null, prefixes)
                    else null
                ApplicationManager.getApplication().invokeLater {
                    if (!request.isCurrent()) return@invokeLater
                    if (fallback != null) navigateToFallback(fallback) else notifyDiffLoadFailed()
                }
                return@executeOnPooledThread
            }
            val diffs = loaded.diffs
            if (!request.isCurrent()) return@executeOnPooledThread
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
            val fallback =
                if (requests.isEmpty() && untrackedFile == null)
                    verifiedFileFallback(directory, target, diffs, prefixes)
                else null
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
                    fallback != null -> navigateToFallback(fallback)
                    else -> notifyNoDiff()
                }
            }
        }
    }

    private data class DiffLoadResult(
        val diffs: List<OpenCodeSnapshotFileDiff>?,
        val allowFileFallback: Boolean,
    )

    private data class FileFallback(val file: VirtualFile, val line: Int?)

    /** Open only the clicked, independently resolved file; never guess a destination or turn. */
    private fun verifiedFileFallback(
        directory: String,
        target: Target,
        diffs: List<OpenCodeSnapshotFileDiff>?,
        prefixes: List<Pair<String, String>>,
    ): FileFallback? {
        val planned = planFileFallback(target, diffs, directory) ?: return null
        val file =
            resolveHighlightFile(planned.filePath, directory, prefixes)?.takeIf {
                it.isValid && !it.isDirectory
            } ?: return null
        return FileFallback(file, planned.line)
    }

    private fun navigateToFallback(fallback: FileFallback) {
        OpenCodeEditorNavigation.navigateInTextEditor(
            project,
            fallback.file,
            OpenFileDescriptor(project, fallback.file, fallback.line ?: 0, -1),
        )
    }

    private fun loadDiffs(
        request: OpenCodeNavigationRequests.Request,
        directory: String,
        target: Target,
    ): DiffLoadResult {
        val (messageID, filePath, tool, vcsMode) = target
        val connection = request.connection ?: return DiffLoadResult(null, false)
        val serverUrl = connection.url
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        if (vcsMode != null) {
            if (filePath == null) return DiffLoadResult(emptyList(), false)
            val result =
                OpenCodeServerProtocol.fetchVcsDiffResult(
                    serverUrl,
                    auth,
                    directory,
                    vcsMode,
                    wireProtocol = connection.wireProtocol,
                )
            if (result is OpenCodeProtocolResult.Failure) return DiffLoadResult(null, true)
            val selected =
                selectDiffs(
                    (result as OpenCodeProtocolResult.Success).value,
                    filePath,
                    directory = directory,
                )
            return DiffLoadResult(selected, selected != null)
        }
        val sessionID = request.sessionID ?: return DiffLoadResult(null, false)
        fun snapshot(): DiffLoadResult {
            val result =
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    serverUrl,
                    auth,
                    directory,
                    sessionID,
                    messageID,
                    wireProtocol = connection.wireProtocol,
                )
            return if (result is OpenCodeProtocolResult.Success) DiffLoadResult(result.value, true)
            else DiffLoadResult(null, true)
        }
        if (tool == null) {
            val snapshot = snapshot()
            if (snapshot.diffs == null) return snapshot
            val selected = selectDiffs(snapshot.diffs, filePath, directory = directory)
            return DiffLoadResult(selected, selected != null)
        }
        val changes = request.toolChanges(directory, tool) ?: return DiffLoadResult(null, true)
        // A missing user ID must never make an older write borrow the latest turn's snapshot.
        var ambiguous = false
        val resolved =
            resolveToolDiffs(
                changes,
                filePath,
                directory,
                onAmbiguous = { ambiguous = true },
            ) {
                if (messageID == null) emptyList() else snapshot().diffs
            }
        return DiffLoadResult(resolved, !ambiguous)
    }

    internal data class Target(
        val messageID: String?,
        val filePath: String?,
        val tool: OpenCodeToolSelection?,
        val vcsMode: String?,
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
            val classic = !OpenCodeApiContract.usesCliHttpApi(wireProtocol)
            if (classic && !frontend.startsWith("solid")) return null
            when (frontend) {
                "solid-summary",
                "rune-summary" ->
                    if (message.isEmpty() || file.isNotEmpty() || part.isEmpty()) return null
                "solid",
                "rune" -> if (message.isEmpty() || file.isEmpty() || part.isEmpty()) return null
                "solid-turn" -> if (message.isEmpty() || part.isNotEmpty()) return null
                "rune-turn" ->
                    if (message.isEmpty() || file.isEmpty() || part.isNotEmpty()) return null
                "rune-review",
                "solid-review" -> {
                    if (file.isEmpty() || part.isNotEmpty()) return null
                    // CLI 2.x resolves Last turn without `from`; 1.x requires the visible
                    // user's ID. A VCS comparison never accepts a message ID.
                    if (message.isNotEmpty() != (classic && mode.isEmpty())) return null
                }
                else -> return null
            }
            val tool =
                if (part.isNotEmpty()) {
                    OpenCodeToolSelection.parse(data, part) ?: return null
                } else {
                    if (data.has("messageByPart") || data.has("scriptFiles")) return null
                    null
                }
            val owners = tool?.messageByPart.orEmpty()
            val scripts = tool?.scriptFiles.orEmpty()
            if (
                classic &&
                    (scripts.isNotEmpty() || owners.keys.any { !OpenCodeApiContract.isPartId(it) })
            )
                return null
            // Rune merges scripts per path; Solid can also combine several ordinary edits.
            if (frontend == "rune" && owners.size > 1 && scripts.keys != owners.keys) return null
            return Target(
                message.ifEmpty { null },
                file.ifEmpty { null },
                tool,
                mode.ifEmpty { null },
                reviewLocation,
            )
        }

        internal data class FileFallbackTarget(val filePath: String, val line: Int?)

        /** Plan a file-only fallback without resolving or guessing a destination. */
        internal fun planFileFallback(
            target: Target,
            diffs: List<OpenCodeSnapshotFileDiff>?,
            directory: String,
        ): FileFallbackTarget? {
            val path = target.filePath ?: return null
            val line =
                if (diffs == null) {
                    null
                } else {
                    val selected = selectDiffs(diffs, path, directory = directory) ?: return null
                    selected.firstNotNullOfOrNull {
                        OpenCodeUnifiedDiff.firstChangedLineIndex(it.patch)
                    }
                }
            return FileFallbackTarget(path, line)
        }

        /** A source icon may open a verified write even when it has no inline patch. */
        internal fun selectToolSource(
            changes: List<OpenCodeToolPartChange>,
            path: String,
            directory: String,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        ): List<OpenCodeSnapshotFileDiff>? {
            val files = changes.flatMap { it.diffs }
            val paths = files.map { it.file } + changes.mapNotNull { it.fileHint }
            val selected =
                if (path in paths) path
                else
                    paths
                        .distinct()
                        .filter { pathsEqual(it, path, directory, caseSensitive) }
                        .singleOrNull() ?: return null
            return files.filter { it.file == selected }
        }

        /** Keep tool order. Only a recorded path can claim a patch from its turn snapshot. */
        internal fun resolveToolDiffs(
            changes: List<OpenCodeToolPartChange>,
            filePath: String?,
            directory: String,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
            onAmbiguous: () -> Unit = {},
            loadSnapshot: () -> List<OpenCodeSnapshotFileDiff>? = { emptyList() },
        ): List<OpenCodeSnapshotFileDiff>? {
            val snapshot by lazy(LazyThreadSafetyMode.NONE, loadSnapshot)
            val diffs = mutableListOf<OpenCodeSnapshotFileDiff>()
            fun addSnapshot(hint: String): Boolean {
                if (filePath != null && !pathsEqual(hint, filePath, directory, caseSensitive))
                    return true
                val files = snapshot ?: return false
                val selected = selectDiffs(files, hint, caseSensitive, directory)
                if (selected == null) {
                    onAmbiguous()
                    return false
                }
                diffs.addAll(selected)
                return true
            }
            for (change in changes) {
                if (change.diffs.isEmpty()) {
                    if (change.fileHint != null && !addSnapshot(change.fileHint)) return null
                    continue
                }
                for (diff in change.diffs) {
                    if (change.recordedScript && diff.patch == null) {
                        if (!addSnapshot(diff.file)) return null
                    } else diffs.add(diff)
                }
            }
            val selected = selectDiffs(diffs.distinct(), filePath, caseSensitive, directory)
            if (selected == null) onAmbiguous()
            return selected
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
            first: String,
            second: String,
            directory: String,
            caseSensitive: Boolean,
        ): Boolean {
            if (first.isEmpty() || second.isEmpty()) return false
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
