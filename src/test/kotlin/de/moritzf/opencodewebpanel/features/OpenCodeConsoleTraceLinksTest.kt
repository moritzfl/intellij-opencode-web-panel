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

class OpenCodeConsoleTraceLinksTest : BasePlatformTestCase() {
    private val header = """Exception in thread "main" java.lang.IllegalStateException: failure"""
    private val frame = "    at example.Main.run(Main.kt:10)"
    private val trace = "$header\n$frame"

    fun testRealConsoleAddsOneLinkOnlyAfterTheFirstCompleteFrame() {
        TrustedProjects.setProjectTrusted(project, true)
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
        val cause = "Caused by: java.io.IOException: detail\n$frame\n    ... 2 more"
        val suppressed = "    Suppressed: java.lang.Exception: inner\n    $frame"
        append("$cause\n$suppressed\n")
        append("ordinary output\n$frame\njava.lang.Error: another\n$frame\n")
        assertEquals(2, editor.links().size)
        assertSame(link, editor.links().first())
        assertEquals("$trace\n$cause\n$suppressed", editor.document.openCodeTraceAt(link.offset))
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
        assertNull(read(("$frame\n").repeat(2_000)))
        assertNull(
            EditorFactory.getInstance()
                .createDocument("$header\nnot a frame")
                .openCodeTraceAt(header.length),
        )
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
