package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * `contains(...)` checks do not catch a broken template. Parse every generated injection with Node
 * when it is on PATH so a quote, brace, or template-literal mistake fails here.
 */
class OpenCodeInjectedScriptSyntaxTest {
    @Test
    fun generatedInjectionScriptsAreValidJavaScript() {
        val scripts = generatedScripts()
        val node = nodeExecutable()
        assumeTrue("node is not on PATH; skipping injected-script syntax check", node != null)

        val failures = mutableListOf<String>()
        for ((name, script) in scripts) {
            val file = Files.createTempFile("opencode-snippet-$name-", ".js")
            try {
                Files.writeString(file, script)
                val process =
                    ProcessBuilder(node, "--check", file.toString())
                        .redirectErrorStream(true)
                        .start()
                val output = process.inputStream.bufferedReader().readText()
                val finished = process.waitFor(15, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    failures += "$name: node --check timed out"
                } else if (process.exitValue() != 0) {
                    failures += "$name: $output"
                }
            } finally {
                Files.deleteIfExists(file)
            }
        }
        if (failures.isNotEmpty()) {
            fail(failures.joinToString("\n"))
        }
        assertEquals(0, failures.size)
    }

    private fun generatedScripts(): List<Pair<String, String>> {
        val hostile = "proj'\\\"\${not}\n</script>\u2028"
        val callback = "window.intellijCallback(${"'payload'"})"
        val dropped =
            OpenCodeServerProtocol.DroppedFilePayload(
                name = "hello 'world'.txt",
                mime = "text/plain",
                lastModified = 123,
                base64 = "aGVsbG8=",
            )
        return listOf(
                "openProject" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        "/tmp/$hostile",
                        "http://127.0.0.1:60482/",
                    ),
                "fileLink" to
                    OpenCodeSolidFrontend.buildFileLinkHandlerScript(
                        "/tmp/$hostile",
                        enabled = true,
                        openFileCallback = callback,
                        version = "2.5.1",
                    ),
                "classicFileLink" to
                    OpenCodeSolidFrontend.buildFileLinkHandlerScript(
                        "/tmp/$hostile",
                        enabled = true,
                        openFileCallback = callback,
                        version = "1.18.0",
                    ),
                "externalLink" to
                    OpenCodeSolidFrontend.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = callback,
                    ),
                "restoreStorage" to
                    OpenCodeSolidFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        """{"settings.v3":"{\\"x\\":1}"}""",
                    ),
                "syncStorage" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(callback),
                "clearStorage" to OpenCodeBrowserSnippets.buildClearOpenCodeWebStateScript(),
                "drop" to
                    OpenCodeSolidFrontend.clipboard.buildDispatchDroppedFilesScript(
                        listOf(dropped),
                        textPlain = listOf("file:$hostile", "line\n$hostile"),
                    ),
                "runeDrop" to
                    OpenCodeRuneFrontend.clipboard.buildDispatchDroppedFilesScript(
                        listOf(dropped),
                        textPlain = listOf("file:$hostile", "line\n$hostile"),
                        requiredPageUrl = hostile,
                    ),
                "compact" to
                    OpenCodeSolidFrontend.layout.buildCompactLayoutScript(
                        true,
                        OpenCodeWireProtocol.V1_18,
                    ),
                "fullWidth" to
                    OpenCodeSolidFrontend.layout.buildCompactLayoutScript(
                        true,
                        OpenCodeWireProtocol.V2_CLI,
                    ),
                "hideWebsite" to
                    OpenCodeSolidFrontend.layout.buildHideWebsiteButtonScript(enabled = true),
                "promotions" to
                    OpenCodeBrowserSnippets.buildHidePromotionalTipsScript(enabled = true),
                "pathHover" to
                    OpenCodeSolidFrontend.layout.buildPathHoverPreviewScript(enabled = true),
                "responseModel" to
                    OpenCodeSolidFrontend.buildResponseModelLabelScript(enabled = true),
                "eventWatchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true),
                "forceReconnect" to OpenCodeBrowserSnippets.buildForceEventReconnectScript(),
                "invalidateNavigation" to
                    OpenCodeBrowserSnippets.buildInvalidateNavigationScript(true),
                "chunkLoad" to
                    OpenCodeSolidFrontend.chunkRecovery.buildScript(
                        enabled = true,
                        fatalCallback = callback,
                    ),
                "runeChunkLoad" to
                    OpenCodeRuneFrontend.chunkRecovery.buildScript(
                        enabled = true,
                        fatalCallback = callback,
                    ),
                "heartbeat" to
                    OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                        enabled = true,
                        heartbeatCallback = callback,
                    ),
                "raster" to OpenCodeBrowserSnippets.buildViewportRasterNudgeScript(),
                "projectSwitch" to
                    OpenCodeSolidFrontend.layout.buildProjectSwitchPromptSuppressionScript(
                        enabled = true,
                    ),
                "cursor" to
                    OpenCodeBrowserSnippets.buildCursorMirrorScript(
                        enabled = true,
                        cursorCallback = callback,
                    ),
                "pasteCapture" to
                    OpenCodeSolidFrontend.clipboard.buildCaptureClipboardPasteScript(
                        hostile,
                        enabled = true,
                    ),
                "paste" to
                    OpenCodeSolidFrontend.clipboard.buildClipboardPasteScript(
                        listOf(dropped),
                        hostile,
                        listOf("file:$hostile"),
                        hostile,
                        callback,
                        enabled = true,
                    ),
                "runePaste" to
                    OpenCodeRuneFrontend.clipboard.buildClipboardPasteScript(
                        listOf(dropped),
                        hostile,
                        listOf("file:$hostile"),
                        hostile,
                        callback,
                        enabled = true,
                    ),
                "codeNav" to
                    OpenCodeSolidFrontend.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = callback,
                    ),
                "diffNav" to
                    OpenCodeSolidFrontend.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = callback,
                        version = "2.5.1",
                    ),
                "classicDiffNav" to
                    OpenCodeSolidFrontend.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = callback,
                        version = "1.18.0",
                    ),
                "shortcuts" to
                    OpenCodeSolidFrontend.shortcuts.buildShortcutDispatchScript(
                        listOf("Mod+Shift+'"),
                        listOf("Mod+N"),
                    ),
                "runeFileLink" to
                    OpenCodeRuneFrontend.buildFileLinkHandlerScript(
                        "/tmp/$hostile",
                        enabled = true,
                        openFileCallback = callback,
                    ),
                "runeExternalLink" to
                    OpenCodeRuneFrontend.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = callback,
                    ),
                "runeCodeNav" to
                    OpenCodeRuneFrontend.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = callback,
                    ),
                "runeResponseModel" to
                    OpenCodeRuneFrontend.buildResponseModelLabelScript(enabled = true),
                "runeDiffNav" to
                    OpenCodeRuneFrontend.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = callback,
                    ),
                "runeShortcuts" to
                    OpenCodeRuneFrontend.shortcuts.buildDispatchScript(
                        OpenCodeBrowserCommand.NEW_SESSION,
                    ),
                "runeDraftShortcuts" to
                    OpenCodeRuneFrontend.shortcuts.buildDispatchScript(
                        OpenCodeBrowserCommand.CHOOSE_BRANCH,
                        requiredPageUrl = hostile,
                    ),
            )
            .map { (name, script) ->
                name to requireNotNull(script) { "Enabled injection missing: $name" }
            }
    }
}
