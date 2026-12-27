package de.moritzf.opencodewebpanel.browser.shared

import com.intellij.util.text.SemVer
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.PERSISTED_STORAGE_KEY_FILTER_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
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
        $READ_SETTINGS_JSON_JS
        """
            .trimIndent()

    @Language("JavaScript")
    internal val SAME_WORKTREE_JS =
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
        private val requestSounds = requireNotNull(SemVer.parseFromText("2.2.3"))
        private val sessionMute = requireNotNull(SemVer.parseFromText("2.3.0"))
        private val hiddenServers = requireNotNull(SemVer.parseFromText("2.4.4"))

        @Language("JavaScript")
        private val READ_SETTINGS_JSON_JS =
            """
            const readSettingsJson = (key, limit = Infinity) => {
              const raw = window.localStorage.getItem(key);
              if (raw === null) return undefined;
              if (raw.length > limit) return null;
              try {
                const parsed = JSON.parse(raw);
                return typeof parsed === 'string' ? JSON.parse(parsed) : parsed;
              } catch (_) { return null; }
            };
            """
                .trimIndent()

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

        /**
         * Only the panel that owns this origin may use its tabs and mute list. Send a separate,
         * transient report, never a new entry in the shared settings snapshot.
         */
        private fun alertReporter(connection: OpenCodeServerConnection, callback: String): String {
            val cli = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
            val version = OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)
            val rune = OpenCodeServerProtocol.isRuneWebUi(connection.version)
            val requests = cli && version != null && version >= requestSounds
            val mute = cli && version != null && version >= sessionMute
            val hide = cli && version != null && version >= hiddenServers
            val origin = escapeJavaScript(OpenCodeServerProtocol.buildOrigin(connection.browserUrl))
            val project = escapeJavaScript(connection.projectID.orEmpty())
            @Language("JavaScript")
            val script =
                """
                const serverKey = ${if (rune) "'sidecar'" else "window.location.origin"};
                const prefsKey = 'opencode.global.dat:session.preferences';
                const tabsKey = 'opencode.window.browser.dat:tabs';
                const serverStore = 'opencode.global.dat:server';
                const watchesAlerts = key => key == null ||
                  ($mute && (key === prefsKey || key === serverStore)) ||
                  (${!rune} && (key === bareSettingsKey || ($cli && key === tabsKey)));
                const needsAudio = ${!rune} && !document.createElement('audio').canPlayType('audio/aac');
                $READ_SETTINGS_JSON_JS
                // Solid groups registered loopback aliases by protocol and port. A project's
                // ocwp-*.localhost origin stays separate. Rune stores the literal sidecar key.
                const loopback = value => {
                  if (!URL.canParse(value)) return;
                  const url = new URL(value);
                  if (['localhost','127.0.0.1','[::1]'].includes(url.hostname)) return url.protocol + url.port;
                };
                const ownEndpoint = ${!rune && mute} && loopback(serverKey);
                const storedServerKey = entry => {
                  // Both clients also read legacy strings and bare {url} records.
                  const base = $rune ? (entry && Object.hasOwn(entry, 'http') ? entry.http : entry)
                    : (entry?.type === 'http' ? entry.http : entry);
                  const url = typeof entry === 'string' ? entry : base?.url;
                  if (typeof url !== 'string' || !url.trim()) return;
                  if (!$rune) return url;
                  const address = url.trim();
                  const normalized = /^https?:\/\//i.test(address)
                    ? address.replace(/^https?/i, scheme => scheme.toLowerCase()) : 'http://' + address;
                  return normalized.replace(/(?<!\/)\/+$/, '');
                };
                const serverScope = servers => {
                  const aliases = new Set([serverKey]);
                  if (ownEndpoint) aliases.add('sidecar');
                  let hidden = false;
                  for (const entry of Array.isArray(servers?.list) ? servers.list : []) {
                    const url = storedServerKey(entry);
                    if (!url) continue;
                    if (ownEndpoint && loopback(url) === ownEndpoint) aliases.add(url);
                    // Home falls back to its own server when every server is flagged hidden.
                    if ($hide && servers.hidden?.[serverKey] === true && servers.hidden[url] !== true) hidden = true;
                  }
                  return { aliases, hidden };
                };
                let lastAlertReport;
                const reportAlerts = key => {
                  if (window.location.origin !== '$origin' || !watchesAlerts(key)) return;
                  let report;
                  try {
                    const prefs = $mute && readSettingsJson(prefsKey, MAX_VALUE_CHARS);
                    const servers = $mute && readSettingsJson(serverStore, MAX_VALUE_CHARS);
                    const { aliases, hidden } = serverScope(servers);
                    const muted = (prefs?.muted ?? []).flatMap(value => {
                      if (typeof value !== 'string') return [];
                      const [server, id, extra] = value.split('\u0000', 3);
                      return aliases.has(server) && id && extra === undefined ? [id] : [];
                    });
                    const state = { muted, hidden };
                    const settings = needsAudio && readSettingsJson(bareSettingsKey, MAX_VALUE_CHARS);
                    if (needsAudio && prefs !== null && servers !== null && settings !== null) {
                      const sounds = settings?.sounds ?? {};
                      state.sounds = {};
                      for (const kind of ['agent', 'permissions', 'errors', ...($requests ? ['questions'] : [])]) {
                        const id = sounds[kind];
                        if (typeof id === 'string' && id.length <= 64) state.sounds[kind] = id;
                        state.sounds[kind + 'Enabled'] = sounds[kind + 'Enabled'] !== false;
                      }
                      if (${cli && !requests}) state.sounds.permissionsEnabled = false;
                      if ($cli) {
                        state.open = (readSettingsJson(tabsKey, MAX_VALUE_CHARS) ?? []).flatMap(tab =>
                          tab?.type === 'session' && tab.server === serverKey
                            ? [tab.sessionId, tab.routeSessionId].filter(id => typeof id === 'string') : []);
                        const permissions = settings?.permissions;
                        const override = permissions?.autoApproveProjects?.['local\u0000$project'];
                        state.auto = typeof override === 'boolean' ? override : permissions?.autoApprove === true;
                      }
                    }
                    report = JSON.stringify(state);
                    if (report.length > MAX_VALUE_CHARS) report = '{}';
                  } catch (_) { report = '{}'; }
                  if (report === lastAlertReport) return;
                  lastAlertReport = report;
                  $callback;
                };
                """
            return script.trimIndent()
        }

        fun buildSyncOpenCodeLocalStorageScript(
            openStorageCallback: String?,
            connection: OpenCodeServerConnection? = null,
            alertCallback: String? = null,
        ): String? {
            if (openStorageCallback == null) return null
            val alerts =
                if (connection != null && alertCallback != null)
                    alertReporter(connection, alertCallback)
                else "const reportAlerts = () => {};"
            @Language("JavaScript")
            val script =
                """
                (() => {
                  $STORAGE_MIRROR_JS
                  // Bound each mirrored value so a single oversized entry cannot bloat the IDE store.
                  const MAX_VALUE_CHARS = 131072;
                  $alerts
                  // Registration can complete after the first injection. Keep the one storage
                  // observer, but replace its reporter with the newly scoped project and callback.
                  window.__opencodeIntellijReportAlerts = reportAlerts;
                  reportAlerts();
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
                  window.addEventListener('storage', event => window.__opencodeIntellijReportAlerts(event.key));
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
                        if (this === window.localStorage) {
                          const changed = method === 'clear' ? null : String(key);
                          if (changed === null || shouldPersistKey(changed)) queueSend();
                          window.__opencodeIntellijReportAlerts(changed);
                        }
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
