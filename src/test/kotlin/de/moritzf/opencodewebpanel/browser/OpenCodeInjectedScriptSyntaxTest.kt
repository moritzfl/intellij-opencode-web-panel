package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.io.File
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
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "/tmp/$hostile",
                        "http://127.0.0.1:60482/",
                    ),
                "fileLink" to
                    OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                        "/tmp/$hostile",
                        enabled = true,
                        openFileCallback = callback,
                    ),
                "externalLink" to
                    OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = callback,
                    ),
                "restoreStorage" to
                    OpenCodeBrowserSnippets.buildRestoreOpenCodeLocalStorageScript(
                        """{"settings.v3":"{\\"x\\":1}"}""",
                    ),
                "syncStorage" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(callback),
                "clearStorage" to OpenCodeBrowserSnippets.buildClearOpenCodeWebStateScript(),
                "drop" to
                    OpenCodeBrowserSnippets.buildDispatchDroppedFilesScript(
                        listOf(dropped),
                        textPlain = listOf("file:$hostile", "line\n$hostile"),
                    ),
                "compact" to
                    OpenCodeBrowserSnippets.buildCompactLayoutScript(
                        true,
                        OpenCodeWireProtocol.V1_18,
                    ),
                "fullWidth" to
                    OpenCodeBrowserSnippets.buildCompactLayoutScript(
                        true,
                        OpenCodeWireProtocol.V2_CLI,
                    ),
                "hideWebsite" to
                    OpenCodeBrowserSnippets.buildHideWebsiteButtonScript(enabled = true),
                "promotions" to
                    OpenCodeBrowserSnippets.buildHidePromotionalTipsScript(enabled = true),
                "pathHover" to OpenCodeBrowserSnippets.buildPathHoverPreviewScript(enabled = true),
                "responseModel" to
                    OpenCodeBrowserSnippets.buildResponseModelLabelScript(enabled = true),
                "eventWatchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true),
                "forceReconnect" to OpenCodeBrowserSnippets.buildForceEventReconnectScript(),
                "chunkLoad" to
                    OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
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
                    OpenCodeBrowserSnippets.buildProjectSwitchPromptSuppressionScript(
                        enabled = true,
                    ),
                "cursor" to
                    OpenCodeBrowserSnippets.buildCursorMirrorScript(
                        enabled = true,
                        cursorCallback = callback,
                    ),
                "pasteCapture" to
                    OpenCodeBrowserSnippets.buildCaptureClipboardPasteScript(
                        hostile,
                        enabled = true,
                    ),
                "paste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScript(
                        listOf(dropped),
                        hostile,
                        listOf("file:$hostile"),
                        hostile,
                        callback,
                        enabled = true,
                    ),
                "codeNav" to
                    OpenCodeBrowserSnippets.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = callback,
                    ),
                "diffNav" to
                    OpenCodeBrowserSnippets.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = callback,
                    ),
                "shortcuts" to
                    OpenCodeBrowserSnippets.buildShortcutDispatchScript(
                        listOf("Mod+Shift+'"),
                        listOf("Mod+N"),
                    ),
                "runeFileLink" to
                    OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                        "/tmp/$hostile",
                        enabled = true,
                        openFileCallback = callback,
                        rune = true,
                    ),
                "runeExternalLink" to
                    OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = callback,
                        rune = true,
                    ),
                "runeCodeNav" to
                    OpenCodeBrowserSnippets.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = callback,
                        rune = true,
                    ),
                "runeResponseModel" to
                    OpenCodeBrowserSnippets.buildResponseModelLabelScript(
                        enabled = true,
                        rune = true,
                    ),
                "runePathHover" to
                    OpenCodeBrowserSnippets.buildPathHoverPreviewScript(
                        enabled = true,
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
                        rune = true,
                    ),
                "runeDiffNav" to
                    OpenCodeBrowserSnippets.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = callback,
                        rune = true,
                    ),
                "runeShortcuts" to
                    OpenCodeBrowserSnippets.buildRuneShortcutDispatchScript(
                        listOf("tab.new" to "mod+n,mod+t"),
                    ),
            )
            .map { (name, script) ->
                name to requireNotNull(script) { "Enabled injection missing: $name" }
            }
    }

    private fun nodeExecutable(): String? {
        val names =
            if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                listOf("node.exe", "node")
            } else {
                listOf("node")
            }
        return System.getenv("PATH")
            .orEmpty()
            .split(File.pathSeparator)
            .asSequence()
            .flatMap { dir -> names.asSequence().map { File(dir, it) } }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.absolutePath
    }
}
