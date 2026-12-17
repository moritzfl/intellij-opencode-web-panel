package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserScriptSupport.PERSISTED_STORAGE_KEY_FILTER_JS
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

internal object OpenCodeStorageScripts {
    @Language("JavaScript")
    private val PERMISSION_SETTINGS_JS =
        """
        const settingsKey = window.localStorage.getItem('opencode.global.dat:settings.v3') !== null
          ? 'opencode.global.dat:settings.v3' : 'settings.v3';
        const withoutPermissionSettings = (value) => {
          try {
            const settings = JSON.parse(value);
            if (settings && Object.hasOwn(settings, 'permissions')) {
              delete settings.permissions;
              return JSON.stringify(settings);
            }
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
          key === 'settings.v3' || key === 'opencode.global.dat:settings.v3'
            ? withoutPermissionSettings(value) : value
        );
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
                  const current = window.localStorage.getItem(settingsKey);
                  const cleared = withoutPermissionSettings(current);
                  if (cleared !== current) window.localStorage.setItem(settingsKey, cleared);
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
              const sameWorktree = (left, right) => {
                if (typeof left !== 'string' || typeof right !== 'string') return false;
                const norm = (value) => {
                  let next = value.replace(/\\/g, '/').replace(/\/+$/g, '');
                  if (/^[A-Za-z]:\//.test(next) || next.startsWith('//')) next = next.toLowerCase();
                  return next;
                };
                return norm(left) === norm(right);
              };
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
    fun buildAutoAcceptStateScript(stateCallback: String?, projectID: String? = null): String? {
        if (stateCallback == null) return null
        val project = projectID?.let { "'${escapeJavaScript(it)}'" } ?: "undefined"
        @Language("JavaScript")
        val script =
            """
            (() => {
              // Each SPA selection gets its own project and JVM revision, even in one document.
              const projectID = $project;
              const scope = 'local';
              const settingsKey = window.localStorage.getItem('opencode.global.dat:settings.v3') !== null
                ? 'opencode.global.dat:settings.v3' : 'settings.v3';
              const read = () => {
                try {
                  const raw = window.localStorage.getItem(settingsKey);
                  const settings = raw ? JSON.parse(raw) : undefined;
                  const permissions = settings?.permissions;
                  const enabled = projectID
                    ? permissions?.autoApproveProjects?.[scope + '\u0000' + projectID] ?? permissions?.autoApprove
                    : permissions?.autoApprove;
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
                if (event.key === settingsKey || event.key === null) refresh();
              });
              for (const method of ['setItem', 'removeItem', 'clear']) {
                const previous = Storage.prototype[method];
                Storage.prototype[method] = function(key) {
                  const result = previous.apply(this, arguments);
                  try {
                    if (this === window.localStorage && (method === 'clear' || key === settingsKey)) refresh();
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
              try { window.localStorage.clear(); } catch (_) {}
              try { window.sessionStorage.clear(); } catch (_) {}
            })();
        """
        return script.trimIndent()
    }

    fun buildRestoreOpenCodeLocalStorageScript(snapshot: String?): String? {
        val text = snapshot?.trim().orEmpty()
        if (text.isBlank() || text == "{}") return null
        val payload = escapeJavaScript(text)
        @Language("JavaScript")
        val script =
            """
            (() => {
              const raw = '$payload';
              $STORAGE_MIRROR_JS
              try {
                const snapshot = JSON.parse(raw);
                if (!snapshot || typeof snapshot !== 'object' || Array.isArray(snapshot)) return;
                for (const [key, value] of Object.entries(snapshot)) {
                  if (!shouldPersistKey(key) || typeof value !== 'string') continue;
                  if (window.localStorage.getItem(key) === null) {
                    window.localStorage.setItem(key, mirrorValue(key, value));
                  }
                }
                // Port-auto relaunches (and localhost↔127.0.0.1 flips) leave stale server keys
                // in already-present entries; rewrite those in place too.
                const existingKeys = [];
                for (let index = 0; index < window.localStorage.length; index += 1) {
                  const key = window.localStorage.key(index);
                  // The live settings.v3 can contain server-scoped auto-accept overrides.
                  if (key !== settingsKey && shouldPersistKey(key)) existingKeys.push(key);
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
              const queueSend = () => {
                if (pending !== undefined) window.clearTimeout(pending);
                pending = window.setTimeout(() => {
                  pending = undefined;
                  send();
                }, 100);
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
              window.addEventListener('pagehide', send);
              window.addEventListener('beforeunload', send);
              send();
            })();
        """
        return script.trimIndent()
    }
}
