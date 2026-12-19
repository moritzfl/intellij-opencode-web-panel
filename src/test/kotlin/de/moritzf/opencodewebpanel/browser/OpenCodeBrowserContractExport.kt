package de.moritzf.opencodewebpanel.browser

import com.google.gson.GsonBuilder
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeBrowserShortcutHandler
import java.nio.file.Files
import java.nio.file.Path

/** Used by scripts/check-browser-contract.mjs; never reconstruct Kotlin strings in the JS tests. */
object OpenCodeBrowserContractExport {
    @JvmStatic
    fun main(args: Array<String>) {
        val (directory, origin, output) = args
        /**
         * The plugin's real dispatch script for one command, using the production keybind
         * resolution (so an audit can never drift from what ships).
         */
        fun dispatch(command: OpenCodeBrowserCommand, requiredPageUrl: String? = null): String? {
            val keybinds = OpenCodeBrowserShortcutHandler.resolveOpenCodeKeybinds(command, null)
            return OpenCodeBrowserSnippets.buildShortcutDispatchScript(
                keybinds.newLayout,
                keybinds.classic,
                requiredPageUrl,
            )
        }
        val snippets =
            mapOf(
                "seed" to OpenCodeBrowserSnippets.buildOpenProjectScript(directory, origin),
                "sharedSeed" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "$directory/nested",
                        origin,
                        selectLegacyProject = false,
                        backendId = "service:contract",
                        sharedProjectID = "contractProjectID",
                        sharedProjectRoot = directory,
                    ),
                "sharedLegacySeed" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "$directory/nested",
                        origin,
                        backendId = "service:contract",
                        sharedProjectID = "contractProjectID",
                        sharedProjectRoot = directory,
                    ),
                "seedProjectIds" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        directory,
                        origin,
                        selectLegacyProject = false,
                        backendId = "native:browser-contract",
                    ),
                "runePermissionOwnerGuard" to
                    OpenCodeBrowserSnippets.buildRunePermissionOwnerGuardScript(
                        "native:browser-contract",
                        directory,
                    ),
                "runePermissionOwnerGuardOther" to
                    OpenCodeBrowserSnippets.buildRunePermissionOwnerGuardScript(
                        "native:other-contract",
                        directory,
                    ),
                "syncStorage" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "window.__storageReports.push(JSON.parse(payload))",
                    ),
                "drop" to
                    OpenCodeBrowserSnippets.buildDispatchDroppedFilesScript(
                        listOf(
                            OpenCodeServerProtocol.DroppedFilePayload(
                                name = "hello.txt",
                                mime = "text/plain",
                                lastModified = 123,
                                base64 = "aGVsbG8=",
                            ),
                        ),
                        textPlain = listOf("file:src/Main.kt"),
                        batchId = "drop-contract",
                        resultCallback = "window.__dropResult = accepted",
                    ),
                "capturePaste" to
                    OpenCodeBrowserSnippets.buildCaptureClipboardPasteScript(
                        "paste-contract",
                        enabled = true,
                    ),
                "guardedCapturePaste" to
                    OpenCodeBrowserSnippets.buildCaptureClipboardPasteScriptAtPage(
                        "paste-contract",
                        enabled = true,
                        requiredPageUrl = "FIXTURE_URL",
                    ),
                "guardedDrop" to
                    OpenCodeBrowserSnippets.buildDispatchDroppedFilesScriptAtPage(
                        emptyList(),
                        textPlain = listOf("file:src/Main.kt"),
                        batchId = "drop-contract",
                        resultCallback = "window.__dropResult = accepted",
                        requiredPageUrl = "FIXTURE_URL",
                    ),
                "paste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScript(
                        emptyList(),
                        "NEW",
                        emptyList(),
                        "paste-contract",
                        "window.__pasteResult = result",
                        enabled = true,
                    ),
                "mixedPaste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScript(
                        listOf(
                            OpenCodeServerProtocol.DroppedFilePayload(
                                name = "hello.txt",
                                mime = "text/plain",
                                lastModified = 123,
                                base64 = "aGVsbG8=",
                            ),
                        ),
                        null,
                        listOf("file:src/Main.kt"),
                        "paste-contract",
                        "window.__pasteResult = result",
                        enabled = true,
                    ),
                "filePaste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScript(
                        listOf(
                            OpenCodeServerProtocol.DroppedFilePayload(
                                name = "hello.txt",
                                mime = "text/plain",
                                lastModified = 123,
                                base64 = "aGVsbG8=",
                            ),
                        ),
                        null,
                        emptyList(),
                        "paste-contract",
                        "window.__pasteResult = result",
                        enabled = true,
                    ),
                "referenceTextPaste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScript(
                        emptyList(),
                        "NEW",
                        listOf("file:src/Main.kt"),
                        "paste-contract",
                        "window.__pasteResult = result",
                        enabled = true,
                    ),
                "guardedPaste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScriptAtPage(
                        emptyList(),
                        "NEW",
                        emptyList(),
                        "paste-contract",
                        "window.__pasteResult = result",
                        enabled = true,
                        requiredPageUrl = "FIXTURE_URL",
                    ),
                "nativePaste" to
                    OpenCodeBrowserSnippets.buildClipboardPasteScript(
                        emptyList(),
                        null,
                        emptyList(),
                        "paste-contract",
                        "window.__pasteResult = result",
                        enabled = true,
                        nativeFallback = true,
                    ),
                "files" to
                    OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                        directory,
                        enabled = true,
                        openFileCallback = "window.__fileCalls.push({href: rawHref, partID})",
                    ),
                "runeFiles" to
                    OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                        directory,
                        enabled = true,
                        openFileCallback =
                            "(() => { const data = typeof payload !== 'undefined' && payload ? JSON.parse(payload) : " +
                                "{ href: rawHref, basePath: directory, partID: partID, literal: false };" +
                                "window.__fileCalls.push({href: data.href, directory: data.basePath, " +
                                "partID: data.partID, literal: data.literal}); })()",
                        rune = true,
                    ),
                "runeExternal" to
                    OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = "window.__externalCalls.push(href)",
                        rune = true,
                    ),
                "code" to
                    OpenCodeBrowserSnippets.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = "window.__codeCalls.push(ref)",
                    ),
                "runeCode" to
                    OpenCodeBrowserSnippets.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = "window.__codeCalls.push(ref)",
                        rune = true,
                    ),
                "diffs" to
                    OpenCodeBrowserSnippets.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback =
                            "window.__diffCalls.push({messageID, filePath, partID, vcsMode, frontend})",
                    ),
                "runeDiffs" to
                    OpenCodeBrowserSnippets.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback =
                            "window.__diffCalls.push({messageID, filePath, partID, vcsMode, frontend})",
                        rune = true,
                    ),
                "chunks" to
                    OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                        enabled = true,
                        fatalCallback = "window.__chunkCalls.push(message)",
                    ),
                "watchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true),
                "pathHover" to
                    OpenCodeBrowserSnippets.buildPathHoverPreviewScript(
                        enabled = true,
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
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
                "promotions" to
                    OpenCodeBrowserSnippets.buildHidePromotionalTipsScript(enabled = true),
                "clearStorage" to OpenCodeBrowserSnippets.buildClearOpenCodeWebStateScript(),
                "cursor" to
                    OpenCodeBrowserSnippets.buildCursorMirrorScript(
                        enabled = true,
                        cursorCallback = "window.__cursors.push(payload)",
                    ),
                "heartbeat" to
                    OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                        enabled = true,
                        heartbeatCallback = "window.__heartbeats.push(visibility)",
                    ),
                "responseModel" to
                    OpenCodeBrowserSnippets.buildResponseModelLabelScript(enabled = true),
                "runeResponseModel" to
                    OpenCodeBrowserSnippets.buildResponseModelLabelScript(
                        enabled = true,
                        rune = true,
                    ),
                "nativeWatchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(
                        enabled = true,
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    ),
                "sharedAutoAcceptDispatch" to
                    dispatch(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, "FIXTURE_URL"),
                "autoAcceptState" to
                    OpenCodeBrowserSnippets.buildAutoAcceptStateScript(
                        "window.__states.push(state)",
                        projectID = "FIXTURE_PROJECT_ID",
                    ),
                "runeAutoAcceptState" to
                    OpenCodeBrowserSnippets.buildAutoAcceptStateScriptAtFrontend(
                        "window.__states.push(state)",
                        projectID = "FIXTURE_PROJECT_ID",
                        rune = true,
                    ),
                "commands" to
                    OpenCodeBrowserCommand.entries.associate { command ->
                        command.intellijActionID.substringAfterLast('.') to dispatch(command)
                    },
                "runeCommands" to
                    OpenCodeBrowserCommand.entries.associate { command ->
                        val bindings =
                            command.newLayoutBindings.map { binding ->
                                val commandID =
                                    if (command == OpenCodeBrowserCommand.CANCEL_OR_STOP)
                                        "prompt.stop"
                                    else binding.commandID
                                commandID to binding.defaultKeybind
                            }
                        command.intellijActionID.substringAfterLast('.') to
                            OpenCodeBrowserSnippets.buildRuneShortcutDispatchScript(bindings)
                    },
            )
        val target = Path.of(output)
        Files.createDirectories(target.parent)
        Files.writeString(target, GsonBuilder().serializeNulls().create().toJson(snippets))
    }
}
