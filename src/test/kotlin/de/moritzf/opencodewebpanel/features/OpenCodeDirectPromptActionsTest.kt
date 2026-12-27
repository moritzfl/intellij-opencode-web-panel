package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.SelectionModel
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.server.OpenCodeCommandTestServer
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.lang.reflect.Proxy
import java.nio.file.Files

class OpenCodeDirectPromptActionsTest : BasePlatformTestCase() {
    private val trace = "java.lang.IllegalStateException: failed\n    at app.Main.run(Main.kt:10)"
    private val stack = OpenCodeExplainStackTraceAction()
    private val explain = OpenCodeExplainSelectionAction()
    private val addSelection = OpenCodeAddSelectionToChatAction()
    private val addFile = OpenCodeAddFileToChatAction()

    fun testEditorActionsFollowTheSelectedFileAndContent() {
        withProjectFiles {
            for ((name, text) in
                listOf(
                    "README.md" to "Usage instructions",
                    "examples.markdown" to trace,
                    "Main.kt" to "fun main() = Unit",
                    "example.java" to trace,
                )) {
                withEditor(it(name, text)) { editor ->
                    assertFalse(name, shown(stack, editor))
                    assertTrue(name, shown(explain, editor))
                    assertTrue(name, shown(addSelection, editor))
                    assertFalse(name, shown(addFile, editor))
                    editor.selectionModel.removeSelection()
                    assertFalse(name, shown(explain, editor))
                    assertFalse(name, shown(addSelection, editor))
                    assertTrue(name, shown(addFile, editor))
                }
            }
            for (name in listOf("server.LOG", "failure.txt", "jvm.stacktrace")) {
                withEditor(it(name, trace)) { editor ->
                    assertTrue(name, shown(stack, editor))
                    assertFalse(name, shown(explain, editor))
                }
            }
            withEditor(it("messages.log", "Request completed successfully")) { editor ->
                assertFalse(shown(stack, editor))
                assertFalse(shown(explain, editor))
            }
        }
    }

    fun testMissingMismatchedAndBlankContextsStayHidden() {
        withProjectFiles { file ->
            val real = file("Main.kt", "fun main() = Unit")
            val other = file("Other.kt", "fun other() = Unit")
            withEditor(real) { editor ->
                for (action in listOf(explain, stack, addSelection)) {
                    assertFalse(shown(action, editor, other))
                }
                OpenCodeProjectSettingsState.getInstance(project).openCodeProjectDirectory =
                    real.parent.path + "/elsewhere"
                assertFalse(shown(explain, editor))
            }
            withEditor(file("blank.kt", "  \n  ")) { editor ->
                for (action in listOf(explain, stack, addSelection)) assertFalse(
                    shown(action, editor),
                )
            }
            withEditor(real, EditorKind.DIFF) { editor ->
                for (action in listOf(explain, stack, addSelection)) assertFalse(
                    shown(action, editor),
                )
            }
        }
    }

    fun testCommandMenusRequireApprovalMatchingContextAndVersionTwoConversation() {
        withProjectFiles { file ->
            val markdown = file("README.md", "Example\nwith two lines")
            val kotlin = file("Main.kt", "fun main() = Unit")
            val root = markdown.parent.toNioPath()
            val directory = root.toString()
            val commands = Files.createDirectories(root.resolve(".opencode/commands"))
            val source = Files.writeString(commands.resolve("review.md"), "Review $1")
            val metadata = commands.resolve("review.ocwp.json")
            Files.writeString(metadata, """{"contexts":["editor-markdown"]}""")
            val store = OpenCodeCustomCommandApprovalStore.getInstance()
            val approval =
                OpenCodeCustomCommandSource.read(directory, "review")!!.approval(directory)!!
            val group = OpenCodeContextCustomCommandActionGroup()
            val tools = OpenCodeRunCustomCommandAction()
            val service = OpenCodeDirectPromptService.getInstance(project)
            val server = OpenCodeCommandTestServer(root)
            Disposer.register(testRootDisposable) { server.close() }
            val runtime = server.runtime(project)
            project.replaceService(OpenCodeProjectRuntime::class.java, runtime, testRootDisposable)
            val connection = server.connection
            assertNotNull(runtime.commands.refresh(server.sources()))
            val discoveryRequests = server.requests.toList()
            val target = OpenCodePromptTargetSnapshot(1, "native", connection, "ses_menu", 1)
            var displayed: OpenCodePromptTargetSnapshot? = target
            service.setTargetProvider { displayed }
            try {
                withEditor(markdown) { editor ->
                    assertFalse(shown(group, editor))
                    assertFalse(shown(tools, editor))
                    store.approve(approval)
                    assertTrue(shown(group, editor))
                    assertFalse(shown(tools, editor))
                    assertFalse(shown(group, editor, kotlin))
                    val child = group.getChildren(event(group, editor, markdown)).single()
                    assertTrue(shown(child, editor))
                    displayed = target.copy(sessionID = "ses_other")
                    assertFalse(shown(child, editor))
                    displayed = target
                    editor.selectionModel.removeSelection()
                    assertTrue(shown(group, editor))
                    val vcsEvent = event(group, editor, markdown, "Vcs.Log.ContextMenu")
                    group.update(vcsEvent)
                    assertFalse(vcsEvent.presentation.isVisible)
                    assertTrue(vcsEvent.presentation.isHideGroupIfEmpty)
                }
                withEditor(kotlin) { assertFalse(shown(group, it)) }
                withEditor(markdown, EditorKind.DIFF) { assertFalse(shown(group, it)) }
                withEditor(
                    file("large.md", "x".repeat(OpenCodeSessionCommand.MAX_ARGUMENT_CHARS + 1)),
                ) {
                    assertFalse(shown(group, it))
                }
                withEditor(file("blank.md", "   ")) { assertFalse(shown(group, it)) }
                Files.delete(metadata)
                withEditor(markdown) { editor ->
                    assertTrue(shown(tools, editor))
                    assertTrue(shown(group, editor))
                    for (invalid in
                        listOf(
                            null,
                            target.copy(
                                connection =
                                    connection.copy(wireProtocol = OpenCodeWireProtocol.V1_18),
                            ),
                            target.copy(connection = connection.copy(locationDirectory = null)),
                            target.copy(
                                connection =
                                    connection.copy(locationDirectory = commands.toString()),
                            ),
                            target.copy(connection = connection.copy(projectID = "global")),
                        )) {
                        displayed = invalid
                        assertFalse(shown(tools, editor))
                        assertFalse(shown(group, editor))
                    }
                    displayed = target
                    Files.writeString(metadata, """{"hidden":true}""")
                    assertFalse(shown(tools, editor))
                    assertFalse(shown(group, editor))
                    assertEquals(
                        "Menu updates must never wait for the CLI",
                        discoveryRequests,
                        server.requests.toList(),
                    )
                    Files.delete(metadata)
                    Files.writeString(source, "New revision")
                    assertFalse(shown(tools, editor))
                    assertFalse(shown(group, editor))
                }
            } finally {
                service.setTargetProvider(null)
                store.revoke(approval.locationKey, approval.name)
            }
        }
    }

    fun testOnlyRealJvmTracesEnableAnalysisInConsoles() {
        TrustedProjects.setProjectTrusted(project, true)
        val factory = EditorFactory.getInstance()
        for (text in
            listOf(
                trace,
                "at app.Main.run(Main.kt:10)",
                "Build failed",
                "at point (A)",
                "at a.b(src.js:22:3)",
                "java.lang.IllegalStateException: header only",
            )) {
            val editor =
                factory.createViewer(factory.createDocument(text), project, EditorKind.CONSOLE)
            try {
                editor.selectionModel.setSelection(0, text.length)
                assertEquals(text, text.contains("Main.kt:10"), shown(stack, editor))
                assertFalse(shown(explain, editor))
                assertFalse(shown(addSelection, editor))
                editor.selectionModel.removeSelection()
                editor.caretModel.moveToOffset(0)
                assertEquals(text, text == trace, shown(stack, editor))
                editor.caretModel.moveToOffset(editor.document.textLength)
                assertFalse(shown(stack, editor))
            } finally {
                factory.releaseEditor(editor)
            }
        }
    }

    private fun withProjectFiles(test: ((String, String) -> VirtualFile) -> Unit) {
        TrustedProjects.setProjectTrusted(project, true)
        val root = Files.createTempDirectory("ocwp-editor").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
        Disposer.register(testRootDisposable) { root.toFile().deleteRecursively() }
        val settings = OpenCodeProjectSettingsState.getInstance(project)
        val mode = settings.projectDirectoryMode
        val directory = settings.openCodeProjectDirectory
        val app = OpenCodeSettingsState.getInstance()
        val drop = app.enableChatFileDrop
        try {
            app.enableChatFileDrop = true
            settings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
            settings.openCodeProjectDirectory = root.toString()
            test { name, text ->
                val path = Files.writeString(root.resolve(name), text)
                checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            }
        } finally {
            settings.projectDirectoryMode = mode
            settings.openCodeProjectDirectory = directory
            app.enableChatFileDrop = drop
        }
    }

    private fun withEditor(
        file: VirtualFile,
        kind: EditorKind = EditorKind.MAIN_EDITOR,
        test: (Editor) -> Unit,
    ) {
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))
        val factory = EditorFactory.getInstance()
        val editor = factory.createEditor(document, project, kind)
        try {
            editor.selectionModel.setSelection(0, document.textLength)
            test(editor)
        } finally {
            factory.releaseEditor(editor)
        }
    }

    private fun shown(
        action: AnAction,
        editor: Editor,
        file: VirtualFile? = FileDocumentManager.getInstance().getFile(editor.document),
    ): Boolean {
        val event = event(action, editor, file)
        action.update(event)
        assertEquals(event.presentation.isVisible, event.presentation.isEnabled)
        return event.presentation.isVisible
    }

    private fun event(
        action: AnAction,
        editor: Editor,
        file: VirtualFile?,
        place: String = ActionPlaces.EDITOR_POPUP,
    ): AnActionEvent {
        val context =
            SimpleDataContext.builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.EDITOR, editor)
                .add(CommonDataKeys.VIRTUAL_FILE, file)
                .build()
        return AnActionEvent.createEvent(
            action,
            context,
            null,
            place,
            ActionUiKind.NONE,
            null,
        )
    }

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
        assertFalse(event.presentation.isVisible)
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
