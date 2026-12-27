package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeAppearanceScripts
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeRecoveryScripts
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeStorageScripts
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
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

    /** Synthetic shortcuts and permission commands require a positively identified client. */
    fun knownFrontend(version: String?): OpenCodeFrontend? =
        version?.takeIf { OpenCodeServerProtocol.parseOpenCodeVersion(it) != null }?.let(::frontend)

    /** While identity is unknown, remember any settings visit that could invalidate a keymap. */
    fun isSettingsRoute(frontend: OpenCodeFrontend?, url: String?): Boolean =
        (frontend ?: OpenCodeRuneFrontend).shortcuts.isSettingsRoute(url)

    /**
     * Maps a CSS cursor computed value to the closest AWT predefined cursor type. Custom `url(...)`
     * cursors resolve through their keyword fallback; CSS values without an AWT counterpart (help,
     * copy, zoom-in, ...) fall back to the default arrow.
     */
    fun awtCursorTypeForCss(cssCursor: String?): Int =
        OpenCodeAppearanceScripts.awtCursorTypeForCss(cssCursor)

    /**
     * User-invoked escape hatch (not an injection feature): wipes the page's localStorage and
     * sessionStorage so a bad persisted value — a corrupt seeded project state or a mirrored
     * snapshot that keeps getting restored — can be cleared without digging into the JCEF profile.
     * The caller clears the IDE-side snapshot and reloads the page afterwards.
     */
    fun buildClearOpenCodeWebStateScript(): String =
        OpenCodeStorageScripts.buildClearOpenCodeWebStateScript()

    fun buildSyncOpenCodeLocalStorageScript(
        openStorageCallback: String?,
        connection: OpenCodeServerConnection? = null,
        alertCallback: String? = null,
    ): String? =
        OpenCodeStorageScripts.buildSyncOpenCodeLocalStorageScript(
            openStorageCallback,
            connection,
            alertCallback,
        )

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

    fun buildInvalidateNavigationScript(enabled: Boolean): String? =
        if (enabled) "window.__opencodeIntellijLinkIntent?.invalidateSession?.();" else null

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
}
