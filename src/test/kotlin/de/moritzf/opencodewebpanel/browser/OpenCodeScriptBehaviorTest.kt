package de.moritzf.opencodewebpanel.browser

import com.google.gson.Gson
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Executes policy-level JS. Actual DOM/SPA integration remains in the real-server browser gate. */
class OpenCodeScriptBehaviorTest {
    @Test
    fun projectSeedPreservesMetadataAndSessionSelectionAndDropsOnlyForeignTabs() {
        runJavaScript(
            mapOf(
                "seed" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "C:/Work/Repo",
                        "http://127.0.0.1:4096",
                    ),
                "seedProjectIds" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "C:/Work/Repo",
                        "http://127.0.0.1:4096",
                        selectLegacyProject = false,
                    ),
            ),
            """
            const key = 'opencode.global.dat:server';
            const layout = 'opencode.global.dat:layout.page';
            const tabs = ['tabs', 'tabs.panes.shared', 'tabs.groups', 'tabs.autoGroups']
              .map(key => 'opencode.window.browser.dat:' + key);
            localStorage.setItem(key, JSON.stringify({ projects: { local: [
              { worktree: 'c:\\work\\repo', expanded: false, extra: 42 },
              { worktree: 'C:/WORK/REPO/' }, { worktree: '/other' }
            ] }, lastProject: { remote: '/remote' }, unknown: 'kept' }));
            localStorage.setItem(layout, JSON.stringify({ lastProjectSession: { sessionID: 'ses_keep' } }));
            for (const key of tabs) localStorage.setItem(key, 'foreign tabs');
            eval(scripts.seed);
            const seeded = JSON.parse(localStorage.getItem(key));
            assert.deepEqual(seeded.projects.local, [
              { worktree: 'C:/Work/Repo', expanded: false, extra: 42 }, { worktree: '/other' }
            ]);
            assert.equal(seeded.lastProject.local, 'C:/Work/Repo');
            assert.equal(seeded.lastProject.remote, '/remote');
            assert.equal(seeded.unknown, 'kept');
            for (const key of tabs) assert.equal(localStorage.getItem(key), null);
            assert.equal(JSON.parse(localStorage.getItem(layout)).lastProjectSession.sessionID, 'ses_keep');
            for (const key of tabs) localStorage.setItem(key, 'current tabs');
            eval(scripts.seed);
            for (const key of tabs) assert.equal(localStorage.getItem(key), 'current tabs');
            localStorage.setItem(key, '[]');
            eval(scripts.seed);
            assert.equal(localStorage.getItem(key), '[]');
            localStorage.setItem(key, JSON.stringify({ lastProjectID: { local: 'other' } }));
            eval(scripts.seedProjectIds);
            assert.deepEqual(JSON.parse(localStorage.getItem(key)), {
              lastProjectID: { local: 'other' },
              projects: { local: [{ worktree: 'C:/Work/Repo', expanded: true }] },
            });
            window.location.origin = 'http://127.0.0.1:9999';
            localStorage.clear();
            eval(scripts.seed);
            assert.equal(localStorage.length, 0);
            """,
        )
    }

    @Test
    fun storageMirrorRestoresOnlyMissingPreferencesAndKeepsWorkspaceStatePrivate() {
        runJavaScript(
            mapOf(
                "restore" to
                    OpenCodeBrowserSnippets.buildRestoreOpenCodeLocalStorageScript(
                        """{"settings.v3":"old","opencode-theme-id":"dark","opencode.global.dat:server":"foreign","opencode.window.browser.dat:tabs":"foreign"}""",
                    ),
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
            ),
            """
            const reports = [];
            localStorage.setItem('settings.v3', 'existing');
            localStorage.setItem('opencode.window.browser.dat:tabs', 'local tabs');
            eval(scripts.restore);
            assert.equal(localStorage.getItem('settings.v3'), 'existing');
            assert.equal(localStorage.getItem('opencode-theme-id'), 'dark');
            assert.equal(localStorage.getItem('opencode.global.dat:server'), null);
            assert.equal(localStorage.getItem('opencode.window.browser.dat:tabs'), 'local tabs');
            eval(scripts.sync);
            assert.deepEqual(reports.pop(), { 'settings.v3': 'existing', 'opencode-theme-id': 'dark' });
            localStorage.setItem('settings.v3', 'changed');
            flushTimers();
            assert.equal(reports.pop()['settings.v3'], 'changed');
            localStorage.setItem('opencode.window.browser.dat:tabs', 'more local tabs');
            flushTimers();
            assert.equal(reports.length, 0);
            localStorage.setItem('settings.v3', 'x'.repeat(131073));
            flushTimers();
            assert.equal('settings.v3' in reports.pop(), false);
            """,
        )
    }

    @Test
    fun storageMirrorStripsPermissionsFromBothSettingsGenerations() {
        runJavaScript(
            mapOf(
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
            ),
            """
            const reports = [];
            const value = () => JSON.stringify({
              general: { locale: 'en' }, permissions: { autoApprove: true },
            });
            localStorage.setItem('settings.v3', value());
            localStorage.setItem('opencode.global.dat:settings.v3', value());
            eval(scripts.sync);
            flushTimers();
            const snapshot = reports.pop();
            for (const key of ['settings.v3', 'opencode.global.dat:settings.v3']) {
              const settings = JSON.parse(snapshot[key]);
              assert.equal(settings.permissions, undefined, key + ' leaked permissions');
              assert.equal(settings.general.locale, 'en');
            }
            """,
        )
    }

    @Test
    fun autoAcceptStateReadsTheProjectOverrideAndReportsChanges() {
        runJavaScript(
            mapOf(
                "state" to
                    OpenCodeBrowserSnippets.buildAutoAcceptStateScript(
                        "window.states.push(state)",
                        projectID = "proj_1",
                    )!!,
                "other" to
                    OpenCodeBrowserSnippets.buildAutoAcceptStateScript(
                        "window.states.push(state); window.otherReports++",
                        projectID = "proj_2",
                    )!!,
            ),
            """
            window.states = [];
            window.otherReports = 0;
            const settings = permissions => JSON.stringify({ general: {}, permissions });
            const last = () => window.states.at(-1);
            eval(scripts.state);
            assert.equal(last(), '0');
            localStorage.setItem('settings.v3', settings({ autoApprove: true }));
            eval(scripts.state);
            // Each report reads the live value; the receiver keeps only the latest state.
            assert.equal(last(), '1');
            localStorage.setItem('settings.v3', settings({
              autoApprove: false, autoApproveProjects: { 'local\u0000proj_1': true },
            }));
            eval(scripts.state);
            assert.equal(last(), '1');
            // A different project's override never leaks into this one.
            localStorage.setItem('settings.v3', settings({
              autoApproveProjects: { 'local\u0000proj_2': true },
            }));
            eval(scripts.state);
            assert.equal(last(), '0');
            // SPA navigation reuses the loaded document and its existing storage listener.
            eval(scripts.other);
            assert.equal(last(), '1');
            localStorage.removeItem('settings.v3');
            assert.equal(last(), '0');
            assert.equal(window.otherReports, 2);
            eval(scripts.state);
            assert.equal(last(), '0');
            // Persisted writes are reported without a second script evaluation.
            flushTimers();
            const before = window.states.length;
            localStorage.setItem('settings.v3', settings({ autoApprove: true }));
            assert.ok(window.states.length > before);
            assert.equal(last(), '1');
            // Unrelated persisted keys do not trigger a report.
            const reports = window.states.length;
            localStorage.setItem('opencode-theme-id', 'dark');
            localStorage.setItem('opencode.global.dat:language', '{"locale":"en"}');
            assert.equal(window.states.length, reports);
            // Unreadable settings send nothing, so a parse error can never flip the toggle.
            const readable = window.states.length;
            localStorage.setItem('settings.v3', 'not json');
            assert.equal(window.states.length, readable);
            assert.equal(last(), '1');
            localStorage.clear();
            assert.equal(last(), '0');
            assert.equal(window.otherReports, 2, 'The previous project still reported a change');
            """,
        )
        assertNull(OpenCodeBrowserSnippets.buildAutoAcceptStateScript(null))
    }

    @Test
    fun autoAcceptStatePrefersRuneNamespacedSettings() {
        runJavaScript(
            mapOf(
                "state" to
                    OpenCodeBrowserSnippets.buildAutoAcceptStateScript(
                        "window.states.push(state)",
                        projectID = "proj_1",
                    )!!,
            ),
            """
            window.states = [];
            const settings = permissions => JSON.stringify({ general: {}, permissions });
            localStorage.setItem('settings.v3', settings({ autoApprove: false }));
            localStorage.setItem('opencode.global.dat:settings.v3', settings({
              autoApprove: false, autoApproveProjects: { 'local\u0000proj_1': true },
            }));
            eval(scripts.state);
            assert.equal(window.states.at(-1), '1');
            localStorage.setItem('opencode.global.dat:settings.v3', settings({ autoApprove: false }));
            assert.equal(window.states.at(-1), '0');
            const reports = window.states.length;
            localStorage.setItem('settings.v3', settings({ autoApprove: true }));
            assert.equal(window.states.at(-1), '0');
            assert.equal(window.states.length, reports, 'Legacy bare settings overrode Rune state');
            """,
        )
    }

    @Test
    fun runeShortcutDispatcherMatchesNativeGrammarAndStoragePrecedence() {
        runJavaScript(
            mapOf(
                "dispatch" to
                    OpenCodeBrowserSnippets.buildRuneShortcutDispatchScript(
                        listOf("settings.open" to "mod+comma"),
                    ),
            ),
            """
            class KeyboardEvent extends Event {
              constructor(type, init) {
                super(type, { cancelable: init.cancelable, bubbles: init.bubbles, composed: init.composed });
                for (const field of ['key', 'code', 'location', 'ctrlKey', 'metaKey', 'altKey', 'shiftKey', 'repeat', 'isComposing']) {
                  this[field] = init[field];
                }
              }
            }
            class Element extends EventTarget {}
            global.KeyboardEvent = KeyboardEvent;
            global.Element = Element;
            Object.defineProperty(globalThis, 'navigator', { value: { platform: 'Linux' }, configurable: true });
            global.location = { href: 'http://127.0.0.1:4096/' };
            global.requestAnimationFrame = callback => { callback(); return 1; };
            window.requestAnimationFrame = global.requestAnimationFrame;
            const canvas = new Element();
            const events = [];
            canvas.addEventListener('keydown', event => {
              events.push({ key: event.key, code: event.code, location: event.location, ctrlKey: event.ctrlKey,
                metaKey: event.metaKey, altKey: event.altKey, shiftKey: event.shiftKey });
              event.preventDefault();
            });
            document.querySelector = selector => selector.includes('canvas[data-rune-canvas]') ? canvas : null;
            document.activeElement = null;
            const namespaced = 'opencode.global.dat:settings.v3';
            const settings = value => JSON.stringify({ keybinds: { 'settings.open': value } });
            const dispatchWith = async (namespacedRaw, bareRaw = null) => {
              localStorage.clear();
              if (namespacedRaw !== null) localStorage.setItem(namespaced, namespacedRaw);
              if (bareRaw !== null) localStorage.setItem('settings.v3', bareRaw);
              events.length = 0;
              await eval(scripts.dispatch);
              return events.slice();
            };
            const check = (event, key, code, mods = {}) => {
              assert.equal(event.key, key);
              assert.equal(event.code, code);
              for (const field of ['ctrlKey', 'metaKey', 'altKey', 'shiftKey']) {
                assert.equal(event[field], mods[field] || false, field);
              }
              if (mods.location !== undefined) assert.equal(event.location, mods.location);
            };
            (async () => {
              for (const [spec, key, code, mods] of [
                ['alt+,', ',', 'Comma', { altKey: true }],
                ['mod++', '+', 'NumpadAdd', { ctrlKey: true, location: 3 }],
                ['ctrl + j', 'j', 'KeyJ', { ctrlKey: true }],
                ['mod+period', '.', 'Period', { ctrlKey: true }],
                ['primary+j', 'j', 'KeyJ', { ctrlKey: true }],
                ['opt+j', 'j', 'KeyJ', { altKey: true }],
                ['alt+shift+=', '+', 'Equal', { altKey: true, shiftKey: true }],
                ['alt+shift+[', '{', 'BracketLeft', { altKey: true, shiftKey: true }],
              ]) {
                const events = await dispatchWith(settings(spec));
                assert.equal(events.length, 1, spec);
                check(events[0], key, code, mods);
              }
              let events = await dispatchWith(settings('mod+alt+j mod+alt+k'));
              assert.equal(events.length, 2);
              check(events[0], 'j', 'KeyJ', { ctrlKey: true, altKey: true });
              check(events[1], 'k', 'KeyK', { ctrlKey: true, altKey: true });
              for (const spec of ['mod+alt+j,mod+notakey', 'mod+k+shift', 'mod+mod+k', ['mod+alt+j']]) {
                events = await dispatchWith(settings(spec));
                assert.equal(events.length, 1, JSON.stringify(spec));
                check(events[0], ',', 'Comma', { ctrlKey: true });
              }
              events = await dispatchWith(JSON.stringify({ keybinds: {} }), settings('alt+j'));
              check(events[0], ',', 'Comma', { ctrlKey: true });
              events = await dispatchWith('{', settings('alt+j'));
              check(events[0], ',', 'Comma', { ctrlKey: true });
              events = await dispatchWith(null, settings('alt+j'));
              check(events[0], 'j', 'KeyJ', { altKey: true });
            })().catch(error => { console.error(error); process.exitCode = 1; });
            """,
        )
    }

    @Test
    fun nativeAutoAcceptStaysOnItsOriginalPanel() {
        val snapshot =
            Gson()
                .toJson(
                    mapOf(
                        "settings.v3" to
                            """{"general":{"locale":"de"},"permissions":{"autoApprove":true,"autoApproveProjects":{"local\u0000project":true}}}""",
                    ),
                )
        runJavaScript(
            mapOf(
                "restore" to
                    OpenCodeBrowserSnippets.buildRestoreOpenCodeLocalStorageScript(snapshot),
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
                "seed" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "/work/project",
                        backendId = "native:project",
                    ),
                "otherBackend" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "/work/project",
                        backendId = "sbx:project",
                    ),
                "otherDirectory" to
                    OpenCodeBrowserSnippets.buildOpenProjectScript(
                        "/work/other",
                        backendId = "sbx:project",
                    ),
            ),
            """
            const key = 'settings.v3';
            const reports = [];
            const general = { locale: 'de' };
            const permissions = {
              autoApprove: true,
              autoApproveProjects: { ['http://127.0.0.1:1234\u0000project']: true },
            };
            const native = JSON.stringify({ general, permissions });
            eval(scripts.restore);
            assert.deepEqual(JSON.parse(localStorage.getItem(key)), { general });

            eval(scripts.seed);
            localStorage.setItem(key, native);
            eval(scripts.seed);
            eval(scripts.restore);
            eval(scripts.sync);
            assert.equal(localStorage.getItem(key), native);
            assert.deepEqual(JSON.parse(reports.pop()[key]), { general });

            eval(scripts.otherBackend);
            assert.deepEqual(JSON.parse(localStorage.getItem(key)), { general });
            localStorage.removeItem('opencode-intellij-permission-owner'); // Profile from before owner markers.
            localStorage.setItem(key, native);
            eval(scripts.otherDirectory);
            assert.deepEqual(JSON.parse(localStorage.getItem(key)), { general });
            """,
        )
    }

    @Test
    fun compactPatchIsIdempotentAndKeepsNativeQueriesWorking() {
        runJavaScript(
            mapOf(
                "compact" to
                    OpenCodeBrowserSnippets.buildCompactLayoutScript(
                        true,
                        OpenCodeWireProtocol.V1_18,
                    ),
            ),
            """
            const nativeQueries = [];
            window.matchMedia = media => { nativeQueries.push(media); return { media, matches: 'native' }; };
            eval(scripts.compact);
            const wrapped = window.matchMedia;
            assert.equal(window.matchMedia('(min-width: 768px)').matches, false);
            assert.equal(window.matchMedia('(max-width: 767px)').matches, true);
            assert.equal(window.matchMedia('(prefers-reduced-motion: reduce)').matches, 'native');
            assert.equal(window.matchMedia('(prefers-color-scheme: dark)').matches, 'native');
            assert.deepEqual(nativeQueries, ['(prefers-reduced-motion: reduce)', '(prefers-color-scheme: dark)']);
            eval(scripts.compact);
            assert.equal(window.matchMedia, wrapped);
            """,
        )
    }

    @Test
    fun heartbeatReportsVisibilityOncePerInstallAndAtBoundedCadence() {
        runJavaScript(
            mapOf(
                "heartbeat" to
                    OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                        true,
                        "reports.push(visibility)",
                    ),
            ),
            """
            const reports = [];
            const intervals = [];
            window.setInterval = (callback, millis) => intervals.push({ callback, millis });
            eval(scripts.heartbeat);
            eval(scripts.heartbeat);
            assert.deepEqual(reports, ['visible']);
            assert.equal(intervals.length, 1);
            assert.equal(intervals[0].millis, 5000);
            document.visibilityState = 'hidden';
            document.dispatchEvent(new Event('visibilitychange'));
            intervals[0].callback();
            assert.deepEqual(reports, ['visible', 'hidden', 'hidden']);
            """,
        )
    }

    private fun runJavaScript(scripts: Map<String, String?>, scenario: String) {
        scripts.forEach { (name, script) ->
            requireNotNull(script) { "Missing enabled script: $name" }
        }
        val node =
            System.getenv("PATH")
                .orEmpty()
                .split(File.pathSeparator)
                .flatMap { dir -> listOf(File(dir, "node"), File(dir, "node.exe")) }
                .firstOrNull { it.isFile && it.canExecute() }
        assumeTrue("node is not on PATH", node != null)
        val directory = Files.createTempDirectory("opencode-js-behavior-")
        try {
            val source = directory.resolve("scenario.cjs")
            Files.writeString(
                source,
                "const scripts = ${Gson().toJson(scripts)};\n" +
                    """
                    const assert = require('node:assert/strict');
                    class Storage {
                      constructor() { this.entries = new Map(); }
                      get length() { return this.entries.size; }
                      key(index) { return [...this.entries.keys()][index] ?? null; }
                      getItem(key) { return this.entries.get(key) ?? null; }
                      setItem(key, value) { this.entries.set(String(key), String(value)); }
                      removeItem(key) { this.entries.delete(key); }
                      clear() { this.entries.clear(); }
                    }
                    global.Storage = Storage;
                    global.window = new EventTarget();
                    global.document = new EventTarget();
                    document.visibilityState = 'visible';
                    global.localStorage = window.localStorage = new Storage();
                    window.location = { origin: 'http://127.0.0.1:4096' };
                    const timers = new Map();
                    let timerID = 0;
                    window.setTimeout = callback => { timers.set(++timerID, callback); return timerID; };
                    window.clearTimeout = id => timers.delete(id);
                    const flushTimers = () => { const pending = [...timers.values()]; timers.clear(); pending.forEach(fn => fn()); };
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
