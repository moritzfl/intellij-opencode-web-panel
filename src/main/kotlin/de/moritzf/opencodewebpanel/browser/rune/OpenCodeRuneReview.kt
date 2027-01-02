package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.ENCODE_SERVER_KEY_JS
import org.intellij.lang.annotations.Language

/** Review scope and file identity for the wide preview, filtered tree and narrow Changes list. */
internal object OpenCodeRuneReview {
    @Language("JavaScript")
    val script =
        $$"""
        $$ENCODE_SERVER_KEY_JS
        const reviewModes = new Map();
        let activeScope;
        const reviewScope = session => {
          if (!session) return null;
          if (activeScope?.route !== location.href || activeScope.revision !== linkIntent.sessionRevision) {
            activeScope = { session, route: location.href, revision: linkIntent.sessionRevision };
          }
          return activeScope;
        };
        const rememberMode = (scope, mode) => {
          if (!scope.key) { scope.picked = mode; return; }
          reviewModes.set(scope.key, mode);
          if (reviewModes.size > 50) reviewModes.delete(reviewModes.keys().next().value);
        };
        const resolveReviewScope = scope => {
          if (scope.directory) return;
          return scope.pending ||= readSessionDirectory(scope.session, AbortSignal.timeout(5000))
            .then(directory => {
              if (!directory || scope !== reviewScope(sessionFromLocation())) return;
              scope.directory = directory;
              scope.key = 'plugin.review:session@local\0' + encodeServerKey(directory) + '/' + scope.session;
              if (scope.picked) rememberMode(scope, scope.picked);
            }).catch(() => {}).finally(() => { scope.pending = null; });
        };
        const reviewMode = scope => {
          const { key, session } = scope;
          if (!key) return null; // Only the initial Location lookup may defer delivery.
          // The bundled panel writes its session store asynchronously. Immediately after a
          // selection the semantic menu item owns the mode; on reload read the same scoped
          // key as Rune (including its legacy bare-session fallback). Never copy this store.
          const picked = reviewModes.get(key);
          try {
            const raw = localStorage.getItem(key) ?? localStorage.getItem('plugin.review:session@' + session);
            const saved = raw && JSON.parse(raw)?.mode;
            const mode = saved == null || saved === 'git' ? 'working' :
              saved === 'branch' || saved === 'turn' ? saved : '';
            if (picked && picked === mode) reviewModes.delete(key);
            return picked || mode;
          } catch (_) {
            return picked || '';
          }
        };
        const treePath = (items, index) => {
          const row = items[index];
          if (row?._a11yPath) return runeRowPath(row, 'rt');
          // A legacy unkeyed leaf is addressable only when every ancestor and intermediate
          // row is mounted in order. Never bridge a gap left by virtualization.
          const parts = [];
          let needed = Number(row?.getAttribute('aria-level'));
          if (!Number.isInteger(needed) || needed < 1 || needed > index + 1) return '';
          for (let cursor = index; cursor >= 0 && needed; cursor--) {
            const item = items[cursor];
            const level = Number(item.getAttribute('aria-level'));
            if (Number(item.getAttribute('aria-posinset')) !== cursor + 1 ||
                Number(item.getAttribute('aria-setsize')) < index + 1 || level < needed) return '';
            if (level !== needed) continue;
            if (cursor !== index && item.getAttribute('aria-expanded') !== 'true') return '';
            parts[--needed] = item.textContent;
          }
          return needed ? '' : runeRelativePath(parts.join('/'));
        };
        const selectedTreePath = () => {
          const items = [...document.querySelectorAll('#review-tree-rows button[role="treeitem"]')];
          const selected = items.filter(item => item.getAttribute('aria-selected') === 'true');
          if (selected.length > 1) return '';
          if (selected.length === 1) {
            return selected[0].hasAttribute('aria-expanded') ? '' : treePath(items, items.indexOf(selected[0]));
          }
          // A single visible leaf in a partially mounted tree does not identify the preview.
          if (!items.length || !items.every((item, index) =>
              Number(item.getAttribute('aria-setsize')) === items.length &&
              Number(item.getAttribute('aria-posinset')) === index + 1 && treePath(items, index))) return '';
          const files = items.filter(item => !item.hasAttribute('aria-expanded'));
          return files.length === 1 ? treePath(items, items.indexOf(files[0])) : '';
        };
        const headerPath = (header, session) => {
          // The heading and the disclosure share the same df{index} row. During a selection
          // change a new tree selection can briefly coexist with the previous preview.
          const key = header._a11yPath.slice(0, -'/inner/file-header'.length);
          if (!key.includes('/review-diff-' + session + '/') || !/\/rows\/df\d+$/.test(key)) return '';
          const headings = [...document.querySelectorAll('[data-rune-a11y] h2')]
            .filter(heading => heading._a11yPath === key);
          if (headings.length !== 1) return '';
          const path = selectedTreePath();
          // 2.7 renders status and counts as children. The heading's accessible name
          // still starts with the path. Only corroborate the independently selected file.
          const label = headings[0].getAttribute('aria-label') ?? headings[0].textContent;
          return path && (label === path || label.startsWith(path + ', ')) ? path : '';
        };
        const reviewHit = (event) => {
          const session = sessionFromLocation();
          if (!session) return null;
          const target = (node, path) => {
            if (!path) return null;
            const owner = /\/js:review:panel:changes:(ses_[\w-]+):/.exec(node._a11yPath || '');
            if (owner && owner[1] !== session) return null;
            const scope = reviewScope(session);
            const mode = reviewMode(scope);
            return mode === '' ? null : { kind: 'review', path, mode, scope, node, key: node._a11yPath };
          };
          for (const row of document.querySelectorAll('#review-filter-rows button[role="option"]')) {
            if (contains(row, event)) return target(row, runeRowPath(row, 'rf'));
          }
          const items = [...document.querySelectorAll('#review-tree-rows button[role="treeitem"]')];
          const index = items.findIndex(item => contains(item, event));
          if (index >= 0 && !items[index].hasAttribute('aria-expanded')) {
            return target(items[index], treePath(items, index));
          }
          for (const button of rows()) {
            if (!contains(button, event)) continue;
            if (button._a11yPath?.endsWith('/inner/file-header')) {
              return target(button, headerPath(button, session));
            }
            const path = runeNarrowPath(button, 'h');
            if (path) return target(button, path);
          }
          return null;
        };
        const installReviewScope = () => {
          let anchor = null;
          let pressed = null;
          const scopeButtons = () => [...document.querySelectorAll('[data-rune-a11y] button')]
            .filter(button => /\/(?:review-mode-btn|narrow-review-scope)$/.test(button._a11yPath || ''));
          const scopeItems = () => [...document.querySelectorAll('#popup-menu[role="menu"] [role="menuitem"]')];
          const choose = (item) => {
            const scope = reviewScope(sessionFromLocation());
            if (!scope || scope !== anchor?.scope || !anchor.button.isConnected) return;
            const match = /\/popup-item-(git|branch|turn)$/.exec(item._a11yPath || '');
            if (!match) return;
            const items = scopeItems();
            if (!items.includes(item) || !['git', 'turn'].every(mode =>
                items.some(entry => entry._a11yPath?.endsWith('/popup-item-' + mode)))) return;
            rememberMode(scope, match[1] === 'git' ? 'working' : match[1]);
            anchor = null;
          };
          const remember = (button) => {
            const scope = button && reviewScope(sessionFromLocation());
            anchor = scope ? { button, scope } : null;
            if (scope) resolveReviewScope(scope);
          };
          const keyboard = event => {
            if (event.key === 'Escape') { anchor = pressed = null; return; }
            if (event.defaultPrevented || (!['Enter', ' '].includes(event.key) && event.type !== 'click')) return;
            const id = document.activeElement?.getAttribute('aria-activedescendant') ||
              event.target?.getAttribute?.('aria-activedescendant');
            const focused = id ? document.getElementById(id) : event.target;
            const rect = focused?.getBoundingClientRect?.();
            if (!rect?.width || !rect.height) return;
            const matches = button => {
              if (button === focused) return true;
              const box = button.getBoundingClientRect();
              return ['left', 'top', 'width', 'height'].every(k => Math.abs(rect[k] - box[k]) <= 2);
            };
            const item = anchor && scopeItems().find(matches);
            if (item) choose(item);
            else remember(scopeButtons().find(matches));
          };
          window.addEventListener('keydown', keyboard, true);
          window.addEventListener('click', event => {
            if (event.detail === 0 && !event.pointerType) keyboard(event);
          }, true);
          window.addEventListener('pointerdown', event => {
            pressed = null;
            if (event.defaultPrevented || event.isPrimary === false || event.button !== 0) return;
            const item = anchor && scopeItems().find(item => contains(item, event));
            if (item) pressed = { item, id: event.pointerId };
            else remember(scopeButtons().find(button => contains(button, event)));
          }, true);
          window.addEventListener('pointerup', event => {
            const down = pressed;
            pressed = null;
            if (down && event.pointerId === down.id && event.button === 0 && contains(down.item, event)) {
              choose(down.item);
            }
          }, true);
          window.addEventListener('pointercancel', () => { pressed = null; }, true);
        };
        """
            .trimIndent()
}
