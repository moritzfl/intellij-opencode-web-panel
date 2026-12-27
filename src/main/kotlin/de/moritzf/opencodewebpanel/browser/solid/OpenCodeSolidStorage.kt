package de.moritzf.opencodewebpanel.browser.solid

import com.intellij.util.text.SemVer
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeStorageScripts
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.intellij.lang.annotations.Language

/** Project history, tabs and draft state belong to the Solid client. */
internal object OpenCodeSolidStorage : OpenCodeStorageScripts() {
    private val projectIdStorageVersion = requireNotNull(SemVer.parseFromText("2.2.0"))

    override fun buildProjectSeed(
        connection: OpenCodeServerConnection,
        backendId: String,
        directory: String,
    ): String? {
        val cli = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        val usesProjectIds =
            cli &&
                OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)?.let {
                    it >= projectIdStorageVersion
                } == true
        return buildOpenProjectScript(
            directory,
            connection.browserUrl,
            selectLegacyProject = !usesProjectIds,
            backendId = backendId.takeIf { cli },
            sharedProjectID =
                connection.projectID.takeIf { OpenCodeServerBackend.isSharedService(backendId) },
            sharedProjectRoot = connection.projectRoot,
        )
    }

    // Solid reads and updates the bare key even when the profile also contains Rune settings.
    @Language("JavaScript")
    override val permissionReader =
        """
        $SETTINGS_READER_JS
        const observes = key => key === bareSettingsKey;
        const readPermissions = () => {
          const settings = readSettingsJson(bareSettingsKey);
          return settings === null ? null : settings?.permissions;
        };
        """
            .trimIndent()

    @Language("JavaScript")
    override val restoreSettings =
        """
        // A namespaced value must never suppress a missing bare settings.v3.
        restoreMissing(bareSettingsKey);
        restoreMissing(namespacedSettingsKey);
        """
            .trimIndent()

    /** Drop tabs from a previous occupant of an auto-port origin before the SPA reads them. */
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
        val ownerSeed =
            backendId?.let { permissionOwner(it, "changedDirectory") }
                ?: "const differentOwner = false;"
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              const directory = '$${directory}';
              const scope = 'local';
              $${originGuard(serverUrl)}
              $$SAME_WORKTREE_JS
              const markerKey = 'opencode-intellij-project';
              try {
                const previous = window.localStorage.getItem(markerKey);
                const changedDirectory = previous !== null && !sameWorktree(previous, directory);
                $$ownerSeed
                if (!previous || changedDirectory || differentOwner) {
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
            // An explicit workspace choice persists a worktree (including "main").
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
}
