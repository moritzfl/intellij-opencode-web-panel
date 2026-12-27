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
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import java.io.File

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

private fun AnActionEvent.draftDestination(): OpenCodeChatInputService.Destination? {
    val project = project ?: return OpenCodeChatInputService.Unavailable
    if (!project.canAddToOpenCodeChat()) return OpenCodeChatInputService.Unavailable
    val chat = project.getServiceIfCreated(OpenCodeChatInputService::class.java) ?: return null
    // Capture the installed panel and its URL together. Keep file checks on the update thread.
    return updateSession.compute(project, "OpenCode draft destination", ActionUpdateThread.EDT) {
        chat.destination()
    }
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
        val project = e.project ?: return false
        val files = files(e)
        if (files.isEmpty()) return false
        val target = e.draftDestination()
        if (target == OpenCodeChatInputService.Unavailable) return false
        val hidden = (target as? OpenCodeChatInputService.Target)?.sandboxShadowedRoots.orEmpty()
        val directory = openCodeProjectDirectory(project)
        return files.all { OpenCodeProjectFile.capture(it, directory, hidden) != null }
    }

    private fun files(e: AnActionEvent): List<File> {
        // The popup belongs to this editor. Project View and tab menus have their own selections.
        if (e.place == ActionPlaces.EDITOR_POPUP) {
            val editor = e.getData(CommonDataKeys.EDITOR) ?: return emptyList()
            val file = e.openCodeEditorFile(editor) ?: return emptyList()
            if (editor.selectionModel.hasSelection(true)) return emptyList()
            return listOf(File(file.path))
        }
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
                e.draftDestination() != OpenCodeChatInputService.Unavailable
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
        if (file.isOpenCodeDiagnosticFile(text)) return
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
                    openCodeProjectDirectory(project),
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
        val project = e.project ?: return false
        if (!TrustedProjects.isProjectTrusted(project)) return false
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return false
        val text = editor.boundedSelection(OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS) ?: return false
        val file = e.openCodeEditorFile(editor) ?: return false
        if (file.isOpenCodeDiagnosticFile(text)) return false
        val prompts = project.getServiceIfCreated(OpenCodeDirectPromptService::class.java)
        val hidden =
            e.updateSession.compute(
                project,
                "OpenCode selection destination",
                ActionUpdateThread.EDT,
            ) {
                prompts?.captureTarget()?.connection?.sandboxShadowedRoots.orEmpty()
            }
        return OpenCodeProjectFile.capture(
            File(file.path),
            openCodeProjectDirectory(project),
            hidden,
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

internal fun activateOpenCodePanel(project: Project) {
    if (!OpenCodeChatInputService.getInstance(project).activatePanel()) {
        ToolWindowManager.getInstance(project)
            .getToolWindow(OPEN_CODE_TOOL_WINDOW_ID)
            ?.activate(null, true)
    }
}
