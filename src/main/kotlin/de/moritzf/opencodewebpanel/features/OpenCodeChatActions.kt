package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import java.io.File

/**
 * Must match the `toolWindow id` declared in plugin.xml. Other OpenCode plugins register the id
 * `OpenCode`, and the IDE rejects a second tool window with the same id, so ours stays unique.
 */
internal const val OPEN_CODE_TOOL_WINDOW_ID = "OpenCodeWebPanel"

/** Stripe title until the panel names its runtime; the id is not shown to users. */
internal const val OPEN_CODE_TOOL_WINDOW_TITLE = "OpenCode"

/**
 * Adds the selected project files to the OpenCode chat as `@path` references, using the same
 * text-drop mechanism as drag-and-drop and paste.
 */
internal class OpenCodeAddFileToChatAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val texts = fileReferenceTexts(e, project)
        if (texts.isEmpty()) return
        sendToOpenCodeChat(project, texts)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        // Only yield to the add-selection action inside the editor popup itself; other menus
        // (project view, editor tabs) should offer the file action even while text is selected.
        val yieldsToSelectionAction =
            e.place == ActionPlaces.EDITOR_POPUP &&
                e.getData(CommonDataKeys.EDITOR)?.selectionModel?.hasSelection() == true
        e.presentation.isEnabledAndVisible =
            project != null &&
                !yieldsToSelectionAction &&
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
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val texts = selectionTexts(project, editor, file)
        if (texts.isEmpty()) return
        sendToOpenCodeChat(project, texts)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            e.project != null &&
                OpenCodeSettingsState.getInstance().enableChatFileDrop &&
                e.getData(CommonDataKeys.EDITOR)?.selectionModel?.hasSelection() == true
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun selectionTexts(project: Project, editor: Editor, file: VirtualFile?): List<String> {
        val selection = editor.selectionModel
        val selectedText = selection.selectedText?.takeIf { it.isNotBlank() } ?: return emptyList()
        val document = editor.document
        val startLine = document.getLineNumber(selection.selectionStart) + 1
        val endLine =
            document.getLineNumber(
                (selection.selectionEnd - 1).coerceAtLeast(selection.selectionStart),
            ) + 1
        val projectDirectory = openCodeProjectDirectory(project)
        val localFile = file?.takeIf { it.isInLocalFileSystem }?.let { File(it.path) }
        val reference = localFile?.let {
            OpenCodeServerProtocol.localFileDropText(it, projectDirectory)
        }
        val displayedPath = reference?.removePrefix("file:") ?: file?.name ?: "selection"
        val fenceLanguage = file?.extension.orEmpty()
        val snippet = buildString {
            if (reference != null) {
                append(reference)
                append('\n')
            }
            append(displayedPath)
            append(" lines ")
            append(startLine)
            if (endLine != startLine) {
                append('-')
                append(endLine)
            }
            append(":\n```")
            append(fenceLanguage)
            append('\n')
            append(selectedText)
            append("\n```")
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
        if (!TrustedProjects.isProjectTrusted(project)) {
            notifyOpenCodeDirectPrompt(
                project,
                OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                "Explain Selection requires a trusted IDE project. Nothing was sent.",
            )
            return
        }
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val selection = editor.selectionModel
        val selectionLength = selection.selectionEnd - selection.selectionStart
        if (selectionLength > OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS) {
            notifyOpenCodeDirectPrompt(
                project,
                OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                OpenCodeExplainSelectionContextError.SELECTION_TOO_LARGE.message(),
            )
            return
        }
        if (selectionLength <= 0) {
            notifyOpenCodeDirectPrompt(
                project,
                OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                OpenCodeExplainSelectionContextError.EMPTY_SELECTION.message(),
            )
            return
        }
        val document = editor.document
        val startLine = document.getLineNumber(selection.selectionStart) + 1
        val endLine =
            document.getLineNumber(
                (selection.selectionEnd - 1).coerceAtLeast(selection.selectionStart),
            ) + 1
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val projectDirectory = openCodeProjectDirectory(project)
        val reference =
            file
                ?.takeIf { it.isInLocalFileSystem }
                ?.let { File(it.path) }
                ?.let { OpenCodeServerProtocol.localFileDropText(it, projectDirectory) }
        when (
            val result =
                buildOpenCodeExplainSelectionContext(
                    selection.selectedText,
                    reference,
                    startLine,
                    endLine,
                    file?.extension,
                )
        ) {
            is OpenCodeExplainSelectionContextResult.Ready -> {
                val service = OpenCodeDirectPromptService.getInstance(project)
                val target = service.captureTarget()
                val accepted =
                    target != null &&
                        service.send(
                            OpenCodeDirectPromptRequest(
                                result.context.prompt,
                                OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                                target,
                            ),
                        )
                activateOpenCodePanel(project)
                if (!accepted) {
                    notifyOpenCodeDirectPrompt(
                        project,
                        OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                        "The conversation target is unavailable or changed. Open the current project conversation and try again. No prompt was sent.",
                    )
                }
            }
            is OpenCodeExplainSelectionContextResult.Failed ->
                notifyOpenCodeDirectPrompt(
                    project,
                    OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                    result.error.message(),
                )
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            e.project != null &&
                e.getData(CommonDataKeys.EDITOR)?.let {
                    hasSelectionForDirectPrompt(
                        it,
                        OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS,
                    )
                } == true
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

/** Oversized selections stay actionable for feedback, but their text is never read here. */
internal fun hasSelectionForDirectPrompt(editor: Editor, maxChars: Int): Boolean {
    val selection = editor.selectionModel
    val length = selection.selectionEnd - selection.selectionStart
    return selection.hasSelection() &&
        length > 0 &&
        (length > maxChars || selection.selectedText?.isNotBlank() == true)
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
