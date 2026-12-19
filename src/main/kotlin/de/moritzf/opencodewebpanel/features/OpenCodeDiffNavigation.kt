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
import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSnapshotFileDiff
import de.moritzf.opencodewebpanel.server.OpenCodeToolPartChange

/**
 * Opens the IDE's native diff viewer for a diff target the user clicked without Alt/Ctrl/Cmd in the
 * OpenCode page (see `OpenCodeBrowserSnippets.buildDiffNavigationScript`). Modified clicks stay
 * with OpenCode's native UI. The page sends `messageID\nfilePath\npartID` (each optional). Chat
 * edit/write/patch uses `partID` (`prt_…`, or a comma-joined group from newer Solid timelines) and
 * the tool parts' own patches; review/turn-summary uses `messageID` + `session.diff`. Session id
 * and directory are derived here.
 */
internal class OpenCodeDiffNavigation(
    private val project: Project,
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    private val projectDirectory: () -> String?,
    private val serverDirectory: () -> String? = projectDirectory,
) {
    fun openDiff(payload: String?) {
        val parts = (payload ?: return).split('\n')
        val messageID = parts.getOrNull(0)?.trim()?.ifBlank { null }
        val filePath = parts.getOrNull(1)?.trim()?.ifBlank { null }
        val partID = parts.getOrNull(2)?.trim()?.ifBlank { null }
        val vcsMode = parts.getOrNull(3)?.trim()?.ifBlank { null }
        val connection = serverManager.getConnection() ?: return
        val directory = serverDirectory()?.takeIf { it.isNotBlank() } ?: return
        val sessionID =
            if (vcsMode != null) {
                null
            } else {
                OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) ?: return
            }
        ApplicationManager.getApplication().executeOnPooledThread {
            val diffs =
                loadDiffs(
                    connection,
                    directory,
                    sessionID,
                    messageID,
                    filePath,
                    partID,
                    vcsMode,
                )
                    ?: run {
                        ApplicationManager.getApplication().invokeLater {
                            if (
                                !project.isDisposed &&
                                    connection.sameProcess(serverManager.getConnection())
                            )
                                notifyDiffLoadFailed()
                        }
                        return@executeOnPooledThread
                    }
            val requests = diffs.mapNotNull(::buildDiffRequest)
            // Git status lists untracked files, but `git diff` omits them. Open the workspace
            // file instead of reporting that a visible Git change has no diff. A returned patch
            // that cannot be reconstructed is still a diff failure, not an untracked file.
            val untrackedFile =
                workspaceFileFallback(vcsMode, filePath, diffs)
                    ?.let(::resolveHighlightFile)
                    ?.takeIf { it.isValid && !it.isDirectory }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed || !connection.sameProcess(serverManager.getConnection()))
                    return@invokeLater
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
        messageID: String?,
        filePath: String?,
        partID: String?,
        vcsMode: String?,
    ): List<OpenCodeSnapshotFileDiff>? {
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
            return selectDiffs((result as OpenCodeProtocolResult.Success).value, filePath)
        }
        if (sessionID == null) return emptyList()
        val partIDs = partIds(partID)
        if (partIDs.isNotEmpty()) {
            if (partIDs.size == 1) {
                val partResult =
                    OpenCodeServerProtocol.fetchToolPartChange(
                        serverUrl,
                        auth,
                        directory,
                        sessionID,
                        partIDs.single(),
                        wireProtocol = connection.wireProtocol,
                    )
                if (partResult is OpenCodeProtocolResult.Failure) return null
                val change = (partResult as OpenCodeProtocolResult.Success).value
                if (change.diffs.isNotEmpty()) {
                    return resolvePartDiffs(change.diffs, filePath)
                }
                val hint = change.fileHint ?: return emptyList()
                val snapshot =
                    OpenCodeServerProtocol.fetchSessionDiffResult(
                        serverUrl,
                        auth,
                        directory,
                        sessionID,
                        messageID,
                        wireProtocol = connection.wireProtocol,
                    )
                if (snapshot is OpenCodeProtocolResult.Failure) return null
                return selectDiffs((snapshot as OpenCodeProtocolResult.Success).value, hint)
            }
            val partResult =
                OpenCodeServerProtocol.fetchToolPartChanges(
                    serverUrl,
                    auth,
                    directory,
                    sessionID,
                    partIDs,
                    wireProtocol = connection.wireProtocol,
                )
            if (partResult is OpenCodeProtocolResult.Failure) return null
            val changes = (partResult as OpenCodeProtocolResult.Success).value
            val direct = resolveGroupedPartDiffs(changes, filePath)
            if (direct.isNotEmpty()) return direct
            val snapshot =
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    serverUrl,
                    auth,
                    directory,
                    sessionID,
                    messageID,
                    wireProtocol = connection.wireProtocol,
                )
            if (snapshot is OpenCodeProtocolResult.Failure) return null
            return resolveGroupedSnapshotDiffs(
                (snapshot as OpenCodeProtocolResult.Success).value,
                changes,
                filePath,
            )
        }
        val snapshot =
            OpenCodeServerProtocol.fetchSessionDiffResult(
                serverUrl,
                auth,
                directory,
                sessionID,
                messageID,
                wireProtocol = connection.wireProtocol,
            )
        if (snapshot is OpenCodeProtocolResult.Failure) return null
        return selectDiffs((snapshot as OpenCodeProtocolResult.Success).value, filePath)
    }

    companion object {
        /** Singular and comma-joined timeline part IDs share the existing payload field. */
        internal fun partIds(value: String?): List<String> =
            value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * Group rows own several tools. Filter their combined diffs globally: applying the
         * singleton mismatch leniency to each member could return an unrelated file.
         */
        internal fun resolveGroupedPartDiffs(
            changes: List<OpenCodeToolPartChange>,
            filePath: String?,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        ): List<OpenCodeSnapshotFileDiff> =
            selectDiffs(changes.flatMap { it.diffs }.distinct(), filePath, caseSensitive)

        /** Fall back only to snapshot entries belonging to the clicked path or write hints. */
        internal fun resolveGroupedSnapshotDiffs(
            snapshot: List<OpenCodeSnapshotFileDiff>,
            changes: List<OpenCodeToolPartChange>,
            filePath: String?,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        ): List<OpenCodeSnapshotFileDiff> {
            val paths =
                if (filePath != null) listOf(filePath)
                else changes.mapNotNull { it.fileHint }.distinct()
            if (paths.isEmpty()) return selectDiffs(snapshot, null, caseSensitive)
            return paths.flatMap { selectDiffs(snapshot, it, caseSensitive) }.distinct()
        }

        /** Working-tree clicks whose file Git status lists but `git diff` omits. */
        internal fun workspaceFileFallback(
            vcsMode: String?,
            filePath: String?,
            diffs: List<OpenCodeSnapshotFileDiff>,
        ): String? = filePath?.takeIf { vcsMode == "working" && diffs.isEmpty() }

        internal fun resolvePartDiffs(
            diffs: List<OpenCodeSnapshotFileDiff>,
            filePath: String?,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        ): List<OpenCodeSnapshotFileDiff> {
            if (diffs.size <= 1 || filePath == null) return diffs
            return selectDiffs(diffs, filePath, caseSensitive)
        }

        /**
         * Keeps only the requested file's diff. A path that cannot be matched yields empty — never
         * the whole turn (basename-only matching used to open the wrong sibling file).
         */
        internal fun selectDiffs(
            diffs: List<OpenCodeSnapshotFileDiff>,
            filePath: String?,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        ): List<OpenCodeSnapshotFileDiff> {
            if (filePath == null) return diffs
            val exact = diffs.filter { pathsEqual(it.file, filePath, caseSensitive) }
            if (exact.isNotEmpty()) return exact
            return listOfNotNull(
                diffs.singleOrNull { matchesFile(it.file, filePath, caseSensitive) },
            )
        }

        /** Match a unique relative-path suffix after exact matches have been exhausted. */
        internal fun matchesFile(
            diffFile: String?,
            requested: String,
            caseSensitive: Boolean = SystemInfo.isFileSystemCaseSensitive,
        ): Boolean {
            val a = normalizePath(diffFile) ?: return false
            val b = normalizePath(requested) ?: return false
            if (a.isEmpty() || b.isEmpty()) return false
            return a.endsWith("/$b", ignoreCase = !caseSensitive) ||
                b.endsWith("/$a", ignoreCase = !caseSensitive)
        }

        private fun pathsEqual(first: String?, second: String, caseSensitive: Boolean): Boolean {
            val a = normalizePath(first) ?: return false
            val b = normalizePath(second) ?: return false
            return a.equals(b, ignoreCase = !caseSensitive)
        }

        private fun normalizePath(path: String?): String? = path?.replace('\\', '/')?.trim(' ', '/')
    }

    private fun buildDiffRequest(diff: OpenCodeSnapshotFileDiff): DiffRequest? =
        createOpenCodeDiffRequest(project, diff, resolveHighlightFile(diff.file))

    private fun resolveHighlightFile(filePath: String?): VirtualFile? {
        val directory = projectDirectory()?.takeIf { it.isNotBlank() } ?: return null
        val target =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                filePath,
                listOf(directory),
                guestToHostPrefixes =
                    OpenCodeHostPaths.guestToHostPrefixes(
                        serverManager.backendId,
                        directory,
                        OpenCodeProjectSettingsState.getInstance(project)
                            .effectiveProjectDirectory(project.basePath),
                    ),
                home = OpenCodeHostPaths.pathHome(serverManager.backendId),
                guessIncomplete = false,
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
