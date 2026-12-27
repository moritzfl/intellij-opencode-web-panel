package de.moritzf.opencodewebpanel.features

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.SelectionModel
import com.intellij.openapi.editor.VisualPosition
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.ui.UiInterceptors
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeUiSetting
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.server.OpenCodeCommandTestServer
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import java.awt.EventQueue
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class OpenCodeDirectPromptActionsTest : BasePlatformTestCase() {
    private val trace = "java.lang.IllegalStateException: failed\n    at app.Main.run(Main.kt:10)"
    private val stack = OpenCodeExplainStackTraceAction()
    private val explain = OpenCodeExplainSelectionAction()
    private val addSelection = OpenCodeAddSelectionToChatAction()
    private val addFile = OpenCodeAddFileToChatAction()
    private val draftTarget =
        OpenCodeChatInputService.Target(
            1,
            1,
            OpenCodeServerProtocol.NavigationRoute("ses_current", null),
            1,
        )

    fun testEditorActionsFollowTheSelectedFileAndContent() {
        withProjectFiles {
            connectedConversation()
            for ((name, text) in
                listOf(
                    "README.md" to trace,
                    "README.de.log" to trace,
                    "README-example.txt" to trace,
                    "README_en.txt" to trace,
                    "readme.txt" to trace,
                    "README.en.txt" to trace,
                    "README" to trace,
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
            for (name in listOf("server.LOG", "failure.txt", "jvm.stacktrace", "failure")) {
                withEditor(it(name, trace)) { editor ->
                    assertTrue(name, shown(stack, editor))
                    assertFalse(name, shown(explain, editor))
                }
            }
            withEditor(it("messages.log", "Request completed successfully")) { editor ->
                assertFalse(shown(stack, editor))
                assertFalse(shown(explain, editor))
            }
            val script = "#!/bin/sh\ncat <<'EOF'\n$trace\nEOF\n"
            for (name in listOf("print-example", "print-example.out", "print-example.txt")) {
                withEditor(it(name, script)) { editor ->
                    val start = script.indexOf(trace)
                    editor.selectionModel.setSelection(start, start + trace.length)
                    assertFalse(name, shown(stack, editor))
                    assertTrue(name, shown(explain, editor))
                }
            }
        }
    }

    fun testRegisteredPopupsOfferOneApplicableExplanationAndOneDraftAction() {
        withProjectFiles { file ->
            val readme = file("README.md", "```text\n$trace\n```")
            val log = file("failure.log", trace)
            fun popup(editor: Editor) = editor.openCodePopupActions().keys
            withFileEditor(readme) { editor ->
                val start = editor.document.text.indexOf(trace)
                editor.selectionModel.setSelection(start, start + trace.length)
                assertEquals(setOf("AddSelectionToChat"), popup(editor))
                connectedConversation()
                assertEquals(setOf("AddSelectionToChat", "ExplainSelection"), popup(editor))
                editor.selectionModel.removeSelection()
                assertEquals(setOf("AddFileToChat"), popup(editor))
            }
            withFileEditor(log) { editor ->
                assertEquals(setOf("AddSelectionToChat", "ExplainStackTrace"), popup(editor))
            }
            val webLog =
                file("web.log", "TypeError: bad input\n    at demo.Widget.run(bundle.js:22)")
            withFileEditor(webLog) { editor ->
                assertEquals(setOf("AddSelectionToChat"), popup(editor))
            }
            withEditor(log, EditorKind.DIFF) { editor -> assertEmpty(popup(editor)) }
            val console = ConsoleViewImpl(project, true)
            Disposer.register(testRootDisposable, console)
            console.component
            console.print(trace, ConsoleViewContentType.ERROR_OUTPUT)
            console.flushDeferredText()
            val editor = checkNotNull(console.editor)
            editor.caretModel.moveToOffset(0)
            assertEquals(setOf("ExplainStackTrace"), popup(editor))
            editor.selectionModel.setSelection(0, 4)
            assertEmpty(popup(editor))
        }
    }

    fun testExplanationsNeedAProjectConversationButDraftsCanStartThePanel() {
        withProjectFiles { file ->
            val source = file("Main.kt", "fun main() = Unit")
            val log = file("failure.log", trace)
            fun checkActions(explainable: Boolean, draft: Boolean = true) {
                withEditor(source) { editor ->
                    assertEquals(explainable, shown(explain, editor))
                    assertEquals(draft, shown(addSelection, editor))
                    editor.selectionModel.removeSelection()
                    assertEquals(draft, shown(addFile, editor))
                }
                withEditor(log) { editor ->
                    assertEquals(explainable, shown(stack, editor))
                    assertFalse(shown(explain, editor))
                }
            }
            checkActions(false)
            val target = connectedConversation()
            checkActions(true)
            val service = OpenCodeDirectPromptService.getInstance(project)
            for (connection in
                listOf(
                    target.connection.copy(wireProtocol = OpenCodeWireProtocol.UNKNOWN),
                    target.connection.copy(projectID = "global"),
                    target.connection.copy(locationDirectory = null),
                    target.connection.copy(locationDirectory = source.parent.path + "/elsewhere"),
                )) {
                service.setTargetProvider { target.copy(connection = connection) }
                checkActions(false)
            }
            service.setTargetProvider { null }
            checkActions(false)
            service.setTargetProvider { target }
            val spec = SbxLaunchSpec.projectSpecPath(source.parent.path)
            Files.createDirectories(spec.parent)
            Files.writeString(spec, "invalid")
            checkActions(false, draft = false)
            Files.delete(spec)
            checkActions(true)
        }
    }

    fun testMissingMismatchedAndBlankContextsStayHidden() {
        withProjectFiles { file ->
            connectedConversation()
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
            for (kind in listOf(EditorKind.DIFF, EditorKind.PREVIEW)) {
                withEditor(real, kind) { editor ->
                    for (action in listOf(explain, stack, addSelection)) assertFalse(
                        shown(action, editor),
                    )
                    editor.selectionModel.removeSelection()
                    assertFalse(shown(addFile, editor))
                }
            }
        }
    }

    fun testMultipleSelectionsNeverSendJustOneRangeOrFallBackToTheFile() {
        withProjectFiles { file ->
            connectedConversation()
            withEditor(file("Sample.kt", "first\nsecond")) { editor ->
                editor.selectionModel.setSelection(0, 5)
                val other = checkNotNull(editor.caretModel.addCaret(VisualPosition(1, 0), true))
                other.setSelection(6, 12)
                for (action in listOf(explain, stack, addSelection, addFile)) {
                    assertFalse(action.javaClass.simpleName, shown(action, editor))
                }
                other.removeSelection()
                assertTrue(editor.selectionModel.hasSelection(true))
                assertFalse(editor.selectionModel.hasSelection())
                assertFalse(shown(addFile, editor))
            }
        }
    }

    fun testFindActionAndShortcutsUseTheFocusedEditorWhileFileMenusKeepTheirOwnTargets() {
        withProjectFiles { file ->
            val main = file("Main.kt", "fun main() = Unit")
            val other = file("Other.kt", "fun example() = Unit")
            val editorPlaces =
                listOf(
                    ActionPlaces.EDITOR_POPUP,
                    ActionPlaces.ACTION_SEARCH,
                    ActionPlaces.KEYBOARD_SHORTCUT,
                )
            fun offered(editor: Editor, file: VirtualFile, place: String): Boolean {
                val e = event(addFile, editor, file, place)
                addFile.update(e)
                return e.presentation.isEnabledAndVisible
            }
            withEditor(main) { editor ->
                for (place in editorPlaces) {
                    assertFalse(place, offered(editor, main, place))
                }
                for (place in
                    listOf(ActionPlaces.EDITOR_TAB_POPUP, ActionPlaces.PROJECT_VIEW_POPUP)) {
                    assertTrue(place, offered(editor, other, place))
                }
                editor.selectionModel.removeSelection()
                for (place in editorPlaces) {
                    assertTrue(place, offered(editor, main, place))
                    assertFalse(place, offered(editor, other, place))
                }
            }
            for (kind in listOf(EditorKind.DIFF, EditorKind.PREVIEW, EditorKind.CONSOLE)) {
                withEditor(main, kind) { editor ->
                    editor.selectionModel.removeSelection()
                    for (place in editorPlaces) assertFalse(place, offered(editor, main, place))
                }
            }
        }
    }

    fun testProjectViewRequiresCompleteBoundedFileSelections() {
        withProjectFiles { file ->
            val first = file("First.kt", "one")
            val second = file("Second.kt", "two")
            fun offered(
                files: Array<VirtualFile>,
                place: String = ActionPlaces.PROJECT_VIEW_POPUP,
            ): Boolean {
                val context =
                    SimpleDataContext.builder()
                        .add(CommonDataKeys.PROJECT, project)
                        .add(CommonDataKeys.VIRTUAL_FILE_ARRAY, files)
                        .build()
                val e =
                    AnActionEvent.createEvent(
                        addFile,
                        context,
                        null,
                        place,
                        ActionUiKind.NONE,
                        null,
                    )
                addFile.update(e)
                return e.presentation.isVisible
            }
            assertTrue(offered(arrayOf(first, second)))
            assertTrue(offered(arrayOf(first, second), ActionPlaces.KEYBOARD_SHORTCUT))
            assertTrue(offered(arrayOf(first, second), ActionPlaces.ACTION_SEARCH))
            assertFalse(offered(arrayOf(first), ActionPlaces.EDITOR_POPUP))
            assertFalse(offered(arrayOf(first, second.parent)))
            assertFalse(offered(Array(OpenCodeFileDropHandler.MAX_DROPPED_PAYLOADS + 1) { first }))
        }
    }

    fun testDraftActionsSnapshotTheEditorAndPreserveInvocationOrder() {
        withProjectFiles { file ->
            val first = file("First.kt", "one\ntwo\nthree")
            val other = file("Other.kt", "other")
            val delivered = mutableListOf<String>()
            val chat = OpenCodeChatInputService.getInstance(project)
            chat.setTargetProvider { draftTarget }
            chat.setActivator {}
            chat.setDispatcher {
                delivered += it.batch.text
                chat.acknowledge(it.attemptID, true)
                true
            }
            try {
                withEditor(first) { editor ->
                    editor.selectionModel.setSelection(4, 8)
                    addFile.actionPerformed(
                        event(addFile, editor, first, ActionPlaces.ACTION_SEARCH),
                    )
                    addSelection.actionPerformed(event(addSelection, editor, first))
                    addFile.actionPerformed(
                        event(addFile, editor, other, ActionPlaces.EDITOR_TAB_POPUP),
                    )
                    editor.selectionModel.removeSelection()
                    addFile.actionPerformed(event(addFile, editor, other))
                    addFile.actionPerformed(
                        event(addFile, editor, first, ActionPlaces.KEYBOARD_SHORTCUT),
                    )
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Draft references were not added",
                    { delivered.size >= 3 },
                    5,
                )
                assertEquals(
                    listOf("First.kt lines 2:\n```kt\ntwo\n```", "file:Other.kt", "file:First.kt"),
                    delivered,
                )
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testColdFileSelectionChecksAllGuestMountsBeforeInsertingTheFirstReference() {
        withProjectFiles { file ->
            val first = file("First.kt", "one").toNioPath()
            val second = file("Second.kt", "two").toNioPath()
            val server = OpenCodeCommandTestServer(first.parent)
            Disposer.register(testRootDisposable) { server.close() }
            val chat = OpenCodeChatInputService.getInstance(project)
            chat.setActivator {}
            try {
                chat.prepareDraft(project) {
                    prepareFiles(listOf(first.toFile(), second.toFile()), it)
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for the cold draft",
                    { chat.queuedCount() == 2 },
                    5,
                )
                val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
                chat.setTargetProvider { draftTarget }
                chat.setDispatcher { submitted.add(it) }
                chat.dispatchPending()
                val firstDelivery = submitted.single()
                val draft = checkNotNull(firstDelivery.batch.draft)
                val connection = server.connection
                assertTrue(draft.filesCurrent(firstDelivery.batch.text, connection))
                assertFalse(
                    draft.filesCurrent(
                        firstDelivery.batch.text,
                        connection.copy(sandboxShadowedRoots = listOf(second)),
                    ),
                )
                chat.acknowledge(firstDelivery.attemptID, true)
                val next = submitted.last()
                assertEquals("file:Second.kt", next.batch.text)
                Files.delete(second)
                assertFalse(draft.filesCurrent(next.batch.text, connection))
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testUnmappedFileCanStillContributeAnExplicitSelectionWithoutAnAbsolutePath() {
        withProjectFiles { file ->
            val source = file("Notes.txt", "selected text")
            val other = Files.createDirectory(source.parent.toNioPath().resolve("other"))
            OpenCodeProjectSettingsState.getInstance(project).openCodeProjectDirectory =
                other.toString()
            val chat = OpenCodeChatInputService.getInstance(project)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setTargetProvider { draftTarget }
            chat.setActivator {}
            chat.setDispatcher { submitted.add(it) }
            try {
                withEditor(source) { editor ->
                    assertTrue(shown(addSelection, editor))
                    assertFalse(shown(explain, editor))
                    addSelection.actionPerformed(event(addSelection, editor, source))
                    editor.selectionModel.removeSelection()
                    assertFalse(shown(addFile, editor))
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for a selection",
                    { submitted.isNotEmpty() },
                    5,
                )
                assertEquals(
                    "Notes.txt lines 1:\n```txt\nselected text\n```",
                    submitted.single().batch.text,
                )
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testQueuedDraftDoesNotFollowAConversationWhenDeliveryIsRetried() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val route = OpenCodeServerProtocol.NavigationRoute("ses_first", "/workspace")
            var displayed = OpenCodeChatInputService.Target(1, 1, route, 1)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setTargetProvider { displayed }
            chat.setActivator {}
            chat.setDispatcher {
                submitted += it
                true
            }
            try {
                chat.prepareDraft(project) { listOf("first", "second") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "The first draft was not offered to the panel",
                    { submitted.isNotEmpty() },
                    5,
                )
                assertTrue(chat.handleDraftResult(submitted.single().attemptID, "retry"))
                assertEquals(2, chat.queuedCount())
                displayed =
                    displayed.copy(route = route.copy(sessionID = "ses_other"), revision = 2)
                chat.dispatchPending()
                assertEquals(1, submitted.size)
                assertEquals(0, chat.queuedCount())
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testColdDraftBindsAtFirstDeliveryAndChecksTheDestinationForEachFile() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            val route = OpenCodeServerProtocol.NavigationRoute(null, "/workspace")
            var displayed = OpenCodeChatInputService.Target(1, 1, route, 1)
            var activated = false
            chat.setActivator { activated = true }
            chat.setTargetProvider { null }
            chat.setDispatcher {
                submitted += it
                true
            }
            try {
                chat.prepareDraft(project) {
                    if (EventQueue.isDispatchThread()) error("Draft preparation blocked the EDT")
                    listOf("first", "second")
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Panel was not activated",
                    { activated },
                    5,
                )
                assertEquals(2, chat.queuedCount())
                assertTrue("No destination yet: keep context queued", submitted.isEmpty())
                val listener =
                    ApplicationManager.getApplication()
                        .messageBus
                        .syncPublisher(OpenCodeSettingsListener.TOPIC)
                listener.uiSettingChanged(OpenCodeUiSetting.CHAT_FILE_DROP, false)
                listener.uiSettingChanged(OpenCodeUiSetting.CHAT_FILE_DROP, true)
                assertEquals(0, chat.queuedCount())
                chat.prepareDraft(project) { listOf("first", "second") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "New context was not queued",
                    { chat.queuedCount() == 2 },
                    5,
                )
                chat.setTargetProvider { displayed }
                chat.dispatchPending()
                assertEquals("first", submitted.single().batch.text)
                assertTrue(chat.acknowledge(submitted.single().attemptID, accepted = false))
                chat.dispatchPending()
                assertEquals(2, submitted.size)
                assertSame(submitted.first().batch, submitted.last().batch)
                displayed = displayed.copy(revision = 2)
                assertTrue(chat.acknowledge(submitted.last().attemptID, accepted = true))
                assertEquals(2, submitted.size)
                assertEquals(0, chat.queuedCount())
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testHomeCanOpenOnlyAnUnsentDraftInTheSameDocument() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val home = draftTarget.copy(route = OpenCodeServerProtocol.NavigationRoute(null, null))
            val next = home.copy(revision = 2, draftID = "one")
            var displayed = home
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setActivator {}
            chat.setTargetProvider { displayed }
            chat.setDispatcher { submitted.add(it) }
            try {
                for ((destination, result) in
                    listOf(
                        draftTarget to "opened:one",
                        next.copy(documentRevision = 1) to "opened:one",
                        next.copy(revision = 4) to "opened:one",
                        next to "retry",
                        next to "opened:another",
                        next to "opened:one",
                    )) {
                    displayed = home
                    chat.prepareDraft(project) { listOf("first", "second") }
                    PlatformTestUtil.waitWithEventsDispatching(
                        "Waiting for Home",
                        { chat.queuedCount() == 2 },
                        5,
                    )
                    val opening = submitted.single()
                    assertTrue(opening.batch.draft!!.onHome)
                    displayed = destination
                    assertTrue(chat.handleDraftResult(opening.attemptID, result))
                    chat.dispatchPending()
                    if (destination == next && result == "opened:one") {
                        PlatformTestUtil.waitWithEventsDispatching(
                            "Waiting for the opened tab",
                            { submitted.size == 2 },
                            5,
                        )
                        assertSame(opening.batch, submitted[1].batch)
                        assertFalse(opening.batch.draft.onHome)
                        displayed = next.copy(draftID = "two")
                        chat.handleDraftResult(submitted.last().attemptID, "accepted")
                        assertEquals(2, submitted.size)
                    } else assertEquals(1, submitted.size)
                    assertEquals(0, chat.queuedCount())
                    submitted.clear()
                }
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testNavigationDuringPreparationAndDisabledDeliveryDoNotBlockANewerDraft() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val settings = OpenCodeSettingsState.getInstance()
            val route = OpenCodeServerProtocol.NavigationRoute("ses_current", "/workspace")
            var displayed = OpenCodeChatInputService.Target(1, 1, route, 1)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setTargetProvider { displayed }
            chat.setActivator {}
            chat.setDispatcher {
                submitted += it
                true
            }
            try {
                chat.prepareDraft(project) { listOf("earlier conversation") }
                displayed = displayed.copy(revision = 2)
                chat.prepareDraft(project) { listOf("new first", "new second") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "No draft delivered",
                    { submitted.isNotEmpty() },
                    5,
                )
                assertEquals("new first", submitted.single().batch.text)
                settings.enableChatFileDrop = false
                chat.acknowledge(submitted.single().attemptID, accepted = true)
                assertEquals(0, chat.queuedCount())
                assertEquals(1, submitted.size)
                settings.enableChatFileDrop = true
                chat.prepareDraft(project) { listOf("later draft") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Stale draft blocked later context",
                    { submitted.size == 2 },
                    5,
                )
                assertEquals("later draft", submitted.last().batch.text)
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testDiscardAndProjectChangesInvalidatePreparedDrafts() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val settings = OpenCodeProjectSettingsState.getInstance(project)
            val delivered = mutableListOf<String>()
            chat.setTargetProvider { draftTarget }
            chat.setActivator {}
            chat.setDispatcher {
                delivered += it.batch.text
                chat.acknowledge(it.attemptID, true)
                true
            }
            try {
                chat.prepareDraft(project) { listOf("discarded") }
                chat.discardPending()
                chat.prepareDraft(project) { listOf("old workspace") }
                settings.openCodeProjectDirectory =
                    Files.createDirectory(Path.of(settings.openCodeProjectDirectory, "another"))
                        .toString()
                chat.prepareDraft(project) { listOf("current workspace") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Current draft was not delivered",
                    { "current workspace" in delivered },
                    5,
                )
                assertEquals(listOf("current workspace"), delivered)
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testColdDraftCannotSurviveRevocationAndImmediateRetrust() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            chat.setActivator {}
            try {
                chat.prepareDraft(project) { listOf("queued") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for a cold draft",
                    { chat.queuedCount() == 1 },
                    5,
                )
                chat.prepareDraft(project) { listOf("preparing") }
                TrustedProjects.setProjectTrusted(project, false)
                TrustedProjects.setProjectTrusted(project, true)
                assertEquals(0, chat.queuedCount())
                chat.prepareDraft(project) { listOf("new") }
                val submitted = mutableListOf<String>()
                chat.setTargetProvider { draftTarget }
                chat.setDispatcher { delivery ->
                    submitted += delivery.batch.text
                    chat.acknowledge(delivery.attemptID, true)
                    true
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for the new draft",
                    { "new" in submitted },
                    5,
                )
                assertEquals(listOf("new"), submitted)
            } finally {
                TrustedProjects.setProjectTrusted(project, true)
                chat.setActivator(null)
                chat.setTargetProvider(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testUnavailableChatHidesDraftActionsAndCannotRedirectContext() {
        withProjectFiles { file ->
            val chat = OpenCodeChatInputService.getInstance(project)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setActivator {}
            chat.setTargetProvider { OpenCodeChatInputService.Unavailable }
            chat.setDispatcher { submitted.add(it) }
            try {
                withEditor(file("Main.kt", "one")) { editor ->
                    assertFalse(shown(addSelection, editor))
                    editor.selectionModel.removeSelection()
                    assertFalse(shown(addFile, editor))
                }
                chat.prepareDraft(project) { listOf("blocked") }
                chat.setTargetProvider { draftTarget }
                chat.prepareDraft(project) { listOf("first", "second") }
                chat.prepareDraft(project) { listOf("next action", "interrupted sibling") }
                chat.prepareDraft(project) { listOf("final action") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for draft dispatch",
                    { chat.queuedCount() == 5 },
                    5,
                )
                val first = submitted.single()
                assertEquals("first", first.batch.text)
                assertTrue(chat.canDeliver(first))
                assertFalse(chat.handleDraftResult(first.attemptID, "foreign"))
                assertEquals(listOf("first", "next action"), submitted.map { it.batch.text })
                assertFalse(chat.canDeliver(first))
                assertFalse(chat.handleDraftResult(first.attemptID, "interrupted"))
                assertTrue(chat.canDeliver(submitted.last()))
                val interrupted = submitted.last()
                assertFalse(chat.handleDraftResult(interrupted.attemptID, "interrupted"))
                assertEquals(
                    listOf("first", "next action", "final action"),
                    submitted.map { it.batch.text },
                )
                assertFalse(chat.handleDraftResult(interrupted.attemptID, "retry"))
                assertTrue(chat.canDeliver(submitted.last()))
                chat.setTargetProvider { null }
                assertFalse(chat.canDeliver(submitted.last()))
                assertEquals(0, chat.queuedCount())
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testPageReadyCallbacksCannotExhaustTheRetryBudgetWhileTheTabIsRestoring() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setActivator {}
            chat.setTargetProvider { draftTarget }
            chat.setDispatcher { false }
            try {
                chat.prepareDraft(project) { listOf("queued") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for a draft while the panel is loading",
                    { chat.queuedCount() == 1 },
                    5,
                )
                repeat(20) { chat.dispatchPending() }
                chat.setDispatcher { submitted.add(it) }
                chat.dispatchPending()
                val first = submitted.single()
                assertTrue(chat.handleDraftResult(first.attemptID, "retry"))
                assertFalse(chat.handleDraftResult(first.attemptID, "accepted"))
                assertFalse(chat.handleDraftResult(first.attemptID, "retry"))
                repeat(20) { chat.dispatchPending() }
                assertEquals("Retried before the composer could be ready", 1, submitted.size)
                chat.prepareDraft(project) { listOf("later") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for the scheduled retry",
                    { submitted.size == 2 && chat.queuedCount() == 2 },
                    5,
                )
                assertSame(first.batch, submitted.last().batch)
                assertFalse(chat.handleDraftResult(first.attemptID, "timeout"))
                chat.handleDraftResult(submitted.last().attemptID, "accepted")
                assertEquals(listOf("queued", "queued", "later"), submitted.map { it.batch.text })
                chat.handleDraftResult(submitted.last().attemptID, "accepted")
                assertEquals(0, chat.queuedCount())
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testDraftRetriesStopWhenTheComposerStaysUnavailable() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setActivator {}
            chat.setTargetProvider { draftTarget }
            chat.setDispatcher { submitted.add(it) }
            try {
                chat.prepareDraft(project) { listOf("cannot focus", "same invocation") }
                chat.prepareDraft(project) { listOf("new invocation") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for draft dispatch",
                    { chat.queuedCount() == 3 },
                    5,
                )
                repeat(20) {
                    if (submitted.last().batch.text == "cannot focus") {
                        assertTrue(chat.acknowledge(submitted.last().attemptID, false))
                        chat.dispatchPending()
                    }
                }
                assertEquals(12, submitted.count { it.batch.text == "cannot focus" })
                assertEquals("new invocation", submitted.last().batch.text)
                assertEquals(1, chat.queuedCount())
                chat.discardPending()
                assertFalse(chat.canDeliver(submitted.last()))
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
            }
        }
    }

    fun testDraftExpiryAndLostAcknowledgementsNeverReplayOrDiscardAnotherAction() {
        withProjectFiles {
            val chat = OpenCodeChatInputService.getInstance(project)
            val submitted = mutableListOf<OpenCodeChatInputService.Delivery>()
            chat.setActivator {}
            chat.setTargetProvider { draftTarget }
            chat.setDispatcher { submitted.add(it) }
            try {
                chat.prepareDraft(project) { listOf("one", "two") }
                chat.prepareDraft(project) { listOf("three", "four") }
                chat.prepareDraft(project) { listOf("five", "six") }
                PlatformTestUtil.waitWithEventsDispatching(
                    "Waiting for the three actions",
                    { chat.queuedCount() == 6 },
                    5,
                )
                val first = submitted.single()
                // Simulate a reload with no subsequent page-ready event.
                chat.requeueInFlight()
                chat.setDispatcher(null)
                chat.expireDraft(first.batch.invocationID)
                assertEquals(4, chat.queuedCount())
                chat.setDispatcher { submitted.add(it) }
                chat.dispatchPending()
                val third = submitted.last()
                assertEquals("three", third.batch.text)
                assertFalse(chat.handleDraftResult(third.attemptID, "timeout"))
                assertFalse(chat.handleDraftResult(third.attemptID, "accepted"))
                val fifth = submitted.last()
                assertEquals("five", fifth.batch.text)
                assertFalse(fifth.batch.invocationID == third.batch.invocationID)
                chat.expireDraft(third.batch.invocationID)
                assertTrue(chat.canDeliver(fifth))
                assertFalse(chat.handleDraftResult(fifth.attemptID, "path"))
                val sixth = submitted.last()
                assertEquals(fifth.batch.invocationID, sixth.batch.invocationID)
                assertFalse(chat.handleDraftResult(sixth.attemptID, "accepted"))
                assertEquals(listOf("one", "three", "five", "six"), submitted.map { it.batch.text })
                assertEquals(0, chat.queuedCount())
            } finally {
                chat.setTargetProvider(null)
                chat.setActivator(null)
                chat.setDispatcher(null)
                chat.discardPending()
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
                withFileEditor(markdown) { editor ->
                    assertFalse(shown(group, editor))
                    assertFalse(shown(tools, editor))
                    assertFalse("/review…" in editor.openCodePopupActions())
                    store.approve(approval)
                    assertTrue(shown(group, editor))
                    assertTrue("/review…" in editor.openCodePopupActions())
                    assertFalse(shown(tools, editor))
                    assertFalse(shown(group, editor, kotlin))
                    val child = group.getChildren(event(group, editor, markdown)).single()
                    assertTrue(shown(child, editor))
                    Files.writeString(metadata, """{"contexts":["tools"]}""")
                    assertFalse("A previous popup retained a hidden shortcut", shown(child, editor))
                    Files.writeString(metadata, """{"contexts":["editor-markdown"]}""")
                    val stamp = Files.getLastModifiedTime(source)
                    Files.writeString(source, "Change $1")
                    Files.setLastModifiedTime(source, stamp)
                    assertFalse("A previous popup retained a changed command", shown(child, editor))
                    Files.writeString(source, "Review $1")
                    Files.setLastModifiedTime(source, stamp)
                    assertTrue(shown(child, editor))
                    displayed = target.copy(sessionID = "ses_other")
                    assertFalse(shown(child, editor))
                    val hidden = listOf(markdown.toNioPath())
                    displayed =
                        target.copy(connection = connection.copy(sandboxShadowedRoots = hidden))
                    assertFalse(shown(group, editor))
                    assertFalse(shown(explain, editor))
                    assertTrue(shown(addSelection, editor))
                    editor.selectionModel.removeSelection()
                    val chat = OpenCodeChatInputService.getInstance(project)
                    chat.setTargetProvider { draftTarget.copy(sandboxShadowedRoots = hidden) }
                    try {
                        assertFalse(shown(addFile, editor))
                        assertFalse(shown(group, editor))
                    } finally {
                        chat.setTargetProvider(null)
                    }
                    displayed = target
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

    fun testFailedCommandLookupRecoversTheMenuWithoutRunningTheCommand() {
        withProjectFiles { file ->
            val source = file("Main.kt", "fun main() = Unit")
            val root = source.parent.toNioPath()
            val commands = Files.createDirectories(root.resolve(".opencode/commands"))
            Files.writeString(commands.resolve("review.md"), "Review the selection")
            val approval =
                OpenCodeCustomCommandSource.read(root.toString(), "review")!!.approval(
                    root.toString(),
                )!!
            val store = OpenCodeCustomCommandApprovalStore.getInstance()
            store.approve(approval)
            Disposer.register(testRootDisposable) {
                store.revoke(approval.locationKey, approval.name)
            }
            val server = OpenCodeCommandTestServer(root)
            Disposer.register(testRootDisposable) { server.close() }
            val runtime = server.runtime(project)
            project.replaceService(OpenCodeProjectRuntime::class.java, runtime, testRootDisposable)
            val target = connectedConversation().copy(connection = server.connection)
            val service = OpenCodeDirectPromptService.getInstance(project)
            service.setTargetProvider { target }
            val sent = mutableListOf<OpenCodeCustomCommandRequest>()
            service.setCustomCommandHandler { sent.add(it) }
            Disposer.register(testRootDisposable) { service.setCustomCommandHandler(null) }
            val notices = mutableListOf<String>()
            project.messageBus
                .connect(testRootDisposable)
                .subscribe(
                    Notifications.TOPIC,
                    object : Notifications {
                        override fun notify(notification: Notification) {
                            if (notification.title == "OpenCode custom command")
                                notices += notification.content
                        }
                    },
                )
            val action = OpenCodeRunCustomCommandAction()
            assertNotNull(runtime.commands.refresh(server.sources()))
            withFileEditor(source) { editor ->
                assertTrue(shown(action, editor))
                server.requests.clear()
                val reads = AtomicInteger()
                server.beforeGet = { path ->
                    server.unavailable = path == "/api/config" && reads.incrementAndGet() == 1
                }
                action.actionPerformed(event(action, editor, source))
                PlatformTestUtil.waitWithEventsDispatching(
                    "Command lookup warning",
                    { notices.isNotEmpty() },
                    5,
                )
                assertTrue(notices.single(), notices.single().contains("Could not load commands"))
                assertTrue(store.isApproved(approval))
                PlatformTestUtil.waitWithEventsDispatching(
                    "Restored command menu",
                    { shown(action, editor) },
                    5,
                )
                assertEquals(
                    listOf("/api/command", "/api/config", "/api/command", "/api/config"),
                    server.requests.toList(),
                )
                assertEmpty(sent)

                store.revoke(approval.locationKey, approval.name)
                action.actionPerformed(event(action, editor, source))
                PlatformTestUtil.waitWithEventsDispatching(
                    "Missing approval",
                    { notices.size == 2 },
                    5,
                )
                assertTrue(notices.last(), notices.last().contains("No approved commands"))
                assertFalse(shown(action, editor))
                assertEmpty(sent)
            }
        }
    }

    fun testLargeCommandMenuOpensASearchableChooserForTheCapturedSelectionOnly() {
        withProjectFiles { file ->
            val markdown = file("README.md", "Selected documentation")
            val root = markdown.parent.toNioPath()
            val commands = Files.createDirectories(root.resolve(".opencode/commands/team"))
            val names = (1..12).map { "team/review_item_${it.toString().padStart(2, '0')}" }
            val all = names + listOf("team/tools", "team/history")
            val server = OpenCodeCommandTestServer(root)
            Disposer.register(testRootDisposable) { server.close() }
            server.registry = all.associateWith { null }
            val menuLookups = AtomicInteger()
            val freshLookups = AtomicInteger()
            val runtime =
                OpenCodeProjectRuntime(project, { server.global }) { menu ->
                    if (menu == null) freshLookups.incrementAndGet()
                    else menuLookups.incrementAndGet()
                    server.backend
                }
            project.replaceService(OpenCodeProjectRuntime::class.java, runtime, testRootDisposable)
            val store = OpenCodeCustomCommandApprovalStore()
            ApplicationManager.getApplication()
                .replaceService(
                    OpenCodeCustomCommandApprovalStore::class.java,
                    store,
                    testRootDisposable,
                )
            for (name in all) {
                val local = name.substringAfter('/')
                Files.writeString(commands.resolve("$local.md"), "Review $name")
                val context =
                    when (name) {
                        "team/tools" -> "tools"
                        "team/history" -> "vcs-history"
                        names.first() -> "editor"
                        else -> "editor-markdown"
                    }
                Files.writeString(
                    commands.resolve("$local.ocwp.json"),
                    """{"contexts":["$context"]}""",
                )
                store.approve(
                    OpenCodeCustomCommandSource.read(root.toString(), name)!!.approval(
                        root.toString(),
                    )!!,
                )
            }
            assertEquals(all.size, runtime.commands.refresh(server.sources())?.size)
            val discoveryRequests = server.requests.toList()
            val group = OpenCodeContextCustomCommandActionGroup()
            val target = OpenCodePromptTargetSnapshot(1, "native", server.connection, "ses_menu", 1)
            val service = OpenCodeDirectPromptService.getInstance(project)
            var displayed = target
            service.setTargetProvider { displayed }
            val requests = mutableListOf<OpenCodeCustomCommandRequest>()
            service.setCustomCommandHandler { requests.add(it) }
            val chat = OpenCodeChatInputService.getInstance(project)
            chat.setActivator {}
            try {
                withFileEditor(markdown) { editor ->
                    freshLookups.set(0)
                    menuLookups.set(0)
                    val popup = editor.openCodePopupActions().keys
                    assertEquals(
                        names.take(8).map { "/$it…" } + "All Commands…",
                        popup.filter { it.startsWith("/") || it == "All Commands…" },
                    )
                    // The editor menu and its expanded submenu each get one IDE update session.
                    assertTrue("Menu lookups: $menuLookups", menuLookups.get() in 1..2)
                    assertEquals(0, freshLookups.get())
                    val children = group.getChildren(event(group, editor, markdown))
                    assertEquals(
                        names.take(8).map { "/$it…" } + "All Commands…",
                        children.map { it.templateText },
                    )
                    val chooser = children.last()
                    assertTrue(shown(chooser, editor))
                    displayed = target.copy(sessionID = "ses_other")
                    assertFalse(shown(chooser, editor))
                    displayed = target
                    assertEquals(discoveryRequests, server.requests.toList())
                    assertEquals(0, freshLookups.get())
                    // The chooser must refresh even commands outside the eight shortcuts.
                    Files.writeString(
                        commands.resolve("review_item_09.md"),
                        "Changed after the popup opened",
                    )
                    Files.writeString(
                        commands.resolve("review_item_10.ocwp.json"),
                        """{"hidden":true}""",
                    )
                    editor.selectionModel.removeSelection()
                    UiInterceptors.register(
                        object :
                            UiInterceptors.UiInterceptor<OpenCodeRunCustomCommandDialog>(
                                OpenCodeRunCustomCommandDialog::class.java,
                            ) {
                            override fun doIntercept(dialog: OpenCodeRunCustomCommandDialog) {
                                val combo =
                                    dialog.preferredFocusedComponent as javax.swing.JComboBox<*>
                                val expected = names.take(8) + names.takeLast(2)
                                assertEquals(
                                    expected.map { "/$it" },
                                    (0 until combo.itemCount).map { combo.getItemAt(it) },
                                )
                                assertEquals("Selected documentation", dialog.arguments())
                                combo.selectedIndex = combo.itemCount - 1
                                dialog.close(DialogWrapper.OK_EXIT_CODE)
                            }
                        },
                    )
                    chooser.actionPerformed(event(chooser, editor, markdown))
                    PlatformTestUtil.waitWithEventsDispatching(
                        "Waiting for command selection",
                        { requests.isNotEmpty() },
                        5,
                    )
                }
                assertTrue("Confirmation reused the popup's workspace", freshLookups.get() > 0)
                val request = requests.single()
                assertEquals(target, request.target)
                assertEquals(names.last(), request.commandName)
                assertEquals("editor-markdown", request.command.context)
                assertEquals("file:README.md", request.file?.reference)
                assertEquals("Selected documentation", request.arguments)
            } finally {
                service.setTargetProvider(null)
                service.setCustomCommandHandler(null)
                chat.setActivator(null)
            }
        }
    }

    fun testOnlyRealJvmTracesEnableAnalysisInConsoles() {
        withProjectFiles {
            connectedConversation()
            checkConsoleActions()
        }
    }

    private fun checkConsoleActions() {
        val factory = EditorFactory.getInstance()
        for (text in
            listOf(
                trace,
                "at app.Main.run(Main.kt:10)",
                "Build failed",
                "at point (A)",
                "at a.b(src.js:22:3)",
                "at example.Main.Run(String input)",
                "System.InvalidOperationException: failure\n   at App.Main.Run(String[] args) in C:\\src\\App.cs:line 7",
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

    private fun connectedConversation(): OpenCodePromptTargetSnapshot {
        val directory = OpenCodeProjectSettingsState.getInstance(project).openCodeProjectDirectory
        val server =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
                locationDirectory = directory,
                projectID = "project",
            )
        val target = OpenCodePromptTargetSnapshot(1, "native", server, "ses_current", 1)
        val service = OpenCodeDirectPromptService.getInstance(project)
        service.setTargetProvider { target }
        Disposer.register(testRootDisposable) { service.setTargetProvider(null) }
        return target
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

    private fun withFileEditor(file: VirtualFile, test: (Editor) -> Unit) {
        val editor = project.openCodeTestEditor(file, testRootDisposable)
        editor.selectionModel.setSelection(0, editor.document.textLength)
        test(editor)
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
