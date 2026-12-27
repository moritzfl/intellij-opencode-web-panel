package de.moritzf.opencodewebpanel.browser

import com.google.gson.GsonBuilder
import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.nio.file.Files
import java.nio.file.Path

/** Used by scripts/check-browser-contract.mjs; never reconstruct Kotlin strings in the JS tests. */
object OpenCodeBrowserContractExport {
    @JvmStatic
    fun main(args: Array<String>) {
        val (directory, origin, output) = args
        fun commands(frontend: OpenCodeFrontend) =
            OpenCodeBrowserCommand.entries.associate { command ->
                command.intellijActionID.substringAfterLast('.') to
                    frontend.shortcuts.buildDispatchScript(command)
            }
        fun solidDiffs(version: String) =
            OpenCodeSolidFrontend.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__diffCalls.push(diffTarget)",
                version = version,
            )
        fun solidFiles(version: String) =
            OpenCodeSolidFrontend.buildFileLinkHandlerScript(
                directory,
                enabled = true,
                openFileCallback = "window.__fileCalls.push(JSON.parse(payload))",
                version = version,
            )
        val snippets =
            mapOf(
                "seed" to OpenCodeSolidFrontend.storage.buildOpenProjectScript(directory, origin),
                "sharedSeed" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        "$directory/nested",
                        origin,
                        selectLegacyProject = false,
                        backendId = "service:contract",
                        sharedProjectID = "contractProjectID",
                        sharedProjectRoot = directory,
                    ),
                "sharedLegacySeed" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        "$directory/nested",
                        origin,
                        backendId = "service:contract",
                        sharedProjectID = "contractProjectID",
                        sharedProjectRoot = directory,
                    ),
                "seedProjectIds" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        directory,
                        origin,
                        selectLegacyProject = false,
                        backendId = "native:browser-contract",
                    ),
                "runePermissionOwnerGuard" to
                    OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript(
                        "native:browser-contract",
                        directory,
                        origin,
                    ),
                "runePermissionOwnerGuardOther" to
                    OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript(
                        "native:other-contract",
                        directory,
                        origin,
                    ),
                "syncStorage" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "window.__storageReports.push(JSON.parse(payload))",
                    ),
                "solidClipboard" to clipboard(OpenCodeSolidFrontend),
                "runeClipboard" to clipboard(OpenCodeRuneFrontend),
                "files" to solidFiles("2.2.0"),
                "classicFiles" to solidFiles("1.18.0"),
                "runeFiles" to
                    OpenCodeRuneFrontend.buildFileLinkHandlerScript(
                        directory,
                        enabled = true,
                        openFileCallback =
                            "(() => { const data = JSON.parse(payload);" +
                                "window.__fileCalls.push({href: data.href, directory: data.basePath, " +
                                "partID: data.partID, literal: data.literal, markdown: data.markdown}); })()",
                    ),
                "external" to
                    OpenCodeSolidFrontend.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = "window.__externalCalls.push(href)",
                    ),
                "runeExternal" to
                    OpenCodeRuneFrontend.buildExternalLinkHandlerScript(
                        enabled = true,
                        openExternalCallback = "window.__externalCalls.push(href)",
                    ),
                "code" to
                    OpenCodeSolidFrontend.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = "window.__codeCalls.push(ref)",
                    ),
                "runeCode" to
                    OpenCodeRuneFrontend.buildCodeNavigationScript(
                        enabled = true,
                        openCodeCallback = "window.__codeCalls.push(ref)",
                    ),
                "diffs" to solidDiffs("2.2.0"),
                "extensionDiffs" to solidDiffs("2.0.22"),
                "layoutDiffs" to solidDiffs("2.0.21"),
                "classicDiffs" to solidDiffs("1.18.0"),
                "runeDiffs" to
                    OpenCodeRuneFrontend.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = "window.__diffCalls.push(diffTarget)",
                    ),
                "runeDiffsSoloWait" to
                    OpenCodeRuneFrontend.buildDiffNavigationScript(
                        enabled = true,
                        openDiffCallback = "window.__diffCalls.push(diffTarget)",
                        version = "2.6.6",
                    ),
                "invalidateNavigation" to
                    OpenCodeBrowserSnippets.buildInvalidateNavigationScript(true),
                "chunks" to
                    OpenCodeSolidFrontend.chunkRecovery.buildScript(
                        enabled = true,
                        fatalCallback = "window.__chunkCalls.push(message)",
                    ),
                "runeChunks" to
                    OpenCodeRuneFrontend.chunkRecovery.buildScript(
                        enabled = true,
                        fatalCallback = "window.__chunkCalls.push(message)",
                    ),
                "watchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true),
                "pathHover" to
                    OpenCodeSolidFrontend.layout.buildPathHoverPreviewScript(
                        enabled = true,
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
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
                    OpenCodeSolidFrontend.buildResponseModelLabelScript(enabled = true),
                "nativeWatchdog" to
                    OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(
                        enabled = true,
                        wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    ),
                "sharedAutoAcceptDispatch" to
                    OpenCodeSolidFrontend.shortcuts.buildDispatchScript(
                        OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT,
                        "FIXTURE_URL",
                    ),
                "autoAcceptState" to
                    OpenCodeSolidFrontend.storage.buildAutoAcceptStateScript(
                        "window.__states.push(state)",
                        projectID = "FIXTURE_PROJECT_ID",
                    ),
                "runeAutoAcceptState" to
                    OpenCodeRuneFrontend.storage.buildAutoAcceptStateScript(
                        "window.__states.push(state)",
                        projectID = "FIXTURE_PROJECT_ID",
                    ),
                "commands" to commands(OpenCodeSolidFrontend),
                "runeCommands" to commands(OpenCodeRuneFrontend),
            )
        val target = Path.of(output)
        Files.createDirectories(target.parent)
        Files.writeString(target, GsonBuilder().serializeNulls().create().toJson(snippets))
    }

    private fun clipboard(frontend: OpenCodeFrontend): Map<String, String?> {
        val clipboard = frontend.clipboard
        val files =
            listOf(
                OpenCodeServerProtocol.DroppedFilePayload(
                    "hello.txt",
                    "text/plain",
                    123,
                    "aGVsbG8=",
                ),
            )
        val references = listOf("file:src/Main.kt")
        val id = "paste-contract"
        fun paste(
            text: String? = null,
            file: Boolean = false,
            reference: Boolean = false,
            native: Boolean = false,
            url: String? = null,
        ) =
            clipboard.buildClipboardPasteScript(
                if (file) files else emptyList(),
                text,
                if (reference) references else emptyList(),
                id,
                "window.__pasteResult = result",
                enabled = true,
                nativeFallback = native,
                requiredPageUrl = url,
            )
        fun drop(text: List<String>, file: Boolean = false, url: String? = null) =
            clipboard.buildDispatchDroppedFilesScript(
                if (file) files else emptyList(),
                textPlain = text,
                batchId = "drop-contract",
                resultCallback = "window.__dropResult = accepted",
                requiredPageUrl = url,
            )
        return mapOf(
            "capturePaste" to clipboard.buildCaptureClipboardPasteScript(id, enabled = true),
            "guardedCapturePaste" to
                clipboard.buildCaptureClipboardPasteScript(id, true, "FIXTURE_URL"),
            "paste" to paste("NEW"),
            "mixedPaste" to paste(file = true, reference = true),
            "filePaste" to paste(file = true),
            "referenceTextPaste" to paste("NEW", reference = true),
            "guardedPaste" to paste("NEW", url = "FIXTURE_URL"),
            "nativePaste" to paste(native = true),
            "chat" to drop(listOf("from IDE")),
            "drop" to drop(references, file = true),
            "guardedDrop" to drop(references, url = "FIXTURE_URL"),
        )
    }
}
