package de.moritzf.opencodewebpanel.browser.solid

import com.intellij.util.text.SemVer
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.SESSION_DIRECTORY_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.VISIT_MATCHING_ELEMENTS_JS
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidScriptSupport.SESSION_ROUTE_JS
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

/** The closed Solid Changes selector exposes a localized label, but no semantic mode. */
internal object OpenCodeSolidReview {
    private val extensionStore = requireNotNull(SemVer.parseFromText("2.0.22"))
    private val pluginStore = requireNotNull(SemVer.parseFromText("2.2.0"))

    /** Shared by the source and diff handlers so a stale preview can never switch destinations. */
    @Language("JavaScript")
    const val REVIEW_ROW_JS =
        """
        const sourceButton = '[data-slot="session-review-view-button"], [data-slot="session-review-summary-open-file"]';
        const reviewRow = start => {
          const item = start?.closest?.('[data-slot="accordion-item"][data-file]');
          const panel = item?.closest('[data-component="session-review"]');
          const path = item?.getAttribute('data-file');
          if (!panel || !path || path.includes('\0')) return null;
          const trigger = item.querySelector('[data-slot="accordion-trigger"]');
          if (!trigger?.querySelector('[data-slot="session-review-trigger-content"]') ||
              trigger.getAttribute('data-key') !== path) return null;
          return { panel, path, trigger };
        };
        // The wide preview and tree are siblings. Cross-check the displayed title against
        // the one selected file in this panel, including Pierre's open shadow tree.
        const previewFile = start => {
          const element = start?.closest?.('[data-slot="session-review-v2-file-title"], [data-slot="artifact-filename"]');
          const preview = element?.closest('[data-slot="session-review-v2-preview"]');
          const sidebar = preview?.closest('[data-component="session-review-v2"]')
            ?.querySelector('[data-slot="session-review-v2-sidebar"]');
          if (!sidebar) return null;
          const selected = [...sidebar.querySelectorAll('[data-slot="file-tree-v2-row"][data-selected][data-path]')];
          for (const host of sidebar.querySelectorAll('file-tree-container')) {
            if (host.shadowRoot) selected.push(...host.shadowRoot.querySelectorAll(
              'button[role="treeitem"][aria-selected="true"][data-item-path]'));
          }
          const row = selected[0];
          if (selected.length !== 1 || row.hasAttribute('aria-expanded') ||
              (row.hasAttribute('data-item-path') && row.getAttribute('data-item-type') !== 'file')) return null;
          const href = row.getAttribute('data-path') ?? row.getAttribute('data-item-path');
          if (!href || href.endsWith('/') || href.includes('\0')) return null;
          const review = !!sidebar.querySelector('[data-component="select-v2"]');
          if (element.matches('[data-slot="artifact-filename"]')) {
            if (review || !element.closest('[data-slot="artifact-toolbar"]') ||
                element.getAttribute('title') !== href) return null;
            const name = element.querySelector('[data-slot="artifact-filename-name"]')?.textContent;
            const dir = element.querySelector('[data-slot="artifact-filename-directory"]')?.textContent || '';
            if (!name || dir + name !== href) return null;
          } else {
            if (!element.closest('[data-slot="session-review-v2-file-header"]')) return null;
            const name = element.querySelector('[data-slot="session-review-v2-file-name"]')?.textContent;
            const dir = element.querySelector('[data-slot="session-review-v2-file-path"]')?.textContent || '';
            if (!name || dir + name !== href) return null;
          }
          return { element, row, href, sidebar, review, literal: true };
        };
        """

    @Language("JavaScript")
    private val cliReads =
        """
        $SESSION_DIRECTORY_JS
        const readReviewSession = async (scope, signal) => ({
          directory: scope.directory || await readSessionDirectory(scope.sessionID, signal),
        });
        const readBranch = async (directory, signal) => {
          const value = await reviewJson('/api/vcs?location%5Bdirectory%5D=' + encodeURIComponent(directory), signal);
          return value?.location?.directory === directory ? value.data?.branch : null;
        };
        """

    /**
     * 1.x Review displays the last visible user's summary. Its session.diff route returns an empty
     * array without a messageID. A revert boundary hides that user and all later messages.
     */
    @Language("JavaScript")
    private val classicReads =
        """
        const readReviewSession = async ({ sessionID }, signal) => {
          const data = await reviewJson('/session/' + sessionID, signal);
          if (data?.id !== sessionID || !absoluteDirectory(data.directory) ||
              Object.hasOwn(data, 'location') || Object.hasOwn(data, 'data')) return null;
          if (!solidSession() && location.pathname.split('/')[1] !== encodeServerKey(data.directory)) return null;
          return data;
        };
        const readBranch = async (directory, signal) => {
          const value = await reviewJson('/vcs?directory=' + encodeURIComponent(directory), signal);
          return { current: value?.branch, default: value?.default_branch };
        };
        const classicTurn = async (session, path, signal, current) => {
          const messageId = id => typeof id === 'string' && /^msg_[\w-]+$/.test(id);
          let boundary = session.revert?.messageID;
          if (session.revert != null && !messageId(boundary)) return;
          const params = new URLSearchParams({ directory: session.directory, limit: '${OpenCodeApiContract.MESSAGE_PAGE_LIMIT}' });
          const seen = new Set(), cursors = new Set();
          for (let page = 0; page < ${OpenCodeApiContract.MESSAGE_PAGE_MAX}; page++) {
            const response = await reviewRead('/session/' + session.id + '/message?' + params, signal);
            const batch = await response.json();
            if (!current() || !Array.isArray(batch) || !batch.length) return;
            for (const entry of batch) {
              const info = entry?.info;
              if (info?.sessionID !== session.id || !messageId(info.id) || seen.has(info.id) ||
                  (info.role !== 'assistant' && info.role !== 'user')) return;
              seen.add(info.id);
            }
            // 1.x returns each page oldest first, and pages backwards via X-Next-Cursor.
            for (let i = batch.length - 1; i >= 0; i--) {
              const { info } = batch[i];
              if (boundary) {
                if (boundary === info.id) {
                  if (info.role !== 'user') return;
                  boundary = null;
                }
                continue;
              }
              if (info.role !== 'user') continue;
              const diffs = info.summary?.diffs;
              return Array.isArray(diffs) && diffs.filter(diff => diff?.file === path).length === 1 ? info.id : null;
            }
            const before = response.headers.get('X-Next-Cursor');
            if (!before || cursors.has(before)) return;
            cursors.add(before);
            params.set('before', before);
          }
        };
        """

    fun buildScript(version: String?): String {
        val cli =
            OpenCodeServerProtocol.parseOpenCodeVersion(version)
                ?: return "const reviewSource = () => null;"
        val classic = cli.major == 1
        val store =
            when {
                cli >= pluginStore -> "plugin"
                cli >= extensionStore -> "extension"
                else -> "layout"
            }
        val lastTurn =
            if (classic)
                """
                const messageID = await classicTurn(session, path, signal, current);
                if (!messageID || !current() || mode !== readMode()) return;
                return { vcsMode: '', messageID, reviewLocation };
                """
            else "return { vcsMode: '', reviewLocation };"
        @Language("JavaScript")
        val script =
            $$"""
            $$SESSION_ROUTE_JS
            const reviewRead = async (url, signal) => {
              const response = await fetch(url, {
                signal, redirect: 'error', headers: { accept: 'application/json' },
              });
              if (!response.ok) throw new Error('Review request failed');
              return response;
            };
            const reviewJson = async (url, signal) => (await reviewRead(url, signal)).json();
            $${if (classic) classicReads else cliReads}
            const reviewStore = '$$store';
            const validMode = key => key === 'git' || key === 'branch' || (key === 'turn' && $${classic || store != "layout"});
            const record = value => {
              if (value === undefined) return {};
              if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid Review store');
              return value;
            };
            const readStore = key => {
              const raw = localStorage.getItem(key);
              return raw === null ? {} : record(JSON.parse(raw));
            };
            const storedMode = ({ sessionID, directory }) => {
              const dir = encodeServerKey(directory);
              if (reviewStore === 'layout') {
                const views = record(readStore('opencode.global.dat:layout').sessionView);
                return record(views['local\0' + dir + '/' + sessionID]).reviewMode;
              }
              // Solid's workspaceStorage hashes the encoded route segment, including its case.
              let hash = 0x811c9dc5;
              for (let i = 0; i < dir.length; i++) hash = Math.imul(hash ^ dir.charCodeAt(i), 0x01000193);
              const storage = 'opencode.workspace.' + dir.slice(0, 12) + '.' + (hash >>> 0).toString(36) + '.dat';
              return readStore(storage + ':session:' + sessionID + ':' + reviewStore + '.review.session').mode;
            };
            let activeReview;
            const reviewScope = () => {
              const sessionID = solidSession() || ($$classic && !location.search &&
                /^\/[\w-]+\/session\/(ses_[\w-]+)\/?$/.exec(location.pathname)?.[1]);
              if (!sessionID) return null;
              if (activeReview?.route !== location.href || activeReview.revision !== linkIntent.sessionRevision) {
                activeReview = { sessionID, route: location.href, revision: linkIntent.sessionRevision };
              }
              return activeReview;
            };
            // During a selection the listbox can close before its final data-selected mutation
            // arrives. Keep the association with that exact selector and session while it closes.
            const triggerSelector = '[data-slot="session-review-v2-sidebar-header"] [data-component="select-v2"], ' +
              '[data-slot="session-review-title"] :is([data-component="select-v2"], [data-slot="select-select-trigger"])';
            const listboxSelector = '[data-slot="select-v2-listbox"], [data-slot="select-select-content-list"]';
            const listboxTriggers = new WeakMap(), selections = new WeakMap();
            const syncReviewMode = listbox => {
              const scope = reviewScope();
              if (!scope) return;
              let owner = listboxTriggers.get(listbox);
              if (!owner) {
                const triggers = Array.from(document.querySelectorAll(triggerSelector)).filter(el =>
                  (el.getAttribute('aria-controls') || '').split(/\s+/).some(id =>
                    document.getElementById(id)?.contains(listbox)));
                if (triggers.length !== 1) return;
                owner = { trigger: triggers[0], scope };
                listboxTriggers.set(listbox, owner);
              }
              const { trigger } = owner;
              if (owner.scope !== scope || !trigger.isConnected) return;
              const selected = listbox.querySelectorAll('[data-key][data-selected], [data-key][aria-selected="true"]');
              const key = selected.length === 1 && selected[0].getAttribute('data-key');
              if (!validMode(key)) {
                selections.delete(trigger);
                trigger.removeAttribute('data-opencode-intellij-review-mode');
                return;
              }
              selections.set(trigger, { scope, key, label: trigger.textContent });
              trigger.setAttribute('data-opencode-intellij-review-mode', key);
            };
            $$VISIT_MATCHING_ELEMENTS_JS
            new MutationObserver(mutations => {
              const listboxes = new Set();
              for (const mutation of mutations) {
                const listbox = mutation.target.closest?.(listboxSelector);
                if (listbox) listboxes.add(listbox);
                for (const node of mutation.addedNodes) {
                  visitMatchingElements(node, listboxSelector, el => listboxes.add(el));
                }
              }
              listboxes.forEach(syncReviewMode);
            }).observe(document.documentElement, { childList: true, subtree: true, attributes: true,
              attributeFilter: ['data-selected', 'aria-selected'] });
            visitMatchingElements(document, listboxSelector, syncReviewMode);
            const reviewSource = panel => {
              const scope = reviewScope();
              const triggers = panel.querySelectorAll(triggerSelector);
              if (!scope || triggers.length !== 1) return null;
              const trigger = triggers[0], selection = selections.get(trigger);
              // A new choice can precede its storage write. Compare the opaque label solely
              // for staleness: the option's data-key identifies the mode in every locale.
              const label = trigger.textContent;
              const picked = selection?.scope === scope && selection.label === label ? selection.key : '';
              return { scope, trigger, label, picked };
            };
            const resolveReview = async ({ scope, picked }, current, path) => {
              const signal = AbortSignal.timeout(5000);
              const sessionID = scope.sessionID;
              const session = await readReviewSession(scope, signal);
              const directory = session?.directory;
              if (!directory || !current() || scope !== reviewScope()) return;
              scope.directory = directory;
              const reviewLocation = { sessionID, directory };
              const readMode = () => {
                if (picked) return picked;
                const saved = storedMode(reviewLocation);
                return saved === undefined ? 'git' : saved;
              };
              const mode = readMode();
              if (!validMode(mode)) return;
              if (mode === 'turn') {
                $$lastTurn
              }
              let vcsMode = 'working';
              if (mode === 'branch') {
                // A saved Branch choice survives checkout of the default branch. Solid
                // displays Git in that case, and switches back when Branch is offered again.
                const branch = await readBranch(directory, signal);
                if (!branch || typeof branch.current !== 'string' || !branch.current ||
                    typeof branch.default !== 'string' || !branch.default ||
                    !current() || mode !== readMode()) return;
                if (branch.current !== branch.default) vcsMode = 'branch';
              }
              return { vcsMode, reviewLocation };
            };
            """
        return script.trimIndent()
    }
}
