package de.moritzf.opencodewebpanel.browser

import com.google.gson.Gson
import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun notificationPreferencesStayOnTheirOwnOriginWithoutChangingSharedStorage() {
        val sharedOrigin = "http://ocwp-abcd.localhost:4096"
        fun sync(
            version: String,
            project: String? = "project",
            browserUrl: String = "http://127.0.0.1:4096",
        ) =
            OpenCodeBrowserSnippets.buildSyncOpenCodeLocalStorageScript(
                "snapshots.push(JSON.parse(payload))",
                OpenCodeServerConnection(
                    "http://127.0.0.1:4096",
                    "",
                    version,
                    if (version.startsWith("1.")) OpenCodeWireProtocol.V1_18
                    else OpenCodeWireProtocol.V2_CLI,
                    1,
                    0,
                    projectID = project,
                    browserUrl = browserUrl,
                ),
                "alerts.push(JSON.parse(report))",
            )
        runJavaScript(
            mapOf("sync" to sync("2.5.1"), "loading" to sync("2.5.1", project = null)),
            """
            const snapshots = [], alerts = [];
            document.createElement = () => ({ canPlayType: () => '' });
            const origin = window.location.origin;
            const key = 'opencode.global.dat:session.preferences';
            const tabsKey = 'opencode.window.browser.dat:tabs';
            const settings = { sounds: {agentEnabled: false, permissions: 'yup-01', private: 'ignored'},
              permissions: { autoApprove: true, autoApproveProjects: {'local\u0000project': false} } };
            localStorage.setItem('settings.v3', JSON.stringify(JSON.stringify(settings)));
            localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({sounds:{agentEnabled:true}}));
            localStorage.setItem(key, JSON.stringify({muted:[origin + '\u0000ses_here','remote\u0000ses_other']}));
            localStorage.setItem(tabsKey, JSON.stringify([
              { type:'session', server:origin, sessionId:'ses_root', routeSessionId:'ses_child' },
              { type:'session', server:'remote', sessionId:'ses_remote' },
              { type:'draft', server:origin, draftID:'draft' },
            ]));
            // The first injection can precede Location registration.
            eval(scripts.loading);
            assert.equal(alerts.at(-1).auto, true);
            eval(scripts.sync);
            assert.deepEqual(alerts.at(-1), {
              muted:['ses_here'], hidden:false, open:['ses_root','ses_child'], auto:false,
              sounds:{agentEnabled:false, permissionsEnabled:true, permissions:'yup-01',
                questionsEnabled:true, errorsEnabled:true}
            });
            assert.equal(key in snapshots[0] || tabsKey in snapshots[0], false);
            assert.equal(JSON.stringify(snapshots[0]).includes('autoApprove'), false);
            const initial = alerts.length;
            localStorage.removeItem(key);
            assert.equal(alerts.length, initial + 1);
            assert.deepEqual(alerts.at(-1).muted, []);
            assert.equal(alerts.at(-1).auto, false, 'A stale reporter kept the global permission scope');
            const servers = 'opencode.global.dat:server';
            const remote = 'https://other.invalid';
            const hidden = { [origin]:true };
            localStorage.setItem(servers, JSON.stringify({ hidden }));
            assert.equal(alerts.at(-1).hidden, false, 'Home always shows at least its own server');
            const invalid = [null, 1, '', '  ', {http:{url:remote}}, {type:'plugin',http:{url:remote}}, {url:1}];
            localStorage.setItem(servers, JSON.stringify({list:[origin, ...invalid], hidden}));
            assert.equal(alerts.at(-1).hidden, false, 'Invalid entries and duplicate keys do not count');
            for (const entry of [remote, {url:remote}, {type:'http',http:{url:remote}}]) {
              localStorage.setItem(servers, JSON.stringify({ list:[entry], hidden }));
              assert.equal(alerts.at(-1).hidden, true);
              localStorage.setItem(servers, JSON.stringify({ list:[entry], hidden:{...hidden, [remote]:true} }));
              assert.equal(alerts.at(-1).hidden, false, 'all hidden falls back to the local server');
            }
            assert.equal(JSON.stringify(alerts).includes(remote), false);
            flushTimers();
            assert.equal(snapshots.length, 2, 'Transient writes persisted a new snapshot');
            localStorage.setItem('settings.v3', '{');
            assert.equal(alerts.at(-1).sounds, undefined);
            localStorage.clear();
            assert.equal(alerts.at(-1).hidden, false);
            assert.deepEqual(alerts.at(-1).open, []);
            const before = alerts.length;
            window.location.origin = 'http://127.0.0.1:4097';
            localStorage.setItem('settings.v3', JSON.stringify(settings));
            assert.equal(alerts.length, before);
            """,
        )
        runJavaScript(
            mapOf("local" to sync("2.5.1"), "shared" to sync("2.5.1", browserUrl = sharedOrigin)),
            """
            const snapshots = [], alerts = [];
            document.createElement = () => ({ canPlayType: () => '' });
            const aliases = ['http://localhost:4096', 'http://[::1]:4096', 'http://localhost:4097',
              'https://localhost:4096', 'sidecar', '$sharedOrigin'];
            localStorage.setItem('opencode.global.dat:session.preferences', JSON.stringify({
              muted: [...aliases.map((key,i) => key + '\u0000ses_' + i), 'sidecar\u0000ses_bad\u0000extra']
            }));
            eval(scripts.local);
            assert.deepEqual(alerts.at(-1).muted, ['ses_4']);
            localStorage.setItem('opencode.global.dat:server', JSON.stringify({list:aliases.slice(0,4)}));
            assert.deepEqual(alerts.at(-1).muted, ['ses_0', 'ses_1', 'ses_4']);
            localStorage.setItem('opencode.global.dat:server', '{');
            assert.deepEqual(alerts.at(-1).muted, ['ses_4'], 'Removed aliases must expire');
            assert.equal(alerts.at(-1).sounds, undefined, 'Broken storage should stay silent');
            window.location.origin = '$sharedOrigin';
            eval(scripts.shared);
            assert.deepEqual(alerts.at(-1).muted, ['ses_5']);
            """,
        )
        runJavaScript(
            mapOf(
                "classic" to sync("1.18.0"),
                "early" to sync("2.0.17"),
                "requests" to sync("2.2.3"),
                "mute" to sync("2.3.0"),
                "hidden" to sync("2.4.4"),
                "rune" to sync("2.6.7"),
                "solid" to sync("2.5.1"),
            ),
            """
            const snapshots = [], alerts = [];
            document.createElement = () => ({ canPlayType: () => '' });
            localStorage.setItem('settings.v3', JSON.stringify({sounds:{questionsEnabled:true}}));
            localStorage.setItem('opencode.global.dat:session.preferences', JSON.stringify({
              muted:['sidecar\u0000ses_1', 'remote\u0000ses_2']
            }));
            localStorage.setItem('opencode.global.dat:server', JSON.stringify({
              list: [{type:'http',http:{url:'https://other.invalid'}}],
              hidden: { [window.location.origin]: true }
            }));
            eval(scripts.classic);
            assert.equal(alerts.at(-1).sounds.questionsEnabled, undefined);
            assert.equal(alerts.at(-1).sounds.permissionsEnabled, true);
            assert.equal(alerts.at(-1).open, undefined);
            assert.deepEqual(alerts.at(-1).muted, []);
            eval(scripts.early);
            assert.deepEqual(alerts.at(-1).open, []);
            assert.equal(alerts.at(-1).sounds.permissionsEnabled, false);
            assert.equal(alerts.at(-1).sounds.questionsEnabled, undefined);
            eval(scripts.requests);
            assert.equal(alerts.at(-1).sounds.permissionsEnabled, true);
            assert.equal(alerts.at(-1).sounds.questionsEnabled, true);
            assert.deepEqual(alerts.at(-1).muted, []);
            eval(scripts.mute);
            assert.deepEqual(alerts.at(-1).muted, ['ses_1']);
            assert.equal(alerts.at(-1).hidden, false);
            eval(scripts.hidden);
            assert.equal(alerts.at(-1).hidden, true);
            document.createElement = () => ({ canPlayType: () => 'probably' });
            eval(scripts.solid);
            assert.equal(alerts.at(-1).sounds, undefined, 'AAC support needs no JVM copy');
            document.createElement = () => { throw Error('Rune owns its audio'); };
            eval(scripts.rune);
            assert.deepEqual(alerts.at(-1), { muted:['ses_1'], hidden:false });
            const servers = 'opencode.global.dat:server';
            const list = [{type:'http',http:{url:'other.invalid:4096/'}}];
            localStorage.setItem(servers, JSON.stringify({
              list:[null, ' ', {http:null, url:'other.invalid'}, {http:{url:1}}], hidden:{sidecar:true}
            }));
            assert.equal(alerts.at(-1).hidden, false);
            localStorage.setItem(servers, JSON.stringify({list, hidden:{sidecar:true}}));
            assert.equal(alerts.at(-1).hidden, true);
            localStorage.setItem(servers, JSON.stringify({
              list:[...list,' HTTPS://third.invalid/// '],
              hidden:{sidecar:true, 'http://other.invalid:4096':true, 'https://third.invalid':true}
            }));
            assert.equal(alerts.at(-1).hidden, false);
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
                    OpenCodeRuneFrontend.shortcuts.buildDispatchScript(
                        OpenCodeBrowserCommand.OPEN_SETTINGS,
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
            class Element extends EventTarget {
              hasAttribute() { return false; }
            }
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
                ['alt+,', '\u0080', 'Comma', { altKey: true }],
                ['mod++', '+', 'NumpadAdd', { ctrlKey: true, location: 3 }],
                ['ctrl + j', 'j', 'KeyJ', { ctrlKey: true }],
                ['mod+period', '.', 'Period', { ctrlKey: true }],
                ['primary+j', 'j', 'KeyJ', { ctrlKey: true }],
                ['opt+j', '\u0080', 'KeyJ', { altKey: true }],
                ['alt+shift+=', '\u0080', 'Equal', { altKey: true, shiftKey: true }],
                ['alt+shift+[', '\u0080', 'BracketLeft', { altKey: true, shiftKey: true }],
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
              check(events[0], '\u0080', 'KeyJ', { altKey: true });
              events = await dispatchWith(null, null, JSON.stringify({
                showAgentPicker: true, keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], '\u0080', 'KeyJ', { altKey: true }, 'pre-split Rune keybinds');
              events = await dispatchWith(settings('mod+comma'), null, JSON.stringify({
                showAgentPicker: true, keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], '\u0080', 'KeyJ', { altKey: true }, 'pre-split Rune beats V3');
              events = await dispatchWith(settings('mod+comma'), null, JSON.stringify({
                keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], ',', 'Comma', { ctrlKey: true }, 'split V3 keybinds win');
              events = await dispatchWith(null, settings('alt+k'), JSON.stringify({
                keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], '\u0080', 'KeyK', { altKey: true }, 'split bare V3 keybinds win');
              events = await dispatchWith(null, null, JSON.stringify({
                keybinds: { 'settings.open': 'alt+j' },
              }));
              check(events[0], '\u0080', 'KeyJ', { altKey: true }, 'Rune-only split keybinds');
              // Keep the physical code and modifiers, but never offer printable input to the editor.
              document.activeElement = { matches: () => true, hasAttribute: () => false };
              events = await dispatchWith(settings('ctrl+alt+j'));
              check(events[0], '\u0080', 'KeyJ', { ctrlKey: true, altKey: true });
              events = await dispatchWith(settings('j'));
              check(events[0], '\u0080', 'KeyJ');
              navigator.platform = 'MacIntel';
              events = await dispatchWith(settings('alt+shift+j'));
              check(events[0], '\u0080', 'KeyJ', { altKey: true, shiftKey: true });
              assert.equal((await dispatchWith(settings('alt+é'))).length, 0,
                'A key with no usable physical code could type into the field');
              document.querySelectorAll = () => [];
              for (const spec of ['alt+space', 'backspace', 'delete', 'enter', 'mod+x', 'ctrl+k', 'left', 'home']) {
                assert.equal((await dispatchWith(settings(spec))).length, 0, 'Unsafe edit outside a composer: ' + spec);
              }
              navigator.platform = 'Linux';
              document.activeElement = null;
              for (const spec of ['mod+v', 'mod+shift+v', 'shift+insert', 'mod+alt+j mod+v']) {
                assert.equal((await dispatchWith(settings(spec))).length, 0, 'Unsafe paste: ' + spec);
              }
              events = await dispatchWith(settings('mod+v, mod+j'));
              check(events[0], 'j', 'KeyJ', { ctrlKey: true });
              canvas.hasAttribute = () => true;
              assert.equal((await dispatchWith(settings('enter'))).length, 0, 'Enter could open a focused file');
              canvas.hasAttribute = () => false;
              document.activeElement = { matches: () => true, enterKeyHint: 'send' };
              global.requestAnimationFrame = callback => {
                document.activeElement.enterKeyHint = '';
                callback();
              };
              events = await dispatchWith(settings('mod+alt+j mod+alt+k'));
              assert.equal(events.length, 1, 'Second stroke followed a reused textarea into a picker');
              document.activeElement = null;
              for (const type of ['keydown', 'pointerdown', 'focusin', 'compositionstart', 'beforeinput', 'blur']) {
                global.requestAnimationFrame = callback => {
                  window.dispatchEvent(new Event(type));
                  callback();
                };
                events = await dispatchWith(settings('mod+alt+j mod+alt+k'));
                assert.equal(events.length, 1, 'Second stroke ignored ' + type);
              }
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
    fun narrowReviewRequiresOneEnabledDestinationAndAnUnambiguousSelection() {
        runJavaScript(
            mapOf(
                "toggle" to
                    OpenCodeRuneFrontend.shortcuts.buildDispatchScript(
                        OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL,
                    ),
            ),
            """
            Object.defineProperty(globalThis, 'navigator', { value: { platform: 'Linux' } });
            const clicks = [];
            const tab = name => ({
              _a11yPath: '/narrow-view-tabs/narrow-view-' + name,
              closest: () => null, getClientRects: () => [{}],
              getAttribute() { return String(!!this.selected); },
              click() { clicks.push(name); },
            });
            const session = tab('session'), changes = tab('review:changes'), other = tab('more');
            const tabs = [session, other];
            const lists = [{ querySelectorAll: () => tabs }];
            let dialog = null;
            document.querySelectorAll = () => lists;
            document.querySelector = selector => selector.startsWith('canvas') ? {} : dialog;
            (async () => {
              session.selected = true;
              await eval(scripts.toggle);
              tabs.push(changes, tab('review:changes'));
              await eval(scripts.toggle);
              tabs.pop();
              changes.disabled = true;
              await eval(scripts.toggle);
              changes.disabled = false;
              other.selected = true;
              await eval(scripts.toggle);
              session.selected = false;
              await eval(scripts.toggle);
              other.selected = false;
              session.selected = true;
              dialog = {};
              await eval(scripts.toggle);
              dialog = null;
              localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
                keybinds: { 'review.toggle': 'none' },
              }));
              await eval(scripts.toggle);
              assert.deepEqual(clicks, []);
              localStorage.clear();
              await eval(scripts.toggle);
              session.selected = false;
              changes.selected = true;
              await eval(scripts.toggle);
              assert.deepEqual(clicks, ['review:changes', 'session']);
            })().catch(error => { console.error(error); process.exitCode = 1; });
            """,
        )
    }

    @Test
    fun runeShortcutReturnsOnlyToTheUninterruptedOriginalComposer() {
        runJavaScript(
            mapOf(
                "palette" to
                    OpenCodeRuneFrontend.shortcuts.buildDispatchScript(
                        OpenCodeBrowserCommand.COMMAND_PALETTE,
                    ),
            ),
            """
            Object.defineProperty(globalThis, 'navigator', { value: { platform: 'MacIntel' } });
            global.KeyboardEvent = class extends Event {
              constructor(type, options) { super(type, options); this.key = options.key; }
            };
            const frames = [];
            global.requestAnimationFrame = fn => frames.push(fn);
            const tick = async () => { frames.shift()?.(); await Promise.resolve(); };
            global.setTimeout = window.setTimeout;
            global.clearTimeout = window.clearTimeout;
            global.location = { href: '' };
            localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
              keybinds: { 'command.palette': 'alt+q' },
            }));
            const field = { matches: () => true };
            const target = new EventTarget();
            target.focus = () => { document.activeElement = target; };
            target.hasAttribute = () => false;
            let clicks, dialog, focused, editorReady;
            const prompt = { _a11yPath: '/prompt-clip/prompt', click() { clicks++; } };
            const form = {
              closest: () => null, getBoundingClientRect: () => ({ width: 320, height: 100 }),
              querySelectorAll: () => editorReady ? [prompt] : [],
            };
            document.hasFocus = () => focused;
            document.querySelectorAll = () => [form];
            document.querySelector = selector => {
              if (selector.startsWith('canvas')) return target;
              if (selector.startsWith('textarea')) return field.enterKeyHint === 'send' ? field : null;
              return dialog;
            };
            target.addEventListener('keydown', event => {
              assert.equal(document.activeElement, target);
              event.preventDefault();
              // The picker reuses the proxy a frame before its mirror appears.
              document.activeElement = field;
              field.enterKeyHint = '';
            });
            (async () => {
              window.navigation = new EventTarget();
              for (const change of ['none', 'route', 'round trip', 'form', 'blur', 'pointerdown', 'typing', 'timeout']) {
                location.href = 'http://127.0.0.1:4096/?session=ses_first';
                editorReady = false;
                focused = form.isConnected = true;
                clicks = 0;
                dialog = null;
                document.activeElement = field;
                field.enterKeyHint = 'send';
                await eval(scripts.palette);
                await tick();
                dialog = {};
                await tick();
                assert.equal(clicks, 0);
                if (change === 'timeout') flushTimers();
                if (change === 'typing') window.dispatchEvent(new KeyboardEvent('keydown', { key: 'a' }));
                window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
                await tick();
                dialog = null;
                document.activeElement = target;
                await tick();
                if (change === 'route') location.href += '2';
                if (change === 'round trip') {
                  window.navigation.dispatchEvent(Object.assign(new Event('currententrychange'), {
                    from: { url: location.href + '2' },
                  }));
                }
                if (change === 'form') form.isConnected = false;
                if (change === 'blur') focused = false;
                if (change === 'pointerdown') window.dispatchEvent(new Event('pointerdown'));
                editorReady = true;
                await tick();
                assert.equal(clicks, change === 'none' ? 1 : 0, change);
                assert.equal(frames.length, 0, change);
                assert.equal(timers.size, 0, change);
              }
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
    fun ownedProjectIdentityDoesNotEnableSolidSharedDraftSeeding() {
        val connection =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "fixture",
                "2.5.1",
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
                "/repo/app",
                "testProjectID",
                "/repo",
            )
        fun seed(backend: String) =
            checkNotNull(
                OpenCodeBrowserSnippets.frontend("2.5.1")
                    .storage
                    .buildProjectSeed(connection, backend, "/repo/app"),
            )
        assertTrue(seed("service:project").contains("testProjectID"))
        assertFalse(seed("native:project").contains("testProjectID"))
        assertFalse(seed("sbx:project").contains("testProjectID"))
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
}
