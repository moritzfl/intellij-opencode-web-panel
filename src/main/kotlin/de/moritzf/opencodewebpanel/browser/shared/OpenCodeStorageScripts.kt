package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.PERSISTED_STORAGE_KEY_FILTER_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

internal object OpenCodeStorageScripts {
    @Language("JavaScript")
    private val SETTINGS_KEYS_JS =
        """
        const bareSettingsKey = 'settings.v3';
        const namespacedSettingsKey = 'opencode.global.dat:settings.v3';
        const runeSettingsKey = 'opencode.global.dat:rune.settings';
        // Rune migrates the bare key only while the namespaced key is absent. Once created,
        // even an empty or malformed namespaced value is authoritative.
        const authoritativeSettingsKey = () =>
          window.localStorage.getItem(namespacedSettingsKey) !== null
            ? namespacedSettingsKey : bareSettingsKey;
        const isV3SettingsKey = (key) => key === bareSettingsKey || key === namespacedSettingsKey;
        const isSettingsKey = (key) => isV3SettingsKey(key) || key === runeSettingsKey;
        const readSettingsJson = (key) => {
          const raw = window.localStorage.getItem(key);
          if (raw === null) return undefined;
          try {
            const parsed = JSON.parse(raw);
            return typeof parsed === 'string' ? JSON.parse(parsed) : parsed;
          } catch (_) { return null; }
        };
        const settingsObject = (value) => value && typeof value === 'object' && !Array.isArray(value) ? value : {};
        const readSolidSettings = () => {
          const value = readSettingsJson(authoritativeSettingsKey());
          return value === null ? null : settingsObject(value);
        };
        const mergeRunePermissions = (rune, v3) => {
          const left = settingsObject(rune?.permissions);
          const right = settingsObject(v3?.permissions);
          if (rune?.permissions == null && v3?.permissions == null) return undefined;
          const merged = Object.assign({}, left, right);
          for (const key of ['projects', 'autoApproveProjects']) {
            if (left[key] != null || right[key] != null) {
              merged[key] = Object.assign({}, settingsObject(left[key]), settingsObject(right[key]));
            }
          }
          return merged;
        };
        const readRuneSettings = () => {
          const runeValue = readSettingsJson(runeSettingsKey);
          const rune = settingsObject(runeValue);
          // A flat pre-split document is complete and wins without consulting V3.
          if (Object.prototype.hasOwnProperty.call(rune, 'showAgentPicker')) return rune;
          const v3Value = window.localStorage.getItem(namespacedSettingsKey) === null
            ? readSettingsJson(bareSettingsKey) : readSettingsJson(namespacedSettingsKey);
          // Missing keys are different from malformed authoritative data. The latter must not
          // turn into an empty permission set and flip a live Auto-Accept toggle.
          if (runeValue === null || v3Value === null) return null;
          const v3 = settingsObject(v3Value);
          const merged = Object.assign({}, rune, v3);
          if (v3.keybinds == null && rune.keybinds != null) merged.keybinds = rune.keybinds;
          const permissions = mergeRunePermissions(rune, v3);
          if (permissions !== undefined) merged.permissions = permissions;
          return merged;
        };
        """
            .trimIndent()

    @Language("JavaScript")
    private val PERMISSION_SETTINGS_JS =
        """
        $SETTINGS_KEYS_JS
        const stripPermissions = (parsed) => {
          if (typeof parsed === 'string') {
            const inner = JSON.parse(parsed);
            const stripped = stripPermissions(inner);
            return stripped === inner ? parsed : JSON.stringify(stripped);
          }
          if (parsed && typeof parsed === 'object' && !Array.isArray(parsed) &&
              Object.hasOwn(parsed, 'permissions')) {
            const copy = { ...parsed };
            delete copy.permissions;
            return copy;
          }
          return parsed;
        };
        const withoutPermissionSettings = (value) => {
          try {
            const parsed = JSON.parse(value);
            const stripped = stripPermissions(parsed);
            return stripped === parsed ? value : JSON.stringify(stripped);
          } catch (_) {}
          return value;
        };
        """
            .trimIndent()

    @Language("JavaScript")
    private val STORAGE_MIRROR_JS =
        """
        $PERSISTED_STORAGE_KEY_FILTER_JS
        $PERMISSION_SETTINGS_JS
        const mirrorValue = (key, value) => rewriteLoopbackServerRefs(
          isSettingsKey(key) ? withoutPermissionSettings(value) : value
        );
        """
            .trimIndent()

    @Language("JavaScript")
    private val SAME_WORKTREE_JS =
        """
        const sameWorktree = (left, right) => {
          if (typeof left !== 'string' || typeof right !== 'string') return false;
          const norm = (value) => {
            let next = value.replace(/\\/g, '/').replace(/\/+$/g, '');
            if (/^[A-Za-z]:\//.test(next) || next.startsWith('//')) next = next.toLowerCase();
            return next;
          };
          return norm(left) === norm(right);
        };
        """
            .trimIndent()

    fun buildOpenProjectScript(
        projectBasePath: String?,
        serverUrl: String? = null,
        selectLegacyProject: Boolean = true,
        backendId: String? = null,
        sharedProjectID: String? = null,
        sharedProjectRoot: String? = null,
    ): String? {
        if (projectBasePath.isNullOrBlank()) return null
        val directory = escapeJavaScript(projectBasePath)
        val originGuard =
            serverUrl
                ?.let(OpenCodeServerProtocol::buildOrigin)
                ?.let(::escapeJavaScript)
                ?.let {
                    @Language("JavaScript")
                    val guard = "if (window.location.origin !== '$it') return;"
                    guard
                }
                .orEmpty()
        @Language("JavaScript")
        val legacySelection =
            if (selectLegacyProject) {
                """
                state.lastProject = state.lastProject && typeof state.lastProject === 'object' && !Array.isArray(state.lastProject)
                  ? state.lastProject : {};
                state.lastProject[scope] = directory;
                """
                    .trimIndent()
            } else if (sharedProjectID != null) {
                """
                const projectID = '${escapeJavaScript(sharedProjectID)}';
                state.lastProjectID = { ...state.lastProjectID, [scope]: projectID };
                const used = state.usedProjectIDs?.[scope];
                if (!Array.isArray(used) || !used.includes(projectID)) {
                  state.usedProjectIDs = { ...state.usedProjectIDs, [scope]: [projectID, ...(Array.isArray(used) ? used : [])] };
                }
                """
            } else ""
        val sharedSeed = if (sharedProjectID == null) "" else sharedDraftSeed(sharedProjectRoot)
        @Language("JavaScript")
        val permissionOwnerSeed =
            backendId
                ?.let {
                    val backend = escapeJavaScript(it)
                    """
                $PERMISSION_SETTINGS_JS
                const ownerKey = 'opencode-intellij-permission-owner';
                const owner = JSON.stringify({ backend: '$backend', directory });
                const rawOwner = window.localStorage.getItem(ownerKey);
                let previousOwner;
                try { previousOwner = JSON.parse(rawOwner); } catch (_) {}
                const differentOwner = rawOwner !== null &&
                  (previousOwner?.backend !== '$backend' || !sameWorktree(previousOwner?.directory, directory));
                if (differentOwner || (previous !== null && !sameWorktree(previous, directory))) {
                  const currentKey = authoritativeSettingsKey();
                  const current = window.localStorage.getItem(currentKey);
                  const cleared = withoutPermissionSettings(current);
                  if (cleared !== current) window.localStorage.setItem(currentKey, cleared);
                }
                if (rawOwner !== owner) window.localStorage.setItem(ownerKey, owner);
                """
                        .trimIndent()
                }
                .orEmpty()
        val differentOwnerCheck = if (backendId == null) "" else " || differentOwner"
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              const directory = '$${directory}';
              const scope = 'local';
              $$originGuard
              $$SAME_WORKTREE_JS
              const markerKey = 'opencode-intellij-project';
              try {
                const previous = window.localStorage.getItem(markerKey);
                $$permissionOwnerSeed
                if (!previous || !sameWorktree(previous, directory)$$differentOwnerCheck) {
                  const staleKeys = [
                    'opencode.window.browser.dat:tabs',
                    'opencode.window.browser.dat:tabs.recent',
                    'opencode.window.browser.dat:tabs.info',
                    'opencode.window.browser.dat:tabs.closed',
                    'opencode.window.browser.dat:tabs.panes',
                    'opencode.window.browser.dat:tabs.panes.shared',
                    'opencode.window.browser.dat:tabs.groups',
                    'opencode.window.browser.dat:tabs.autoGroups',
                  ];
                  for (const key of staleKeys) window.localStorage.removeItem(key);
                }
                if (previous !== directory) window.localStorage.setItem(markerKey, directory);
              } catch (_) {}
              try {
                const storageKey = 'opencode.global.dat:server';
                const raw = window.localStorage.getItem(storageKey);
                let parsed = {};
                let parseFailed = false;
                try { parsed = raw ? JSON.parse(raw) : {}; } catch (_) { parseFailed = true; }
                const isPlainObject = !!parsed && typeof parsed === 'object' && !Array.isArray(parsed);
                if (!parseFailed && parsed !== null && !isPlainObject) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Skipping OpenCode project seed: unrecognized project-state schema');
                  }
                } else {
                  const state = isPlainObject ? parsed : {};
                  state.projects = state.projects && typeof state.projects === 'object' && !Array.isArray(state.projects)
                    ? state.projects : {};
                  const projects = Array.isArray(state.projects[scope]) ? state.projects[scope] : [];
                  let found = false;
                  const nextProjects = [];
                  for (const project of projects) {
                    if (!project || !sameWorktree(project.worktree, directory)) {
                      nextProjects.push(project);
                      continue;
                    }
                    if (found) continue;
                    found = true;
                    nextProjects.push(Object.assign({}, project, {
                      worktree: directory,
                      expanded: typeof project.expanded === 'boolean' ? project.expanded : true,
                    }));
                  }
                  if (!found) nextProjects.unshift({ worktree: directory, expanded: true });
                  state.projects[scope] = nextProjects;
                  $$legacySelection
                  const nextRaw = JSON.stringify(state);
                  if (nextRaw !== raw) window.localStorage.setItem(storageKey, nextRaw);
                  $$sharedSeed
                }
              } catch (error) {
                if (window.console && window.console.warn) {
                  window.console.warn('Failed to seed OpenCode project state', error);
                }
              }
            })();
        """
        return script.trimIndent()
    }

    /**
     * Isolates native auto-accept choices when a Rune origin changes backend or canonical
     * directory. Runs at document start and is idempotent for retries. Unlike
     * [buildOpenProjectScript], this guard never writes Solid project markers, project preferences,
     * or session tabs.
     */
    fun buildRunePermissionOwnerGuardScript(
        backendId: String?,
        canonicalDirectory: String?,
    ): String? {
        if (backendId.isNullOrBlank() || canonicalDirectory.isNullOrBlank()) return null
        val backend = escapeJavaScript(backendId)
        val directory = escapeJavaScript(canonicalDirectory)
        @Language("JavaScript")
        val script =
            """
            (() => {
              const directory = '$directory';
              $SAME_WORKTREE_JS
              try {
                $PERMISSION_SETTINGS_JS
                const ownerKey = 'opencode-intellij-permission-owner';
                const owner = JSON.stringify({ backend: '$backend', directory });
                const rawOwner = window.localStorage.getItem(ownerKey);
                let previousOwner;
                try { previousOwner = JSON.parse(rawOwner); } catch (_) {}
                const differentOwner = rawOwner !== null &&
                  (previousOwner?.backend !== '$backend' || !sameWorktree(previousOwner?.directory, directory));
                if (differentOwner) {
                  // All generations are one logical settings profile. Clear every live copy so
                  // a later migration cannot resurrect the previous owner's permissions.
                  for (const key of [namespacedSettingsKey, bareSettingsKey, runeSettingsKey]) {
                    const current = window.localStorage.getItem(key);
                    const cleared = withoutPermissionSettings(current);
                    if (cleared !== current) window.localStorage.setItem(key, cleared);
                  }
                }
                if (rawOwner !== owner) window.localStorage.setItem(ownerKey, owner);
              } catch (_) {}
            })();
            """
        return script.trimIndent()
    }

    /**
     * A service's default project can be unrelated to this panel. Seed an empty window once,
     * leaving Home, notifications and existing tabs to the SPA. Older 2.x and native New Tab
     * resolve Local to the main checkout even for a draft opened in a subdirectory.
     */
    @Language("JavaScript")
    private fun sharedDraftSeed(projectRoot: String?): String =
        $$"""
        if (window.__ocwpSharedDrafts) return;
        window.__ocwpSharedDrafts = true;
        const key = 'opencode.window.browser.dat:tabs';
        const tabs = () => JSON.parse(localStorage.getItem(key) || '[]');
        if (location.pathname === '/' && document.readyState === 'loading' && tabs().length === 0) {
          const draftID = crypto.randomUUID();
          localStorage.setItem(key, JSON.stringify([
            { type: 'draft', server: location.origin, draftID, directory, worktree: directory }
          ]));
          history.replaceState(history.state, '', '/new-session?draftId=' + draftID);
        }
        const root = '$${escapeJavaScript(projectRoot.orEmpty())}';
        if (!root || sameWorktree(root, directory)) return;
        const currentDraft = () => {
          if (location.pathname !== '/new-session') return;
          const id = new URLSearchParams(location.search).get('draftId');
          try {
            return tabs().find(t => t.type === 'draft' && t.server === location.origin && t.draftID === id);
          } catch (_) {}
        };
        // Recent versions navigate optimistically to the new session before issuing the POST.
        let pending;
        window.navigation?.addEventListener('navigate', e => {
          const target = new URL(e.destination.url);
          if (target.href === location.href) return;
          pending = target.origin === location.origin && /^\/server\/[^/]+\/session\/ses_/.test(target.pathname)
            ? { url: target.href, draft: currentDraft() } : undefined;
        });
        const previousFetch = window.fetch;
        window.fetch = async function(input, init) {
          if (input instanceof Request && input.method === 'POST' && !init?.body &&
              input.url === location.origin + '/api/session') {
            const active = currentDraft();
            const draft = active ?? (pending?.url === location.href ? pending.draft : undefined);
            pending = undefined;
            // Home creates a draft at the checkout root. An explicit workspace choice
            // persists a worktree (including "main"); leave those and other projects alone.
            if (draft && (sameWorktree(draft.directory, directory) || sameWorktree(draft.directory, root)) &&
                (!draft.worktree || sameWorktree(draft.worktree, directory))) {
              const body = await input.clone().json().catch(() => null);
              if (body?.id?.startsWith('ses_') && !body.parentID && sameWorktree(body.location?.directory, root) &&
                  (active || body.id === location.pathname.split('/').pop())) {
                body.location.directory = directory;
                input = new Request(input, { body: JSON.stringify(body) });
              }
            }
          }
          return previousFetch.call(this, input, init);
        };
        """

    /**
     * Reports OpenCode 2's native auto-accept state to the JVM so the panel's toggle mirrors it.
     *
     * OpenCode keys the default and per-project overrides in `settings.v3` under `permissions`
     * (project keys are `<scope>\0<projectID>`). Only the default is readable without knowing the
     * session's project ID, which is the state shown on Home and on builds before 2.0.28. A
     * conversation's own project override is resolved JVM-side from [projectID] when present.
     */
    fun buildAutoAcceptStateScript(stateCallback: String?, projectID: String? = null): String? =
        buildAutoAcceptStateScriptAtFrontend(stateCallback, projectID, rune = false)

    fun buildAutoAcceptStateScriptAtFrontend(
        stateCallback: String?,
        projectID: String? = null,
        rune: Boolean = false,
    ): String? {
        if (stateCallback == null) return null
        val project = projectID?.let { "'${escapeJavaScript(it)}'" } ?: "undefined"
        val reader = if (rune) "readRuneSettings" else "readSolidSettings"
        val observer = if (rune) "isSettingsKey" else "isV3SettingsKey"
        @Language("JavaScript")
        val script =
            """
            (() => {
              // Each SPA selection gets its own project and JVM revision, even in one document.
              const projectID = $project;
              const scope = 'local';
              const runeFrontend = ${rune};
              $SETTINGS_KEYS_JS
              const read = () => {
                try {
                  const settings = ${reader}();
                  if (settings === null) return '';
                  const permissions = settings?.permissions;
                  const override = permissions?.autoApproveProjects?.[scope + '\u0000' + projectID] ??
                    (runeFrontend ? permissions?.projects?.[scope + '\u0000' + projectID] : undefined);
                  const enabled = projectID ? override ?? permissions?.autoApprove : permissions?.autoApprove;
                  return enabled === true ? '1' : '0';
                } catch (_) {
                  return '';
                }
              };
              const report = () => {
                const state = read();
                if (!state) return;
                try { $stateCallback; } catch (_) {}
              };
              const installed = !!window.__opencodeIntellijAutoAcceptStateReport;
              window.__opencodeIntellijAutoAcceptStateReport = report;
              report();
              if (installed) return;
              const refresh = () => window.__opencodeIntellijAutoAcceptStateReport();
              window.addEventListener('storage', (event) => {
                if (${observer}(event.key) || event.key === null) refresh();
              });
              for (const method of ['setItem', 'removeItem', 'clear']) {
                const previous = Storage.prototype[method];
                Storage.prototype[method] = function(key) {
                  const result = previous.apply(this, arguments);
                  try {
                    if (this === window.localStorage &&
                        (method === 'clear' || ${observer}(String(key)))) refresh();
                  } catch (_) {}
                  return result;
                };
              }
            })();
        """
        return script.trimIndent()
    }

    fun buildClearOpenCodeWebStateScript(): String {
        @Language("JavaScript")
        val script =
            """
            (() => {
              // Explicit user reset is the one operation allowed to erase saved tip history.
              window.__opencodeIntellijClearWebState = true;
              try { window.localStorage.clear(); } catch (_) {}
              try { window.sessionStorage.clear(); } catch (_) {}
              delete window.__opencodeIntellijClearWebState;
            })();
        """
        return script.trimIndent()
    }

    fun buildRestoreOpenCodeLocalStorageScript(snapshot: String?): String? =
        buildRestoreOpenCodeLocalStorageScriptAtFrontend(snapshot, rune = false)

    fun buildRestoreOpenCodeLocalStorageScriptAtFrontend(
        snapshot: String?,
        rune: Boolean,
    ): String? {
        val text = snapshot?.trim().orEmpty()
        if (text.isBlank() || text == "{}") return null
        val payload = escapeJavaScript(text)
        val settingsRestore =
            if (rune) {
                """
                // Pre-split Rune is one complete document. Split Rune and V3 are complementary;
                // restore each missing document without replacing a live generation.
                const snapshotString = key => typeof snapshot[key] === 'string' ? snapshot[key] : null;
                const live = key => window.localStorage.getItem(key) !== null;
                const v3SnapshotKey = snapshotString(namespacedSettingsKey) !== null
                  ? namespacedSettingsKey : snapshotString(bareSettingsKey) !== null ? bareSettingsKey : null;
                const liveV3Key = live(namespacedSettingsKey) ? namespacedSettingsKey
                  : live(bareSettingsKey) ? bareSettingsKey : null;
                const runeSnapshot = snapshotString(runeSettingsKey);
                let runeDocument;
                let runeMalformed = false;
                try {
                  const parsed = runeSnapshot === null ? undefined : JSON.parse(runeSnapshot);
                  runeDocument = typeof parsed === 'string' ? JSON.parse(parsed) : parsed;
                } catch (_) { runeMalformed = true; }
                const preSplit = runeDocument && typeof runeDocument === 'object' &&
                  !Array.isArray(runeDocument) && Object.hasOwn(runeDocument, 'showAgentPicker');
                const splitRune = runeSnapshot !== null && !runeMalformed && !preSplit;
                const hasLiveSettings = live(bareSettingsKey) || live(namespacedSettingsKey) || live(runeSettingsKey);
                if (splitRune) {
                  // V3 alternatives remain generations: never resurrect the non-authoritative one.
                  if (v3SnapshotKey !== null && !live(v3SnapshotKey) &&
                      (liveV3Key === null || liveV3Key === v3SnapshotKey) &&
                      (!hasLiveSettings || live(runeSettingsKey) || liveV3Key !== null)) {
                    window.localStorage.setItem(v3SnapshotKey, mirrorValue(v3SnapshotKey, snapshot[v3SnapshotKey]));
                  }
                  if (!live(runeSettingsKey)) {
                    window.localStorage.setItem(runeSettingsKey, mirrorValue(runeSettingsKey, runeSnapshot));
                  }
                } else {
                  let settingsSnapshotKey = v3SnapshotKey;
                  if (preSplit || !runeMalformed && runeSnapshot !== null && settingsSnapshotKey === null) {
                    settingsSnapshotKey = runeSettingsKey;
                  }
                  if (!hasLiveSettings && settingsSnapshotKey !== null) {
                    const value = snapshot[settingsSnapshotKey];
                    window.localStorage.setItem(settingsSnapshotKey, mirrorValue(settingsSnapshotKey, value));
                  }
                }
                """
            } else {
                """
                // Solid reads the bare key directly. Restore each generation independently;
                // a namespaced value must never suppress a missing bare settings.v3.
                for (const key of [bareSettingsKey, namespacedSettingsKey]) {
                  if (typeof snapshot[key] !== 'string' || window.localStorage.getItem(key) !== null) continue;
                  window.localStorage.setItem(key, mirrorValue(key, snapshot[key]));
                }
                """
            }
        @Language("JavaScript")
        val script =
            """
            (() => {
              const raw = '$payload';
              $STORAGE_MIRROR_JS
              try {
                const snapshot = JSON.parse(raw);
                if (!snapshot || typeof snapshot !== 'object' || Array.isArray(snapshot)) return;
                $settingsRestore
                for (const [key, value] of Object.entries(snapshot)) {
                  if (isSettingsKey(key) || !shouldPersistKey(key) || typeof value !== 'string') continue;
                  if (window.localStorage.getItem(key) === null) {
                    window.localStorage.setItem(key, mirrorValue(key, value));
                  }
                }
                // Port-auto relaunches (and localhost↔127.0.0.1 flips) leave stale server keys
                // in already-present entries; rewrite those in place too.
                const existingKeys = [];
                for (let index = 0; index < window.localStorage.length; index += 1) {
                  const key = window.localStorage.key(index);
                  // Live settings in either generation can contain server-scoped auto-accept overrides.
                  if (!isSettingsKey(key) && shouldPersistKey(key)) existingKeys.push(key);
                }
                for (const key of existingKeys) {
                  const current = window.localStorage.getItem(key);
                  if (typeof current !== 'string') continue;
                  const rewritten = rewriteLoopbackServerRefs(current);
                  if (rewritten !== current) window.localStorage.setItem(key, rewritten);
                }
              } catch (error) {
                if (window.console && window.console.warn) {
                  window.console.warn('Failed to restore OpenCode localStorage snapshot', error);
                }
              }
            })();
        """
        return script.trimIndent()
    }

    fun buildSyncOpenCodeLocalStorageScript(openStorageCallback: String?): String? {
        if (openStorageCallback == null) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              $STORAGE_MIRROR_JS
              // Bound each mirrored value so a single oversized entry (e.g. a huge cached theme
              // CSS) cannot bloat the IDE-side settings store.
              const MAX_VALUE_CHARS = 131072;
              const snapshot = () => {
                const entries = {};
                for (let index = 0; index < window.localStorage.length; index += 1) {
                  const key = window.localStorage.key(index);
                  if (!shouldPersistKey(key)) continue;
                  const value = window.localStorage.getItem(key);
                  if (typeof value === 'string' && value.length <= MAX_VALUE_CHARS) {
                    entries[key] = mirrorValue(key, value);
                  }
                }
                return entries;
              };
              const send = () => {
                let payload = '{}';
                try {
                  payload = JSON.stringify(snapshot());
                } catch (_) {
                  return;
                }
                $openStorageCallback;
              };
              if (window.__opencodeIntellijLocalStorageSyncInstalled) {
                send();
                return;
              }
              window.__opencodeIntellijLocalStorageSyncInstalled = true;
              let pending = undefined;
              let flushing = false;
              const queueSend = () => {
                if (pending !== undefined) {
                  window.clearTimeout(pending);
                  pending = undefined;
                }
                // Rune can persist its write-behind state after our pagehide listener. Once
                // unloading starts, every wrapped write must reach the JVM before the page dies.
                if (flushing) {
                  send();
                  return;
                }
                pending = window.setTimeout(() => {
                  pending = undefined;
                  send();
                }, 100);
              };
              const flush = () => {
                flushing = true;
                queueSend();
              };
              const resume = () => {
                // beforeunload may be canceled and pagehide may enter bfCache. If the document
                // survives, restore normal debouncing instead of sending every later write.
                flushing = false;
                if (pending !== undefined) {
                  window.clearTimeout(pending);
                  pending = undefined;
                }
                queueSend();
              };
              const originalSetItem = Storage.prototype.setItem;
              const originalRemoveItem = Storage.prototype.removeItem;
              const originalClear = Storage.prototype.clear;
              // The original method always runs first and its result is always returned; the
              // mirror tail is additionally try-caught so no bug in it can ever escalate into
              // breaking the SPA's own storage operations (this is the only page-wide API patch).
              Storage.prototype.setItem = function(key, value) {
                const result = originalSetItem.apply(this, arguments);
                try {
                  if (this === window.localStorage && shouldPersistKey(String(key))) queueSend();
                } catch (_) {}
                return result;
              };
              Storage.prototype.removeItem = function(key) {
                const result = originalRemoveItem.apply(this, arguments);
                try {
                  if (this === window.localStorage && shouldPersistKey(String(key))) queueSend();
                } catch (_) {}
                return result;
              };
              Storage.prototype.clear = function() {
                const result = originalClear.apply(this, arguments);
                try {
                  if (this === window.localStorage) queueSend();
                } catch (_) {}
                return result;
              };
              document.addEventListener('visibilitychange', () => {
                if (document.visibilityState === 'hidden') send();
              });
              window.addEventListener('pagehide', flush);
              window.addEventListener('beforeunload', flush);
              window.addEventListener('pageshow', resume);
              document.addEventListener('visibilitychange', () => {
                if (!document.hidden) resume();
              });
              send();
            })();
        """
        return script.trimIndent()
    }
}
