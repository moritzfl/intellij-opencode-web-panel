package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneShortcutScripts
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeAppearanceScripts
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeClipboardScripts
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeRecoveryScripts
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeStorageScripts
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeNavigationScripts
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol

internal object OpenCodeBrowserSnippets {

    const val EVENT_STREAM_STALL_TIMEOUT_MILLIS =
        OpenCodeBrowserScriptSupport.EVENT_STREAM_STALL_TIMEOUT_MILLIS
    const val MIN_EVENT_STREAM_STALL_TIMEOUT_MILLIS =
        OpenCodeBrowserScriptSupport.MIN_EVENT_STREAM_STALL_TIMEOUT_MILLIS

    /** Both frontends speak CLI 2.x. Older servers without a version use the original Solid UI. */
    fun frontend(version: String?): OpenCodeFrontend =
        if (OpenCodeServerProtocol.isRuneWebUi(version)) OpenCodeRuneFrontend
        else OpenCodeSolidFrontend

    /**
     * Maps a CSS cursor computed value to the closest AWT predefined cursor type. Custom `url(...)`
     * cursors resolve through their keyword fallback; CSS values without an AWT counterpart (help,
     * copy, zoom-in, ...) fall back to the default arrow.
     */
    fun awtCursorTypeForCss(cssCursor: String?): Int =
        OpenCodeAppearanceScripts.awtCursorTypeForCss(cssCursor)

    /**
     * Seeds the opencode SPA's project state for [projectBasePath].
     *
     * Seed before the SPA reads localStorage. CLI 2.2+ migrates the projects entry into its own
     * used-project list and ignores the old directory-based `lastProject`.
     *
     * Auto-port loopback origins are reused across IDE projects. OpenCode 2 persists session tabs
     * by origin (`opencode.window.browser.dat:tabs`), so a previous occupant's `ses_` ids reopen as
     * "This session cannot be found". Drop stale tabs when the origin's directory changes. Pass
     * [backendId] for CLI 2.x to also isolate native auto-accept choices across origin
     * reassignments.
     */
    fun buildOpenProjectScript(
        projectBasePath: String?,
        serverUrl: String? = null,
        selectLegacyProject: Boolean = true,
        backendId: String? = null,
        sharedProjectID: String? = null,
        sharedProjectRoot: String? = null,
    ): String? =
        OpenCodeStorageScripts.buildOpenProjectScript(
            projectBasePath,
            serverUrl,
            selectLegacyProject,
            backendId,
            sharedProjectID,
            sharedProjectRoot,
        )

    fun buildRunePermissionOwnerGuardScript(
        backendId: String?,
        canonicalDirectory: String?,
    ): String? =
        OpenCodeStorageScripts.buildRunePermissionOwnerGuardScript(backendId, canonicalDirectory)

    /**
     * User-invoked escape hatch (not an injection feature): wipes the page's localStorage and
     * sessionStorage so a bad persisted value — a corrupt seeded project state or a mirrored
     * snapshot that keeps getting restored — can be cleared without digging into the JCEF profile.
     * The caller clears the IDE-side snapshot and reloads the page afterwards.
     */
    fun buildClearOpenCodeWebStateScript(): String =
        OpenCodeStorageScripts.buildClearOpenCodeWebStateScript()

    fun buildRestoreOpenCodeLocalStorageScript(snapshot: String?): String? =
        OpenCodeStorageScripts.buildRestoreOpenCodeLocalStorageScript(snapshot)

    fun buildRestoreOpenCodeLocalStorageScriptAtFrontend(
        snapshot: String?,
        rune: Boolean,
    ): String? =
        OpenCodeStorageScripts.buildRestoreOpenCodeLocalStorageScriptAtFrontend(snapshot, rune)

    fun buildSyncOpenCodeLocalStorageScript(openStorageCallback: String?): String? =
        OpenCodeStorageScripts.buildSyncOpenCodeLocalStorageScript(openStorageCallback)

    /** Reports OpenCode 2's native auto-accept state using the original Solid/V3 reader. */
    fun buildAutoAcceptStateScript(stateCallback: String?, projectID: String? = null): String? =
        OpenCodeStorageScripts.buildAutoAcceptStateScript(stateCallback, projectID)

    /** Reports Auto-Accept using the selected frontend's authoritative settings documents. */
    fun buildAutoAcceptStateScriptAtFrontend(
        stateCallback: String?,
        projectID: String? = null,
        rune: Boolean = false,
    ): String? =
        OpenCodeStorageScripts.buildAutoAcceptStateScriptAtFrontend(stateCallback, projectID, rune)

    /** Dispatches a remapped IntelliJ action through OpenCode's current page-local command map. */
    fun buildShortcutDispatchScript(
        newLayoutKeybinds: List<String>,
        classicKeybinds: List<String>,
        requiredPageUrl: String? = null,
    ): String? =
        OpenCodeNavigationScripts.buildShortcutDispatchScript(
            newLayoutKeybinds,
            classicKeybinds,
            requiredPageUrl,
        )

    /** Dispatches through Rune's live keymap instead of Solid's layout-specific chord lists. */
    fun buildRuneShortcutDispatchScript(
        bindings: List<Pair<String?, String>>,
        requiredPageUrl: String? = null,
    ): String = OpenCodeRuneShortcutScripts.buildShortcutDispatchScript(bindings, requiredPageUrl)

    /**
     * Gives the SPA's `/global/event` reader the stall detection it does not have, so a socket the
     * OS severed silently (laptop sleep, VPN/adapter change — common on Windows, where a half-open
     * TCP connection is not reset) cannot leave the page permanently deaf.
     *
     * OpenCode's stream loop (`packages/app/src/context/server-sdk.tsx`) reconnects only when the
     * response iterator *ends or throws*; it has no read timeout and its only resume hook is
     * `pageshow` with `event.persisted`, which never fires for a live JCEF page. A half-open socket
     * therefore delivers neither bytes nor an error and `for await` blocks forever: the page keeps
     * its last state, never learns about `permission.replied` (so an IDE-answered permission prompt
     * stays on screen) and cannot start a new turn until a manual reload.
     *
     * The fix stays outside SPA internals: `window.fetch` is wrapped so the event-stream response
     * body is piped through a reader that aborts the request after [stallTimeoutMillis] without a
     * single byte. The abort surfaces as a normal stream error, which is exactly the signal
     * OpenCode's own reconnect loop already handles. The server emits `server.heartbeat` every 10s,
     * so silence well past that is unambiguous evidence of a dead transport.
     *
     * Must run before the SPA bundle captures `window.fetch` (`onLoadStart`).
     */
    fun buildEventStreamWatchdogScript(
        enabled: Boolean,
        stallTimeoutMillis: Int = EVENT_STREAM_STALL_TIMEOUT_MILLIS,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.UNKNOWN,
    ): String? =
        OpenCodeRecoveryScripts.buildEventStreamWatchdogScript(
            enabled,
            stallTimeoutMillis,
            wireProtocol,
        )

    /**
     * Drops the page's event stream immediately so OpenCode's reconnect loop reopens it. Used when
     * the IDE already knows the transport cannot have survived (resume from system suspend),
     * instead of waiting out the watchdog's silence budget.
     *
     * No-op when the watchdog is not installed, so it is safe to fire unconditionally.
     */
    fun buildForceEventReconnectScript(): String =
        OpenCodeRecoveryScripts.buildForceEventReconnectScript()

    fun isInPlaceDialogRepaintEvent(type: String): Boolean =
        OpenCodeAppearanceScripts.isInPlaceDialogRepaintEvent(type)

    /**
     * Forces Chromium to re-raster the viewport after an in-page layout change without resizing the
     * Swing host. A 1px host bounds change reallocates the OSR surface and flashes on Windows.
     * Toggle a 1px CSS translate on `documentElement` (no OpenCode selectors) after two animation
     * frames, then fire `resize` so the SPA relayouts.
     */
    fun buildViewportRasterNudgeScript(): String =
        OpenCodeAppearanceScripts.buildViewportRasterNudgeScript()

    fun buildHidePromotionalTipsScript(enabled: Boolean): String? =
        OpenCodeAppearanceScripts.buildHidePromotionalTipsScript(enabled)

    /**
     * Signals the IDE that the page raised a failed lazy-chunk import — the error OpenCode's own
     * error boundary presents as "Failed to fetch dynamically imported module". CEF only reports
     * main-frame failures to the JVM, so a chunk that times out (e.g. the panel was on a dead
     * origin after a server restart, or a hung first-run Windows server stalls delivery) leaves the
     * SPA stuck behind its error boundary until a manual reload. Chromium also caches the failed
     * import per renderer, so retrying the import keeps failing; only a full reload recovers it.
     *
     * The listener only signals; the JVM side decides whether and when to reload. It must run
     * before the SPA bundle (`onLoadStart`/document-start), because a boot chunk can already be the
     * failing one. Errors are delivered through capture-phase `error` (module-script src) and
     * `unhandledrejection` (uncaught `import()`). Solid's error boundary often *catches* the
     * rejected lazy() promise (route chunks such as `new-session-*.js`), so those events never fire
     * — the same TypeError is then copied into the error-page details field (engine text, not a
     * localized label). Scan that field with `setTimeout` retries: `requestAnimationFrame` does not
     * run in a hidden JCEF tool window, and Kobalte may assign `textarea.value` after the first
     * frame. Only readOnly fields count as the error page: editable inputs can hold the same pasted
     * engine text, and reloading a healthy session out from under the user is worse than missing
     * the scan. Every page gets at most one signal.
     */
    fun buildChunkLoadRecoveryScript(enabled: Boolean, fatalCallback: String?): String? =
        OpenCodeRecoveryScripts.buildChunkLoadRecoveryScript(enabled, fatalCallback)

    /**
     * Mirrors the web page's mouse cursor to the IDE. JCEF's off-screen rendering does not reliably
     * propagate Chromium's cursor changes to the Swing component, so the embedded panel never shows
     * text or link cursors and can get stuck with a stale resize cursor. This tracks the hovered
     * element's effective CSS cursor (including the I-beam that browsers render for `cursor: auto`
     * over selectable text) and reports each transition through [cursorCallback]; the IDE applies
     * the matching AWT cursor to the panel. While a button is held the cursor from the drag start
     * is kept, matching Chromium's own behavior during drags.
     */
    fun buildCursorMirrorScript(enabled: Boolean, cursorCallback: String?): String? =
        OpenCodeAppearanceScripts.buildCursorMirrorScript(enabled, cursorCallback)

    fun buildDispatchDroppedFilesScript(
        files: List<OpenCodeServerProtocol.DroppedFilePayload>,
        textPlain: List<String> = emptyList(),
        enabled: Boolean = true,
        batchId: String? = null,
        resultCallback: String? = null,
        focusPrompt: Boolean = false,
    ): String? =
        OpenCodeClipboardScripts.buildDispatchDroppedFilesScript(
            files,
            textPlain,
            enabled,
            batchId,
            resultCallback,
            focusPrompt,
        )

    /** Route-pinned variant used when asynchronous delivery must not follow SPA navigation. */
    fun buildDispatchDroppedFilesScriptAtPage(
        files: List<OpenCodeServerProtocol.DroppedFilePayload>,
        textPlain: List<String> = emptyList(),
        enabled: Boolean = true,
        batchId: String? = null,
        resultCallback: String? = null,
        focusPrompt: Boolean = false,
        requiredPageUrl: String,
    ): String? =
        OpenCodeClipboardScripts.buildDispatchDroppedFilesScriptAtPage(
            files,
            textPlain,
            enabled,
            batchId,
            resultCallback,
            focusPrompt,
            requiredPageUrl,
        )

    /**
     * Renderer liveness heartbeat for the JVM-side
     * [de.moritzf.opencodewebpanel.toolWindow.OpenCodeRendererWatchdog]. A dead renderer never
     * schedules the timer and never delivers the callback, so staleness is the reliable signal — no
     * pinging back into the page. Reports the page's `visibilityState` on a 5s timer and on every
     * `visibilitychange` (including hide) so the JVM can pause the stall clock. Do not beat from
     * `requestAnimationFrame` — that floods the JCEF IPC channel at display refresh.
     */
    fun buildRendererHeartbeatScript(enabled: Boolean, heartbeatCallback: String?): String? =
        OpenCodeRecoveryScripts.buildRendererHeartbeatScript(enabled, heartbeatCallback)

    /** Capture the destination before background image/file preparation, without changing focus. */
    fun buildCaptureClipboardPasteScript(batchId: String, enabled: Boolean): String? =
        OpenCodeClipboardScripts.buildCaptureClipboardPasteScript(batchId, enabled)

    fun buildCaptureClipboardPasteScriptAtPage(
        batchId: String,
        enabled: Boolean,
        requiredPageUrl: String,
    ): String? =
        OpenCodeClipboardScripts.buildCaptureClipboardPasteScriptAtPage(
            batchId,
            enabled,
            requiredPageUrl,
        )

    /**
     * Deliver one IDE clipboard snapshot to its original focused field. A synthetic paste has no
     * browser default insertion, so ordinary inputs use insertText (preserving native undo) when
     * the page does not handle it. Only an explicit `native` result may request a native fallback;
     * stale/partially accepted pastes must never be replayed into a different field or duplicated.
     */
    fun buildClipboardPasteScript(
        files: List<OpenCodeServerProtocol.DroppedFilePayload>,
        text: String?,
        fileReferences: List<String>,
        batchId: String,
        resultCallback: String?,
        enabled: Boolean,
        nativeFallback: Boolean = false,
    ): String? =
        OpenCodeClipboardScripts.buildClipboardPasteScript(
            files,
            text,
            fileReferences,
            batchId,
            resultCallback,
            enabled,
            nativeFallback,
        )

    fun buildClipboardPasteScriptAtPage(
        files: List<OpenCodeServerProtocol.DroppedFilePayload>,
        text: String?,
        fileReferences: List<String>,
        batchId: String,
        resultCallback: String?,
        enabled: Boolean,
        nativeFallback: Boolean = false,
        requiredPageUrl: String,
    ): String? =
        OpenCodeClipboardScripts.buildClipboardPasteScriptAtPage(
            files,
            text,
            fileReferences,
            batchId,
            resultCallback,
            enabled,
            nativeFallback,
            requiredPageUrl,
        )
}
