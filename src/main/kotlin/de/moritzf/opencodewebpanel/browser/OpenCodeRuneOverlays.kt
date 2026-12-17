package de.moritzf.opencodewebpanel.browser

import org.intellij.lang.annotations.Language

/** Small plugin-owned HTML overlays for information Rune does not expose in its canvas. */
internal object OpenCodeRuneOverlays {
    fun buildResponseModelLabelScript(): String {
        @Language("JavaScript")
        val script =
            """

            (() => {
              if (window.__opencodeIntellijRuneResponseModelInstalled) return;
              if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return;
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              if (!canvas) return;
              window.__opencodeIntellijRuneResponseModelInstalled = true;
              const root = document.querySelector('[data-rune-a11y]');
              if (!root) return;
              const clean = (value) => (value || '').replace(/[\u202A-\u202E]/g, '').trim();
              const narrow = () => window.matchMedia('(max-width: 767px)').matches;
              const sessionID = () => {
                const query = new URLSearchParams(location.search).get('session') || '';
                if (/^ses_[A-Za-z0-9_-]+$/.test(query)) return query;
                const scroller = document.querySelector('section[id^="scroll-ses_"]');
                return scroller ? scroller.id.slice('scroll-'.length) : '';
              };
              const labels = new Map();
              let generation = 0;
              let refreshQueued = false;
              let dataPromise;
              const capitalize = (value) => value ? value[0].toUpperCase() + value.slice(1) : '';
              const load = async () => {
                const session = sessionID();
                if (!session) return { messages: [], names: new Map() };
                let directory = '';
                const infoResponse = await fetch('/api/session/' + encodeURIComponent(session), {
                  headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                });
                if (infoResponse.ok) {
                  const infoJson = await infoResponse.json();
                  const info = infoJson.data || infoJson;
                  directory = info.location?.directory || info.directory || '';
                }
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
                const names = new Map();
                try {
                  const response = await fetch('/api/model', {
                    headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                  });
                  if (response.ok) {
                    const json = await response.json();
                    for (const model of json.data || json || []) {
                      if (model && typeof model.id === 'string' && typeof model.providerID === 'string' &&
                          typeof model.name === 'string' && model.name && model.status !== 'deprecated') {
                        names.set(model.providerID + '/' + model.id, model.name);
                      }
                    }
                  }
                } catch (_) {}
                return { messages, names };
              };
              const modelLabel = (message, names) => {
                const model = message.model || {};
                const id = typeof model.id === 'string' ? model.id : '';
                if (!id) return '';
                const name = names.get((model.providerID || '') + '/' + id) || id;
                return model.variant && model.variant !== 'default'
                  ? name + ' (' + capitalize(model.variant) + ')' : name;
              };
              const candidateFor = (text) => {
                const candidates = [...root.querySelectorAll('p, div, span')].filter(element =>
                  clean(element.textContent) === text);
                return candidates.sort((left, right) => {
                  const a = left.getBoundingClientRect();
                  const b = right.getBoundingClientRect();
                  return a.width * a.height - b.width * b.height;
                })[0] || null;
              };
              const nativeModelNear = (candidate, label, id) => {
                const rect = candidate.getBoundingClientRect();
                return [...root.querySelectorAll('*')].some(element => {
                  const other = element.getBoundingClientRect();
                  if (other.top < rect.bottom - 4 || other.top > rect.bottom + 40) return false;
                  const text = clean(element.textContent);
                  return text.includes(id) || (label && text.includes(label));
                });
              };
              const position = (entry) => {
                if (!entry.candidate.isConnected) {
                  entry.element.remove();
                  labels.delete(entry.key);
                  return;
                }
                const rect = entry.candidate.getBoundingClientRect();
                entry.element.style.left = Math.max(0, rect.left) + 'px';
                entry.element.style.top = (rect.bottom + 2) + 'px';
                entry.element.style.maxWidth = Math.max(0, rect.width) + 'px';
              };
              const refresh = async () => {
                const current = ++generation;
                if (!narrow()) {
                  for (const entry of labels.values()) entry.element.remove();
                  labels.clear();
                  return;
                }
                if (!dataPromise) dataPromise = load().catch(() => ({ messages: [], names: new Map() }));
                const { messages, names } = await dataPromise;
                if (current !== generation || !narrow()) return;
                const seen = new Set();
                for (const message of [...messages].reverse()) {
                  if (message?.type !== 'assistant' || !message.time || message.time.completed == null) continue;
                  const model = modelLabel(message, names);
                  const id = message.model?.id || '';
                  if (!model || !id) continue;
                  const agent = capitalize(typeof message.agent === 'string' ? message.agent : '');
                  const label = [agent, model].filter(Boolean).join(' · ');
                  for (const [index, part] of (message.content || message.parts || []).entries()) {
                    if (part?.type !== 'text' || typeof part.text !== 'string') continue;
                    const text = clean(part.text);
                    if (!text) continue;
                    const key = message.id + ':' + index;
                    seen.add(key);
                    const candidate = candidateFor(text);
                    if (!candidate || nativeModelNear(candidate, model, id)) continue;
                    let entry = labels.get(key);
                    if (!entry) {
                      const element = document.createElement('div');
                      element.setAttribute('data-opencode-intellij-response-model', message.id);
                      element.textContent = label;
                      element.style.cssText = 'position:fixed;z-index:2147483000;pointer-events:none;' +
                        'font:12px/16px sans-serif;color:#888;background:Canvas;padding:1px 4px;' +
                        'border-radius:3px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;';
                      document.body.appendChild(element);
                      entry = { key, candidate, element };
                      labels.set(key, entry);
                    }
                    entry.candidate = candidate;
                    position(entry);
                  }
                }
                for (const [key, entry] of labels) {
                  if (!seen.has(key)) {
                    entry.element.remove();
                    labels.delete(key);
                  }
                }
              };
              const queue = () => {
                if (refreshQueued) return;
                refreshQueued = true;
                requestAnimationFrame(() => {
                  refreshQueued = false;
                  refresh().catch(() => {});
                });
              };
              new MutationObserver(queue).observe(root, { childList: true, subtree: true, characterData: true });
              window.addEventListener('resize', queue);
              document.addEventListener('scroll', queue, true);
              queue();
            })();
            """
                .trimIndent()
        return script
    }

    fun buildPathHoverPreviewScript(): String {
        @Language("JavaScript")
        val script =
            """

            (() => {
              if (window.__opencodeIntellijRunePathHoverInstalled) return;
              if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return;
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              if (!canvas) return;
              window.__opencodeIntellijRunePathHoverInstalled = true;
              const clean = (value) => (value || '').replace(/[\u202A-\u202E]/g, '').trim();
              const root = document.querySelector('[data-rune-a11y]');
              if (!root) return;
              const overlay = document.createElement('div');
              overlay.setAttribute('data-opencode-intellij-path-preview', '');
              overlay.style.cssText = 'display:none;position:fixed;z-index:2147483001;pointer-events:none;' +
                'max-width:min(480px,calc(100vw - 16px));padding:8px 10px;border:1px solid #8884;' +
                'border-radius:6px;background:Canvas;color:CanvasText;box-shadow:0 4px 16px #0002;' +
                'font:12px/18px sans-serif;white-space:pre-wrap;overflow-wrap:anywhere;';
              document.body.appendChild(overlay);
              let sessionsPromise;
              let hovered = null;
              let timer = 0;
              let generation = 0;
              const loadSessions = async () => {
                const directory = new URLSearchParams(location.search).get('directory') || '';
                const params = new URLSearchParams({ order: 'desc', limit: '500' });
                if (directory) params.set('location[directory]', directory);
                const response = await fetch('/api/session?' + params, {
                  headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                });
                if (!response.ok) throw new Error('session request failed: ' + response.status);
                const json = await response.json();
                const entries = json.data || json;
                if (!Array.isArray(entries)) throw new Error('invalid session response');
                const byTitle = new Map();
                const ambiguous = new Set();
                for (const session of entries) {
                  const title = clean(session.title);
                  if (!title) continue;
                  if (byTitle.has(title)) ambiguous.add(title);
                  else byTitle.set(title, session);
                }
                for (const title of ambiguous) byTitle.delete(title);
                return byTitle;
              };
              const sessions = () => sessionsPromise ||= loadSessions().catch(() => new Map());
              const hide = () => {
                generation++;
                clearTimeout(timer);
                hovered = null;
                overlay.style.display = 'none';
              };
              const position = (tab) => {
                const rect = tab.getBoundingClientRect();
                overlay.style.left = Math.max(8, Math.min(rect.left, window.innerWidth - overlay.offsetWidth - 8)) + 'px';
                overlay.style.top = Math.min(rect.bottom + 6, window.innerHeight - overlay.offsetHeight - 8) + 'px';
              };
              const preview = async (tab) => {
                const title = clean(tab.textContent);
                const current = ++generation;
                clearTimeout(timer);
                hovered = tab;
                overlay.style.display = 'none';
                if (!title) return;
                timer = setTimeout(async () => {
                  let byTitle = await sessions();
                  let session = byTitle.get(title);
                  if (!session) {
                    // A tab created after the initial read gets one fresh lookup, never a guess.
                    sessionsPromise = loadSessions().catch(() => new Map());
                    byTitle = await sessions();
                    session = byTitle.get(title);
                  }
                  if (current !== generation || hovered !== tab || !session) return;
                  const directory = clean(session.location?.directory || session.directory);
                  if (!directory) return;
                  const project = directory.replace(/[\\/]+$/, '').split(/[\\/]/).pop() || directory;
                  overlay.replaceChildren();
                  const heading = document.createElement('div');
                  heading.style.fontWeight = '600';
                  heading.textContent = clean(session.title) || title;
                  const path = document.createElement('div');
                  path.style.opacity = '0.75';
                  path.textContent = project + '\n' + directory;
                  overlay.append(heading, path);
                  overlay.style.display = 'block';
                  position(tab);
                }, 250);
              };
              const tabAt = (event) => [...root.querySelectorAll('[role="tab"]')].find(tab => {
                const rect = tab.getBoundingClientRect();
                return rect.width > 0 && rect.height > 0 &&
                  event.clientX >= rect.left && event.clientX <= rect.right &&
                  event.clientY >= rect.top && event.clientY <= rect.bottom;
              }) || null;
              document.addEventListener('pointermove', (event) => {
                const tab = tabAt(event);
                if (tab === hovered) return;
                if (!tab) {
                  hide();
                  return;
                }
                preview(tab).catch(() => hide());
              }, true);
              document.addEventListener('pointerdown', hide, true);
              window.addEventListener('resize', hide);
              document.addEventListener('scroll', hide, true);
              document.addEventListener('visibilitychange', () => { if (document.hidden) hide(); });
              sessions().catch(() => {});
            })();
            """
                .trimIndent()
        return script
    }
}
