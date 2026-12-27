package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import java.io.File
import java.nio.file.Path

/**
 * Must match the `toolWindow id` declared in plugin.xml. Other OpenCode plugins register the id
 * `OpenCode`, and the IDE rejects a second tool window with the same id, so ours stays unique.
 */
internal const val OPEN_CODE_TOOL_WINDOW_ID = "OpenCodeWebPanel"

/** Stripe title until the panel names its runtime; the id is not shown to users. */
internal const val OPEN_CODE_TOOL_WINDOW_TITLE = "OpenCode"

/** Reject unrelated data-context files, diff/preview panes, and embedded input fields. */
internal fun AnActionEvent.openCodeEditorFile(editor: Editor): VirtualFile? {
    if (
        editor.isDisposed ||
            editor.project != project ||
            editor.isOneLineMode ||
            (editor.editorKind != EditorKind.MAIN_EDITOR && editor.editorKind != EditorKind.UNTYPED)
    )
        return null
    val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
    if (!file.isValid || !file.isInLocalFileSystem || file.isDirectory) return null
    val contextFile = getData(CommonDataKeys.VIRTUAL_FILE)
    return file.takeIf { contextFile == null || contextFile == file }
}

private fun Editor.hasSingleSelection(limit: Int): Boolean =
    selectionModel.hasSelection() &&
        selectionModel.selectionEnd - selectionModel.selectionStart in 1..limit &&
        caretModel.caretCount == 1

internal fun Editor.boundedSelection(limit: Int): String? =
    if (hasSingleSelection(limit)) selectionModel.selectedText?.takeIf { it.isNotBlank() } else null

internal fun Project.canAddToOpenCodeChat(): Boolean =
    !isDisposed &&
        OpenCodeSettingsState.getInstance().enableChatFileDrop &&
        TrustedProjects.isProjectTrusted(this)

private fun AnActionEvent.draftWorkspace(): OpenCodeHostPaths.Workspace? {
    val project = project ?: return null
    if (!project.canAddToOpenCodeChat()) return null
    val chat = project.getServiceIfCreated(OpenCodeChatInputService::class.java)
    // Capture the installed panel and its URL together. Keep file checks on the update thread.
    val target =
        updateSession.compute(project, "OpenCode draft destination", ActionUpdateThread.EDT) {
            chat?.destination()
        }
    if (target == OpenCodeChatInputService.Unavailable) return null
    val hidden = (target as? OpenCodeChatInputService.Target)?.sandboxShadowedRoots.orEmpty()
    return menuWorkspace(project.openCodeWorkspaceDirectory(), hidden)
}

private val MENU_WORKSPACE = Key.create<MenuWorkspace>("OpenCodeWebPanel.workspace")

private class MenuWorkspace(val project: Project, val selected: String, val hidden: List<Path>) {
    val value = project.openCodeDraftWorkspace(selected, hidden)
}

/**
 * Share one physical root and YAML read within an IDE update, including negative results.
 * Invocations and dispatch use fresh disk checks even for edits with an unchanged timestamp.
 */
private fun AnActionEvent.menuWorkspace(
    selected: String?,
    hidden: List<Path>,
): OpenCodeHostPaths.Workspace? {
    val project = project ?: return null
    if (selected == null) return null
    val snapshot =
        updateSession.sharedData(MENU_WORKSPACE) { MenuWorkspace(project, selected, hidden) }
    if (snapshot.project !== project || snapshot.selected != selected) return null
    return if (snapshot.hidden == hidden) snapshot.value
    else project.openCodeDraftWorkspace(selected, hidden)
}

internal fun AnActionEvent.promptMenuWorkspace(
    target: OpenCodePromptTargetSnapshot,
): OpenCodeHostPaths.Workspace? =
    menuWorkspace(project?.openCodeWorkspaceDirectory(), target.connection.sandboxShadowedRoots)
        ?.takeIf { it.matches(target.backendId, target.connection) }

/** Even a cold draft cannot follow a link away from the project's existing backend. */
internal fun Project.openCodeDraftWorkspace(
    selected: String?,
    hidden: List<Path>,
): OpenCodeHostPaths.Workspace? {
    val current = OpenCodeHostPaths.configuredWorkspace(selected, hidden) ?: return null
    val pinned = OpenCodeServerBackendRegistry.getInstance().pinnedDirectory(this, selected)
    return current.takeIf { pinned == null || pinned == it.root.toString() }
}

/** Insert references for the selected project files, preserving the Project View selection. */
internal class OpenCodeAddFileToChatAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (!project.canAddToOpenCodeChat()) return
        val files = files(e)
        if (files.isEmpty()) return
        OpenCodeChatInputService.getInstance(project).prepareDraft(project) { directory ->
            prepareFiles(files, directory)
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = isApplicable(e)
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun isApplicable(e: AnActionEvent): Boolean {
        val files = files(e)
        if (files.isEmpty()) return false
        val workspace = e.draftWorkspace() ?: return false
        return files.all {
            OpenCodeProjectFile.capture(it, workspace.directory.toString(), workspace.shadowed) !=
                null
        }
    }

    private fun files(e: AnActionEvent): List<File> {
        // Find Action and shortcuts inherit the focused editor. File menus own their selection
        // even when the data context still contains an editor for a different file.
        val fileMenu =
            e.place == ActionPlaces.PROJECT_VIEW_POPUP || e.place == ActionPlaces.EDITOR_TAB_POPUP
        val editor = if (fileMenu) null else e.getData(CommonDataKeys.EDITOR)
        if (editor != null) {
            val file = e.openCodeEditorFile(editor) ?: return emptyList()
            if (editor.selectionModel.hasSelection(true)) return emptyList()
            return listOf(File(file.path))
        }
        if (e.place == ActionPlaces.EDITOR_POPUP) return emptyList()
        val files =
            e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.asList()
                ?: listOfNotNull(e.getData(CommonDataKeys.VIRTUAL_FILE))
        if (
            files.size > OpenCodeFileDropHandler.MAX_DROPPED_PAYLOADS ||
                files.any { !it.isValid || !it.isInLocalFileSystem || it.isDirectory }
        )
            return emptyList()
        return files.map { File(it.path) }
    }
}

/** Adds the file and line numbers with the selected text as one fenced snippet. */
internal class OpenCodeAddSelectionToChatAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (!project.canAddToOpenCodeChat()) return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.openCodeEditorFile(editor) ?: return
        val text = editor.boundedSelection(OpenCodeClipboardText.MAX_CHARS) ?: return
        val startLine = editor.document.getLineNumber(editor.selectionModel.selectionStart) + 1
        val endLine = editor.document.getLineNumber(editor.selectionModel.selectionEnd - 1) + 1
        val path = File(file.path)
        val extension = file.extension
        OpenCodeChatInputService.getInstance(project).prepareDraft(project) { directory ->
            val reference =
                OpenCodeProjectFile.capture(path, directory, target?.sandboxShadowedRoots.orEmpty())
                    ?.reference
            val displayedPath = reference?.removePrefix("file:") ?: path.name
            val fence = openCodeCodeFence(text)
            val snippet = buildString {
                append(openCodeSingleLineMetadata(displayedPath))
                append(" lines ")
                append(startLine)
                if (endLine != startLine) append("-$endLine")
                append(":\n")
                append(fence)
                appendLine(openCodeFenceLanguage(extension))
                append(text)
                if (!text.endsWith('\n')) append('\n')
                append(fence)
            }
            listOf(snippet)
        }
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible =
            editor != null &&
                e.openCodeEditorFile(editor) != null &&
                editor.hasSingleSelection(OpenCodeClipboardText.MAX_CHARS) &&
                editor.document.charsSequence
                    .subSequence(
                        editor.selectionModel.selectionStart,
                        editor.selectionModel.selectionEnd,
                    )
                    .isNotBlank() &&
                e.draftWorkspace() != null
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}

/**
 * Sends one explicit explanation request with read-only instructions to the displayed conversation.
 */
internal class OpenCodeExplainSelectionAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val selection = editor.selectionModel
        val text = editor.boundedSelection(OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS) ?: return
        val file = e.openCodeEditorFile(editor) ?: return
        if (file.isOpenCodeDiagnosticFile(editor.document, text)) return
        val path = File(file.path)
        val extension = file.extension
        val document = editor.document
        val startLine = document.getLineNumber(selection.selectionStart) + 1
        val endLine = document.getLineNumber(selection.selectionEnd - 1) + 1
        explainWithOpenCode(
            project,
            OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
            { it.message() },
        ) { target ->
            val source =
                OpenCodeProjectFile.capture(
                    path,
                    target.workingDirectory(project),
                    target.connection.sandboxShadowedRoots,
                )
            buildOpenCodeExplainSelectionContext(
                text,
                source?.reference,
                startLine,
                endLine,
                extension,
                source,
            )
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = isApplicable(e)
    }

    private fun isApplicable(e: AnActionEvent): Boolean {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return false
        val text = editor.boundedSelection(OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS) ?: return false
        val file = e.openCodeEditorFile(editor) ?: return false
        if (file.isOpenCodeDiagnosticFile(editor.document, text)) return false
        val target = e.promptMenuTarget() ?: return false
        val workspace = e.promptMenuWorkspace(target) ?: return false
        return OpenCodeProjectFile.capture(
            File(file.path),
            workspace.directory.toString(),
            workspace.shadowed,
        ) != null
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun OpenCodeExplainSelectionContextError.message(): String =
        when (this) {
            OpenCodeExplainSelectionContextError.EMPTY_SELECTION ->
                "Select text to explain. Nothing was sent."
            OpenCodeExplainSelectionContextError.SELECTION_TOO_LARGE ->
                "The selection exceeds $OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS characters. Select a smaller region; nothing was sent."
            OpenCodeExplainSelectionContextError.FILE_NOT_IN_PROJECT ->
                "Select text in a local file inside this project's OpenCode directory. Nothing was sent."
            OpenCodeExplainSelectionContextError.FILE_REFERENCE_TOO_LONG ->
                "The file path is too long to send safely. Nothing was sent."
            OpenCodeExplainSelectionContextError.INVALID_SELECTION ->
                "The selection changed. Select the text again; nothing was sent."
            OpenCodeExplainSelectionContextError.PROMPT_TOO_LARGE ->
                "The selection and its safe formatting exceed the prompt limit. Select a smaller region; nothing was sent."
        }
}

internal fun Project.openCodeWorkspaceDirectory(): String? =
    OpenCodeProjectSettingsState.getInstance(this).effectiveProjectDirectory(basePath)

internal fun activateOpenCodePanel(project: Project) {
    if (!OpenCodeChatInputService.getInstance(project).activatePanel()) {
        ToolWindowManager.getInstance(project)
            .getToolWindow(OPEN_CODE_TOOL_WINDOW_ID)
            ?.activate(null, true)
    }
}
