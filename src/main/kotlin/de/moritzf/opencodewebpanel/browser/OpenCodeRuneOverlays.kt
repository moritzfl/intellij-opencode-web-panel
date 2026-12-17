package de.moritzf.opencodewebpanel.browser

import org.intellij.lang.annotations.Language

/** Small plugin-owned HTML overlays for information Rune does not expose in its canvas. */
internal object OpenCodeRuneOverlays {
    fun buildResponseModelLabelScript(): String {
        @Language("JavaScript")
        val script =
            """

            (() => {
              const install = () => {
                if (window.__opencodeIntellijRuneResponseModelInstalled) return true;
                if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return true;
                const canvas = document.querySelector('canvas[data-rune-canvas]');
                if (!canvas) return false;
                const root = document.querySelector('[data-rune-a11y]');
                if (!root) return false;
                window.__opencodeIntellijRuneResponseModelInstalled = true;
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
              let dataSession = '';
              let dataDirty = false;
              let dataLoadedAt = 0;
              let dataLoading = false;
              let retryTimer = 0;
              let retryAttempts = 0;
              const capitalize = (value) => value ? value[0].toUpperCase() + value.slice(1) : '';
              const load = async (session) => {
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
                  const modelParams = new URLSearchParams();
                  if (directory) modelParams.set('location[directory]', directory);
                  const modelQuery = modelParams.toString();
                  const response = await fetch('/api/model' + (modelQuery ? '?' + modelQuery : ''), {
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
              const candidateFor = (text, index) => {
                const candidates = index.get(text) || [];
                // Ancestors repeat their descendant's text. Only a single leaf-most match is
                // safe: duplicate responses must not receive an arbitrary model label.
                const leaves = candidates.filter(element =>
                  !candidates.some(other => other !== element && element.contains(other)));
                return leaves.length === 1 ? leaves[0] : null;
              };
              const nativeModelNear = (candidate, label, id, dom) => {
                const rect = candidate.getBoundingClientRect();
                return dom.some(entry => {
                  const other = entry.rect;
                  if (other.top < rect.bottom - 4 || other.top > rect.bottom + 40) return false;
                  return entry.text.includes(id) || (label && entry.text.includes(label));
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
              const clearLabels = () => {
                for (const entry of labels.values()) entry.element.remove();
                labels.clear();
              };
              const cancelRetry = () => {
                if (retryTimer) clearTimeout(retryTimer);
                retryTimer = 0;
              };
              const scheduleRetry = (delay) => {
                if (retryTimer) return;
                retryTimer = setTimeout(() => {
                  retryTimer = 0;
                  queue();
                }, Math.max(0, delay));
              };
              const positionLabels = () => {
                if (!narrow()) {
                  clearLabels();
                  return;
                }
                for (const entry of [...labels.values()]) position(entry);
              };
              let positionQueued = false;
              const queuePosition = () => {
                if (positionQueued) return;
                positionQueued = true;
                requestAnimationFrame(() => {
                  positionQueued = false;
                  positionLabels();
                });
              };
              let wasNarrow = narrow();
              const queueResize = () => {
                const current = narrow();
                if (current === wasNarrow) {
                  queuePosition();
                  return;
                }
                wasNarrow = current;
                queue();
              };
              const refresh = async () => {
                const current = ++generation;
                const session = sessionID();
                if (session !== dataSession) {
                  dataSession = session;
                  dataPromise = undefined;
                  dataDirty = false;
                  dataLoadedAt = 0;
                  dataLoading = false;
                  retryAttempts = 0;
                  cancelRetry();
                  clearLabels();
                }
                if (!narrow() || !session) {
                  clearLabels();
                  return;
                }
                if (dataDirty && dataPromise && !dataLoading && Date.now() - dataLoadedAt >= 500) {
                  dataPromise = undefined;
                }
                let pending = dataPromise;
                if (!pending) {
                  dataDirty = false;
                  cancelRetry();
                  // Completion belongs to the load, not to a caller that may since have become
                  // stale. This keeps the next trailing refresh 500ms behind the actual read.
                  pending = load(session).then(result => {
                    if (dataPromise === pending && dataSession === session) {
                      dataLoadedAt = Date.now();
                      dataLoading = false;
                    }
                    return result;
                  }, () => {
                    if (dataPromise === pending && dataSession === session) {
                      dataLoadedAt = Date.now();
                      dataLoading = false;
                    }
                    return { messages: [], names: new Map() };
                  });
                  dataPromise = pending;
                  dataLoading = true;
                }
                const { messages, names } = await pending;
                if (current !== generation || session !== sessionID() || !narrow()) return;
                if (!messages.length) {
                  // The accessibility root can appear before the session's first REST read.
                  // Retry briefly instead of caching that transient empty result forever.
                  if (dataPromise === pending) dataPromise = undefined;
                  if (retryAttempts < 20) {
                    retryAttempts++;
                    scheduleRetry(250);
                  }
                  clearLabels();
                  return;
                }
                if (dataDirty) {
                  // One trailing refresh, measured from the load's actual completion. Further
                  // mutations coalesce into that timer instead of causing back-to-back reads.
                  scheduleRetry(500 - (Date.now() - dataLoadedAt));
                }
                retryAttempts = 0;
                const seen = new Set();
                const textCounts = new Map();
                for (const message of messages) {
                  if (message?.type !== 'assistant' || !message.time || message.time.completed == null) continue;
                  for (const part of message.content || message.parts || []) {
                    if (part?.type !== 'text' || typeof part.text !== 'string') continue;
                    const text = clean(part.text);
                    if (text) textCounts.set(text, (textCounts.get(text) || 0) + 1);
                  }
                }
                const dom = [...root.querySelectorAll('*')].map(element => ({
                  element, text: clean(element.textContent), rect: element.getBoundingClientRect(),
                }));
                const candidateIndex = new Map();
                for (const entry of dom) {
                  if (!/^(?:P|DIV|SPAN)$/.test(entry.element.tagName) ||
                      entry.rect.width <= 0 || entry.rect.height <= 0 || !entry.text) continue;
                  const candidates = candidateIndex.get(entry.text) || [];
                  candidates.push(entry.element);
                  candidateIndex.set(entry.text, candidates);
                }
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
                    if (!text || textCounts.get(text) !== 1) continue;
                    const key = message.id + ':' + index;
                    const candidate = candidateFor(text, candidateIndex);
                    if (!candidate || nativeModelNear(candidate, model, id, dom)) continue;
                    seen.add(key);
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
                const sessionChanged = sessionID() !== dataSession;
                dataDirty = true;
                if (retryTimer && !sessionChanged) {
                  queuePosition();
                  return;
                }
                if (refreshQueued) return;
                refreshQueued = true;
                requestAnimationFrame(() => {
                  refreshQueued = false;
                  refresh().catch(() => {});
                });
              };
              new MutationObserver(queue).observe(root, { childList: true, subtree: true, characterData: true });
              window.addEventListener('resize', queueResize);
              window.addEventListener('popstate', queue);
              window.addEventListener('hashchange', queue);
              document.addEventListener('scroll', queuePosition, true);
              queue();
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

    fun buildPathHoverPreviewScript(): String {
        @Language("JavaScript")
        val script =
            """

            (() => {
              const install = () => {
                if (window.__opencodeIntellijRunePathHoverInstalled) return true;
                if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return true;
                const canvas = document.querySelector('canvas[data-rune-canvas]');
                if (!canvas) return false;
                const root = document.querySelector('[data-rune-a11y]');
                if (!root) return false;
                window.__opencodeIntellijRunePathHoverInstalled = true;
              const clean = (value) => (value || '').replace(/[\u202A-\u202E]/g, '').trim();
              const overlay = document.createElement('div');
              overlay.setAttribute('data-opencode-intellij-path-preview', '');
              overlay.style.cssText = 'display:none;position:fixed;z-index:2147483001;pointer-events:none;' +
                'max-width:min(480px,calc(100vw - 16px));padding:8px 10px;border:1px solid #8884;' +
                'border-radius:6px;background:Canvas;color:CanvasText;box-shadow:0 4px 16px #0002;' +
                'font:12px/18px sans-serif;white-space:pre-wrap;overflow-wrap:anywhere;';
              document.body.appendChild(overlay);
              let hovered = null;
              let timer = 0;
              let generation = 0;
              const basename = (value) => clean(value).replace(/[\\/]+$/, '').split(/[\\/]/).pop() || '';
              const loadSessions = async () => {
                const entries = [];
                let cursor = '';
                for (let page = 0; page < 4; page++) {
                  const params = new URLSearchParams({
                    parentID: 'null', archived: 'false', order: 'desc', limit: '500',
                  });
                  if (cursor) params.set('cursor', cursor);
                  const response = await fetch('/api/session?' + params, {
                    headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                  });
                  if (!response.ok) throw new Error('session request failed: ' + response.status);
                  const json = await response.json();
                  const pageEntries = json.data || json;
                  if (!Array.isArray(pageEntries)) throw new Error('invalid session response');
                  entries.push(...pageEntries);
                  if (pageEntries.length < 500) {
                    cursor = '';
                    break;
                  }
                  cursor = json.cursor?.next || '';
                  if (!cursor) break;
                }
                // Never attribute a title from a truncated, potentially ambiguous index.
                if (cursor) return new Map();
                let projects = [];
                try {
                  const response = await fetch('/api/project', {
                    headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                  });
                  if (response.ok) {
                    const json = await response.json();
                    const listed = json.data || json;
                    if (Array.isArray(listed)) projects = listed;
                  }
                } catch (_) {}
                const projectByID = new Map(projects.filter(project => project?.id).map(project => [project.id, project]));
                const byID = new Map();
                for (const session of entries) {
                  if (session?.id && !byID.has(session.id)) byID.set(session.id, session);
                }
                const byTitle = new Map();
                const ambiguous = new Set();
                for (const session of byID.values()) {
                  const title = clean(session.title);
                  if (!title) continue;
                  if (byTitle.has(title)) {
                    ambiguous.add(title);
                    continue;
                  }
                  const directory = clean(session.location?.directory || session.directory);
                  const project = projectByID.get(session.projectID || session.projectId);
                  const projectName = clean(project?.name) || basename(project?.canonical || project?.directory) || basename(directory);
                  // Do not scope by the current directory: a tab may belong to a linked worktree.
                  // Only a globally unique title is safe without a session id in the tab DOM.
                  byTitle.set(title, { ...session, projectName });
                }
                for (const title of ambiguous) byTitle.delete(title);
                return byTitle;
              };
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
                const title = clean(tab.getAttribute('aria-label') || tab.textContent);
                const current = ++generation;
                const previewRoute = location.href;
                clearTimeout(timer);
                hovered = tab;
                overlay.style.display = 'none';
                if (!title) return;
                timer = setTimeout(async () => {
                  const byTitle = await loadSessions().catch(() => new Map());
                  if (current !== generation || hovered !== tab || previewRoute !== location.href) return;
                  const session = byTitle.get(title);
                  if (!session) return;
                  const directory = clean(session.location?.directory || session.directory);
                  if (!directory) return;
                  const project = clean(session.projectName) || basename(directory);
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
