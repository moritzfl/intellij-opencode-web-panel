package de.moritzf.opencodewebpanel.browser

import org.intellij.lang.annotations.Language

/** Diff/edit hit-testing for OpenCode 2.6's canvas UI and its semantic accessibility mirror. */
internal object OpenCodeRuneNavigationScripts {
    fun buildDiffNavigationScript(openDiffCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              if (window.__opencodeIntellijRuneDiffNavInstalled) return;
              const clean = (value) => (value || '').replace(/[\u202A-\u202E]/g, '').trim();
              const platform = (navigator.userAgentData?.platform || navigator.platform || '').trim();
              const isMac = /^(?:mac|iphone|ipad|ipod|ios)/i.test(platform);
              const isDiffGesture = (event) => event.altKey || (isMac ? event.metaKey : event.ctrlKey);
              const reviewModes = new Map();
              const reviewMode = (session) => reviewModes.get(session) || 'working';
              const sessionFromLocation = () => {
                const query = new URLSearchParams(location.search).get('session') || '';
                if (/^ses_[A-Za-z0-9_-]+$/.test(query)) return query;
                const scroller = document.querySelector('section[id^="scroll-ses_"]');
                return scroller ? scroller.id.slice('scroll-'.length) : '';
              };
              const pointInRect = (rect, event) => rect.width > 0 && rect.height > 0 &&
                event.clientX >= rect.left && event.clientX <= rect.right &&
                event.clientY >= rect.top && event.clientY <= rect.bottom;
              const targetElement = (target) => {
                const node = target?.startContainer || target;
                return node?.nodeType === 1 ? node : node?.parentElement || null;
              };
              const styleOf = (element) => {
                try { return window.getComputedStyle(element); } catch (_) { return null; }
              };
              const visibleRects = (target) => {
                const element = targetElement(target);
                if (!element) return [];
                const style = styleOf(element);
                if (style && (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse')) return [];
                let rects;
                try {
                  rects = target.getClientRects ? Array.from(target.getClientRects()) :
                    (target.getBoundingClientRect ? [target.getBoundingClientRect()] : []);
                } catch (_) { return []; }
                const clips = [];
                for (let ancestor = element; ancestor; ancestor = ancestor.parentElement) {
                  const parentStyle = styleOf(ancestor);
                  if (parentStyle?.display === 'none') return [];
                  if (!parentStyle || !/(?:auto|scroll|hidden|clip|overlay)/.test(
                    [parentStyle.overflow, parentStyle.overflowX, parentStyle.overflowY].join(' '))) continue;
                  if (ancestor.getBoundingClientRect) clips.push(ancestor.getBoundingClientRect());
                }
                return rects.map(rect => clips.reduce((current, clip) => ({
                  left: Math.max(current.left, clip.left), top: Math.max(current.top, clip.top),
                  right: Math.min(current.right, clip.right), bottom: Math.min(current.bottom, clip.bottom),
                  width: Math.min(current.right, clip.right) - Math.max(current.left, clip.left),
                  height: Math.min(current.bottom, clip.bottom) - Math.max(current.top, clip.top),
                }), rect)).filter(rect => rect.width > 0 && rect.height > 0);
              };
              const contains = (target, event) => {
                if (target?.nodeType === 1 || target?.startContainer) {
                  return visibleRects(target).some(rect => pointInRect(rect, event));
                }
                return pointInRect(target, event);
              };
              const rows = () => Array.from(document.querySelectorAll('[data-rune-a11y] button[aria-expanded]'));
              const actions = () => Array.from(document.querySelectorAll('[data-rune-a11y] button[aria-haspopup="menu"]'));
              const centerY = (rect) => rect.top + rect.height / 2;
              // Rune file rows have a sibling actions button ending in the same locale-independent
              // path. This distinguishes them from translated disclosure labels without scraping text.
              const pathFor = (button) => {
                const path = clean(button.textContent);
                if (!path) return '';
                const rect = button.getBoundingClientRect();
                const owner = actions().find(action => {
                  const other = action.getBoundingClientRect();
                  return Math.abs(centerY(other) - centerY(rect)) <= 10 &&
                    clean(action.textContent).endsWith(': ' + path);
                });
                return owner ? path : '';
              };
              const inTurn = (button) => button.closest('section[id^="scroll-ses_"]') !== null &&
                (button.parentElement?.hasAttribute('data-rune-scroll-content') === true ||
                  (button.parentElement?.id === 'timeline' &&
                    button.parentElement?.getAttribute('role') === 'document'));
              const isSummary = (button) => {
                if (pathFor(button)) return false;
                // Group triggers must be direct disclosures in the original scroll content or the
                // newer timeline document. Nested tool wrappers, toolbar and composer disclosures
                // remain excluded even when their labels contain numbers.
                if (!inTurn(button)) return false;
                const label = clean(button.textContent);
                // Up to two edited files are named. Counted labels have no locale-independent
                // ownership marker in Rune's mirror; never guess that “Turn 2” or “2 errors” is
                // a file group. A future explicit aria-controls relationship can opt in safely.
                const namedFiles = /\.[A-Za-z0-9]{1,8}(?:\s*,\s*[^,]*\.[A-Za-z0-9]{1,8})*$/.test(label);
                if (namedFiles) return true;
                const controlled = button.getAttribute('aria-controls');
                const owner = controlled ? document.getElementById(controlled) : null;
                return !!owner && [...owner.querySelectorAll('button[aria-expanded]')].some(pathFor);
              };
              const treePath = (items, index) => {
                const parts = [];
                let needed = Number(items[index]?.getAttribute('aria-level') || 1);
                let cursor = index;
                while (needed >= 1) {
                  let found = -1;
                  for (let i = cursor; i >= 0; i--) {
                    if (Number(items[i].getAttribute('aria-level') || 1) === needed) {
                      found = i;
                      break;
                    }
                  }
                  // Virtualization can mount a leaf without its ancestors. Never reconstruct a
                  // path from whichever rows happen to be visible.
                  if (found < 0) return '';
                  const item = items[found];
                  const position = Number(item.getAttribute('aria-posinset') || 0);
                  const size = Number(item.getAttribute('aria-setsize') || 0);
                  if (position < 1 || (size > 0 && position > size)) return '';
                  parts[needed - 1] = clean(item.textContent);
                  cursor = found - 1;
                  needed--;
                }
                return parts.filter(Boolean).join('/');
              };
              const completeTree = (items) => {
                if (!items.length) return false;
                // Rune's tree positions are flattened row indexes, not per-level sibling indexes.
                const size = Number(items[0].getAttribute('aria-setsize') || 0);
                return size > 0 && items.length === size && items.every((item, index) =>
                  Number(item.getAttribute('aria-posinset') || 0) === index + 1 &&
                  Number(item.getAttribute('aria-setsize') || 0) === size &&
                  !!treePath(items, index));
              };
              const selectedTreePath = () => {
                const tree = document.querySelector('#review-tree-rows');
                if (!tree) return '';
                const items = [...tree.querySelectorAll('button[role="treeitem"]')];
                const selected = items.findIndex(item => item.getAttribute('aria-selected') === 'true');
                if (selected >= 0) {
                  // Directories own expansion, including dotted and nested directories.
                  return items[selected].hasAttribute('aria-expanded') ? '' : treePath(items, selected);
                }
                if (!completeTree(items)) return '';
                const files = items.map((item, index) => ({ item, index }))
                  .filter(({ item }) => !item.hasAttribute('aria-expanded'));
                return files.length === 1 ? treePath(items, files[0].index) : '';
              };
              const reviewHeaderPath = (pane) => {
                // A heading mixes filenames and localized stats. Only a structural selected row
                // is authoritative; if the tree is absent or incomplete, fail closed.
                return document.querySelector('#review-tree-rows') ? selectedTreePath() : '';
              };
              const reviewHit = (event) => {
                const session = sessionFromLocation();
                const tree = document.querySelector('#review-tree-rows');
                if (tree) {
                  const items = [...tree.querySelectorAll('button[role="treeitem"]')];
                  const index = items.findIndex(item => contains(item, event));
                  if (index >= 0) {
                    const target = items[index];
                    // Both files and directories have levels; only directories have expanded.
                    if (!target.hasAttribute('aria-expanded')) {
                      const path = treePath(items, index);
                      if (path) return { kind: 'review', path, mode: reviewMode(session) };
                    }
                  }
                }
                const pane = document.querySelector('#side-panel');
                const headerButton = pane?.querySelector('button[aria-expanded]');
                if (pane && headerButton && contains(headerButton, event)) {
                  const path = reviewHeaderPath(pane);
                  if (path) return { kind: 'review', path, mode: reviewMode(session) };
                }
                return null;
              };
              const summaryOwners = new WeakMap();
              const summaryIdentity = (button) => {
                const cached = summaryOwners.get(button);
                if (cached) return cached;
                const summaries = rows().filter(isSummary);
                const identity = {
                  label: clean(button.textContent),
                  index: summaries.indexOf(button),
                  count: summaries.length,
                };
                if (isSummary(button)) summaryOwners.set(button, identity);
                return identity;
              };
              const rememberSummaryOwners = () => {
                for (const button of rows()) {
                  if (isSummary(button)) summaryIdentity(button);
                }
              };
              const ownedGroupIdentity = (button, all, index) => {
                if (!inTurn(button) || pathFor(button)) return null;
                const paths = [];
                for (let cursor = index + 1; cursor < all.length; cursor++) {
                  const path = pathFor(all[cursor]);
                  if (!path) break;
                  paths.push(path);
                }
                // Counted text is not ownership evidence. The following structural file rows are.
                // Repeated counted groups remain fail-closed because they have no safe row index.
                return paths.length ? {
                  label: clean(button.textContent), paths, index: -1, count: 0,
                } : null;
              };
              const ownerForRow = (button) => {
                const all = rows();
                for (let index = all.indexOf(button) - 1; index >= 0; index--) {
                  const cached = summaryOwners.get(all[index]);
                  if (cached) return cached;
                  if (isSummary(all[index])) return summaryIdentity(all[index]);
                  if (pathFor(all[index])) continue;
                  return ownedGroupIdentity(all[index], all, index);
                }
                return null;
              };
              const hitTest = (event) => {
                const review = reviewHit(event);
                if (review) return review;
                for (const button of rows()) {
                  if (!contains(button, event)) continue;
                  const path = pathFor(button);
                  if (path) return { kind: 'file', path, owner: ownerForRow(button) };
                  if (isSummary(button)) return { kind: 'summary', owner: summaryIdentity(button) };
                }
                return null;
              };
              const messageCache = new Map();
              const messagesFor = (session) => {
                const cached = messageCache.get(session);
                if (cached) return cached;
                const pending = (async () => {
                  let directory = '';
                  try {
                    const infoResponse = await fetch('/api/session/' + encodeURIComponent(session), {
                      headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                    });
                    if (infoResponse.ok) {
                      const infoJson = await infoResponse.json();
                      const info = infoJson.data || infoJson;
                      directory = info.location?.directory || info.directory || '';
                    }
                  } catch (_) {}
                  const messages = [];
                  let cursor = '';
                  for (let page = 0; page < 4; page++) {
                    const params = new URLSearchParams({ limit: '50' });
                    if (directory) params.set('location[directory]', directory);
                    if (cursor) params.set('cursor', cursor);
                    const response = await fetch('/api/session/' + encodeURIComponent(session) + '/message?' + params, {
                      headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                    });
                    if (!response.ok) throw new Error('message request failed: ' + response.status);
                    const json = await response.json();
                    const entries = json.data || json;
                    if (!Array.isArray(entries)) throw new Error('invalid message response');
                    messages.push(...entries);
                    cursor = json.cursor?.next || '';
                    if (!cursor) break;
                  }
                  return { messages, directory };
                })();
                messageCache.set(session, pending);
                if (messageCache.size > 4) messageCache.delete(messageCache.keys().next().value);
                // Cache only in-flight work. Fulfilled message lists can gain new tool calls
                // between two clicks and must never become a stale permanent snapshot.
                pending.then(() => {
                  if (messageCache.get(session) === pending) messageCache.delete(session);
                }, () => {
                  if (messageCache.get(session) === pending) messageCache.delete(session);
                });
                return pending;
              };
              const normalize = (value) => clean(value).replace(/\\/g, '/').replace(/^\.\//, '').replace(/^\/+|\/+$/g, '');
              const samePath = (first, second) => {
                const a = normalize(first);
                const b = normalize(second);
                return !!a && !!b && (a === b || a.endsWith('/' + b) || b.endsWith('/' + a));
              };
              const partPathGroups = (part) => {
                const state = part.state || {};
                const metadata = state.metadata || {};
                const input = state.input || {};
                const present = value => typeof value === 'string' && clean(value);
                const groups = [[input.path, input.filePath, metadata.filepath, metadata.filediff?.file]
                  .filter(present)];
                for (const file of metadata.files || []) {
                  groups.push([file.file, file.relativePath, file.filePath].filter(present));
                }
                return groups.filter(group => group.length);
              };
              const partPaths = (part) => partPathGroups(part).flat();
              const changePart = (part) => {
                if (part?.type !== 'tool') return false;
                const name = clean(part.name).toLowerCase().replace(/[-_]/g, '');
                const metadata = part.state?.metadata || {};
                return ['edit', 'write', 'patch', 'applypatch', 'multiedit'].includes(name) ||
                  !!metadata.filediff || (Array.isArray(metadata.files) && metadata.files.length > 0);
              };
              const matchRank = (paths, target) => {
                if (paths.some(path => normalize(path) === normalize(target))) return 2;
                return paths.some(path => samePath(path, target)) ? 1 : 0;
              };
              const pathSpecificity = (value) => {
                const raw = clean(value).replace(/\\/g, '/');
                return (/^(?:[A-Za-z]:\/|\/)/.test(raw) ? 1000 : 0) +
                  normalize(value).split('/').filter(Boolean).length;
              };
              const canonicalPath = (directory, value) => {
                const raw = clean(value).replace(/\\/g, '/');
                if (!raw) return '';
                const base = clean(directory).replace(/\\/g, '/').replace(/\/+$/, '');
                const combined = /^(?:[A-Za-z]:\/|\/)/.test(raw) ? raw : base ? base + '/' + raw : raw;
                const drive = /^[A-Za-z]:\//.test(combined);
                const prefix = combined.startsWith('//') ? '//' : combined.startsWith('/') ? '/' :
                  drive ? combined.slice(0, 3).toLowerCase() : '';
                const rest = prefix ? combined.slice(prefix.length) : combined;
                const parts = [];
                for (const part of rest.split('/')) {
                  if (!part || part === '.') continue;
                  if (part === '..') {
                    if (parts.length && parts[parts.length - 1] !== '..') parts.pop();
                    else if (!prefix) parts.push(part);
                    continue;
                  }
                  parts.push(part);
                }
                return prefix + parts.join('/');
              };
              const turnsFor = (messages) => {
                const turns = [];
                let current = null;
                for (const message of [...messages].reverse()) {
                  if (message?.type === 'user' && message.id) {
                    current = { userID: message.id, messages: [], paths: [] };
                    turns.push(current);
                  }
                  if (!current) continue;
                  current.messages.push(message);
                  for (const part of message.content || message.parts || []) {
                    if (changePart(part)) current.paths.push(...partPaths(part));
                  }
                }
                return turns;
              };
              const fileSet = (paths) => new Set(paths.map(path => normalize(path).split('/').pop()).filter(Boolean));
              const labelFileSet = (label) => new Set(clean(label).match(/[A-Za-z0-9_.-]+\.[A-Za-z0-9]{1,8}/g) || []);
              const sameFileSet = (left, right) => left.size === right.size && [...left].every(value => right.has(value));
              const ownerTurn = (owner, turns) => {
                if (!owner?.label) return null;
                const expected = owner.paths?.length ? fileSet(owner.paths) : labelFileSet(owner.label);
                if (!expected.size) return null;
                const candidates = turns.filter(turn => sameFileSet(fileSet(turn.paths), expected));
                if (candidates.length === 1) return candidates[0];
                // Repeated file sets are safe only when every turn and every summary is visible
                // in the same chronological order. Virtualization makes ownership unknown.
                if (owner.index >= 0 && owner.count === turns.length && candidates.length === turns.length) {
                  return turns[owner.index] || null;
                }
                return null;
              };
              const resolveFile = async (session, path, owner) => {
                const { messages, directory } = await messagesFor(session);
                const turns = turnsFor(messages);
                const owned = ownerTurn(owner, turns);
                if (!owned) return null;
                const candidates = [];
                for (const message of [...owned.messages].reverse()) {
                  for (const part of [...(message.content || message.parts || [])].reverse()) {
                    if (!changePart(part) || !part.id) continue;
                    for (const paths of partPathGroups(part)) {
                      const rank = matchRank(paths, path);
                      if (!rank) continue;
                      const matching = paths.filter(candidate => rank === 2
                        ? normalize(candidate) === normalize(path) : samePath(candidate, path));
                      const matched = [...matching].sort((left, right) =>
                        pathSpecificity(right) - pathSpecificity(left))[0];
                      const resolved = canonicalPath(directory, matched);
                      if (resolved) candidates.push({ part, rank, resolved });
                    }
                  }
                }
                const groups = new Map();
                for (const candidate of candidates) {
                  const group = groups.get(candidate.resolved) || [];
                  group.push(candidate);
                  groups.set(candidate.resolved, group);
                }
                let bestRank = 0;
                for (const group of groups.values()) {
                  for (const candidate of group) bestRank = Math.max(bestRank, candidate.rank);
                }
                const best = [...groups.values()].filter(group =>
                  group.some(candidate => candidate.rank === bestRank));
                const ambiguous = best.length > 1;
                // Each group is newest-first. Recency wins inside one resolved file even when an
                // older alias had a better spelling rank; distinct equal-best files stay ambiguous.
                const selected = ambiguous ? null : best[0]?.[0];
                return { messageID: owned.userID, partID: selected ? selected.part.id : '' };
              };
              const install = () => {
                if (window.__opencodeIntellijRuneDiffNavInstalled) return true;
                if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return true;
                const canvas = document.querySelector('canvas[data-rune-canvas]');
                if (!canvas) return false;
                window.__opencodeIntellijRuneDiffNavInstalled = true;
                let activation = 0;
                let scopeAnchor = null;
                let scopeRoute = location.href;
                const resetScopeRoute = () => {
                  if (scopeRoute === location.href) return;
                  scopeRoute = location.href;
                  scopeAnchor = null;
                };
                const scopeButtonAt = (event) => {
                  const panel = document.querySelector('#side-panel');
                  if (!panel) return null;
                  const identified = [...panel.querySelectorAll('button')].find(button =>
                    /\/(?:review-mode-btn|narrow-review-scope)$/.test(button._a11yPath || '') &&
                    contains(button, event));
                  if (identified) return identified;
                  const panelRect = panel.getBoundingClientRect();
                  return [...panel.querySelectorAll('button')].find(button => {
                    if (!contains(button, event) || button.hasAttribute('aria-expanded')) {
                      return false;
                    }
                    const rect = button.getBoundingClientRect();
                    // The scope selector is in the Review toolbar above the filter and tree.
                    return rect.top >= panelRect.top && rect.bottom <= panelRect.top + 100;
                  }) || null;
                };
                const scopeMode = (count, index) => {
                  // Rune exposes Git/Turn, or Git/Branch/Turn when a non-default branch exists.
                  // These are structural positions, never translated menu labels.
                  if (count === 2) return index === 0 ? 'working' : index === 1 ? 'turn' : '';
                  if (count === 3) return ['working', 'branch', 'turn'][index] || '';
                  return '';
                };
                const scopeMenu = () => document.querySelector('#popup-menu[role="menu"]');
                const scopeItems = (menu) => [...(menu?.querySelectorAll('[role="menuitem"]') || [])];
                const menuBelongsToScope = (menu, anchor) => {
                  if (!menu || !anchor?.button?.isConnected) return false;
                  const button = anchor.button.getBoundingClientRect();
                  const popup = menu.getBoundingClientRect();
                  // Rune anchors this menu directly below its trigger. This relation, rather
                  // than a translated label or item count alone, rejects unrelated popups.
                  return Math.abs(popup.left - button.left) <= 6 &&
                    popup.top >= button.bottom - 2 && popup.top - button.bottom <= 16;
                };
                const selectScope = (item, menu) => {
                  if (!scopeAnchor || !menuBelongsToScope(menu, scopeAnchor)) return false;
                  const items = scopeItems(menu);
                  const mode = scopeMode(items.length, items.indexOf(item));
                  if (!mode) return false;
                  reviewModes.set(scopeAnchor.session, mode);
                  scopeAnchor = null;
                  return true;
                };
                const focusedElement = (event) => {
                  const active = document.activeElement;
                  const id = active?.getAttribute?.('aria-activedescendant') ||
                    event.target?.getAttribute?.('aria-activedescendant');
                  return id ? document.getElementById(id) :
                    (event.target?.nodeType === 1 ? event.target : null);
                };
                const sameGeometry = (first, second) => {
                  if (!first || !second) return false;
                  const a = first.getBoundingClientRect();
                  const b = second.getBoundingClientRect();
                  return a.width > 0 && a.height > 0 && b.width > 0 && b.height > 0 &&
                    Math.abs(a.left - b.left) <= 2 && Math.abs(a.top - b.top) <= 2 &&
                    Math.abs(a.width - b.width) <= 2 && Math.abs(a.height - b.height) <= 2;
                };
                const focusedScopeButton = (event) => {
                  const focused = focusedElement(event);
                  const panel = document.querySelector('#side-panel');
                  if (!focused || !panel) return null;
                  const identified = [...panel.querySelectorAll('button')].find(button =>
                    /\/(?:review-mode-btn|narrow-review-scope)$/.test(button._a11yPath || '') &&
                    sameGeometry(button, focused));
                  if (identified) return identified;
                  const panelRect = panel.getBoundingClientRect();
                  return [...panel.querySelectorAll('button')].find(button => {
                    const rect = button.getBoundingClientRect();
                    return !button.hasAttribute('aria-expanded') && sameGeometry(button, focused) &&
                      rect.top >= panelRect.top && rect.bottom <= panelRect.top + 100;
                  }) || null;
                };
                const focusedScopeItem = (event) => {
                  const focused = focusedElement(event);
                  const menu = scopeMenu();
                  return scopeItems(menu).find(item => sameGeometry(item, focused)) || null;
                };
                const noteScopeKeyboard = (event) => {
                  resetScopeRoute();
                  rememberSummaryOwners();
                  if (event.key === 'Escape') {
                    scopeAnchor = null;
                    return;
                  }
                  if (event.defaultPrevented || (event.key !== 'Enter' && event.key !== ' ')) return;
                  const item = focusedScopeItem(event);
                  if (item) {
                    selectScope(item, scopeMenu());
                    return;
                  }
                  const button = focusedScopeButton(event);
                  if (button) scopeAnchor = { button, session: sessionFromLocation() };
                };
                window.addEventListener('keydown', noteScopeKeyboard, true);
                window.addEventListener('click', (event) => {
                  rememberSummaryOwners();
                  if (event.detail !== 0) return;
                  resetScopeRoute();
                  const item = focusedScopeItem(event);
                  if (item) {
                    selectScope(item, scopeMenu());
                    return;
                  }
                  const button = focusedScopeButton(event) || scopeButtonAt(event);
                  if (button) scopeAnchor = { button, session: sessionFromLocation() };
                }, true);
                window.addEventListener('pointerdown', (event) => {
                  resetScopeRoute();
                  rememberSummaryOwners();
                  const menu = scopeMenu();
                  const items = scopeItems(menu);
                  const scopeIndex = items.findIndex(item => contains(item, event));
                  if (scopeIndex >= 0 && selectScope(items[scopeIndex], menu)) return;
                  const button = scopeButtonAt(event);
                  scopeAnchor = button ? { button, session: sessionFromLocation() } : null;
                  if (scopeAnchor) return;
                  if (event.defaultPrevented || !isDiffGesture(event)) return;
                  const hit = hitTest(event);
                  if (!hit) return;
                  event.preventDefault();
                  event.stopImmediatePropagation();
                  const current = ++activation;
                  const session = sessionFromLocation();
                  const route = location.href;
                  const finish = (messageID, filePath, partID, frontend, mode = '') => {
                    if (current !== activation || route !== location.href) return;
                    const vcsMode = mode;
                    try {
                      $${openDiffCallback};
                    } catch (error) {
                      if (window.console && window.console.warn) {
                        window.console.warn('Failed to forward Rune diff target to IntelliJ', error);
                      }
                    }
                  };
                  if (hit.kind === 'review') {
                    if (hit.mode === 'turn') {
                      if (!session) return;
                      messagesFor(session).then(({ messages }) => {
                        const latest = turnsFor(messages).at(-1);
                        if (latest) finish(latest.userID, hit.path, '', 'rune-review', '');
                      }).catch(() => {});
                    } else {
                      finish('', hit.path, '', 'rune-review', hit.mode);
                    }
                    return;
                  }
                  if (!session) return;
                  if (hit.kind === 'summary') {
                    messagesFor(session).then(({ messages }) => {
                      const owned = ownerTurn(hit.owner, turnsFor(messages));
                      if (owned) finish(owned.userID, '', '', 'rune-summary');
                    }).catch(() => {});
                  } else {
                    resolveFile(session, hit.path, hit.owner).then(target => {
                      if (target) finish(target.messageID, hit.path, target.partID, 'rune');
                    }).catch(() => {});
                  }
                }, true);
                return true;
              };
              if (!install()) {
                const observer = new MutationObserver(() => {
                  if (install()) observer.disconnect();
                });
                observer.observe(document.documentElement || document, { childList: true, subtree: true });
              }
            })();
            """
                .trimIndent()
        return script
    }
}
