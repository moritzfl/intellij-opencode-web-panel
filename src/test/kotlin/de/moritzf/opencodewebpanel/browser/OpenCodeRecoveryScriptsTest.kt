package de.moritzf.opencodewebpanel.browser

import com.google.gson.Gson
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Builder safeguards and script behavior contracts; real DOM integration lives in browser gates.
 */
class OpenCodeRecoveryScriptsTest {
    @Test
    fun buildEventStreamWatchdogScriptIsMissingWhenDisabled() {
        for (protocol in OpenCodeWireProtocol.entries) {
            assertNull(
                OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(
                    enabled = false,
                    wireProtocol = protocol,
                ),
            )
        }
    }

    @Test
    fun buildEventStreamWatchdogScriptDefersOnlyToTheNativeCliV2Watchdog() {
        for (protocol in OpenCodeWireProtocol.entries) {
            val script =
                OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(
                    enabled = true,
                    wireProtocol = protocol,
                )
            assertEquals(protocol == OpenCodeWireProtocol.V2_CLI, script == null)
        }
    }

    @Test
    fun buildEventStreamWatchdogScriptWatchesEveryEventRouteGeneration() {
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!

        assertTrue(script.contains("window.__opencodeIntellijEventWatchdogInstalled"))
        // All event route generations the SPA may pick, matched by pathname (not full URL) so
        // origin rewrites and directory/workspace query parameters cannot bypass the watchdog.
        assertTrue(script.contains("'/global/event'"))
        assertTrue(script.contains("'/event'"))
        assertTrue(script.contains("'/api/event'"))
        assertTrue(script.contains("new URL(requestUrl(input), location.href).pathname"))
        assertTrue(script.contains("typeof input.url === 'string'"))
        assertTrue(script.contains("typeof input.href === 'string'"))
        // Recovery works by aborting so OpenCode's own reconnect loop sees a stream error;
        // the plugin must never reimplement the stream or reload the page here.
        assertTrue(script.contains("controller.abort()"))
        assertFalse(script.contains("location.reload"))
    }

    @Test
    fun buildEventStreamWatchdogScriptDoesNotClaimInstallBeforeWrap() {
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!
        val installedAt = script.indexOf("window.__opencodeIntellijEventWatchdogInstalled = true")
        val fetchGuardAt = script.indexOf("typeof realFetch !== 'function'")
        assertTrue(installedAt > 0)
        assertTrue(fetchGuardAt > 0)
        assertTrue(fetchGuardAt < installedAt)
    }

    @Test
    fun buildEventStreamWatchdogScriptRewrapsRequestInputs() {
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!
        assertTrue(script.contains("input instanceof Request"))
        assertTrue(script.contains("new Request(input, options)"))
        assertTrue(script.contains("globalThis.fetch = watchedFetch"))
    }

    @Test
    fun buildEventStreamWatchdogScriptChainsTheCallerAbortSignal() {
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!

        // The SPA cancels its own stream on stop()/cleanup; dropping that signal would leak
        // the previous connection on every reconnect.
        assertTrue(script.contains("outer.addEventListener('abort'"))
        assertTrue(script.contains("outer.removeEventListener('abort'"))
        assertTrue(script.contains("if (outer.aborted) controller.abort();"))
    }

    @Test
    fun buildEventStreamWatchdogScriptTimesOutBeforeResponseHeaders() {
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!

        val armAt = script.indexOf("arm();")
        val fetchAt = script.indexOf("return realFetch.call")
        assertTrue(armAt > 0)
        assertTrue(fetchAt > armAt)
    }

    @Test
    fun buildEventStreamWatchdogScriptKeepsTimeoutAboveTheHeartbeatInterval() {
        // Heartbeats arrive every 10s; a timeout at or below that would reconnect endlessly on
        // a perfectly healthy stream.
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!
        assertTrue(
            script.contains(
                "const STALL_MS = ${OpenCodeBrowserSnippets.EVENT_STREAM_STALL_TIMEOUT_MILLIS};",
            ),
        )

        val clamped =
            OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(
                enabled = true,
                stallTimeoutMillis = 1_000,
            )!!
        assertTrue(
            clamped.contains(
                "const STALL_MS = ${OpenCodeBrowserSnippets.MIN_EVENT_STREAM_STALL_TIMEOUT_MILLIS};",
            ),
        )
    }

    @Test
    fun buildForceEventReconnectScriptIsANoOpWithoutTheWatchdog() {
        val script = OpenCodeBrowserSnippets.buildForceEventReconnectScript()

        // Fired unconditionally on resume, including when the safeguard is off and the hook
        // was never installed, so it must guard before calling.
        assertTrue(script.contains("typeof force === 'function'"))
        assertTrue(script.contains("window.__opencodeIntellijForceEventReconnect"))
    }

    @Test
    fun buildChunkLoadRecoveryScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                enabled = false,
                fatalCallback = "report();",
            ),
        )
    }

    @Test
    fun buildChunkLoadRecoveryScriptIsMissingWithoutACallbackChannel() {
        // The JCEF callback channel can fail to be created (out-of-process CEF on Windows);
        // the feature then injects nothing instead of shipping a broken reporter into the page.
        assertNull(
            OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                enabled = true,
                fatalCallback = null,
            ),
        )
    }

    @Test
    fun buildRendererHeartbeatScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                enabled = false,
                heartbeatCallback = "beat();",
            ),
        )
    }

    @Test
    fun buildRendererHeartbeatScriptIsMissingWithoutACallbackChannel() {
        // Without a JCEF callback channel (macOS/Windows out-of-process JCEF can refuse its
        // creation) the heartbeat is pointless — a silence-only watchdog would recover
        // spuriously. Inject nothing then.
        assertNull(
            OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                enabled = true,
                heartbeatCallback = null,
            ),
        )
    }

    @Test
    fun buildRendererHeartbeatScriptIsIdempotentAndReportsVisibility() {
        val script =
            OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                enabled = true,
                heartbeatCallback = "beat(visibility);",
            )!!

        assertTrue(script.contains("window.__opencodeIntellijRendererHeartbeatInstalled"))
        assertTrue(script.contains("document.visibilityState"))
        assertTrue(script.contains("setInterval"))
        assertTrue(script.contains("addEventListener('visibilitychange', beat)"))
        assertFalse(script.contains("requestAnimationFrame"))
        assertFalse(script.contains("if (!document.hidden)"))
    }

    @Test
    fun buildChunkLoadRecoveryScriptIsIdempotent() {
        val script =
            OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                enabled = true,
                fatalCallback = "report();",
            )!!

        assertTrue(script.contains("window.__opencodeIntellijChunkRecoveryInstalled"))
    }

    @Test
    fun buildChunkLoadRecoveryScriptCoversScriptSrcAndImportFailures() {
        val script =
            OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                enabled = true,
                fatalCallback = "report();",
            )!!

        // Module-script src failures surface as resource error events (event.target.src);
        // import() failures surface as the "dynamically imported module" message the boundary
        // shows.
        // Solid's error boundary often catches the rejected lazy() promise, so the same engine
        // text is scanned from the error-page details field (textarea/input value).
        // Hidden JCEF does not run requestAnimationFrame; scans use setTimeout instead.
        // Only readOnly fields are scanned: editable inputs can hold pasted engine text.
        assertTrue(script.contains("addEventListener('error'"))
        assertTrue(script.contains("addEventListener('unhandledrejection'"))
        assertTrue(script.contains("target.tagName === 'SCRIPT'"))
        assertTrue(script.contains("failed to fetch dynamically imported module"))
        assertTrue(script.contains("textarea, input, [data-slot=\"input-input\"]"))
        assertTrue(script.contains("isReadOnlyField"))
        assertTrue(script.contains("setTimeout"))
        assertTrue(script.contains("visibilitychange"))
        assertFalse(script.contains("requestAnimationFrame"))
        assertTrue(script.contains("assets"))
        assertTrue(script.contains("_?assets"))
        assertFalse(script.contains("location.reload"))
    }

    @Test
    fun buildChunkLoadRecoveryScriptSignalsAtMostOncePerPage() {
        val script =
            OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                enabled = true,
                fatalCallback = "report();",
            )!!

        // The boundary is terminal: after the first report the reload fixes the renderer, so a
        // second signal would only race another reload into the load the first one started.
        assertTrue(script.contains("let notified = false;"))
        assertTrue(script.contains("notified = true;"))
        assertTrue(script.contains("observer.disconnect()"))
    }

    @Test
    fun runeBootStatusBehaviorReportsCaughtAppFailureAndRejectsFalseAlarms() {
        runChunkRecoveryJavaScript(
            """
            const arbitrary = makeElement('DIV');
            arbitrary.textContent = 'Failed to fetch dynamically imported module: https://example.com/app.js';
            elements.push(arbitrary);
            mutate(arbitrary, [arbitrary]);
            assert.equal(reports.length, 0, 'arbitrary user text triggered Rune recovery');

            const status = makeElement('DIV', 'status');
            status.setAttribute('data-kind', 'error');
            status.textContent = 'Something went wrong';
            elements.push(status);
            mutate(status);
            assert.equal(reports.length, 0, 'ordinary status error triggered Rune recovery');

            status.textContent = 'Failed to fetch https://example.com/assets/other.js';
            mutate(status);
            assert.equal(reports.length, 0, 'non-boot asset triggered Rune recovery');

            status.textContent = 'Failed to fetch https://example.com/app.js';
            window.__runeWasm = {};
            mutate(status);
            assert.equal(reports.length, 0, 'application error after boot triggered Rune recovery');
            delete window.__runeWasm;

            canvas = {};
            status.textContent = 'Failed to fetch';
            mutate(status);
            assert.equal(reports.length, 0, 'bare application fetch error triggered Rune recovery');
            canvas = null;

            bootMarker = null;
            status.textContent = 'Failed to fetch';
            mutate(status);
            assert.equal(reports.length, 0, 'bare fetch error without Rune boot provenance triggered recovery');
            bootMarker = {};

            const editable = makeElement('TEXTAREA');
            editable.value = 'Failed to fetch dynamically imported module: https://example.com/app.js';
            elements.push(editable);
            mutate(editable, [editable]);
            flushTimers();
            assert.equal(reports.length, 0, 'editable user text triggered recovery');

            status.textContent = 'Failed to fetch dynamically imported module: https://example.com/app.js?v=2';
            mutate(status);
            assert.equal(reports.length, 1, 'caught Rune app.js rejection was not reported');
            assert.ok(reports[0].includes('app.js'));

            status.textContent = 'Failed to fetch https://example.com/app_bg.wasm';
            mutate(status);
            window.dispatchEvent({
              type: 'unhandledrejection',
              reason: new Error('Failed to fetch https://example.com/chunk-loader.js'),
            });
            assert.equal(reports.length, 1, 'Rune recovery notified more than once');
            assert.equal(observers[0].disconnected, true);
            """,
        )
    }

    @Test
    fun runeBootStatusBehaviorAcceptsBareWasmFetchOnlyDuringPendingBoot() {
        runChunkRecoveryJavaScript(
            """
            const status = makeElement('DIV', 'status');
            status.setAttribute('data-kind', 'error');
            status.textContent = 'Failed to fetch';
            elements.push(status);

            window.__runeWasm = {};
            mutate(status);
            assert.equal(reports.length, 0, 'bare application fetch error triggered recovery');
            delete window.__runeWasm;

            // boot.js fetch(app_bg.wasm) can expose only this bare Chromium message.
            mutate(status);
            assert.equal(reports.length, 1, 'bare boot Wasm fetch error was not reported');
            assert.equal(reports[0], 'Failed to fetch');
            """,
        )
    }

    @Test
    fun buildChunkLoadRecoveryScriptAdaptsRuneBootStatusWithNarrowBootEvidence() {
        val script =
            OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                enabled = true,
                fatalCallback = "report();",
            )!!

        assertTrue(script.contains("div#status[data-kind=\"error\"]"))
        assertTrue(script.contains("script#page[type=\"application/json\"]"))
        assertTrue(script.contains("app\\.js"))
        assertTrue(script.contains("app_bg\\.wasm"))
        assertTrue(script.contains("boot\\.js"))
        assertTrue(script.contains("chunk-loader\\.js"))
        assertTrue(script.contains("isRuneBootAssetUrl(text) &&"))
        assertTrue(script.contains("!window.__runeWasm"))
        assertTrue(script.contains("canvas[data-rune-canvas]"))
        assertTrue(script.contains("attributeFilter: ['readonly', 'disabled', 'data-kind']"))
        assertTrue(
            script.contains(
                "visitMatchingElements(node, runeBootStatusSelector, scanRuneBootStatus)",
            ),
        )
        assertTrue(
            script.contains(
                "visitMatchingElements(document, runeBootStatusSelector, scanRuneBootStatus)",
            ),
        )
        assertTrue(script.contains("const bareBootFailure"))
        // The adapter adds a status observer; it does not replace Solid's read-only-field path.
        assertTrue(script.contains("const scanErrorField"))
        assertTrue(script.contains("isReadOnlyField"))
        assertFalse(script.contains("location.reload"))
    }

    @Test
    fun buildEventStreamWatchdogScriptExposesTheForceReconnectHook() {
        val script = OpenCodeBrowserSnippets.buildEventStreamWatchdogScript(enabled = true)!!

        assertTrue(script.contains("window.__opencodeIntellijForceEventReconnect = () =>"))
        // Finished streams must leave the tracking set or the hook would abort dead controllers
        // and leak them for the lifetime of the page.
        assertTrue(script.contains("active.delete(controller)"))
    }

    private fun runChunkRecoveryJavaScript(scenario: String) {
        val script =
            requireNotNull(
                OpenCodeBrowserSnippets.buildChunkLoadRecoveryScript(
                    enabled = true,
                    fatalCallback = "reports.push(message)",
                ),
            )
        val scripts = mapOf("chunks" to script)
        val node =
            System.getenv("PATH")
                .orEmpty()
                .split(File.pathSeparator)
                .flatMap { dir -> listOf(File(dir, "node"), File(dir, "node.exe")) }
                .firstOrNull { it.isFile && it.canExecute() }
        assumeTrue("node is not on PATH", node != null)
        val directory = Files.createTempDirectory("opencode-recovery-js-")
        try {
            val source = directory.resolve("scenario.cjs")
            Files.writeString(
                source,
                "const scripts = ${Gson().toJson(scripts)};\n" +
                    """
                    const assert = require('node:assert/strict');
                    const reports = [];
                    class Target {
                      constructor() { this.listeners = new Map(); }
                      addEventListener(type, callback) {
                        const callbacks = this.listeners.get(type) || [];
                        callbacks.push(callback);
                        this.listeners.set(type, callbacks);
                      }
                      dispatchEvent(event) {
                        for (const callback of this.listeners.get(event.type) || []) callback(event);
                      }
                    }
                    global.window = new Target();
                    global.document = new Target();
                    window.location = { origin: 'http://127.0.0.1:4096' };
                    document.nodeType = 9;
                    document.documentElement = null;
                    document.hidden = false;
                    document.visibilityState = 'visible';
                    const elements = [];
                    const observers = [];
                    const timers = [];
                    let bootMarker = {};
                    let canvas = null;
                    const matchesSelector = (element, selector) => {
                      if (selector === 'div#status[data-kind="error"]') {
                        return element.tagName === 'DIV' && element.id === 'status' &&
                          element.getAttribute('data-kind') === 'error';
                      }
                      if (selector === 'textarea, input, [data-slot="input-input"]') {
                        return element.tagName === 'TEXTAREA' || element.tagName === 'INPUT' ||
                          element.getAttribute('data-slot') === 'input-input';
                      }
                      return false;
                    };
                    const makeElement = (tagName, id = '') => {
                      const attributes = new Map();
                      return {
                        nodeType: 1, tagName, id, isConnected: true, textContent: '', parentElement: null,
                        setAttribute(name, value) { attributes.set(name, String(value)); },
                        getAttribute(name) { return attributes.has(name) ? attributes.get(name) : null; },
                        hasAttribute(name) { return attributes.has(name); },
                        matches(selector) { return matchesSelector(this, selector); },
                        closest(selector) { return this.matches(selector) ? this : null; },
                        querySelectorAll() { return []; },
                      };
                    };
                    document.querySelector = selector => {
                      if (selector === 'script#page[type="application/json"]') return bootMarker;
                      if (selector === 'canvas[data-rune-canvas]') return canvas;
                      return elements.find(element => matchesSelector(element, selector)) || null;
                    };
                    document.querySelectorAll = selector =>
                      elements.filter(element => matchesSelector(element, selector));
                    global.MutationObserver = class {
                      constructor(callback) {
                        this.callback = callback;
                        this.disconnected = false;
                        observers.push(this);
                      }
                      observe() {}
                      disconnect() { this.disconnected = true; }
                    };
                    global.setTimeout = callback => { timers.push(callback); return timers.length; };
                    global.clearTimeout = () => {};
                    window.setTimeout = global.setTimeout;
                    window.clearTimeout = global.clearTimeout;
                    const flushTimers = () => {
                      const pending = timers.splice(0);
                      pending.forEach(callback => callback());
                    };
                    const mutate = (target, addedNodes = []) =>
                      observers[0].callback([{ target, addedNodes }]);
                    eval(scripts.chunks);
                    """
                        .trimIndent() +
                    "\n" +
                    scenario.trimIndent(),
            )
            val output = directory.resolve("output.txt").toFile()
            val process =
                ProcessBuilder(node!!.absolutePath, source.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(output)
                    .start()
            try {
                assertTrue("JavaScript timed out", process.waitFor(15, TimeUnit.SECONDS))
                assertEquals(output.readText(), 0, process.exitValue())
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    process.waitFor(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
