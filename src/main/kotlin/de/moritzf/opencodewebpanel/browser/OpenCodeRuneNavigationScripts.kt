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
              const contains = (rect, event) => rect.width > 0 && rect.height > 0 &&
                event.clientX >= rect.left && event.clientX <= rect.right &&
                event.clientY >= rect.top && event.clientY <= rect.bottom;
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
              const isSummary = (button) => {
                if (pathFor(button)) return false;
                // Collapsed file groups end in one or more file names. The verb before them is
                // deliberately irrelevant and may be localized.
                return /\.[A-Za-z0-9]{1,8}(?:\s*,\s*[^,]*\.[A-Za-z0-9]{1,8})*$/.test(clean(button.textContent));
              };
              const treePath = (items, index) => {
                const parts = [];
                for (let i = 0; i <= index; i++) {
                  const itemLevel = Number(items[i].getAttribute('aria-level') || 1);
                  parts[itemLevel - 1] = clean(items[i].textContent);
                  parts.length = itemLevel;
                }
                return parts.filter(Boolean).join('/');
              };
              const selectedTreePath = () => {
                const tree = document.querySelector('#review-tree-rows');
                if (!tree) return '';
                const items = [...tree.querySelectorAll('button[role="treeitem"]')];
                const selected = items.findIndex(item => item.getAttribute('aria-selected') === 'true');
                if (selected >= 0) return treePath(items, selected);
                const files = items.map((item, index) => ({ item, index })).filter(({ item }) =>
                  Number(item.getAttribute('aria-level') || 1) > 1 || !item.hasAttribute('aria-expanded'));
                return files.length === 1 ? treePath(items, files[0].index) : '';
              };
              const reviewHeaderPath = (pane) => {
                const structural = selectedTreePath();
                if (structural) return structural;
                const heading = clean(pane?.querySelector('h2')?.textContent);
                // Only one comma gives an unambiguous one-stat split. Multiple comma/numeric
                // segments can be filename text or stats; without a structural row, do not guess.
                const firstComma = heading.indexOf(',');
                if (firstComma > 0 && heading.indexOf(',', firstComma + 1) < 0 &&
                    /^\s*\d+(?:\s|$)/.test(heading.slice(firstComma + 1))) {
                  return clean(heading.slice(0, firstComma));
                }
                return '';
              };
              const reviewHit = (event) => {
                const session = sessionFromLocation();
                const tree = document.querySelector('#review-tree-rows');
                if (tree) {
                  const items = [...tree.querySelectorAll('button[role="treeitem"]')];
                  const index = items.findIndex(item => contains(item.getBoundingClientRect(), event));
                  if (index >= 0) {
                    const target = items[index];
                    const level = Number(target.getAttribute('aria-level') || 1);
                    const name = clean(target.textContent);
                    // Directory rows expand the tree; only file rows are diff targets.
                    if (level > 1 || /\.[A-Za-z0-9]{1,8}$/.test(name)) {
                      const path = treePath(items, index);
                      if (path) return { kind: 'review', path, mode: reviewMode(session) };
                    }
                  }
                }
                const pane = document.querySelector('section[aria-label="Review"]');
                const headerButton = pane?.querySelector('button[aria-expanded]');
                if (pane && headerButton && contains(headerButton.getBoundingClientRect(), event)) {
                  const path = reviewHeaderPath(pane);
                  if (path) return { kind: 'review', path, mode: reviewMode(session) };
                }
                return null;
              };
              const hitTest = (event) => {
                const review = reviewHit(event);
                if (review) return review;
                for (const button of rows()) {
                  if (!contains(button.getBoundingClientRect(), event)) continue;
                  const path = pathFor(button);
                  if (path) return { kind: 'file', path };
                  if (isSummary(button)) return { kind: 'summary' };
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
                  return messages;
                })();
                messageCache.set(session, pending);
                if (messageCache.size > 4) messageCache.delete(messageCache.keys().next().value);
                pending.catch(() => messageCache.delete(session));
                return pending;
              };
              const normalize = (value) => clean(value).replace(/\\/g, '/').replace(/^\.\//, '').replace(/^\/+|\/+$/g, '');
              const samePath = (first, second) => {
                const a = normalize(first);
                const b = normalize(second);
                return !!a && !!b && (a === b || a.endsWith('/' + b) || b.endsWith('/' + a));
              };
              const partPaths = (part) => {
                const state = part.state || {};
                const metadata = state.metadata || {};
                const input = state.input || {};
                const paths = [input.path, input.filePath, metadata.filepath, metadata.filediff?.file];
                for (const file of metadata.files || []) {
                  paths.push(file.file, file.relativePath, file.filePath);
                }
                return paths.filter(path => typeof path === 'string' && clean(path));
              };
              const matchRank = (paths, target) => {
                if (paths.some(path => normalize(path) === normalize(target))) return 2;
                return paths.some(path => samePath(path, target)) ? 1 : 0;
              };
              const userAfter = (messages, index) => {
                for (let i = index + 1; i < messages.length; i++) {
                  if (messages[i]?.type === 'user' && messages[i].id) return messages[i].id;
                }
                return messages.find(message => message?.type === 'user' && message.id)?.id || '';
              };
              const resolveFile = async (session, path) => {
                const messages = await messagesFor(session);
                let bestRank = 0;
                let bestPath = '';
                let best = null;
                let ambiguous = false;
                messages.forEach((message, messageIndex) => {
                  for (const part of [...(message.content || message.parts || [])].reverse()) {
                    if (part?.type !== 'tool' || !part.id) continue;
                    const paths = partPaths(part);
                    const rank = matchRank(paths, path);
                    if (!rank) continue;
                    const matched = paths.find(candidate =>
                      rank === 2 ? normalize(candidate) === normalize(path) : samePath(candidate, path));
                    if (rank > bestRank) {
                      bestRank = rank;
                      bestPath = matched;
                      best = { part, messageIndex };
                      ambiguous = false;
                    } else if (rank === bestRank && !samePath(matched, bestPath)) {
                      ambiguous = true;
                    }
                  }
                });
                const messageID = best ? userAfter(messages, best.messageIndex) : userAfter(messages, -1);
                // Newest-first REST order means the first best match is Rune's last chronological
                // call for a repeated path. Ambiguous suffixes fall back to the turn snapshot.
                return { messageID, partID: best && !ambiguous ? best.part.id : '' };
              };
              const install = () => {
                if (window.__opencodeIntellijRuneDiffNavInstalled) return true;
                if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return true;
                const canvas = document.querySelector('canvas[data-rune-canvas]');
                if (!canvas) return false;
                window.__opencodeIntellijRuneDiffNavInstalled = true;
                let activation = 0;
                let scopeAnchor = null;
                const scopeButtonAt = (event) => {
                  const panel = document.querySelector('#side-panel');
                  if (!panel) return null;
                  const panelRect = panel.getBoundingClientRect();
                  return [...panel.querySelectorAll('button')].find(button => {
                    if (!contains(button.getBoundingClientRect(), event) || button.hasAttribute('aria-expanded')) {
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
                window.addEventListener('keydown', (event) => {
                  if (event.key === 'Escape') scopeAnchor = null;
                }, true);
                window.addEventListener('pointerdown', (event) => {
                  const scopeItems = [...document.querySelectorAll('#popup-menu [role="menuitem"]')];
                  const scopeIndex = scopeItems.findIndex(item => contains(item.getBoundingClientRect(), event));
                  const mode = scopeMode(scopeItems.length, scopeIndex);
                  if (scopeIndex >= 0 && scopeAnchor && mode) {
                    reviewModes.set(sessionFromLocation(), mode);
                    scopeAnchor = null;
                    return;
                  }
                  scopeAnchor = scopeButtonAt(event);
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
                      messagesFor(session).then(messages => {
                        finish(userAfter(messages, -1), hit.path, '', 'rune-review', '');
                      }).catch(() => finish('', hit.path, '', 'rune-review', ''));
                    } else {
                      finish('', hit.path, '', 'rune-review', hit.mode);
                    }
                    return;
                  }
                  if (!session) return;
                  if (hit.kind === 'summary') {
                    messagesFor(session).then(messages => {
                      finish(userAfter(messages, -1), '', '', 'rune-summary');
                    }).catch(() => finish('', '', '', 'rune-summary'));
                  } else {
                    resolveFile(session, hit.path).then(target => {
                      finish(target.messageID, hit.path, target.partID, 'rune');
                    }).catch(() => finish('', hit.path, '', 'rune'));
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
