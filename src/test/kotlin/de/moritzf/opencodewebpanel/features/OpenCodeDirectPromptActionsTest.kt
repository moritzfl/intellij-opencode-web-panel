package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.SelectionModel
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.lang.reflect.Proxy

class OpenCodeDirectPromptActionsTest : BasePlatformTestCase() {
    fun testOversizedCodeSelectionIsRejectedBeforeReadingText() {
        assertOversizedSelectionNotRead(
            OpenCodeExplainSelectionAction(),
            OPEN_CODE_EXPLAIN_SELECTION_MAX_CHARS,
        )
    }

    fun testOversizedStackTraceIsRejectedBeforeReadingText() {
        assertOversizedSelectionNotRead(
            OpenCodeExplainStackTraceAction(),
            OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS,
        )
    }

    private fun assertOversizedSelectionNotRead(action: AnAction, maxChars: Int) {
        val selection =
            proxy(SelectionModel::class.java) { method ->
                when (method) {
                    "hasSelection" -> true
                    "getSelectionStart" -> 0
                    "getSelectionEnd" -> maxChars + 1
                    "getSelectedText" -> throw AssertionError("Oversized selectedText was read")
                    else -> null
                }
            }
        val editor =
            proxy(Editor::class.java) { method ->
                if (method == "getSelectionModel") selection else null
            }
        val context =
            SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.EDITOR, editor)
                .build()
        val event =
            AnActionEvent.createEvent(
                action,
                context,
                null,
                ActionPlaces.EDITOR_POPUP,
                ActionUiKind.NONE,
                null,
            )

        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        TrustedProjects.setProjectTrusted(project, true)
        action.actionPerformed(event)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(type: Class<T>, handler: (String) -> Any?): T {
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(type),
        ) { _, method, _ ->
            when (method.name) {
                "toString" -> "Fake${type.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                else -> handler(method.name) ?: defaultValue(method.returnType)
            }
        } as T
    }

    private fun defaultValue(type: Class<*>): Any? =
        when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> '\u0000'
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }
}
