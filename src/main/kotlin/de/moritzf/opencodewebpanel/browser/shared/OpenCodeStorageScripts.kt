package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.PERSISTED_STORAGE_KEY_FILTER_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

/**
 * Storage isolation and mirroring apply to every profile, including when a port changes clients.
 */
internal abstract class OpenCodeStorageScripts {
    abstract fun buildProjectSeed(
        connection: OpenCodeServerConnection,
        backendId: String,
        directory: String,
    ): String?

    /** Defines `observes(key)` and `readPermissions()` for the current client. */
    protected abstract val permissionReader: String

    /** Selects which missing settings documents to restore from `snapshot`. */
    protected abstract val restoreSettings: String

    @Language("JavaScript")
    protected val SETTINGS_READER_JS =
        """
        $SETTINGS_KEYS_JS
        const readSettingsJson = key => {
          const raw = window.localStorage.getItem(key);
          if (raw === null) return undefined;
          try {
            const parsed = JSON.parse(raw);
            return typeof parsed === 'string' ? JSON.parse(parsed) : parsed;
          } catch (_) { return null; }
        };
        """
            .trimIndent()

    @Language("JavaScript")
    protected val SAME_WORKTREE_JS =
        """
        const sameWorktree = (left, right) => {
          if (typeof left !== 'string' || typeof right !== 'string') return false;
          const norm = (value) => {
            if (/^(?:[A-Za-z]:[\\/]|[\\/]{2})/.test(value)) {
              value = value.replace(/\\/g, '/').toLowerCase();
            }
            return value.replace(/\/+$/g, '');
          };
          return norm(left) === norm(right);
        };
        """
            .trimIndent()

    protected fun originGuard(serverUrl: String?): String =
        serverUrl
            ?.let(OpenCodeServerProtocol::buildOrigin)
            ?.let { "if (window.location.origin !== '${escapeJavaScript(it)}') return;" }
            .orEmpty()

    /** An explicit owner supersedes any legacy project marker left by a previous frontend. */
    @Language("JavaScript")
    protected fun permissionOwner(backendId: String, legacyChange: String = "false"): String =
        """
        $PERMISSION_SETTINGS_JS
        const ownerKey = 'opencode-intellij-permission-owner';
        const backend = '${escapeJavaScript(backendId)}';
        const owner = JSON.stringify({ backend, directory });
        const rawOwner = window.localStorage.getItem(ownerKey);
        let previousOwner;
        try { previousOwner = JSON.parse(rawOwner); } catch (_) {}
        const differentOwner = rawOwner === null ? $legacyChange :
          previousOwner?.backend !== backend || !sameWorktree(previousOwner?.directory, directory);
        if (differentOwner) {
          // A later upgrade or downgrade can make any of these copies authoritative again.
          for (const key of [namespacedSettingsKey, bareSettingsKey, runeSettingsKey]) {
            const current = window.localStorage.getItem(key);
            const cleared = withoutPermissionSettings(current);
            if (cleared !== current) window.localStorage.setItem(key, cleared);
          }
        }
        if (rawOwner !== owner) window.localStorage.setItem(ownerKey, owner);
        """
            .trimIndent()

    /** Report the active project's override, or the global state on Home. */
    fun buildAutoAcceptStateScript(stateCallback: String?, projectID: String? = null): String? {
        if (stateCallback == null) return null
        val project = projectID?.let { "'${escapeJavaScript(it)}'" } ?: "undefined"
        @Language("JavaScript")
        val script =
            """
            (() => {
              // Each SPA selection gets its own project and JVM revision, even in one document.
              const projectID = $project;
              $permissionReader
              const report = () => {
                try {
                  const permissions = readPermissions();
                  if (permissions === null) return;
                  const override = projectID ? permissions?.autoApproveProjects?.['local\u0000' + projectID] : undefined;
                  const enabled = typeof override === 'boolean' ? override : permissions?.autoApprove;
                  const state = enabled === true ? '1' : '0';
                  $stateCallback;
                } catch (_) {}
              };
              const installed = !!window.__opencodeIntellijAutoAcceptStateReport;
              window.__opencodeIntellijAutoAcceptStateReport = report;
              report();
              if (installed) return;
              const refresh = () => window.__opencodeIntellijAutoAcceptStateReport();
              window.addEventListener('storage', (event) => {
                if (observes(event.key) || event.key === null) refresh();
              });
              for (const method of ['setItem', 'removeItem', 'clear']) {
                const previous = Storage.prototype[method];
                Storage.prototype[method] = function(key) {
                  const result = previous.apply(this, arguments);
                  try {
                    if (this === window.localStorage && (method === 'clear' || observes(String(key)))) refresh();
                  } catch (_) {}
                  return result;
                };
              }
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
                const restoreMissing = key => {
                  const value = snapshot[key];
                  if (typeof value === 'string' && window.localStorage.getItem(key) === null) {
                    window.localStorage.setItem(key, mirrorValue(key, value));
                  }
                };
                $restoreSettings
                for (const key of Object.keys(snapshot)) {
                  if (!isSettingsKey(key) && shouldPersistKey(key)) restoreMissing(key);
                }
                // Port-auto relaunches (and localhost↔127.0.0.1 flips) leave stale server keys
                // in already-present entries; rewrite those in place too.
                const existingKeys = [];
                for (let index = 0; index < window.localStorage.length; index += 1) {
                  const key = window.localStorage.key(index);
                  // Live settings can contain server-scoped auto-accept overrides.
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

    companion object {
        @Language("JavaScript")
        private val SETTINGS_KEYS_JS =
            """
            const bareSettingsKey = 'settings.v3';
            const namespacedSettingsKey = 'opencode.global.dat:settings.v3';
            const runeSettingsKey = 'opencode.global.dat:rune.settings';
            const isSettingsKey = key =>
              key === bareSettingsKey || key === namespacedSettingsKey || key === runeSettingsKey;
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

        fun buildSyncOpenCodeLocalStorageScript(openStorageCallback: String?): String? {
            if (openStorageCallback == null) return null
            @Language("JavaScript")
            val script =
                """
                (() => {
                  $STORAGE_MIRROR_JS
                  // Bound each mirrored value so a single oversized entry cannot bloat the IDE store.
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
                    let payload;
                    try { payload = JSON.stringify(snapshot()); } catch (_) { return; }
                    $openStorageCallback;
                  };
                  if (window.__opencodeIntellijLocalStorageSyncInstalled) {
                    send();
                    return;
                  }
                  window.__opencodeIntellijLocalStorageSyncInstalled = true;
                  let pending;
                  let flushing = false;
                  const queueSend = () => {
                    if (pending !== undefined) {
                      window.clearTimeout(pending);
                      pending = undefined;
                    }
                    // A client can persist write-behind state after our pagehide listener. Once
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
                    // beforeunload may be canceled and pagehide may enter bfCache.
                    flushing = false;
                    queueSend();
                  };
                  // Preserve native exceptions and return values even if the mirror fails.
                  for (const method of ['setItem', 'removeItem', 'clear']) {
                    const previous = Storage.prototype[method];
                    Storage.prototype[method] = function(key) {
                      const result = previous.apply(this, arguments);
                      try {
                        if (this === window.localStorage && (method === 'clear' || shouldPersistKey(String(key)))) queueSend();
                      } catch (_) {}
                      return result;
                    };
                  }
                  document.addEventListener('visibilitychange', () => {
                    if (document.visibilityState === 'hidden') send();
                    else if (!document.hidden) resume();
                  });
                  window.addEventListener('pagehide', flush);
                  window.addEventListener('beforeunload', flush);
                  window.addEventListener('pageshow', resume);
                  send();
                })();
                """
            return script.trimIndent()
        }
    }
}
