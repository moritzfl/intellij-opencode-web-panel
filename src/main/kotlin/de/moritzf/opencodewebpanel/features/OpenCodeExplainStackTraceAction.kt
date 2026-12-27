package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.fileTypes.FileTypeRegistry
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry

/** Documentation and scripts can contain complete JVM traces, even in a file named *.out. */
internal fun VirtualFile.isOpenCodeDiagnosticFile(document: Document, text: String): Boolean {
    if (isOpenCodeReadme(nameSequence) || document.charsSequence.startsWith("#!")) return false
    return when (extension?.lowercase()) {
        "log",
        "out",
        "err",
        "trace",
        "stacktrace",
        "dump" -> true
        "txt",
        null ->
            when (FileTypeRegistry.getInstance().getFileTypeByFileName(nameSequence)) {
                PlainTextFileType.INSTANCE,
                UnknownFileType.INSTANCE -> text.lineSequence().any(::isOpenCodeStackFrame)
                else -> false
            }
        else -> false
    }
}

internal class OpenCodeExplainStackTraceAction : DumbAwareAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val text = traceContext(e) ?: return
        explainOpenCodeStackTrace(project, text)
    }

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabledAndVisible =
            project != null &&
                traceContext(e)?.let {
                    buildOpenCodeExplainStackTraceContext(it) is OpenCodeExplanation.Ready
                } == true &&
                e.promptMenuTarget()?.workingDirectory(project) != null
    }

    private fun traceContext(e: AnActionEvent): String? {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        if (editor.isDisposed || editor.project != e.project) return null
        // The console popup and Find Action are keyboard alternatives to the painted link.
        // Never fall back to the caret when a selection is invalid or too large.
        if (editor.editorKind == EditorKind.CONSOLE && !editor.selectionModel.hasSelection()) {
            if (editor.caretModel.caretCount != 1) return null
            val document = editor.document
            if (document.lineCount < 2) return null
            val line = document.getLineNumber(editor.caretModel.offset)
            return document.openCodeTraceAt(document.getLineEndOffset(line))
        }
        val text = editor.boundedSelection(OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS) ?: return null
        if (
            editor.editorKind != EditorKind.CONSOLE &&
                e.openCodeEditorFile(editor)?.isOpenCodeDiagnosticFile(editor.document, text) !=
                    true
        )
            return null
        return text
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}

internal fun explainOpenCodeStackTrace(project: Project, text: String) {
    explainWithOpenCode(project, OpenCodeDirectPromptKind.EXPLAIN_STACK_TRACE, { it.message() }) {
        val roots = buildList {
            project.basePath?.let(::add)
            val selected = project.openCodeWorkspaceDirectory()
            selected?.let(::add)
            OpenCodeServerBackendRegistry.getInstance()
                .pinnedDirectory(project, selected)
                ?.let(::add)
            runCatching { System.getProperty("user.home") }.getOrNull()?.let(::add)
        }
        buildOpenCodeExplainStackTraceContext(text, resolveOpenCodeStackTraceRedactions(roots))
    }
}

private fun OpenCodeExplainStackTraceContextError.message(): String =
    when (this) {
        OpenCodeExplainStackTraceContextError.EMPTY_SELECTION ->
            "Select a JVM stack trace to explain. Nothing was sent."
        OpenCodeExplainStackTraceContextError.SELECTION_TOO_LARGE ->
            "The stack trace exceeds $OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS characters. Select a smaller region; nothing was sent."
        OpenCodeExplainStackTraceContextError.LINE_TOO_LONG ->
            "A stack trace line exceeds 4,000 characters. Select a smaller region; nothing was sent."
        OpenCodeExplainStackTraceContextError.NO_STACK_FRAMES ->
            "No JVM stack frames were found in the selection. Nothing was sent."
        OpenCodeExplainStackTraceContextError.TOO_MANY_FRAMES ->
            "The stack trace exceeds 80 frames. Select the relevant frames; nothing was sent."
        OpenCodeExplainStackTraceContextError.INVALID_STACK_TRACE ->
            "The stack trace has an unsupported format. Nothing was sent."
        OpenCodeExplainStackTraceContextError.PROMPT_TOO_LARGE ->
            "The normalized stack trace exceeds the prompt limit. Select fewer frames; nothing was sent."
    }
