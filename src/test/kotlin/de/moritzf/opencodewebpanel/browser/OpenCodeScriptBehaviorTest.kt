package de.moritzf.opencodewebpanel.browser

import com.google.gson.Gson
import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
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
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        "C:/Work/Repo",
                        "http://127.0.0.1:4096",
                    ),
                "seedProjectIds" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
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
                    OpenCodeSolidFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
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
    fun storageRestoreTreatsBothSettingsGenerationsAsOneLogicalValue() {
        val bare = """{"general":{"locale":"bare-snapshot"}}"""
        val namespaced = """{"general":{"locale":"namespaced-snapshot"}}"""
        val liveBare = """{"general":{"locale":"live-bare"}}"""
        val liveNamespaced = """{"general":{"locale":"live-namespaced"}}"""
        runJavaScript(
            mapOf(
                "restoreBoth" to
                    OpenCodeRuneFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        Gson()
                            .toJson(
                                mapOf(
                                    "settings.v3" to bare,
                                    "opencode.global.dat:settings.v3" to namespaced,
                                ),
                            ),
                    ),
                "restoreBare" to
                    OpenCodeRuneFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        Gson().toJson(mapOf("settings.v3" to bare)),
                    ),
                "restoreSolidBoth" to
                    OpenCodeSolidFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        Gson()
                            .toJson(
                                mapOf(
                                    "settings.v3" to bare,
                                    "opencode.global.dat:settings.v3" to namespaced,
                                ),
                            ),
                    ),
            ),
            """
            const bareKey = 'settings.v3';
            const namespacedKey = 'opencode.global.dat:settings.v3';
            eval(scripts.restoreBoth);
            assert.equal(localStorage.getItem(bareKey), null);
            assert.equal(localStorage.getItem(namespacedKey), '$namespaced');

            localStorage.clear();
            localStorage.setItem(bareKey, '$liveBare');
            eval(scripts.restoreBoth);
            assert.equal(localStorage.getItem(bareKey), '$liveBare');
            assert.equal(localStorage.getItem(namespacedKey), null,
              'A namespaced snapshot resurrected beside live bare settings');

            localStorage.clear();
            localStorage.setItem(namespacedKey, '$liveNamespaced');
            eval(scripts.restoreBoth);
            assert.equal(localStorage.getItem(namespacedKey), '$liveNamespaced');
            assert.equal(localStorage.getItem(bareKey), null,
              'A bare snapshot resurrected beside live namespaced settings');

            localStorage.clear();
            eval(scripts.restoreBare);
            assert.equal(localStorage.getItem(bareKey), '$bare');
            assert.equal(localStorage.getItem(namespacedKey), null);

            localStorage.setItem(bareKey, '$liveBare');
            localStorage.setItem(namespacedKey, '$liveNamespaced');
            eval(scripts.restoreBoth);
            assert.equal(localStorage.getItem(bareKey), '$liveBare');
            assert.equal(localStorage.getItem(namespacedKey), '$liveNamespaced');

            localStorage.clear();
            eval(scripts.restoreSolidBoth);
            assert.equal(localStorage.getItem(bareKey), '$bare',
              'Solid restore dropped the bare settings generation');
            assert.equal(localStorage.getItem(namespacedKey), '$namespaced');
            """,
        )
    }

    @Test
    fun storageRestoreCompletesSplitRuneDocumentsWithoutReplacingLiveValues() {
        val namespacedKey = "opencode.global.dat:settings.v3"
        val runeKey = "opencode.global.dat:rune.settings"
        val v3 = """{"general":{"locale":"v3"},"permissions":{"autoApprove":true}}"""
        val rune =
            """{"keybinds":{"settings.open":"alt+j"},"permissions":{"projects":{"local\u0000proj_1":true}}}"""
        val preSplit =
            """{"showAgentPicker":true,"general":{"locale":"pre"},"permissions":{"autoApprove":true}}"""
        runJavaScript(
            mapOf(
                "restoreSplit" to
                    OpenCodeRuneFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        Gson().toJson(mapOf(namespacedKey to v3, runeKey to rune)),
                    ),
                "restorePreSplit" to
                    OpenCodeRuneFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        Gson().toJson(mapOf(namespacedKey to v3, runeKey to preSplit)),
                    ),
                "restoreMalformed" to
                    OpenCodeRuneFrontend.storage.buildRestoreOpenCodeLocalStorageScript(
                        Gson().toJson(mapOf(namespacedKey to v3, runeKey to "{")),
                    ),
            ),
            """
            const namespacedKey = '$namespacedKey';
            const runeKey = '$runeKey';
            eval(scripts.restoreSplit);
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).general.locale, 'v3');
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).keybinds['settings.open'], 'alt+j');
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).permissions, undefined);
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).permissions, undefined);

            localStorage.clear();
            localStorage.setItem(namespacedKey, '{"general":{"locale":"live"}}');
            eval(scripts.restoreSplit);
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).general.locale, 'live');
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).keybinds['settings.open'], 'alt+j');

            localStorage.clear();
            localStorage.setItem(runeKey, '{"keybinds":{"live":"alt+l"}}');
            eval(scripts.restoreSplit);
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).keybinds.live, 'alt+l');
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).general.locale, 'v3');

            localStorage.clear();
            eval(scripts.restorePreSplit);
            assert.equal(localStorage.getItem(namespacedKey), null);
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).showAgentPicker, true);

            localStorage.clear();
            eval(scripts.restoreMalformed);
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).general.locale, 'v3');
            assert.equal(localStorage.getItem(runeKey), null);
            """,
        )
    }

    @Test
    fun storageMirrorStripsPermissionsFromSettingsDocuments() {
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
            localStorage.setItem('opencode.global.dat:rune.settings', value());
            eval(scripts.sync);
            flushTimers();
            const snapshot = reports.pop();
            for (const key of ['settings.v3', 'opencode.global.dat:settings.v3', 'opencode.global.dat:rune.settings']) {
              const settings = JSON.parse(snapshot[key]);
              assert.equal(settings.permissions, undefined, key + ' leaked permissions');
              assert.equal(settings.general.locale, 'en');
            }
            """,
        )
    }

    @Test
    fun storageMirrorStripsDoubleEncodedPermissionsAndPreservesTheStringLayer() {
        runJavaScript(
            mapOf(
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
            ),
            """
            const reports = [];
            const value = JSON.stringify({
              general: { locale: 'en' }, permissions: { autoApprove: true },
            });
            const doubleEncoded = JSON.stringify(value);
            for (const key of ['settings.v3', 'opencode.global.dat:settings.v3', 'opencode.global.dat:rune.settings']) {
              localStorage.setItem(key, doubleEncoded);
            }
            eval(scripts.sync);
            flushTimers();
            const snapshot = reports.pop();
            for (const key of ['settings.v3', 'opencode.global.dat:settings.v3', 'opencode.global.dat:rune.settings']) {
              const inner = JSON.parse(snapshot[key]);
              assert.equal(typeof inner, 'string', key + ' lost its encoding layer');
              const settings = JSON.parse(inner);
              assert.equal(settings.permissions, undefined, key + ' leaked double-encoded permissions');
              assert.equal(settings.general.locale, 'en');
            }
            """,
        )
    }

    @Test
    fun storageMirrorFlushesPendingAndLateWritesDuringPagehide() {
        runJavaScript(
            mapOf(
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
            ),
            """
            const reports = [];
            const key = 'opencode.global.dat:settings.v3';
            const value = locale => JSON.stringify({ general: { locale } });
            const locales = () => reports.map(report => JSON.parse(report[key]).general.locale);
            localStorage.setItem(key, value('initial'));
            eval(scripts.sync);
            reports.length = 0;
            localStorage.setItem(key, value('pending'));
            assert.equal(reports.length, 0);

            // Rune's write-behind flush runs after the panel's pagehide listener.
            window.addEventListener('pagehide', () => localStorage.setItem(key, value('rune-pagehide')));
            window.dispatchEvent(new Event('pagehide'));
            assert.deepEqual(locales(), ['pending', 'rune-pagehide']);
            flushTimers();
            assert.equal(reports.length, 2, 'A stale debounced timer fired after pagehide');

            window.addEventListener('beforeunload', () => localStorage.setItem(key, value('rune-unload')));
            const beforeUnloadReports = reports.length;
            window.dispatchEvent(new Event('beforeunload'));
            assert.equal(reports.length, beforeUnloadReports + 2);
            assert.equal(locales().at(-1), 'rune-unload');
            """,
        )
    }

    @Test
    fun storageMirrorResumesDebouncingWhenAnUnloadIsCanceled() {
        runJavaScript(
            mapOf(
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
            ),
            """
            const reports = [];
            const key = 'opencode.global.dat:settings.v3';
            const value = locale => JSON.stringify({ general: { locale } });
            localStorage.setItem(key, value('initial'));
            eval(scripts.sync);
            reports.length = 0;

            window.dispatchEvent(new Event('beforeunload'));
            assert.equal(reports.length, 1);
            window.dispatchEvent(new Event('pageshow'));
            reports.length = 0;
            localStorage.setItem(key, value('one'));
            localStorage.setItem(key, value('two'));
            assert.equal(reports.length, 0, 'A surviving page sent every write synchronously');
            flushTimers();
            assert.equal(reports.length, 1);
            assert.equal(JSON.parse(reports[0][key]).general.locale, 'two');

            window.dispatchEvent(new Event('pagehide'));
            document.visibilityState = 'visible';
            document.dispatchEvent(new Event('visibilitychange'));
            reports.length = 0;
            localStorage.setItem(key, value('three'));
            localStorage.setItem(key, value('four'));
            assert.equal(reports.length, 0, 'A bfCache-restored page lost debouncing');
            flushTimers();
            assert.equal(reports.length, 1);
            assert.equal(JSON.parse(reports[0][key]).general.locale, 'four');
            """,
        )
    }

    @Test
    fun autoAcceptStateReadsTheProjectOverrideAndReportsChanges() {
        runJavaScript(
            mapOf(
                "state" to
                    OpenCodeSolidFrontend.storage.buildAutoAcceptStateScript(
                        "window.states.push(state)",
                        projectID = "proj_1",
                    )!!,
                "other" to
                    OpenCodeSolidFrontend.storage.buildAutoAcceptStateScript(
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
        assertNull(OpenCodeSolidFrontend.storage.buildAutoAcceptStateScript(null))
        assertNull(OpenCodeRuneFrontend.storage.buildAutoAcceptStateScript(null))
    }

    @Test
    fun autoAcceptSolidIgnoresRuneDocumentsAndMalformedRuneJson() {
        runJavaScript(
            mapOf(
                "state" to
                    OpenCodeSolidFrontend.storage.buildAutoAcceptStateScript(
                        "window.states.push(state)",
                        projectID = "proj_1",
                    )!!,
            ),
            """
            window.states = [];
            const namespacedKey = 'opencode.global.dat:settings.v3';
            const runeKey = 'opencode.global.dat:rune.settings';
            const settings = enabled => JSON.stringify({ permissions: { autoApprove: enabled } });
            localStorage.setItem(namespacedKey, settings(true));
            localStorage.setItem(runeKey, '{');
            eval(scripts.state);
            assert.equal(window.states.at(-1), '0', 'Solid read a namespaced value without bare settings');
            localStorage.setItem('settings.v3', settings(true));
            assert.equal(window.states.at(-1), '1');
            const reports = window.states.length;
            localStorage.setItem(runeKey, JSON.stringify({
              showAgentPicker: true, permissions: { autoApprove: false },
            }));
            localStorage.setItem(namespacedKey, settings(false));
            assert.equal(window.states.length, reports, 'Solid observed a Rune-only write');
            assert.equal(window.states.at(-1), '1', 'Rune overrode authoritative Solid V3 state');
            localStorage.setItem('settings.v3', settings(false));
            assert.equal(window.states.at(-1), '0');
            localStorage.setItem('settings.v3', JSON.stringify({ permissions: {
              autoApprove: false, projects: { 'local\u0000proj_1': true },
            } }));
            assert.equal(window.states.at(-1), '0', 'Solid used Rune projects as a fallback');
            """,
        )
    }

    @Test
    fun autoAcceptRuneOverlaysTheEntireProjectMapAndGlobalDefaultIndependently() {
        runJavaScript(
            mapOf(
                "first" to
                    OpenCodeRuneFrontend.storage.buildAutoAcceptStateScript(
                        "window.states.push(state)",
                        projectID = "proj_1",
                    )!!,
                "second" to
                    OpenCodeRuneFrontend.storage.buildAutoAcceptStateScript(
                        "window.states.push(state); window.secondReports++",
                        projectID = "proj_2",
                    )!!,
            ),
            """
            window.states = [];
            window.secondReports = 0;
            const namespacedKey = 'opencode.global.dat:settings.v3';
            const runeKey = 'opencode.global.dat:rune.settings';
            localStorage.setItem(runeKey, JSON.stringify({ permissions: {
              autoApprove: false,
              projects: { 'local\u0000proj_1': true, 'local\u0000proj_2': true },
            } }));
            localStorage.setItem(namespacedKey, JSON.stringify({ permissions: {
              autoApproveProjects: { 'local\u0000proj_2': false },
            } }));
            eval(scripts.first);
            assert.equal(window.states.at(-1), '0', 'A stale project override survived a new V3 map');
            localStorage.setItem(namespacedKey, JSON.stringify({ permissions: { autoApproveProjects: {} } }));
            assert.equal(window.states.at(-1), '0', 'An empty project map restored a removed override');
            localStorage.setItem(namespacedKey, JSON.stringify({ permissions: {
              autoApprove: false, autoApproveProjects: null,
            } }));
            assert.equal(window.states.at(-1), '1', 'Null V3 field erased the flat project map');
            localStorage.setItem(namespacedKey, JSON.stringify({ permissions: {
              autoApprove: true, autoApproveProjects: { 'local\u0000proj_2': false },
            } }));
            assert.equal(window.states.at(-1), '1', 'Global default did not apply');
            eval(scripts.second);
            assert.equal(window.states.at(-1), '0', 'V3 project override did not win by field');
            assert.equal(window.secondReports, 1);
            """,
        )
    }

    @Test
    fun autoAcceptStatePrefersRuneNamespacedSettings() {
        runJavaScript(
            mapOf(
                "state" to
                    OpenCodeRuneFrontend.storage.buildAutoAcceptStateScript(
                        "window.states.push(state)",
                        projectID = "proj_1",
                    )!!,
            ),
            """
            window.states = [];
            const bareKey = 'settings.v3';
            const namespacedKey = 'opencode.global.dat:settings.v3';
            const runeKey = 'opencode.global.dat:rune.settings';
            const settings = permissions => JSON.stringify({ general: {}, permissions });
            localStorage.setItem(bareKey, settings({
              autoApprove: true, autoApproveProjects: { 'local\u0000proj_1': false },
            }));
            const nativeSetItem = Storage.prototype.setItem;
            const nativeRemoveItem = Storage.prototype.removeItem;
            eval(scripts.state);
            assert.equal(window.states.at(-1), '0');

            // First namespaced key creation switches the authoritative generation immediately.
            localStorage.setItem(namespacedKey, settings({
              autoApprove: false, autoApproveProjects: { 'local\u0000proj_1': true },
            }));
            assert.equal(window.states.at(-1), '1');
            localStorage.setItem(namespacedKey, settings({ autoApprove: false }));
            assert.equal(window.states.at(-1), '0');

            // Both generations are observed, but only the authoritative one supplies state.
            const reports = window.states.length;
            localStorage.setItem(bareKey, settings({ autoApprove: true }));
            assert.equal(window.states.at(-1), '0');
            assert.equal(window.states.length, reports + 1, 'The legacy generation was not observed');
            nativeRemoveItem.call(localStorage, namespacedKey);
            window.dispatchEvent(Object.assign(new Event('storage'), { key: namespacedKey }));
            assert.equal(window.states.at(-1), '1', 'Removal did not fall back to bare settings');
            nativeSetItem.call(localStorage, bareKey, settings({ autoApprove: false }));
            window.dispatchEvent(Object.assign(new Event('storage'), { key: bareKey }));
            assert.equal(window.states.at(-1), '0', 'A bare storage event was not observed');
            localStorage.removeItem(bareKey);
            assert.equal(window.states.at(-1), '0');

            localStorage.setItem(bareKey, settings({ autoApprove: false }));
            localStorage.setItem(namespacedKey, settings({ autoApprove: true }));
            assert.equal(window.states.at(-1), '1', 'A later first key creation was missed');

            localStorage.clear();
            localStorage.setItem(runeKey, JSON.stringify({
              showAgentPicker: true,
              permissions: { autoApprove: false, projects: { 'local\u0000proj_1': true } },
            }));
            window.dispatchEvent(Object.assign(new Event('storage'), { key: runeKey }));
            assert.equal(window.states.at(-1), '1', 'Pre-split Rune project permissions were ignored');
            localStorage.setItem(namespacedKey, settings({ autoApprove: false }));
            assert.equal(window.states.at(-1), '1', 'V3 overrode a pre-split Rune document');
            """,
        )
    }

    @Test
    fun runeShortcutDispatcherMatchesNativeGrammarAndStoragePrecedence() {
        runJavaScript(
            mapOf(
                "dispatch" to
                    OpenCodeRuneFrontend.shortcuts.buildShortcutDispatchScript(
                        listOf("settings.open" to "mod+comma"),
                        requiredPageUrl = "http://127.0.0.1:4096/",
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
            const runeKey = 'opencode.global.dat:rune.settings';
            const settings = value => JSON.stringify({ keybinds: { 'settings.open': value } });
            const dispatchWith = async (namespacedRaw, bareRaw = null, runeRaw = null) => {
              localStorage.clear();
              if (namespacedRaw !== null) localStorage.setItem(namespaced, namespacedRaw);
              if (bareRaw !== null) localStorage.setItem('settings.v3', bareRaw);
              if (runeRaw !== null) localStorage.setItem(runeKey, runeRaw);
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
              events = await dispatchWith(null, null, JSON.stringify({
                showAgentPicker: true, keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], 'j', 'KeyJ', { altKey: true }, 'pre-split Rune keybinds');
              events = await dispatchWith(settings('mod+comma'), null, JSON.stringify({
                showAgentPicker: true, keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], 'j', 'KeyJ', { altKey: true }, 'pre-split Rune beats V3');
              events = await dispatchWith(settings('mod+comma'), null, JSON.stringify({
                keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], ',', 'Comma', { ctrlKey: true }, 'split V3 keybinds win');
              events = await dispatchWith(null, settings('alt+k'), JSON.stringify({
                keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], 'k', 'KeyK', { altKey: true }, 'split bare V3 keybinds win');
              events = await dispatchWith(null, null, JSON.stringify({
                keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], 'j', 'KeyJ', { altKey: true }, 'Rune-only split keybinds');
              global.requestAnimationFrame = callback => {
                location.href += '?session=ses_other';
                callback();
              };
              events = await dispatchWith(settings('mod+alt+j mod+alt+k'));
              assert.equal(events.length, 1, 'Second key followed the first into another route');
              check(events[0], 'j', 'KeyJ', { ctrlKey: true, altKey: true });
            })().catch(error => { console.error(error); process.exitCode = 1; });
            """,
        )
    }

    @Test
    fun runePermissionOwnerGuardClearsOnlyChangedOwnersWithoutSolidWrites() {
        runJavaScript(
            mapOf(
                "guard" to
                    OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript(
                        backendId = "native:project",
                        canonicalDirectory = "/work/project",
                    ),
                "otherBackend" to
                    OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript(
                        backendId = "sbx:project",
                        canonicalDirectory = "/work/project",
                    ),
                "otherDirectory" to
                    OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript(
                        backendId = "sbx:project",
                        canonicalDirectory = "/work/other",
                    ),
            ),
            """
            const bareKey = 'settings.v3';
            const namespacedKey = 'opencode.global.dat:settings.v3';
            const runeKey = 'opencode.global.dat:rune.settings';
            const ownerKey = 'opencode-intellij-permission-owner';
            const solidEntries = {
              'opencode-intellij-project': 'solid marker',
              'opencode.global.dat:server': 'solid project',
              'opencode.global.dat:layout.page': 'solid layout',
              'opencode.window.browser.dat:tabs': 'solid tabs',
            };
            for (const [key, value] of Object.entries(solidEntries)) localStorage.setItem(key, value);
            const settings = (locale, autoApprove) => JSON.stringify({
              general: { locale }, permissions: { autoApprove },
            });
            localStorage.setItem(bareKey, settings('bare', true));
            localStorage.setItem(runeKey, JSON.stringify({
              showAgentPicker: true, general: { locale: 'rune' }, permissions: { autoApprove: true },
            }));

            // A profile without an owner marker is adopted without destroying its choices.
            eval(scripts.guard);
            assert.equal(JSON.parse(localStorage.getItem(bareKey)).permissions.autoApprove, true);
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).permissions.autoApprove, true);
            assert.deepEqual(JSON.parse(localStorage.getItem(ownerKey)), {
              backend: 'native:project', directory: '/work/project',
            });

            localStorage.setItem(namespacedKey, settings('namespaced', false));
            eval(scripts.guard);
            assert.equal(JSON.parse(localStorage.getItem(bareKey)).permissions.autoApprove, true);
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).permissions.autoApprove, false,
              'A same-owner retry cleared live permissions');
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).permissions.autoApprove, true,
              'A same-owner retry cleared legacy Rune permissions');

            eval(scripts.otherBackend);
            for (const key of [bareKey, namespacedKey, runeKey]) {
              assert.equal(JSON.parse(localStorage.getItem(key)).permissions, undefined, key);
            }
            assert.equal(JSON.parse(localStorage.getItem(bareKey)).general.locale, 'bare');
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).general.locale, 'namespaced');
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).general.locale, 'rune');

            localStorage.setItem(bareKey, settings('bare-again', true));
            localStorage.setItem(namespacedKey, settings('namespaced-again', true));
            localStorage.setItem(runeKey, JSON.stringify({
              showAgentPicker: true, general: { locale: 'rune-again' }, permissions: { autoApprove: true },
            }));
            eval(scripts.otherBackend);
            assert.equal(JSON.parse(localStorage.getItem(bareKey)).permissions.autoApprove, true);
            assert.equal(JSON.parse(localStorage.getItem(namespacedKey)).permissions.autoApprove, true,
              'An idempotent retry cleared new same-owner choices');
            assert.equal(JSON.parse(localStorage.getItem(runeKey)).permissions.autoApprove, true,
              'An idempotent retry cleared new legacy Rune choices');

            eval(scripts.otherDirectory);
            for (const key of [bareKey, namespacedKey, runeKey]) {
              assert.equal(JSON.parse(localStorage.getItem(key)).permissions, undefined, key);
            }
            for (const [key, value] of Object.entries(solidEntries)) {
              assert.equal(localStorage.getItem(key), value, key + ' was modified');
            }
            """,
        )
        assertNull(
            OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript(null, "/work/project"),
        )
        assertNull(
            OpenCodeRuneFrontend.storage.buildPermissionOwnerGuardScript("native:project", null),
        )
    }

    @Test
    fun projectSeedIsBoundToTheBrowserOriginAndClearsAllSettingsWhenTheOwnerChanges() {
        val connection =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "fixture",
                "2.6.4",
                OpenCodeWireProtocol.V2_CLI,
                1L,
                0L,
                browserUrl = "http://ocwp-fixture.localhost:4096",
            )
        fun seed(version: String, directory: String) =
            OpenCodeBrowserSnippets.frontend(version)
                .storage
                .buildProjectSeed(connection.copy(version = version), "service:fixture", directory)
        runJavaScript(
            mapOf(
                "rune" to seed("v2.6.4", "/work/project"),
                "solid" to seed("2.5.1", "/work/project"),
                "other" to seed("2.5.1", "/work/other"),
                "backslash" to seed("2.6.0", "/work\\other"),
            ),
            """
            const keys = ['settings.v3', 'opencode.global.dat:settings.v3', 'opencode.global.dat:rune.settings'];
            const marker = 'opencode-intellij-project';
            const owner = 'opencode-intellij-permission-owner';
            const saved = JSON.stringify({ general: { locale: 'de' }, permissions: { autoApprove: true } });
            eval(scripts.rune);
            eval(scripts.solid);
            assert.equal(localStorage.length, 0, 'Seed ran on the physical service origin');
            window.location.origin = 'http://ocwp-fixture.localhost:4096';
            localStorage.setItem(marker, '/work/old');
            eval(scripts.rune);
            assert.equal(localStorage.getItem(marker), '/work/old');
            assert.equal(JSON.parse(localStorage.getItem(owner)).directory, '/work/project');
            for (const key of keys) localStorage.setItem(key, saved);
            eval(scripts.solid);
            assert.equal(localStorage.getItem(marker), '/work/project');
            for (const key of keys) assert.equal(localStorage.getItem(key), saved, key);
            eval(scripts.other);
            for (const key of keys) {
              assert.deepEqual(JSON.parse(localStorage.getItem(key)), { general: { locale: 'de' } }, key);
              localStorage.setItem(key, saved);
            }
            eval(scripts.backslash);
            for (const key of keys) assert.equal(JSON.parse(localStorage.getItem(key)).permissions, undefined, key);
            """,
        )
        assertNull(
            OpenCodeRuneFrontend.storage.buildProjectSeed(
                connection.copy(wireProtocol = OpenCodeWireProtocol.UNKNOWN),
                "service:fixture",
                "/work/project",
            ),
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
                    OpenCodeSolidFrontend.storage.buildRestoreOpenCodeLocalStorageScript(snapshot),
                "sync" to
                    OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                        "reports.push(JSON.parse(payload))",
                    ),
                "seed" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        "/work/project",
                        backendId = "native:project",
                    ),
                "otherBackend" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
                        "/work/project",
                        backendId = "sbx:project",
                    ),
                "otherDirectory" to
                    OpenCodeSolidFrontend.storage.buildOpenProjectScript(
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
                    OpenCodeSolidFrontend.layout.buildCompactLayoutScript(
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
