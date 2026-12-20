package de.moritzf.opencodewebpanel.features

import com.intellij.ide.BrowserUtil
import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.projectView.impl.ProjectViewImpl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ActionCallback
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.GlobalSearchScopesCore
import com.intellij.util.concurrency.AppExecutorUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeUnifiedDiff
import de.moritzf.opencodewebpanel.server.formatOpenCodeServerRuntimeLabel
import java.nio.file.Files
import java.nio.file.Path

internal class OpenCodeIdeNavigation(
    private val project: Project,
    private val requests: OpenCodeNavigationRequests,
    private val serverManager: OpenCodeServerBackend,
    private val projectDirectory: () -> String?,
    private val serverDirectory: () -> String? = projectDirectory,
    private val disposed: () -> Boolean = { false },
) {
    fun openFileLinkInIde(payload: OpenCodeServerProtocol.OpenFileLinkPayload) {
        val request = requests.begin() ?: return
        val targetHref = payload.href
        val partID = payload.partID
        val directoryLink = targetHref.endsWith('/')
        val allowDirectory = directoryLink || payload.markdown
        // Resolution hits the filesystem and may fall back to a bounded project search, so it
        // must not run on the browser callback thread. Neither caller uses the result.
        ApplicationManager.getApplication().executeOnPooledThread {
            val projectBasePath = projectDirectory()
            val baseCandidates =
                request.resolveBases(payload.basePath, projectBasePath, project.basePath)
                    ?: return@executeOnPooledThread
            val recordMiss =
                navigationMissRecorder(
                    OpenCodeNavigationMissKind.FILE_LINK,
                    targetHref,
                    projectBasePath,
                    baseCandidates.firstOrNull(),
                )
            val target =
                if (payload.literal) {
                    OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                        targetHref,
                        baseCandidates.take(1),
                        guestToHostPrefixes = guestToHostPrefixes(),
                        home = pathHome(),
                        allowDirectory = allowDirectory,
                    )
                } else {
                    OpenCodeServerProtocol.resolveFileLinkWithBases(
                        targetHref,
                        baseCandidates,
                        guestToHostPrefixes = guestToHostPrefixes(),
                        home = pathHome(),
                        guessIncomplete = !directoryLink,
                        allowDirectory = allowDirectory,
                        includeMountRoots = !request.sessionScoped,
                    )
                }
            if (!request.isCurrent()) return@executeOnPooledThread
            val virtualFile = target?.let {
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(it.path)
            }
            if (
                target == null ||
                    virtualFile == null ||
                    (directoryLink && !virtualFile.isDirectory) ||
                    (virtualFile.isDirectory && (!allowDirectory || target.line != null))
            ) {
                if (request.isCurrent()) recordMiss?.invoke()
                return@executeOnPooledThread
            }
            if (virtualFile.isDirectory) {
                ApplicationManager.getApplication().invokeLater {
                    if (request.isCurrent()) revealDirectory(virtualFile, request)
                }
                return@executeOnPooledThread
            }
            val hintedLine = target.line
            ApplicationManager.getApplication().invokeLater {
                if (!request.isCurrent()) return@invokeLater
                navigateToEditor(virtualFile, hintedLine, target.column, target.endLine)
            }
            if (hintedLine != null || partID.isNullOrBlank()) return@executeOnPooledThread
            val directory =
                if (request.sessionScoped) baseCandidates.single()
                else request.routeDirectory ?: serverDirectory()
            val line =
                runCatching {
                    firstChangeLineFromPart(partID, targetHref, request, directory)
                }
                    .onFailure { error ->
                        if (error is ProcessCanceledException) throw error
                        thisLogger().debug("Could not resolve a diff line for part $partID", error)
                    }
                    .getOrNull() ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater {
                if (!request.isCurrent()) return@invokeLater
                navigateToEditor(virtualFile, line, target.column, target.endLine)
            }
        }
    }

    fun openExternalLinkInBrowser(href: String?) {
        val serverUrl = serverManager.getBrowserUrl() ?: return
        val target = OpenCodeServerProtocol.externalHttpUrl(href, serverUrl) ?: return
        ApplicationManager.getApplication().executeOnPooledThread { BrowserUtil.browse(target) }
    }

    fun openCodeReferenceInIde(ref: String?) {
        val text = ref?.takeIf { it.isNotBlank() } ?: return
        if (text.endsWith('/')) {
            openFileLinkInIde(
                OpenCodeServerProtocol.OpenFileLinkPayload(text, serverDirectory(), literal = true),
            )
            return
        }
        val parsed = OpenCodeServerProtocol.parseCodeReference(text) ?: return
        val request = requests.begin() ?: return
        // Path resolve hits the filesystem and may best-guess an incomplete subpath; keep it
        // off the browser JS-query callback thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            val projectBasePath = projectDirectory()
            val bases =
                request.resolveBases(projectBasePath, project.basePath)
                    ?: return@executeOnPooledThread
            val prefixes = guestToHostPrefixes()
            val home = pathHome()
            val recordMiss =
                navigationMissRecorder(
                    OpenCodeNavigationMissKind.CODE_REFERENCE,
                    text,
                    projectBasePath,
                    bases.firstOrNull(),
                )
            val literal =
                if (text != parsed.path || parsed.qualifiedName != null)
                    OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                        text,
                        bases,
                        guestToHostPrefixes = prefixes,
                        home = home,
                        allowDirectory = true,
                    )
                else null
            val directVirtualFile =
                if (literal == null)
                    resolveCodeReferencePath(parsed, bases, request.sessionScoped, prefixes, home)
                else LocalFileSystem.getInstance().refreshAndFindFileByNioFile(literal.path)
            if (!request.isCurrent()) return@executeOnPooledThread
            if (directVirtualFile != null) {
                if (directVirtualFile.isDirectory) {
                    ApplicationManager.getApplication().invokeLater {
                        if (request.isCurrent()) revealDirectory(directVirtualFile, request)
                    }
                    return@executeOnPooledThread
                }
                val line =
                    if (literal != null) null
                    else parsed.line ?: memberLine(directVirtualFile, parsed.memberName)
                ApplicationManager.getApplication().invokeLater {
                    if (!request.isCurrent()) return@invokeLater
                    if (literal != null) navigateToEditor(directVirtualFile, null, null)
                    else navigateToEditor(directVirtualFile, line, parsed.column, parsed.endLine)
                }
                return@executeOnPooledThread
            }
            // A missing file on an explicit mount cannot be substituted by a same-named IDE file.
            if (
                OpenCodeHostPaths.explicitMountPath(
                    parsed.path,
                    bases.firstOrNull(),
                    prefixes,
                    home,
                ) != null
            ) {
                if (request.isCurrent()) recordMiss?.invoke()
                return@executeOnPooledThread
            }
            val hidden = OpenCodeHostPaths.shadowedRoots(prefixes)
            val location =
                if (request.sessionScoped)
                    OpenCodeServerProtocol.applyGuestToHostPrefixes(bases.single(), prefixes)
                else null
            ReadAction.nonBlocking<Pair<VirtualFile, Int?>?> {
                    val virtualFile =
                        resolveCodeReferenceFileName(
                            parsed,
                            codeReferenceScope(project, location, hidden),
                        ) ?: return@nonBlocking null
                    if (
                        hidden.isNotEmpty() &&
                            (!virtualFile.isInLocalFileSystem ||
                                OpenCodeHostPaths.isShadowed(virtualFile.toNioPath(), hidden))
                    )
                        return@nonBlocking null
                    virtualFile to (parsed.line ?: memberLine(virtualFile, parsed.memberName))
                }
                .finishOnUiThread(ModalityState.defaultModalityState()) { target ->
                    if (target == null) {
                        if (recordMiss != null) {
                            ApplicationManager.getApplication().executeOnPooledThread {
                                if (request.isCurrent()) recordMiss()
                            }
                        }
                        return@finishOnUiThread
                    }
                    if (request.isCurrent()) {
                        navigateToEditor(target.first, target.second, parsed.column, parsed.endLine)
                    }
                }
                .expireWith(project)
                .inSmartMode(project)
                .expireWhen { !request.isCurrent() }
                .submit(AppExecutorUtil.getAppExecutorService())
        }
    }

    private fun navigationMissRecorder(
        kind: OpenCodeNavigationMissKind,
        target: String?,
        projectBasePath: String?,
        referenceBasePath: String?,
    ): (() -> Unit)? {
        if (!OpenCodeSettingsState.getInstance().logNavigationMisses) return null
        val ideBasePath = project.basePath
        val runtime = formatOpenCodeServerRuntimeLabel(serverManager.backendId)
        val version = serverManager.getServerVersion()
        return {
            if (
                !project.isDisposed &&
                    !disposed() &&
                    OpenCodeSettingsState.getInstance().logNavigationMisses
            ) {
                OpenCodeNavigationMissLog.getInstance(project)
                    .record(
                        kind,
                        target,
                        ideBasePath,
                        projectBasePath,
                        runtime,
                        version,
                        referenceDirectory = referenceBasePath,
                    )
            }
        }
    }

    private fun firstChangeLineFromPart(
        partID: String?,
        fileHint: String?,
        request: OpenCodeNavigationRequests.Request,
        directory: String?,
    ): Int? {
        if (partID.isNullOrBlank()) return null
        val connection = request.connection ?: return null
        val sessionID = request.sessionID ?: return null
        val directory = directory ?: return null
        val partIDs = OpenCodeDiffNavigation.partIds(partID)
        if (partIDs.isEmpty()) return null
        val result =
            OpenCodeServerProtocol.fetchToolPartChanges(
                connection.url,
                OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                directory,
                sessionID,
                partIDs,
                wireProtocol = connection.wireProtocol,
            )
        if (!request.isCurrent()) return null
        val changes = (result as? OpenCodeProtocolResult.Success)?.value ?: return null
        val diffs =
            OpenCodeDiffNavigation.resolveToolDiffs(changes, fileHint, directory) ?: return null
        return diffs.firstNotNullOfOrNull { OpenCodeUnifiedDiff.firstChangedLineIndex(it.patch) }
    }

    private fun revealDirectory(
        directory: VirtualFile,
        request: OpenCodeNavigationRequests.Request,
    ) {
        if (project.isDisposed || disposed() || !directory.isValid || !directory.isDirectory) return
        revealDirectoryInProjectView(project, directory) {
            !request.isCurrent() || !directory.isValid
        }
    }

    private fun navigateToEditor(
        virtualFile: VirtualFile,
        line: Int?,
        column: Int?,
        endLine: Int? = null,
    ) {
        if (project.isDisposed || disposed()) return
        try {
            val descriptor = OpenFileDescriptor(project, virtualFile, line ?: -1, column ?: -1)
            OpenCodeEditorNavigation.navigateInTextEditor(project, virtualFile, descriptor)
                ?: return
            selectLineRange(virtualFile, line, endLine)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: ClassCastException) {
            thisLogger().warn("Could not open ${virtualFile.path} in the IDE", e)
        }
    }

    /**
     * A `path:12-34` reference selects the whole range; a single line keeps the caret where
     * [OpenFileDescriptor] put it. Guarded by the document's real line count so a stale range
     * cannot throw.
     */
    private fun selectLineRange(virtualFile: VirtualFile, line: Int?, endLine: Int?) {
        if (line == null || endLine == null || endLine <= line || line < 0) return
        val manager = FileEditorManager.getInstance(project)
        val editor =
            (manager.getSelectedEditor(virtualFile) as? TextEditor)?.editor
                ?: manager.selectedTextEditor?.takeIf { candidate ->
                    FileDocumentManager.getInstance().getFile(candidate.document) == virtualFile
                }
                ?: return
        val document = editor.document
        if (line >= document.lineCount) return
        if (endLine >= document.lineCount) return
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(endLine)
        editor.selectionModel.setSelection(start, end)
        editor.caretModel.moveToOffset(start)
    }

    private fun resolveCodeReferencePath(
        parsed: OpenCodeServerProtocol.ParsedCodeReference,
        bases: List<String>,
        sessionScoped: Boolean,
        prefixes: List<Pair<String, String>>,
        home: String?,
    ): VirtualFile? {
        if (parsed.qualifiedName != null) return null
        if (bases.isEmpty() && prefixes.isEmpty()) {
            val absolute =
                runCatching { Path.of(parsed.path) }.getOrNull()?.takeIf { it.isAbsolute }
                    ?: return null
            if (!Files.isRegularFile(absolute)) return null
            return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(absolute)
        }
        // A path-style inline reference can point to an existing directory without a final slash.
        // Only a direct hit may reveal a directory. Never use filename search for that decision.
        val exact =
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                parsed.path,
                bases,
                guestToHostPrefixes = prefixes,
                home = home,
                allowDirectory = parsed.line == null && parsed.memberName == null,
            )
        if (exact != null)
            return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(exact.path)
        if (!parsed.hasPath && parsed.extension == null) return null
        // The resolver already tries both slash spellings and performs a bounded tree search.
        val target =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                parsed.path,
                bases,
                guestToHostPrefixes = prefixes,
                home = home,
                includeMountRoots = !sessionScoped,
            ) ?: return null
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target.path)
    }

    // Class references resolve through the filename index only (Foo -> Foo.kt/.java/...).
    // A PsiShortNamesCache lookup would also find classes in unrelated file names, but that
    // requires the com.intellij.java plugin; a best-effort click-to-navigate feature does
    // not justify that dependency.
    private fun resolveCodeReferenceFileName(
        parsed: OpenCodeServerProtocol.ParsedCodeReference,
        scope: GlobalSearchScope,
    ): VirtualFile? {
        val matches =
            OpenCodeServerProtocol.codeReferenceFileNames(parsed)
                .asSequence()
                .flatMap { fileName ->
                    FilenameIndex.getVirtualFilesByName(fileName, scope).asSequence()
                }
                .distinct()
                .toList()
        val picked =
            OpenCodeServerProtocol.pickDistinctPath(matches.map { it.path }, parsed.path)
                ?: return null
        return matches.firstOrNull { it.path.replace('\\', '/') == picked.replace('\\', '/') }
    }

    private fun memberLine(virtualFile: VirtualFile, memberName: String?): Int? {
        val member = memberName?.trim()?.ifBlank { null } ?: return null
        val text =
            runCatching { Files.readString(virtualFile.toNioPath()) }
                .onFailure { error ->
                    if (error is ProcessCanceledException) throw error
                    thisLogger()
                        .debug("Could not read ${virtualFile.path} to locate a member", error)
                }
                .getOrNull() ?: return null
        return OpenCodeServerProtocol.findMemberLineIndex(text, member)
    }

    private fun pathHome(): String? = OpenCodeHostPaths.pathHome(serverManager.backendId)

    private fun guestToHostPrefixes(): List<Pair<String, String>> {
        val root =
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath)
        return OpenCodeHostPaths.guestToHostPrefixes(
            serverManager.backendId,
            projectDirectory(),
            root,
        )
    }
}

/** A project can index sibling worktrees or several content roots with identical class names. */
internal fun codeReferenceScope(
    project: Project,
    location: String?,
    hidden: List<Path> = emptyList(),
): GlobalSearchScope {
    var scope = GlobalSearchScope.projectScope(project)
    val files = LocalFileSystem.getInstance()
    if (location != null) {
        val path =
            runCatching { Path.of(location) }.getOrNull() ?: return GlobalSearchScope.EMPTY_SCOPE
        val root =
            files.findFileByNioFile(path)?.takeIf { it.isDirectory }
                ?: return GlobalSearchScope.EMPTY_SCOPE
        scope = scope.intersectWith(GlobalSearchScopesCore.directoryScope(project, root, true))
    }
    for (path in hidden) {
        val root = files.findFileByNioFile(path) ?: continue
        val masked =
            if (root.isDirectory) GlobalSearchScopesCore.directoryScope(project, root, true)
            else GlobalSearchScope.fileScope(project, root)
        scope = scope.intersectWith(GlobalSearchScope.notScope(masked))
    }
    return scope
}

internal fun revealDirectoryInProjectView(
    project: Project,
    directory: VirtualFile,
    disposed: () -> Boolean = { false },
): ActionCallback {
    val result = ActionCallback()
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.PROJECT_VIEW)
    if (toolWindow == null) {
        if (project.isDisposed || disposed()) {
            result.setDone()
        } else {
            ProjectView.getInstance(project).refresh()
            ProjectView.getInstance(project)
                .selectCB(null, directory, true)
                .notifyWhenDone(result)
                .notifyWhenRejected(result)
        }
        return result
    }
    // Project View panes are lazy. Activating first creates the pane; selecting before this
    // callback would silently do nothing on an IDE where Project View has never been opened.
    toolWindow.activate {
        if (project.isDisposed || disposed()) {
            result.setDone()
            return@activate
        }
        val projectView = ProjectView.getInstance(project)
        if (projectView is ProjectViewImpl) projectView.setupImpl(toolWindow)
        projectView.refresh()
        projectView
            .selectCB(null, directory, true)
            .notifyWhenDone(result)
            .notifyWhenRejected(result)
    }
    return result
}
