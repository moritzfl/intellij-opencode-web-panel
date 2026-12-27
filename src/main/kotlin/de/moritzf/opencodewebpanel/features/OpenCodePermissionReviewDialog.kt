package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonPrimitive
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JComponent

/** Separate the literal request from the proposed project rule, even when both look alike. */
internal class OpenCodePermissionReviewDialog(
    project: Project,
    private val review: OpenCodePermissionReview,
) : DialogWrapper(project, true) {
    private val requested =
        details(
            "Requested access",
            8,
            buildString {
                appendLine("Action: ${quoted(review.scope.action)}")
                for (resource in review.scope.resources) appendLine("Resource: ${quoted(resource)}")
                appendLine()
                appendLine("Directory: ${quoted(review.directory)}")
                val session = review.session
                if (session.title.isNotBlank())
                    appendLine("Conversation: ${quoted(session.title.take(512))}")
                append("Session ID: ${session.id}")
            },
        )
    private val save = JBCheckBox("Always allow matching requests in this OpenCode project")
    private val deny =
        object : DialogWrapperAction("Deny") {
            override fun doAction(e: ActionEvent?) = close(NEXT_USER_EXIT_CODE)
        }

    init {
        title = "Review OpenCode Permission"
        setOKButtonText("Allow Once")
        init()
        setModal(true)
        save.addItemListener {
            setOKButtonText(if (save.isSelected) "Always Allow" else "Allow Once")
        }
    }

    fun decision(): OpenCodePermissionResponse? =
        when (exitCode) {
            OK_EXIT_CODE ->
                if (review.canSave && save.isSelected) OpenCodePermissionResponse.ALWAYS
                else OpenCodePermissionResponse.ONCE
            NEXT_USER_EXIT_CODE -> OpenCodePermissionResponse.REJECT
            else -> null
        }

    override fun createActions(): Array<Action> = arrayOf(okAction, deny, cancelAction)

    override fun getPreferredFocusedComponent(): JComponent = requested

    override fun createCenterPanel() = panel {
        row { label("Requested access:").component.labelFor = requested }
        row { cell(JBScrollPane(requested)).align(Align.FILL).resizableColumn() }.resizableRow()
        if (review.canSave) {
            val rule =
                details(
                    "Proposed project rule",
                    3,
                    buildString {
                        appendLine("Action: ${quoted(review.scope.action)}")
                        for (pattern in review.scope.save) appendLine("Pattern: ${quoted(pattern)}")
                        append("Project ID: ${quoted(checkNotNull(review.session.projectID))}")
                    },
                )
            row { label("Proposed project rule:").component.labelFor = rule }
            row { cell(JBScrollPane(rule)).align(Align.FILL).resizableColumn() }.resizableRow()
            row {
                cell(save)
                    .comment(
                        "OpenCode saves this rule for all conversations in the project and may approve other matching requests immediately. The pattern * matches every resource.",
                        MAX_LINE_LENGTH_WORD_WRAP,
                    )
            }
        }
        row {
            comment(
                "Allow Once approves only this request. Deny can reject all pending permission requests in this conversation. Cancel leaves the request pending.",
                MAX_LINE_LENGTH_WORD_WRAP,
            )
        }
    }

    private fun details(name: String, rows: Int, content: String) =
        JBTextArea(rows, 48).apply {
            accessibleContext.accessibleName = name
            isEditable = false
            border = JBUI.Borders.empty(4)
            lineWrap = true
            wrapStyleWord = true
            setFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null)
            setFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null)
            text = content
            caretPosition = 0
        }

    // Keep quotes, line breaks and direction overrides in server text distinguishable from labels.
    private fun quoted(value: String) = buildString {
        for (c in JsonPrimitive(value).toString()) {
            if (
                c.isISOControl() ||
                    c.category == CharCategory.FORMAT ||
                    c.category == CharCategory.LINE_SEPARATOR ||
                    c.category == CharCategory.PARAGRAPH_SEPARATOR
            )
                append("\\u" + c.code.toString(16).padStart(4, '0'))
            else append(c)
        }
    }
}
