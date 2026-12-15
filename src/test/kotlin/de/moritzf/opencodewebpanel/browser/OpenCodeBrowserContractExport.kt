package de.moritzf.opencodewebpanel.browser

import com.google.gson.GsonBuilder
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
                "capturePaste" to
                    OpenCodeBrowserSnippets.buildCaptureClipboardPasteScript(
                        "paste-contract",
                        enabled = true,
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
                "code" to
                    OpenCodeBrowserSnippets.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = "window.__codeCalls.push(ref)",
                    ),
                "diffs" to
                    OpenCodeBrowserSnippets.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback =
                            "window.__diffCalls.push({messageID, filePath, partID, vcsMode})",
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
                "responseModel" to
                    OpenCodeBrowserSnippets.buildResponseModelLabelScript(enabled = true),
                "nativeWatchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(
                        enabled = true,
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    ),
                "toggleAutoAcceptDispatch" to dispatch(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT),
                "sharedAutoAcceptDispatch" to
                    dispatch(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, "FIXTURE_URL"),
                "autoAcceptState" to
                    OpenCodeBrowserSnippets.buildAutoAcceptStateScript(
                        "window.__states.push(state)",
                        projectID = "FIXTURE_PROJECT_ID",
                    ),
                // Real generated dispatch scripts for the shortcut audit (one per candidate).
                "dispatchSettings" to dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS),
                "dispatchSearch" to dispatch(OpenCodeBrowserCommand.SEARCH_SESSIONS),
                "dispatchReview" to dispatch(OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL),
                "dispatchJump" to dispatch(OpenCodeBrowserCommand.JUMP_TO_MESSAGE),
                "dispatchOpenFile" to dispatch(OpenCodeBrowserCommand.OPEN_FILE),
                "dispatchNewTab" to dispatch(OpenCodeBrowserCommand.NEW_SESSION),
                "dispatchCloseTab" to dispatch(OpenCodeBrowserCommand.CLOSE_TAB),
            )
        val target = Path.of(output)
        Files.createDirectories(target.parent)
        Files.writeString(target, GsonBuilder().serializeNulls().create().toJson(snippets))
    }
}
