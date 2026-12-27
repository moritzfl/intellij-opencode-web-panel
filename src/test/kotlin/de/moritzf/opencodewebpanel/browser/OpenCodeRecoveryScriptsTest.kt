package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Builder safeguards and script behavior contracts; real DOM integration lives in browser gates.
 */
class OpenCodeRecoveryScriptsTest {
    @Test
    fun onlyLinuxRuneSkipsTheOptionalWarmWorkerDuringBoot() {
        val origin = "http://127.0.0.1:4096"
        assertNull(OpenCodeSolidFrontend.buildBootScript(origin, isLinux = true))
        assertNull(OpenCodeRuneFrontend.buildBootScript(origin, isLinux = false))
        runJavaScript(
            mapOf("boot" to OpenCodeRuneFrontend.buildBootScript(origin, isLinux = true)),
            """
            const location = new URL('$origin/?session=ses_example&directory=%2Fsrc');
            const native = window.Worker = class {
              constructor(url, options) { this.args = [url, options]; }
            };
            const install = () => eval(scripts.boot);
            document.readyState = 'loading';
            window.top = {};
            install();
            assert.equal(window.Worker, native);
            window.top = window;
            location.port = '4097';
            install();
            assert.equal(window.Worker, native);
            location.port = '4096';
            location.pathname = '/other';
            install();
            assert.equal(window.Worker, native);
            location.pathname = '/';
            install();
            const guarded = window.Worker;
            install();
            assert.equal(window.Worker, guarded);
            const url = new URL('/warm.js?v=fixture', location);
            const options = { name: 'warm' };
            assert.throws(() => new guarded(url, options), { name: 'NotSupportedError' });
            class Child extends guarded {}
            for (const pair of [
              [new URL('/main.js', location), options],
              [new URL('http://127.0.0.1:4097/warm.js'), options],
              [url, { name: 'other' }], [url, undefined], ['worker.js', options],
            ]) {
              const child = new Child(...pair);
              assert(child instanceof Child && child instanceof native);
              assert.deepEqual(child.args, pair);
            }
            document.readyState = 'complete';
            window.dispatchEvent(new Event('load'));
            install();
            assert.equal(window.Worker, native);
            assert(new guarded(url, options) instanceof native);
            assert.equal(location.search, '?session=ses_example&directory=%2Fsrc');
            document.readyState = 'interactive';
            install();
            const replacement = window.Worker = class {};
            window.dispatchEvent(new Event('load'));
            assert.equal(window.Worker, replacement);
            """,
        )
    }

    @Test
    fun sharedRuneResumesOnlyOnLocalOfflineTransitions() {
        val origin = "http://ocwp-${"1".repeat(32)}.localhost:4096"
        assertNull(
            OpenCodeSolidFrontend.buildBootScript(origin, isLinux = true, sharedService = true),
        )
        assertNull(OpenCodeRuneFrontend.buildBootScript(origin, isLinux = false))
        assertNull(OpenCodeSolidFrontend.resumeSharedEventsScript)
        runJavaScript(
            mapOf(
                "retry" to OpenCodeRuneFrontend.resumeSharedEventsScript,
                "boot" to
                    OpenCodeRuneFrontend.buildBootScript(
                        origin,
                        isLinux = false,
                        sharedService = true,
                    ),
            ),
            """
            const location = new URL('$origin/?session=ses_example&directory=%2Fsrc');
            const network = Object.assign(new EventTarget(), { effectiveType: '4g' });
            const navigator = { onLine: false, connection: network };
            const install = () => eval(scripts.boot);
            const retry = () => eval(scripts.retry);
            document.querySelector = () => null;
            let wakes = 0;
            window.addEventListener('online', () => wakes++);
            const fire = (target, type) => target.dispatchEvent(new Event(type));
            const check = expected => { flushTimers(); assert.equal(wakes, expected); };
            window.top = {};
            install();
            window.top = window;
            location.port = '4097';
            install();
            location.port = '4096';
            location.pathname = '/other';
            install();
            location.pathname = '/';
            location.searchParams.set('server', 'https://other.invalid');
            install();
            location.searchParams.delete('server');
            fire(document, 'runepresent');
            check(0);
            install();
            install();
            retry();
            check(0);
            fire(document, 'runepresent');
            retry();
            check(1);
            fire(document, 'runepresent');
            network.rtt = 200;
            fire(network, 'change');
            document.hidden = true;
            fire(document, 'visibilitychange');
            check(1);
            document.hidden = false;
            fire(document, 'visibilitychange');
            fire(document, 'resume');
            fire(window, 'pageshow');
            check(2);
            network.effectiveType = '3g';
            fire(network, 'change');
            check(3);
            fire(window, 'offline');
            navigator.onLine = true;
            check(3);
            fire(document, 'visibilitychange');
            check(3);
            navigator.onLine = false;
            fire(window, 'offline');
            location.searchParams.set('server', 'https://other.invalid');
            check(3);
            location.searchParams.delete('server');
            fire(window, 'offline');
            check(4);
            // Rune can install its listeners after the first paint and wake.
            let received = 0;
            window.addEventListener('online', () => received++);
            location.searchParams.set('server', 'https://other.invalid');
            retry();
            location.searchParams.delete('server');
            check(4);
            retry();
            retry();
            check(5);
            assert.equal(received, 1);
            assert.equal(navigator.onLine, false);
            navigator.onLine = true;
            retry();
            check(5);
            assert.equal(navigator.onLine, true);
            """,
        )
    }

    @Test
    fun lateRuneInjectionLeavesOnlineSessionsAloneAndSurvivesMissingNetworkInformation() {
        val origin = "http://ocwp-${"1".repeat(32)}.localhost:4096"
        runJavaScript(
            mapOf(
                "boot" to
                    OpenCodeRuneFrontend.buildBootScript(
                        origin,
                        isLinux = false,
                        sharedService = true,
                    ),
            ),
            """
            const location = new URL('$origin/');
            const navigator = { onLine: true };
            window.top = window;
            document.querySelector = selector => selector === '[data-rune-a11y]' ? {} : null;
            let wakes = 0;
            window.addEventListener('online', () => wakes++);
            eval(scripts.boot);
            flushTimers();
            window.dispatchEvent(new Event('pageshow'));
            document.dispatchEvent(new Event('visibilitychange'));
            document.dispatchEvent(new Event('resume'));
            flushTimers();
            assert.equal(wakes, 0);
            navigator.onLine = false;
            window.dispatchEvent(new Event('offline'));
            assert.equal(wakes, 0);
            flushTimers();
            assert.equal(wakes, 1);
            eval(scripts.boot);
            flushTimers();
            assert.equal(wakes, 1);
            """,
        )
    }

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
        for (frontend in listOf(OpenCodeSolidFrontend, OpenCodeRuneFrontend)) {
            assertNull(
                frontend.chunkRecovery.buildScript(enabled = false, fatalCallback = "report();"),
            )
        }
    }

    @Test
    fun buildChunkLoadRecoveryScriptIsMissingWithoutACallbackChannel() {
        // The JCEF callback channel can fail to be created (out-of-process CEF on Windows);
        // the feature then injects nothing instead of shipping a broken reporter into the page.
        for (frontend in listOf(OpenCodeSolidFrontend, OpenCodeRuneFrontend)) {
            assertNull(frontend.chunkRecovery.buildScript(enabled = true, fatalCallback = null))
        }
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
            OpenCodeSolidFrontend.chunkRecovery.buildScript(
                enabled = true,
                fatalCallback = "report();",
            )!!

        assertTrue(script.contains("window.__opencodeIntellijChunkRecoveryInstalled"))
    }

    @Test
    fun buildChunkLoadRecoveryScriptCoversScriptSrcAndImportFailures() {
        val script =
            OpenCodeSolidFrontend.chunkRecovery.buildScript(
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
        assertFalse(script.contains("data-rune-canvas"))
        assertFalse(script.contains("chunk-loader"))
        assertFalse(script.contains("location.reload"))
    }

    @Test
    fun buildChunkLoadRecoveryScriptSignalsAtMostOncePerPage() {
        val script =
            OpenCodeSolidFrontend.chunkRecovery.buildScript(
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

            bootMarker = null;
            status.textContent = 'Failed to fetch';
            mutate(status);
            assert.equal(reports.length, 0, 'bare fetch error without Rune boot provenance triggered recovery');
            status.textContent = '';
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
            rejectAsset('chunk-loader.js');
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

            // boot.js fetch(app_bg.wasm) can expose only this bare Chromium message.
            mutate(status);
            assert.equal(reports.length, 1, 'bare boot Wasm fetch error was not reported');
            assert.equal(reports[0], 'Failed to fetch');
            """,
        )
    }

    @Test
    fun runeLeavesTheBootDocumentOnceAndStillHandlesLazyAssets() {
        for (ready in listOf("window.__runeWasm = {};", "canvas = {};")) {
            runChunkRecoveryJavaScript(
                """
                const status = makeElement('DIV', 'status');
                status.setAttribute('data-kind', 'error');
                status.textContent = 'Failed to fetch https://example.com/app.js';
                elements.push(status);
                $ready
                mutate(status);
                assert.equal(observers[0].disconnected, true, 'boot observer survived boot');
                assert.equal(reports.length, 0, 'application status triggered recovery');
                status.textContent = 'Failed to fetch';
                mutate(status);
                assert.equal(reports.length, 0, 'bare application error triggered recovery');
                rejectAsset('snippets/panel/inline.js');
                assert.deepEqual(reports, ['Failed to fetch https://example.com/snippets/panel/inline.js']);
                """,
            )
        }
    }

    @Test
    fun buildChunkLoadRecoveryScriptAdaptsRuneBootStatusWithNarrowBootEvidence() {
        val script =
            OpenCodeRuneFrontend.chunkRecovery.buildScript(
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
        assertTrue(script.contains("window.__runeWasm"))
        assertTrue(script.contains("canvas[data-rune-canvas]"))
        assertTrue(script.contains("attributeFilter: ['data-kind', 'data-rune-canvas']"))
        assertTrue(script.contains("const bareBootFailure"))
        assertFalse(script.contains("scanErrorField"))
        assertFalse(script.contains("isReadOnlyField"))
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
                OpenCodeRuneFrontend.chunkRecovery.buildScript(
                    enabled = true,
                    fatalCallback = "reports.push(message)",
                ),
            )
        runJavaScript(
            mapOf("chunks" to script),
            """
            const reports = [], elements = [], observers = [];
            let bootMarker = {}, canvas = null;
            const makeElement = (tagName, id = '') => ({
              tagName, id, textContent: '',
              setAttribute(name, value) { this[name] = value; },
            });
            document.querySelector = selector => {
              if (selector === 'script#page[type="application/json"]') return bootMarker;
              if (selector === 'canvas[data-rune-canvas]') return canvas;
              if (selector === 'div#status[data-kind="error"]') return elements.find(el =>
                el.tagName === 'DIV' && el.id === 'status' && el['data-kind'] === 'error');
              return null;
            };
            global.MutationObserver = class {
              constructor(callback) { this.callback = callback; observers.push(this); }
              observe() {}
              disconnect() { this.disconnected = true; }
            };
            const mutate = (target, addedNodes = []) => {
              for (const observer of observers) {
                if (!observer.disconnected) observer.callback([{ target, addedNodes }]);
              }
            };
            const rejectAsset = path => {
              const event = new Event('unhandledrejection');
              event.reason = new Error('Failed to fetch https://example.com/' + path);
              window.dispatchEvent(event);
            };
            eval(scripts.chunks);
            eval(scripts.chunks);
            assert.equal(observers.length, 1);
            """
                .trimIndent() + "\n" + scenario.trimIndent(),
        )
    }
}
