package de.moritzf.opencodewebpanel.features

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeExplainStackTraceContextTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun normalizesTraceAndExcludesUnrelatedOutputAndSecrets() {
        val prompt =
            readyPrompt(
                """
                [info] unrelated console output
                Exception in thread "main" java.lang.IllegalStateException: failed for /Users/test/project/src/Main.kt
                    at com.example.Main.run(/Users/test/project/src/Main.kt:42) ~[classes/:na]
                    at com.example.Main.main(Main.kt:10)
                Caused by: java.io.IOException: Authorization: Bearer dummy-bearer
                    at java.base/java.io.File.read(File.java:100)
                Suppressed: java.lang.RuntimeException: token=dummy-token
                    ... 2 more
                [debug] also unrelated
                """
                    .trimIndent(),
                listOf("/Users/test", "/Users/test/project"),
            )

        assertTrue(prompt.contains("failed for <path>/src/Main.kt"))
        assertTrue(prompt.contains("at com.example.Main.run(Main.kt:42)"))
        assertTrue(prompt.contains("at com.example.Main.main(Main.kt:10)"))
        assertTrue(prompt.contains("at java.base/java.io.File.read(File.java:100)"))
        assertTrue(prompt.contains("... 2 more"))
        assertEquals(2, prompt.lineSequence().count { it == "[credential redacted]" })
        assertFalse(prompt.contains("[info]"))
        assertFalse(prompt.contains("[debug]"))
        assertFalse(prompt.contains("classes/:na"))
        assertFalse(prompt.contains("dummy-token"))
        assertFalse(prompt.contains("Bearer"))
        assertFalse(prompt.contains("/Users/test"))
    }

    @Test
    fun stripsWindowsAbsoluteAndTraversalPathsButKeepsRelativeFrames() {
        val prompt =
            readyPrompt(
                """
                java.lang.RuntimeException: boom
                    at a.B(C:\work\src\A.kt:7)
                    at a.B(../outside/B.kt:8)
                    at a.B(src/C.kt:9)
                    at a.B(Native Method)
                    at a.B(Unknown Source)
                """
                    .trimIndent(),
            )

        assertTrue(prompt.contains("at a.B(A.kt:7)"))
        assertTrue(prompt.contains("at a.B(B.kt:8)"))
        assertTrue(prompt.contains("at a.B(src/C.kt:9)"))
        assertTrue(prompt.contains("at a.B(Native Method)"))
        assertTrue(prompt.contains("at a.B(Unknown Source)"))
        assertFalse(prompt.contains("C:\\work"))
        assertFalse(prompt.contains("../outside"))
    }

    @Test
    fun unrelatedLinesBreakBlocksButIndependentTracesRemainSupported() {
        val prompt =
            readyPrompt(
                """
                java.lang.RuntimeException: first
                    at a.B(A.kt:1)
                [info] unrelated
                Caused by: unrelatedCause
                    at a.C(C.kt:2)
                Suppressed: unrelatedSuppressed
                java.lang.IllegalStateException: second
                    at a.D(D.kt:3)
                """
                    .trimIndent(),
            )

        assertTrue(prompt.contains("java.lang.RuntimeException: first"))
        assertTrue(prompt.contains("at a.B(A.kt:1)"))
        assertTrue(prompt.contains("java.lang.IllegalStateException: second"))
        assertTrue(prompt.contains("at a.D(D.kt:3)"))
        assertFalse(prompt.contains("unrelatedCause"))
        assertFalse(prompt.contains("unrelatedSuppressed"))
        assertFalse(prompt.contains("at a.C(C.kt:2)"))
        assertFalse(prompt.contains("[info]"))
    }

    @Test
    fun quotedAndEscapedCredentialLinesFailClosed() {
        val quoted = "two words"
        val json = "second value"
        val prompt =
            readyPrompt(
                """
                java.lang.RuntimeException: "token=$quoted"
                    at a.B(A.kt:1)
                Caused by: java.io.IOException: {\"token\":\"escaped value\"}
                    at a.C(C.kt:2)
                Suppressed: java.lang.Exception: {"password":"$json"}
                    at a.D(D.kt:3)
                """
                    .trimIndent(),
            )

        assertEquals(3, prompt.lineSequence().count { it == "[credential redacted]" })
        assertTrue(prompt.contains("at a.B(A.kt:1)"))
        assertTrue(prompt.contains("at a.C(C.kt:2)"))
        assertTrue(prompt.contains("at a.D(D.kt:3)"))
        assertFalse(prompt.contains(quoted))
        assertFalse(prompt.contains(json))
        assertFalse(prompt.contains("escaped value"))
        assertFalse(prompt.contains("json secret"))
    }

    @Test
    fun camelCaseAssignmentsFailClosedButOrdinaryIdentifiersRemain() {
        val prompt =
            readyPrompt(
                """
                java.lang.RuntimeException: accessToken=camel-value
                    at com.example.token.Main.run(A.kt:1)
                Caused by: java.lang.Exception: {"clientSecret":"json-value"}
                    at a.C(C.kt:2)
                """
                    .trimIndent(),
            )

        assertTrue(prompt.contains("at com.example.token.Main.run(A.kt:1)"))
        assertTrue(prompt.contains("at a.C(C.kt:2)"))
        assertFalse(prompt.contains("camel-value"))
        assertFalse(prompt.contains("json-value"))
    }

    @Test
    fun logbackElisionsKeepTheRootCauseAndRedactTabSeparatedAssignments() {
        val prompt =
            readyPrompt(
                "java.lang.IllegalStateException: failed\n" +
                    "\tat app.Service.run(Service.kt:7)\n" +
                    "Caused by: java.io.IOException: authorization\t:\tBearer fixture-value\n" +
                    "\tat app.Client.call(Client.java:12)\n" +
                    "\t... 3 common frames omitted\n" +
                    "Caused by: java.net.ConnectException: connection refused\n" +
                    "\tat app.Client.open(Client.java:23)\n" +
                    "\t... 4 common frames omitted\n" +
                    "unrelated log entry\n\tat other.Task.run(Other.java:8)",
            )
        assertTrue(prompt.contains("... 3 common frames omitted"))
        assertTrue(prompt.contains("Caused by: java.net.ConnectException: connection refused"))
        assertTrue(prompt.contains("at app.Client.open(Client.java:23)"))
        assertFalse(prompt.contains("fixture-value"))
        assertFalse(prompt.contains("Other.java"))
    }

    @Test
    fun longCredentialSeparatorsStayWithinTheJvmStack() {
        val padding = " ".repeat(3_800)
        val prompt =
            readyPrompt(
                "java.lang.Exception: authorization$padding: fixture-value\n    at app.Main.run(Main.kt:3)",
            )
        assertTrue(prompt.contains("redacted", ignoreCase = true))
        assertFalse(prompt.contains("fixture-value"))
    }

    @Test
    fun blankLinesAlsoBreakTraceBlocks() {
        val prompt =
            readyPrompt(
                "java.lang.RuntimeException: first\n" +
                    "    at a.B(A.kt:1)\n\n" +
                    "Caused by: unrelatedCause\n" +
                    "    at a.C(C.kt:2)\n" +
                    "java.lang.IllegalStateException: second\n" +
                    "    at a.D(D.kt:3)",
            )

        assertTrue(prompt.contains("java.lang.RuntimeException: first"))
        assertTrue(prompt.contains("at a.B(A.kt:1)"))
        assertTrue(prompt.contains("java.lang.IllegalStateException: second"))
        assertTrue(prompt.contains("at a.D(D.kt:3)"))
        assertFalse(prompt.contains("unrelatedCause"))
        assertFalse(prompt.contains("at a.C(C.kt:2)"))
    }

    @Test
    fun windowsRootAliasesAreCaseInsensitive() {
        val backslash =
            readyPrompt(
                "java.lang.RuntimeException: C:\\work\\project\\src\\Main.kt\n    at a.B(A.kt:1)",
                listOf("C:\\Work\\Project"),
            )
        assertFalse(backslash.contains("C:\\work\\project"))
        assertTrue(backslash.contains("<path>\\src\\Main.kt"))

        val slash =
            readyPrompt(
                "java.lang.RuntimeException: C:/work/project/src/Main.kt\n    at a.B(A.kt:1)",
                listOf("C:\\Work\\Project"),
            )
        assertFalse(slash.contains("C:/work/project"))
        assertTrue(slash.contains("<path>/src/Main.kt"))
    }

    @Test
    fun resolverRetainsRawAndCurrentRealPathAliases() {
        val real = temp.newFolder("real-project").toPath().toRealPath()
        val link = temp.getRoot().toPath().resolve("project-link")
        assumeTrue("Symbolic links are required", createLink(link, real))

        val aliases = resolveOpenCodeStackTraceRedactions(listOf(link.toString()))

        assertTrue(aliases.contains(link.toString()))
        assertTrue(aliases.contains(real.toString()))
        val prompt =
            readyPrompt(
                "java.lang.RuntimeException: $real/Main.kt\n    at a.B(A.kt:1)",
                aliases,
            )
        assertFalse(prompt.contains(real.toString()))
        assertTrue(prompt.contains("<path>/Main.kt"))
    }

    @Test
    fun rejectsEmptyMalformedAndOversizedInput() {
        assertEquals(
            OpenCodeExplainStackTraceContextError.EMPTY_SELECTION,
            build(" ").error(),
        )
        assertEquals(
            OpenCodeExplainStackTraceContextError.NO_STACK_FRAMES,
            build("java.lang.RuntimeException: no frames").error(),
        )
        assertEquals(
            OpenCodeExplainStackTraceContextError.INVALID_STACK_TRACE,
            build("java.lang.RuntimeException: x\n    at broken(").error(),
        )
        assertEquals(
            OpenCodeExplainStackTraceContextError.LINE_TOO_LONG,
            build("x".repeat(4_001)).error(),
        )
        assertEquals(
            OpenCodeExplainStackTraceContextError.SELECTION_TOO_LARGE,
            build("x".repeat(OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS + 1)).error(),
        )
    }

    @Test
    fun onlyJvmFramesEnableAnalysisIncludingSelectionsStartingAtACause() {
        for (text in
            listOf(
                "at some point (yesterday)",
                "at run(index.js:2:7)",
                "at example.run(index.js:2:7)",
                "at app.Main.run(yesterday)",
                "at app.Main.Run(System.String name)",
                "at /private/workspace/app.Main.run(Main.kt:10)",
                "at dir/sub/path/app.Main.run(Main.kt:10)",
                "at app../Main.run(Main.kt:10)",
                "at app.Main..run(Main.kt:10)",
                "at app.Main.<invalid>(Main.kt:10)",
                "at app.Main.run!(Main.kt:10)",
                "at Example.run(Example.java:15)extra",
            )) {
            assertTrue(text, build(text) is OpenCodeExplanation.Failed)
        }
        val cause =
            "Caused by: java.io.IOException: failed\n    at app//example.File.read(File.kt:27)"
        assertTrue(readyPrompt(cause).contains(cause))
        assertTrue(readyPrompt("    at a.B.<init>(B.java:2)").contains("a.B.<init>"))
        assertTrue(readyPrompt("    at a.B.<clinit>(B.java)").contains("B.java"))
        assertTrue(readyPrompt("    at a.B.read(SourceFile)").contains("SourceFile"))
        assertTrue(readyPrompt("    at a.B.read(Generated:7)").contains("Generated:7"))
        for (method in
            listOf(
                "app/java.base@21.0.5/java.io.File.read",
                "java.base@17-ea/java.lang.Thread.run",
                "a.B\$\$Lambda\$1/0x000000001abcdef0.run",
                "a.B\$Companion.getValue-abc123",
                "例.実行.呼出",
            )) {
            val line = "    at $method(SourceFile:1)"
            assertTrue(method, isOpenCodeStackFrame(line))
            assertTrue(readyPrompt(line).contains(line))
        }
        assertTrue(isOpenCodeStackFrame("at " + "x.".repeat(1_900) + "f(A.kt:1)"))
    }

    @Test
    fun aLineNumberDoesNotMakeAnUnrelatedFileAJvmSource() {
        for (file in listOf("bundle.js", "Main.kt.js", "Runner.cs", "test.py", "README.md", "")) {
            val frame = "    at demo.Widget.run($file:22)"
            assertFalse(frame, isOpenCodeStackFrame(frame))
            assertTrue(frame, build(frame) is OpenCodeExplanation.Failed)
            assertTrue(frame, build("TypeError: bad input\n$frame") is OpenCodeExplanation.Failed)
        }
        for (file in
            listOf(
                "src/App.kt",
                "Widget.java",
                "Parser.scala",
                "app.clj",
                "Generated",
                "SourceFile",
            )) {
            val frame = "    at demo.Widget.run($file:22)"
            assertTrue(frame, isOpenCodeStackFrame(frame))
            assertTrue(readyPrompt(frame).contains(frame))
        }
    }

    @Test
    fun recognizesKotlinTestNamesWithSpacesOnlyAtKotlinSourceLocations() {
        val actual = `rejects empty input (after trim)`().stackTrace.first()
        val frame = "\tat $actual"
        assertTrue(isOpenCodeStackFrame(frame))
        assertTrue(readyPrompt(frame).contains("rejects empty input (after trim)("))
        val name = "app//demo.ParserTest.parses valid UTF-8"
        val script = "at $name(/workspace/Test.kts:17) ~[test-classes/:na]"
        assertTrue(isOpenCodeStackFrame(script))
        assertTrue(readyPrompt(script).contains("at $name(Test.kts:17)"))
        for (invalid in
            listOf(
                "at some point (Test.kt:1)",
                "at app.Test.run (Test.kt:1)",
                "at app.Test.returns a value (Test.kt:1)",
                "at $name(Unknown Source)",
                "at $name(Test.kt:0)",
                "at $name(Test.kt:8:2)",
                "at $name(Test.kt.js:1)",
                "at $name(Test.cs:1)",
                "at $name(System.String argument)",
            )) {
            assertFalse(invalid, isOpenCodeStackFrame(invalid))
            assertTrue(invalid, build(invalid) is OpenCodeExplanation.Failed)
        }
    }

    private fun `rejects empty input (after trim)`() = IllegalArgumentException("empty")

    @Test
    fun invalidFrameLineNumbersFailClosed() {
        for (location in
            listOf(
                "A.kt:-1",
                "A.kt:+1",
                "A.kt:0",
                "A.kt:1234567890",
                "A.kt:999999999999999999999",
            )) {
            assertEquals(
                location,
                OpenCodeExplainStackTraceContextError.INVALID_STACK_TRACE,
                build("java.lang.RuntimeException: x\n    at a.B($location)").error(),
            )
        }
    }

    @Test
    fun frameLimitHasAnExplicitBoundary() {
        val frames = { count: Int ->
            "java.lang.RuntimeException: x\n" +
                List(count) { "    at a.B(A.kt:${it + 1})" }.joinToString("\n")
        }
        assertTrue(build(frames(80)) is OpenCodeExplanation.Ready)
        assertEquals(
            OpenCodeExplainStackTraceContextError.TOO_MANY_FRAMES,
            build(frames(81)).error(),
        )
    }

    @Test
    fun fenceAndTotalPromptSizeCannotBeBrokenByTraceText() {
        val fenced = readyPrompt("java.lang.RuntimeException: ```\n    at a.B(A.kt:1)")
        assertTrue(fenced.contains("````text\n"))

        val expandingTrace = expandingStackTrace()
        assertTrue(expandingTrace.length <= OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS)
        assertEquals(
            OpenCodeExplainStackTraceContextError.PROMPT_TOO_LARGE,
            build(expandingTrace).error(),
        )
    }

    private fun build(selectedText: String?, redactions: List<String> = emptyList()) =
        buildOpenCodeExplainStackTraceContext(selectedText, redactions)

    private fun readyPrompt(selectedText: String, redactions: List<String> = emptyList()): String {
        val result = build(selectedText, redactions)
        assertTrue(result is OpenCodeExplanation.Ready)
        return (result as OpenCodeExplanation.Ready).prompt
    }

    private fun OpenCodeExplanation<OpenCodeExplainStackTraceContextError>.error() =
        (this as OpenCodeExplanation.Failed).error

    private fun createLink(link: Path, target: Path): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
}

// Tabs expand during normalization; the fence must also outgrow the longest backtick run.
internal fun expandingStackTrace(): String {
    val cause = "Caused by: java.lang.Exception: "
    val expandingLine = cause + "\t".repeat(4_000 - cause.length - 1) + "x"
    return (listOf("java.lang.RuntimeException: x", "    at a.B(A.kt:1)") +
            List(12) { expandingLine } +
            (cause + "`".repeat(1_850)))
        .joinToString("\n")
}
