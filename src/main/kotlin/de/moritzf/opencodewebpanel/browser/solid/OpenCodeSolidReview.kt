package de.moritzf.opencodewebpanel.browser.solid

import com.intellij.util.text.SemVer
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.SESSION_DIRECTORY_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.VISIT_MATCHING_ELEMENTS_JS
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidScriptSupport.SESSION_ROUTE_JS
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

/** The closed Solid Changes selector exposes a localized label, but no semantic mode. */
internal object OpenCodeSolidReview {
    private val extensionStore = requireNotNull(SemVer.parseFromText("2.0.22"))
    private val pluginStore = requireNotNull(SemVer.parseFromText("2.2.0"))

    fun buildScript(version: String?): String {
        val cli = OpenCodeServerProtocol.parseOpenCodeVersion(version)
        if (cli == null || cli.major < 2) {
            // Classic Review uses data-file and message IDs. It has no CLI Changes selector.
            return "const reviewSource = () => null;"
        }
        val store =
            when {
                cli >= pluginStore -> "plugin"
                cli >= extensionStore -> "extension"
                else -> "layout"
            }
        @Language("JavaScript")
        val script =
            $$"""
            $$SESSION_ROUTE_JS
            $$SESSION_DIRECTORY_JS
            const reviewStore = '$$store';
            const validMode = key => key === 'git' || key === 'branch' || (key === 'turn' && reviewStore !== 'layout');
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
              const sessionID = solidSession();
              if (!sessionID) return null;
              if (activeReview?.route !== location.href || activeReview.revision !== linkIntent.sessionRevision) {
                activeReview = { sessionID, route: location.href, revision: linkIntent.sessionRevision };
              }
              return activeReview;
            };
            // During a selection the listbox can close before its final data-selected mutation
            // arrives. Keep the association with that exact selector and session while it closes.
            const triggerSelector = '[data-slot="session-review-v2-sidebar-header"] [data-component="select-v2"]';
            const listboxSelector = '[data-slot="select-v2-listbox"]';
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
            const reviewSource = sidebar => {
              const scope = reviewScope();
              const triggers = sidebar.querySelectorAll(triggerSelector);
              if (!scope || triggers.length !== 1) return null;
              const trigger = triggers[0], selection = selections.get(trigger);
              // A new choice can precede its storage write. Compare the opaque label solely
              // for staleness: the option's data-key identifies the mode in every locale.
              const label = trigger.textContent;
              const picked = selection?.scope === scope && selection.label === label ? selection.key : '';
              return { scope, trigger, label, picked };
            };
            const resolveReview = async ({ scope, picked }, current) => {
              const signal = AbortSignal.timeout(5000);
              const sessionID = scope.sessionID;
              const directory = scope.directory || await readSessionDirectory(sessionID, signal);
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
              let vcsMode = mode === 'turn' ? '' : 'working';
              if (mode === 'branch') {
                // A saved Branch choice survives checkout of the default branch. Solid
                // displays Git in that case, and switches back when Branch is offered again.
                const response = await fetch('/api/vcs?location%5Bdirectory%5D=' + encodeURIComponent(directory), {
                  signal, redirect: 'error', headers: { accept: 'application/json' },
                });
                if (!response.ok) return;
                const json = await response.json();
                const branch = json.data?.branch;
                if (json.location?.directory !== directory || !branch ||
                    typeof branch.current !== 'string' || !branch.current ||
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
