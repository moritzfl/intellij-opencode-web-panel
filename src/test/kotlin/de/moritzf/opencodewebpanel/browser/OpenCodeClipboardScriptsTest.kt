package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Builder safeguards and external contracts; DOM behavior lives in scripts/browser-contract.js. */
class OpenCodeClipboardScriptsTest {
    private val clipboard = OpenCodeSolidFrontend.clipboard

    @Test
    fun draftActionsRequireAnAcknowledgementChannelAndStayWithinTheirClient() {
        fun build(
            frontend: OpenCodeFrontend,
            enabled: Boolean = true,
            callback: String? = "window.result = [attemptId, result]",
            directory: String? = null,
            home: OpenCodeWireProtocol? = null,
            validForMillis: Int = 3_000,
        ) =
            frontend.clipboard.buildAddToDraftScript(
                "file:src/A'B.kt",
                "batch",
                "attempt",
                callback,
                "http://example.test/new-session?draftId=one",
                enabled,
                startedAtMillis = 1,
                validForMillis = validForMillis,
                draftDirectory = directory,
                invocationId = "action",
                homeProtocol = home,
            )
        for (frontend in listOf(OpenCodeRuneFrontend, OpenCodeSolidFrontend)) {
            assertNull(frontend.clipboard.buildDraftActivityScript(enabled = false))
            assertNull(build(frontend, enabled = false))
            assertNull(build(frontend, callback = null))
            assertNull(build(frontend, validForMillis = 0))
            val script = build(frontend)!!
            assertTrue(script.contains("file:src/A\\'B.kt"))
            assertTrue(script.contains("location.href !== route"))
            assertFalse(script.contains("KeyboardEvent"))
            assertFalse(script.contains("localStorage"))
        }
        val rune = build(OpenCodeRuneFrontend, directory = "/project")!!
        assertTrue(rune.contains("mention-file:"))
        assertFalse(rune.contains("new DragEvent"))
        assertTrue(rune.contains("opencode.window."))
        assertTrue(rune.contains("sessionStorage.getItem"))
        assertFalse(rune.contains("setItem("))
        assertFalse(rune.contains("opencode.window.browser.dat:tabs"))
        val solid = build(OpenCodeSolidFrontend, directory = "/project")!!
        assertTrue(solid.contains("opencode.window.browser.dat:tabs"))
        assertTrue(solid.contains("new DragEvent"))
        assertFalse(solid.contains("data-rune"))
        for (protocol in listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V2_CLI)) {
            assertNull(build(OpenCodeRuneFrontend, home = protocol))
            assertNull(build(OpenCodeSolidFrontend, enabled = false, home = protocol))
            val home = build(OpenCodeSolidFrontend, home = protocol)!!
            assertTrue(home.contains("home-new-session"))
            assertTrue(home.contains("modulepreload") == (protocol == OpenCodeWireProtocol.V2_CLI))
            assertFalse(home.contains("file:src/"))
            assertFalse(home.contains("new ClipboardEvent"))
            assertFalse(home.contains("setItem("))
        }
    }

    @Test
    fun composersUseOnlyTheirOwnClientAndDoNotDependOnTranslatedLabels() {
        fun script(frontend: OpenCodeFrontend) =
            frontend.clipboard.buildDispatchDroppedFilesScript(emptyList(), listOf("example"))!!
        val rune = script(OpenCodeRuneFrontend)
        val solid = script(OpenCodeSolidFrontend)
        assertTrue(rune.contains("canvas[data-rune-canvas]"))
        assertFalse(rune.contains("composer-editor"))
        assertFalse(rune.contains("textarea[aria-label="))
        assertFalse(solid.contains("data-rune"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptCreatesBrowserDropEvent() {
        val script =
            clipboard.buildDispatchDroppedFilesScript(
                listOf(
                    OpenCodeServerProtocol.DroppedFilePayload(
                        name = "hello 'world'.txt",
                        mime = "text/plain",
                        lastModified = 123,
                        base64 = "aGVsbG8=",
                    ),
                ),
            )!!

        assertTrue(script.contains("new DataTransfer()"))
        assertTrue(script.contains("new File([decode(entry.base64)], entry.name"))
        assertTrue(script.contains("[data-component=\"prompt-input\"][contenteditable=\"true\"]"))
        assertTrue(
            script.contains("[data-component=\"composer-editor\"][contenteditable=\"true\"]"),
        )
        assertTrue(script.contains("const event = new DragEvent('drop'"))
        assertTrue(script.contains("return event.defaultPrevented"))
        assertTrue(script.contains("hello \\'world\\'.txt"))
        assertTrue(script.contains("aGVsbG8="))
        assertTrue(script.contains("const focusPrompt = false"))
        assertTrue(script.contains("if (focusPrompt)"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptFocusesPromptOnlyWhenRequested() {
        val script =
            clipboard.buildDispatchDroppedFilesScript(
                emptyList(),
                textPlain = listOf("file:src/main/App.kt"),
                enabled = true,
                focusPrompt = true,
            )!!

        assertTrue(script.contains("const focusPrompt = true"))
        assertTrue(script.contains("if (focusPrompt)"))
        assertTrue(script.contains("target.focus()"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptEscapesUnsafeCharactersInFileNames() {
        val script =
            clipboard.buildDispatchDroppedFilesScript(
                listOf(
                    OpenCodeServerProtocol.DroppedFilePayload(
                        name = "a<b\u2028c\u2029d\u0000e",
                        mime = "text/plain",
                        lastModified = 1,
                        base64 = "aGVsbG8=",
                    ),
                ),
            )!!

        assertTrue(script.contains("a\\u003Cb\\u2028c\\u2029d\\u0000e"))
        assertFalse(script.contains("a<b"))
        assertFalse(script.contains("\u2028"))
        assertFalse(script.contains("\u0000"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptCanForwardTextPlainDropData() {
        val script =
            clipboard.buildDispatchDroppedFilesScript(
                emptyList(),
                textPlain = listOf("file:src/main/App.kt"),
                enabled = true,
            )!!

        assertTrue(script.contains("transfer.setData('text/plain', 'file:src/main/App.kt')"))
        assertTrue(script.contains("const event = new DragEvent('drop'"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptDispatchesTextPlainDropsSeparately() {
        val script =
            clipboard.buildDispatchDroppedFilesScript(
                emptyList(),
                textPlain = listOf("file:CHANGELOG.md", "file:gradle.properties"),
                enabled = true,
            )!!

        assertTrue(
            script.contains(
                "results.push(dispatchDrop((transfer) => transfer.setData('text/plain', 'file:CHANGELOG.md')))",
            ),
        )
        assertTrue(
            script.contains(
                "results.push(dispatchDrop((transfer) => transfer.setData('text/plain', 'file:gradle.properties')))",
            ),
        )
    }

    @Test
    fun buildDispatchDroppedFilesScriptPastesGenericTextAndReportsAcceptance() {
        val script =
            clipboard.buildDispatchDroppedFilesScript(
                emptyList(),
                textPlain = listOf("selected code"),
                batchId = "chat-1",
                resultCallback = "window.intellijResult(batchId, accepted)",
            )!!

        assertTrue(script.contains("new ClipboardEvent('paste'"))
        assertTrue(script.contains("results.push(dispatchPaste('selected code'))"))
        assertTrue(script.contains("const batchId = 'chat-1'"))
        assertTrue(script.contains("window.intellijResult(batchId, accepted)"))
        assertTrue(script.contains("results.every(Boolean)"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptPastesMultilineSelectionBeginningWithFileReference() {
        val selection =
            """
            |file:src/main/App.kt
            |src/main/App.kt lines 1-2:
            |```kotlin
            |fun main() = Unit
            |```
            """
                .trimMargin()

        val script =
            clipboard.buildDispatchDroppedFilesScript(
                emptyList(),
                textPlain = listOf(selection),
            )!!

        assertTrue(script.contains("results.push(dispatchPaste('file:src/main/App.kt\\n"))
        assertFalse(script.contains("transfer.setData('text/plain', 'file:src/main/App.kt\\n"))
    }

    @Test
    fun buildDispatchDroppedFilesScriptIsMissingWithoutFiles() {
        assertNull(clipboard.buildDispatchDroppedFilesScript(emptyList()))
        assertNull(
            clipboard.buildDispatchDroppedFilesScript(
                emptyList(),
                textPlain = emptyList(),
                enabled = true,
            ),
        )
    }

    @Test
    fun buildDispatchDroppedFilesScriptIsMissingWhenDisabled() {
        assertNull(
            clipboard.buildDispatchDroppedFilesScript(
                listOf(
                    OpenCodeServerProtocol.DroppedFilePayload(
                        name = "hello.txt",
                        mime = "text/plain",
                        lastModified = 123,
                        base64 = "aGVsbG8=",
                    ),
                ),
                enabled = false,
            ),
        )
    }

    @Test
    fun clipboardScriptsAreMissingWhenDisabled() {
        assertNull(
            clipboard.buildCaptureClipboardPasteScript("paste-1", enabled = false),
        )
        assertNull(
            clipboard.buildClipboardPasteScript(
                emptyList(),
                "text",
                emptyList(),
                "paste-1",
                "callback(result)",
                enabled = false,
            ),
        )
    }

    @Test
    fun clipboardBridgeRequiresResultChannelForNativeFallback() {
        assertNull(
            clipboard.buildClipboardPasteScript(
                emptyList(),
                "text",
                emptyList(),
                "paste-1",
                null,
                enabled = true,
            ),
        )
    }
}
