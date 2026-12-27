package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState

/** Explains an explicitly selected JVM stack trace in the verified displayed conversation. */
internal class OpenCodeExplainStackTraceAction : DumbAwareAction() {
    private val kind = OpenCodeDirectPromptKind.EXPLAIN_STACK_TRACE

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        fun notify(message: String) = notifyOpenCodeDirectPrompt(project, kind, message)
        if (!TrustedProjects.isProjectTrusted(project)) {
            notify("${kind.actionName} requires a trusted IDE project. Nothing was sent.")
            return
        }
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val selection = editor.selectionModel
        val selectionLength = selection.selectionEnd - selection.selectionStart
        if (selectionLength > OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS) {
            notify(OpenCodeExplainStackTraceContextError.SELECTION_TOO_LARGE.message())
            return
        }
        if (selectionLength <= 0) {
            notify(OpenCodeExplainStackTraceContextError.EMPTY_SELECTION.message())
            return
        }
        val selectedText = selection.selectedText
        val roots = buildList {
            project.basePath?.let(::add)
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath)
                ?.let(::add)
            runCatching { System.getProperty("user.home") }.getOrNull()?.let(::add)
        }
        val service = OpenCodeDirectPromptService.getInstance(project)
        val target = service.captureTarget()
        if (target == null) {
            activateOpenCodePanel(project)
            notify(
                "The conversation target is unavailable or changed. Open the current project conversation and try again. No prompt was sent.",
            )
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val result =
                buildOpenCodeExplainStackTraceContext(
                    selectedText,
                    resolveOpenCodeStackTraceRedactions(roots),
                )
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                when (result) {
                    is OpenCodeExplainStackTraceContextResult.Ready -> {
                        val accepted =
                            service.send(
                                OpenCodeDirectPromptRequest(result.context.prompt, kind, target),
                            )
                        activateOpenCodePanel(project)
                        if (!accepted) {
                            notify(
                                "The conversation target is unavailable or changed. Open the current project conversation and try again. No prompt was sent.",
                            )
                        }
                    }
                    is OpenCodeExplainStackTraceContextResult.Failed ->
                        notify(result.error.message())
                }
            }
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            e.project != null &&
                e.getData(CommonDataKeys.EDITOR)?.let {
                    hasSelectionForDirectPrompt(
                        it,
                        OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS,
                    )
                } == true
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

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
                "The selected stack trace has an unsupported format. Nothing was sent."
            OpenCodeExplainStackTraceContextError.PROMPT_TOO_LARGE ->
                "The normalized stack trace exceeds the prompt limit. Select fewer frames; nothing was sent."
        }
}
