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
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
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

internal fun Editor.boundedSelection(limit: Int): String? {
    val selection = selectionModel
    if (
        !selection.hasSelection() ||
            selection.selectionEnd - selection.selectionStart !in 1..limit ||
            caretModel.caretCount != 1
    )
        return null
    return selection.selectedText?.takeIf { it.isNotBlank() }
}

/** A symlink under the workspace can point to an unrelated file. Check before direct submission. */
internal fun openCodeProjectFileReference(file: File, directory: String?): String? {
    if (directory.isNullOrBlank()) return null
    return runCatching {
        val reference = OpenCodeServerProtocol.localFileDropText(file, directory) ?: return null
        reference.takeIf { file.toPath().toRealPath().startsWith(Path.of(directory).toRealPath()) }
    }
        .getOrNull()
}

/**
 * Adds the selected project files to the OpenCode chat as `@path` references, using the same
 * text-drop mechanism as drag-and-drop and paste.
 */
internal class OpenCodeAddFileToChatAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (
            !OpenCodeSettingsState.getInstance().enableChatFileDrop ||
                !TrustedProjects.isProjectTrusted(project)
        )
            return
        val texts = fileReferenceTexts(e, project)
        if (texts.isEmpty()) return
        sendToOpenCodeChat(project, texts)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        // Only yield to the add-selection action inside the editor popup itself; other menus
        // (project view, editor tabs) should offer the file action even while text is selected.
        val editor = e.getData(CommonDataKeys.EDITOR)
        val applicable =
            e.place != ActionPlaces.EDITOR_POPUP ||
                (editor != null &&
                    !editor.selectionModel.hasSelection() &&
                    e.openCodeEditorFile(editor) != null)
        e.presentation.isEnabledAndVisible =
            project != null &&
                applicable &&
                TrustedProjects.isProjectTrusted(project) &&
                OpenCodeSettingsState.getInstance().enableChatFileDrop &&
                fileReferenceTexts(e, project).isNotEmpty()
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun fileReferenceTexts(e: AnActionEvent, project: Project): List<String> {
        val files =
            e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList()
                ?: listOfNotNull(e.getData(CommonDataKeys.VIRTUAL_FILE))
        val projectDirectory = openCodeProjectDirectory(project) ?: return emptyList()
        return files
            .filter { it.isInLocalFileSystem && !it.isDirectory }
            .mapNotNull {
                OpenCodeServerProtocol.localFileDropText(File(it.path), projectDirectory)
            }
            .distinct()
    }
}

/**
 * Adds the current editor selection to the OpenCode chat: an `@path` reference for the file plus
 * the selected lines as a fenced snippet, so the question can refer to the exact code.
 */
internal class OpenCodeAddSelectionToChatAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        if (
            !OpenCodeSettingsState.getInstance().enableChatFileDrop ||
                !TrustedProjects.isProjectTrusted(project)
        )
            return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.openCodeEditorFile(editor) ?: return
        val texts = selectionTexts(project, editor, file)
        if (texts.isEmpty()) return
        sendToOpenCodeChat(project, texts)
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible =
            e.project?.let(TrustedProjects::isProjectTrusted) == true &&
                OpenCodeSettingsState.getInstance().enableChatFileDrop &&
                editor != null &&
                editor.selectionModel.hasSelection() &&
                e.openCodeEditorFile(editor) != null &&
                editor.document.charsSequence
                    .subSequence(
                        editor.selectionModel.selectionStart,
                        editor.selectionModel.selectionEnd,
                    )
                    .isNotBlank()
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun selectionTexts(project: Project, editor: Editor, file: VirtualFile): List<String> {
        val selection = editor.selectionModel
        val selectedText = selection.selectedText?.takeIf { it.isNotBlank() } ?: return emptyList()
        val document = editor.document
        val startLine = document.getLineNumber(selection.selectionStart) + 1
        val endLine =
            document.getLineNumber(
                (selection.selectionEnd - 1).coerceAtLeast(selection.selectionStart),
            ) + 1
        val projectDirectory = openCodeProjectDirectory(project)
        val reference = OpenCodeServerProtocol.localFileDropText(File(file.path), projectDirectory)
        val displayedPath = reference?.removePrefix("file:") ?: file.name
        val fence = openCodeCodeFence(selectedText)
        val snippet = buildString {
            if (reference != null) {
                append(reference)
                append('\n')
            }
            append(openCodeSingleLineMetadata(displayedPath))
            append(" lines ")
            append(startLine)
            if (endLine != startLine) {
                append('-')
                append(endLine)
            }
            append(":\n")
            append(fence)
            append(openCodeFenceLanguage(file.extension))
            append('\n')
            append(selectedText)
            if (!selectedText.endsWith('\n')) append('\n')
            append(fence)
        }
        return listOf(snippet)
    }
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
        if (file.isOpenCodeDiagnosticFile(text)) return
        val path = File(file.path)
        val extension = file.extension
        val document = editor.document
        val startLine = document.getLineNumber(selection.selectionStart) + 1
        val endLine = document.getLineNumber(selection.selectionEnd - 1) + 1
        explainWithOpenCode(project, OpenCodeDirectPromptKind.EXPLAIN_SELECTION, { it.message() }) {
            val reference = openCodeProjectFileReference(path, openCodeProjectDirectory(project))
            buildOpenCodeExplainSelectionContext(text, reference, startLine, endLine, extension)
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = isApplicable(e)
    }

    private fun isApplicable(e: AnActionEvent): Boolean {
        val project = e.project ?: return false
        if (!TrustedProjects.isProjectTrusted(project)) return false
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return false
        val text = editor.boundedSelection(OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS) ?: return false
        val file = e.openCodeEditorFile(editor) ?: return false
        if (file.isOpenCodeDiagnosticFile(text)) return false
        return openCodeProjectFileReference(
            File(file.path),
            openCodeProjectDirectory(project),
        ) != null
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun OpenCodeExplainSelectionContextError.message(): String =
        when (this) {
            OpenCodeExplainSelectionContextError.EMPTY_SELECTION ->
                "Select non-blank code to explain. Nothing was sent."
            OpenCodeExplainSelectionContextError.SELECTION_TOO_LARGE ->
                "The selection exceeds $OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS characters. Select a smaller region; nothing was sent."
            OpenCodeExplainSelectionContextError.FILE_NOT_IN_PROJECT ->
                "Select code in a local file inside this project's OpenCode directory. Nothing was sent."
            OpenCodeExplainSelectionContextError.FILE_REFERENCE_TOO_LONG ->
                "The file path is too long to send safely. Nothing was sent."
            OpenCodeExplainSelectionContextError.INVALID_SELECTION ->
                "The selection changed. Select the code again; nothing was sent."
            OpenCodeExplainSelectionContextError.PROMPT_TOO_LARGE ->
                "The selection and its safe formatting exceed the prompt limit. Select a smaller region; nothing was sent."
        }
}

internal fun openCodeProjectDirectory(project: Project): String? {
    return SbxLaunchSpec.hostOpenCodeDirectory(
        OpenCodeProjectSettingsState.getInstance(project)
            .effectiveProjectDirectory(project.basePath),
    )
}

private fun sendToOpenCodeChat(project: Project, texts: List<String>) {
    val service = OpenCodeChatInputService.getInstance(project)
    service.send(texts)
    // Bring the panel forward; if the texts were queued because the page is not ready yet, the
    // activation triggers content creation and the panel flushes the queue once loaded.
    activateOpenCodePanel(project)
}

internal fun activateOpenCodePanel(project: Project) {
    if (!OpenCodeChatInputService.getInstance(project).activatePanel()) {
        ToolWindowManager.getInstance(project)
            .getToolWindow(OPEN_CODE_TOOL_WINDOW_ID)
            ?.activate(null, true)
    }
}
