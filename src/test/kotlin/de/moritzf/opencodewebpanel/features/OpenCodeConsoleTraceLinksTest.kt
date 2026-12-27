package de.moritzf.opencodewebpanel.features

import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol

class OpenCodeConsoleTraceLinksTest : BasePlatformTestCase() {
    private val header = """Exception in thread "main" java.lang.IllegalStateException: failure"""
    private val frame = "    at example.Main.run(Main.kt:10)"
    private val trace = "$header\n$frame"

    private fun connect() {
        val service = OpenCodeDirectPromptService.getInstance(project)
        val server =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
                locationDirectory = "/workspace",
                projectID = "project",
            )
        service.setTargetProvider {
            OpenCodePromptTargetSnapshot(1, "native", server, "ses_test", 1)
        }
        Disposer.register(testRootDisposable) { service.setTargetProvider(null) }
    }

    fun testExistingConsoleFollowsConversationAvailabilityWithoutChangingText() {
        TrustedProjects.setProjectTrusted(project, true)
        val factory = EditorFactory.getInstance()
        val document = factory.createDocument(trace)
        val console = factory.createViewer(document, project, EditorKind.CONSOLE)
        try {
            UIUtil.dispatchAllInvocationEvents()
            assertEmpty(console.links())
            connect()
            UIUtil.dispatchAllInvocationEvents()
            val link = console.links().single()
            connect()
            UIUtil.dispatchAllInvocationEvents()
            assertSame(link, console.links().single())
            OpenCodeDirectPromptService.getInstance(project).setTargetProvider(null)
            UIUtil.dispatchAllInvocationEvents()
            assertEmpty(console.links())
            assertFalse(link.isValid)
            WriteCommandAction.runWriteCommandAction(project) { document.setText("$trace\n$trace") }
            UIUtil.dispatchAllInvocationEvents()
            assertEmpty(console.links())
            connect()
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(2, console.links().size)
            assertEquals("$trace\n$trace", document.text)
        } finally {
            factory.releaseEditor(console)
        }
    }

    fun testRealConsoleAddsOneLinkOnlyAfterTheFirstCompleteFrame() {
        TrustedProjects.setProjectTrusted(project, true)
        connect()
        val console = ConsoleViewImpl(project, true)
        Disposer.register(testRootDisposable, console)
        console.component
        val editor = checkNotNull(console.editor)
        fun append(text: String) {
            console.print(text, ConsoleViewContentType.ERROR_OUTPUT)
            console.flushDeferredText()
            UIUtil.dispatchAllInvocationEvents()
        }
        assertEquals(EditorKind.CONSOLE, editor.editorKind)
        append("normal output\n$header\n")
        assertEmpty(editor.links())
        append(frame.dropLast(1))
        assertEmpty(editor.links())
        append(")\n")
        val link = editor.links().single()
        assertEquals(editor.document.getLineEndOffset(1), link.offset)
        assertEquals(trace, editor.document.openCodeTraceAt(link.offset))
        assertTrue(link.widthInPixels > 0)
        val testFrame = "    at example.MainTest.rejects empty input (after trim)(MainTest.kt:21)"
        append("$testFrame\n")
        assertSame(link, editor.links().single())
        val cause = "Caused by: java.io.IOException: detail\n$frame\n    ... 2 more"
        val suppressed = "    Suppressed: java.lang.Exception: inner\n    $frame"
        append("$cause\n$suppressed\n")
        append("ordinary output\n$frame\njava.lang.Error: another\n$frame\n")
        append("TypeError: bad input\n    at demo.Widget.run(bundle.js:22)\n")
        assertEquals(2, editor.links().size)
        assertSame(link, editor.links().first())
        assertEquals(
            "$trace\n$testFrame\n$cause\n$suppressed",
            editor.document.openCodeTraceAt(link.offset),
        )
        assertEquals(
            "java.lang.Error: another\n$frame",
            editor.document.openCodeTraceAt(editor.links().last().offset),
        )
        assertFalse(editor.document.text.contains(OpenCodeTraceLink.LABEL))
        console.clear()
        PlatformTestUtil.waitWithEventsDispatching(
            "Console clear did not remove the trace and links",
            { editor.document.textLength == 0 && editor.links().isEmpty() },
            5,
        )
        assertEmpty(editor.links())
        assertFalse(link.isValid)
        assertNull(editor.document.openCodeTraceAt(0))
        append(trace)
        assertEquals(trace, editor.document.openCodeTraceAt(editor.links().single().offset))
    }

    fun testOnlyConsoleEditorsReceiveLinksAndEditsInvalidateStaleLinks() {
        TrustedProjects.setProjectTrusted(project, true)
        connect()
        val factory = EditorFactory.getInstance()
        val document = factory.createDocument(trace)
        val main = factory.createViewer(document, project, EditorKind.MAIN_EDITOR)
        val console = factory.createViewer(document, project, EditorKind.CONSOLE)
        try {
            UIUtil.dispatchAllInvocationEvents()
            assertEmpty(main.links())
            val link = console.links().single()
            assertNull(document.openCodeTraceAt(link.offset - 1))
            assertNull(document.openCodeTraceAt(document.textLength + 1))
            WriteCommandAction.runWriteCommandAction(project) {
                document.replaceString(
                    document.getLineStartOffset(1),
                    document.textLength,
                    "normal output",
                )
            }
            assertNull(document.openCodeTraceAt(link.offset))
            UIUtil.dispatchAllInvocationEvents()
            assertEmpty(console.links())
            WriteCommandAction.runWriteCommandAction(project) {
                document.setText("log entry\n".repeat(900) + trace)
            }
            repeat(5) { UIUtil.dispatchAllInvocationEvents() }
            assertEquals(trace, document.openCodeTraceAt(console.links().single().offset))
        } finally {
            factory.releaseEditor(main)
            factory.releaseEditor(console)
        }
    }

    fun testTraceBoundariesAndOversizedContinuations() {
        fun read(tail: String) =
            EditorFactory.getInstance()
                .createDocument("$trace\n$tail")
                .openCodeTraceAt(header.length)
        for (tail in
            listOf(
                "",
                "debug output\n$frame",
                "$header\n$frame",
                "\nCaused by: java.lang.Error: unrelated\n$frame",
                "Caused by: unrelated output\n$frame",
                "Suppressed: unrelated output\n$frame",
                "response: " + "x".repeat(60_000),
            )) {
            assertEquals(trace, read(tail))
        }
        assertNull(read("    at example.Main.run("))
        assertNull(read("    at example.Main.run(" + "a".repeat(4_000) + ")"))
        assertNull(read("Caused by: java.io.IOException: " + "x".repeat(4_000)))
        assertNull(read("    Suppressed: java.lang.Error: " + "x".repeat(4_000)))
        val logback =
            "\t... 2 common frames omitted\nCaused by: java.io.IOException: failed\n$frame"
        assertEquals("$trace\n$logback", read(logback))
        assertNull(read("$logback\n" + "$frame\n".repeat(79)))
        assertEquals(trace, read("... 2 common frames omitted by another process\n$frame"))
        assertNull(read(("$frame\n").repeat(80)))
        assertNull(read(("$frame\n").repeat(2_000)))
        assertNull(
            EditorFactory.getInstance()
                .createDocument("$header\nnot a frame")
                .openCodeTraceAt(header.length),
        )
    }

    fun testConsoleOnlyOffersLinksForTracesThatFitThePrompt() {
        TrustedProjects.setProjectTrusted(project, true)
        connect()
        val factory = EditorFactory.getInstance()
        val preceding = "$trace\nordinary log\n"
        val full = "$header\n" + "$frame\n".repeat(80)
        val document = factory.createDocument(preceding + full)
        val editor = factory.createViewer(document, project, EditorKind.CONSOLE)
        try {
            UIUtil.dispatchAllInvocationEvents()
            val first = editor.links().first()
            assertEquals(2, editor.links().size)
            for (tail in
                listOf(
                    frame,
                    "    at app.Main.run(",
                    "Caused by: java.lang.Error: " + "x".repeat(4_000),
                )) {
                val offset = document.textLength
                WriteCommandAction.runWriteCommandAction(project) {
                    document.insertString(offset, tail)
                }
                UIUtil.dispatchAllInvocationEvents()
                assertSame(first, editor.links().single())
                WriteCommandAction.runWriteCommandAction(project) {
                    document.deleteString(offset, document.textLength)
                }
                UIUtil.dispatchAllInvocationEvents()
                assertEquals(2, editor.links().size)
            }
            assertEquals(preceding + full, document.text)
            val expanded = expandingStackTrace()
            WriteCommandAction.runWriteCommandAction(project) {
                document.setText(expanded + "\n" + trace)
            }
            UIUtil.dispatchAllInvocationEvents()
            assertNull(document.openCodeTraceAt(expanded.indexOf('\n')))
            assertEquals(trace, document.openCodeTraceAt(editor.links().single().offset))
            WriteCommandAction.runWriteCommandAction(project) {
                document.setText(expanded.replace('\t', ' '))
            }
            UIUtil.dispatchAllInvocationEvents()
            assertNotNull(document.openCodeTraceAt(editor.links().single().offset))
        } finally {
            factory.releaseEditor(editor)
        }
    }

    fun testTrimmingTheStartOfACyclicConsoleRechecksTheFirstRemainingHeader() {
        TrustedProjects.setProjectTrusted(project, true)
        connect()
        val factory = EditorFactory.getInstance()
        val foreign = "System.InvalidOperationException: failure\n   at App.Main.Run(String input)"
        val document = factory.createDocument("$trace\n$foreign\n$trace")
        val editor = factory.createViewer(document, project, EditorKind.CONSOLE)
        try {
            UIUtil.dispatchAllInvocationEvents()
            val last = editor.links().last()
            assertEquals(2, editor.links().size)
            WriteCommandAction.runWriteCommandAction(project) {
                document.deleteString(0, header.indexOf(": failure"))
            }
            UIUtil.dispatchAllInvocationEvents()
            assertSame(last, editor.links().single())
            assertEquals(trace, document.openCodeTraceAt(last.offset))
        } finally {
            factory.releaseEditor(editor)
        }
    }

    fun testSelectedTraceAndLinkEndAtTheSameUnrelatedOutput() {
        for (prefix in listOf("Caused by:", "Suppressed:")) {
            val selected = "$trace\n$prefix ordinary log message\n    at other.Work.run(Other.kt:5)"
            val inline =
                EditorFactory.getInstance().createDocument(selected).openCodeTraceAt(header.length)
            assertEquals(trace, inline)
            assertEquals(
                buildOpenCodeExplainStackTraceContext(inline),
                buildOpenCodeExplainStackTraceContext(selected),
            )
        }
    }

    private fun Editor.links() =
        inlayModel.getAfterLineEndElementsInRange(
            0,
            document.textLength,
            OpenCodeTraceLink::class.java,
        )
}
