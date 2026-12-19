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
                let positionQueued = false;
                let dataPromise;
                let dataSession = '';
                let dataDirty = false;
                let dataLoadedAt = 0;
                let dataLoading = false;
                let retryTimer = 0;
                let retryAttempts = 0;
                let pointer = { x: -1, y: -1 };
                let localePromise;
                const localeID = document.documentElement.lang || navigator.language || 'en';
                const pageMetadata = (() => {
                  try { return JSON.parse(document.querySelector('#page')?.textContent || '{}'); } catch (_) { return {}; }
                })();
                const catalogID = (() => {
                  const initial = window.opencodeInitialLocale?.[0];
                  if (initial) return initial;
                  const tags = Array.isArray(pageMetadata.locales) ? pageMetadata.locales : [];
                  const wanted = String(localeID).toLowerCase();
                  const exact = tags.find(([, tag]) => String(tag).toLowerCase() === wanted);
                  if (exact) return exact[0];
                  if (wanted.startsWith('zh')) return /hant|-tw|-hk|-mo/.test(wanted) ? 'zht' : 'zh';
                  const base = wanted.split('-')[0];
                  const match = tags.find(([id, tag]) =>
                    String(id).toLowerCase() === base || String(tag).toLowerCase() === base);
                  const aliases = { pt: 'br', nb: 'no', nn: 'no' };
                  return match?.[0] || aliases[base] || base;
                })();
                const capitalize = (value) => value ? value[0].toUpperCase() + value.slice(1) : '';
                const locale = () => localePromise ||= fetch('i18n/' + encodeURIComponent(catalogID) + '.json', {
                  headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                }).then(response => response.ok ? response.json() : {}).catch(() => ({}));
                const format = (template, values) => String(template).replace(
                  /\{\{(count|minutes|seconds|value|model)\}\}/g,
                  (match, key) => values[key] ?? match,
                );
                const number = (value, fraction = false) => {
                  try {
                    return new Intl.NumberFormat(localeID, fraction
                      ? { minimumFractionDigits: 1, maximumFractionDigits: 1 }
                      : undefined).format(value);
                  } catch (_) {
                    return String(value);
                  }
                };
                const load = async (session) => {
                  if (!session) return { messages: [], names: new Map(), catalogLoaded: false, locale: {} };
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
                    if (entries.length < 50) {
                      cursor = '';
                      break;
                    }
                    cursor = json.cursor?.next || '';
                    if (!cursor) break;
                  }
                  const names = new Map();
                  let catalogLoaded = false;
                  try {
                    const modelParams = new URLSearchParams();
                    if (directory) modelParams.set('location[directory]', directory);
                    const modelQuery = modelParams.toString();
                    const response = await fetch('/api/model' + (modelQuery ? '?' + modelQuery : ''), {
                      headers: { accept: 'application/json' }, signal: AbortSignal.timeout(4000),
                    });
                    if (response.ok) {
                      catalogLoaded = true;
                      const json = await response.json();
                      for (const model of json.data || json || []) {
                        const id = model?.id || model?.modelID;
                        if (model && typeof id === 'string' && typeof model.providerID === 'string' &&
                            typeof model.name === 'string' && model.name && model.status !== 'deprecated') {
                          names.set(model.providerID + '/' + id, model.name);
                        }
                      }
                    }
                  } catch (_) {}
                  return { messages, names, catalogLoaded, locale: await locale() };
                };
                const displayModel = (id) => {
                  if (!id) return 'Default model';
                  const parts = id.split('-').filter(Boolean);
                  const out = [];
                  for (let index = 0; index < parts.length; index++) {
                    const part = parts[index];
                    if (/^\d+$/.test(part)) {
                      let value = part;
                      while (index + 1 < parts.length && /^\d+$/.test(parts[index + 1]) && parts[index + 1].length <= 2) {
                        value += '.' + parts[++index];
                      }
                      out.push(value);
                    } else if (part.toLowerCase() === 'gpt') {
                      out.push('GPT');
                    } else {
                      out.push(capitalize(part));
                    }
                  }
                  return out.length ? out.join(' ') : 'Default model';
                };
                const modelName = (message, names, catalogLoaded, strings) => {
                  const model = message.model || {};
                  const id = typeof model.id === 'string' ? model.id : '';
                  if (!id) return '';
                  const key = (model.providerID || '') + '/' + id;
                  if (names.has(key)) return names.get(key);
                  if (catalogLoaded) {
                    return format(strings['dialog.model.unavailable'] || '{{model}} (unavailable)', { model: id });
                  }
                  return displayModel(id);
                };
                const variantName = (message) => {
                  const variant = message.model?.variant;
                  return typeof variant === 'string' && variant && variant !== 'default' ? capitalize(variant) : '';
                };
                const isAssistant = (message) => message?.type === 'assistant';
                const partsOf = (message) => message?.content || message?.parts || [];
                const isText = (part) => part?.type === 'text' && typeof part.text === 'string' && clean(part.text);
                const isNoteBoundary = (message) => message?.type === 'note' || message?.type === 'shell';
                const isSyntheticInput = (message) => {
                  if (message?.type !== 'synthetic' || !message.metadata || typeof message.metadata !== 'object') return false;
                  const kind = message.metadata.kind ?? message.metadata.type;
                  return ['restart', 'finished', 'job'].includes(kind);
                };
                // Synthetic system rows and shell/note rows delimit visible turns. Only actual
                // prompt-like inputs start duration/TPS measurements.
                const isBoundary = (message) => message?.type === 'user' || isNoteBoundary(message) || message?.type === 'synthetic';
                const isInput = (message) => message?.type === 'user' || isSyntheticInput(message);
                const isIdle = (message) => message?.type === 'idle';
                const measurementStart = (messages, end, legacy) => {
                  let input = -1;
                  for (let index = end - 1; index >= 0; index--) {
                    const message = messages[index];
                    // A synthetic input is a hard turn boundary, not another prompt to overwrite
                    // with an older user message while scanning backward.
                    if (isSyntheticInput(message)) return index;
                    if (isInput(message)) {
                      if (legacy) return index;
                      input = index;
                      continue;
                    }
                    if (isIdle(message) || isBoundary(message)) return input >= 0 ? input : index;
                  }
                  return input;
                };
                const turns = (messages) => {
                  const result = [];
                  let turn = [];
                  for (const message of messages) {
                    if (isBoundary(message) && turn.length) {
                      result.push(turn);
                      turn = [];
                    }
                    turn.push(message);
                  }
                  if (turn.length) result.push(turn);
                  return result;
                };
                const replyDetails = (turn) => {
                  const reply = [...turn].reverse().find(message =>
                    isAssistant(message) && message.time?.completed != null && partsOf(message).some(isText));
                  if (!reply) return null;
                  const parts = partsOf(reply);
                  let partIndex = -1;
                  for (let index = parts.length - 1; index >= 0; index--) {
                    if (isText(parts[index])) { partIndex = index; break; }
                  }
                  return partIndex < 0 ? null : { reply, partIndex, text: clean(parts[partIndex].text) };
                };
                const durationFor = (messages, reply, strings) => {
                  const end = messages.indexOf(reply) + 1;
                  if (end <= 0 || reply.time?.completed == null) return '';
                  const start = measurementStart(messages, end, !messages.some(isIdle));
                  const input = start >= 0 && isInput(messages[start]) ? messages[start] : null;
                  const started = input?.time?.created ?? reply.time?.created;
                  if (started == null) return '';
                  const total = Math.max(0, Math.round((reply.time.completed - started) / 1000));
                  const values = {
                    count: number(total),
                    minutes: number(Math.floor(total / 60)),
                    seconds: number(total % 60),
                  };
                  const template = total < 60
                    ? strings['ui.message.duration.seconds'] || '{{count}}s'
                    : strings['ui.message.duration.minutesSeconds'] || '{{minutes}}m {{seconds}}s';
                  return format(template, values);
                };
                const tokensPerSecond = (messages, reply, strings) => {
                  const end = messages.indexOf(reply) + 1;
                  if (end <= 0) return '';
                  const start = measurementStart(messages, end, !messages.some(isIdle));
                  const steps = messages.slice(start + 1, end).filter(isAssistant);
                  if (!steps.length) return '';
                  let output = 0;
                  let total = 0;
                  for (const message of steps) {
                    const streamed = message.time?.streamed;
                    if (typeof streamed !== 'number') return '';
                    const usage = message.tokens || {};
                    const tokens = Number(usage.output || 0) + Number(usage.reasoning || 0);
                    const request = Math.max(0, streamed - Number(message.time?.created || 0));
                    const first = message.time?.firstToken;
                    const decode = typeof first === 'number' ? Math.max(0, streamed - first) : null;
                    const reasoning = Number(usage.reasoning || 0);
                    const hidden = reasoning > 0 && message.content !== undefined &&
                      (message.content || []).reduce((length, part) => length +
                        (part?.type === 'reasoning' ? (part.text?.length ?? 0) : 0), 0) < reasoning;
                    // Match Rune's native request/decode split and hidden-reasoning guard.
                    total += decode !== null && tokens <= decode / 1000 * 3000 && !hidden ? decode : request;
                    output += tokens;
                  }
                  if (output <= 0 || total <= 0) return '';
                  return format(strings['ui.message.tokensPerSecond'] || '{{value}} tok/s', {
                    value: number(output / (total / 1000), true),
                  });
                };
                const candidateFor = (text, index) => {
                  const candidates = index.get(text) || [];
                  const leaves = candidates.filter(element =>
                    !candidates.some(other => other !== element && element.contains(other)));
                  return leaves.length === 1 ? leaves[0] : null;
                };
                const copyVisible = (element) => {
                  for (let current = element; current; current = current.parentElement) {
                    if (current.inert || current.getAttribute('aria-hidden') === 'true' ||
                        current.getAttribute('aria-disabled') === 'true') return false;
                    const style = window.getComputedStyle(current);
                    if (style.display === 'none' || style.visibility === 'hidden' ||
                        style.visibility === 'collapse' || style.opacity === '0') return false;
                  }
                  return true;
                };
                const copyAnchor = (candidate, dom) => {
                  const rect = candidate.getBoundingClientRect();
                  const candidates = dom.filter(entry => {
                    const element = entry.element;
                    if (!copyVisible(element)) return false;
                    const other = entry.rect;
                    return element.tagName === 'BUTTON' && !element.hasAttribute('aria-expanded') &&
                      !element.hasAttribute('aria-haspopup') && other.width >= 12 && other.width <= 32 &&
                      Math.abs(other.width - other.height) <= 2 && other.top >= rect.bottom - 4 &&
                      other.top <= rect.bottom + 80 && other.left >= rect.left - 8 && other.left <= rect.right + 8;
                  });
                  const identified = candidates.filter(entry =>
                    entry.element._a11yPath?.endsWith('/actions/copy') === true);
                  if (identified.length === 1) return identified[0].element;
                  if (identified.length > 1) return null;
                  return candidates.length === 1 && !candidates[0].element._a11yPath ?
                    candidates[0].element : null;
                };
                const clearLabels = () => {
                  for (const entry of labels.values()) entry.element.remove();
                  labels.clear();
                };
                const position = (entry) => {
                  if (!entry.candidate.isConnected || !entry.anchor.isConnected) {
                    entry.element.remove();
                    labels.delete(entry.key);
                    return;
                  }
                  const rect = entry.anchor.getBoundingClientRect();
                  entry.element.style.left = (rect.right + 4) + 'px';
                  entry.element.style.top = (rect.top + (rect.height - 20) / 2) + 'px';
                  entry.element.style.display = entry.hovered && narrow() ? 'flex' : 'none';
                };
                const updateHover = () => {
                  for (const entry of [...labels.values()]) {
                    if (!entry.candidate.isConnected || !entry.anchor.isConnected) {
                      entry.hovered = false;
                      position(entry);
                      continue;
                    }
                    const text = entry.candidate.getBoundingClientRect();
                    const copy = entry.anchor.getBoundingClientRect();
                    const left = Math.min(text.left, copy.left) - 4;
                    const right = Math.max(text.right, copy.right) + 4;
                    const top = Math.min(text.top, copy.top) - 4;
                    const bottom = Math.max(text.bottom, copy.bottom) + 4;
                    entry.hovered = pointer.x >= left && pointer.x <= right &&
                      pointer.y >= top && pointer.y <= bottom;
                    position(entry);
                  }
                };
                const positionLabels = () => {
                  if (!narrow()) {
                    clearLabels();
                    return;
                  }
                  updateHover();
                };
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
                const renderItems = (entry, items) => {
                  const signature = items.map(item => (item.variant ? 'v' : 'i') + item.text).join('|');
                  if (entry.signature === signature) return;
                  entry.signature = signature;
                  entry.element.replaceChildren();
                  items.forEach((item, index) => {
                    if (index > 0 && !item.variant) {
                      const separator = document.createElement('span');
                      separator.textContent = '·';
                      entry.element.appendChild(separator);
                    }
                    const span = document.createElement('span');
                    span.textContent = item.text;
                    entry.element.appendChild(span);
                  });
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
                      return { messages: [], names: new Map(), catalogLoaded: false, locale: {} };
                    });
                    dataPromise = pending;
                    dataLoading = true;
                  }
                  const { messages, names, catalogLoaded, locale: strings } = await pending;
                  if (current !== generation || session !== sessionID() || !narrow()) return;
                  if (!messages.length) {
                    if (dataPromise === pending) dataPromise = undefined;
                    if (retryAttempts < 20) {
                      retryAttempts++;
                      scheduleRetry(250);
                    }
                    clearLabels();
                    return;
                  }
                  if (dataDirty) scheduleRetry(500 - (Date.now() - dataLoadedAt));
                  retryAttempts = 0;
                  const seen = new Set();
                  const chronological = [...messages].reverse();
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
                  const orderedTurns = turns(chronological);
                  const apiTextCounts = new Map();
                  for (const turn of orderedTurns) {
                    const details = replyDetails(turn);
                    if (details) apiTextCounts.set(details.text, (apiTextCounts.get(details.text) || 0) + 1);
                  }
                  const claimedCandidates = new Set();
                  const claimedAnchors = new Set();
                  // Newest turns claim a visible row first; older virtualized duplicates cannot
                  // reuse its candidate or Copy response anchor with different metadata.
                  for (const turn of [...orderedTurns].reverse()) {
                    const details = replyDetails(turn);
                    if (!details || apiTextCounts.get(details.text) !== 1) continue;
                    const { reply, partIndex, text } = details;
                    const candidate = candidateFor(text, candidateIndex);
                    if (!candidate || claimedCandidates.has(candidate)) continue;
                    const anchor = copyAnchor(candidate, dom);
                    if (!anchor || claimedAnchors.has(anchor)) continue;
                    claimedCandidates.add(candidate);
                    claimedAnchors.add(anchor);
                    const items = [];
                    // Only the answering message can identify its model. Never borrow an earlier
                    // step's model when this reply omitted its own metadata.
                    const model = modelName(reply, names, catalogLoaded, strings);
                    if (model) items.push({ text: model, variant: false });
                    const variant = variantName(reply);
                    if (variant) items.push({ text: variant, variant: true });
                    const duration = durationFor(chronological, reply, strings);
                    if (duration) items.push({ text: duration, variant: false });
                    const tps = tokensPerSecond(chronological, reply, strings);
                    if (tps) items.push({ text: tps, variant: false });
                    if (!items.length) continue;
                    const key = reply.id + ':' + partIndex;
                    seen.add(key);
                    let entry = labels.get(key);
                    if (!entry) {
                      const element = document.createElement('div');
                      element.setAttribute('data-opencode-intellij-response-model', reply.id);
                      element.style.cssText = 'position:fixed;z-index:2147483000;pointer-events:none;display:none;' +
                        'align-items:center;gap:4px;height:20px;font:440 12px/18px var(--rune-sans,sans-serif);' +
                        'letter-spacing:.05px;color:color-mix(in srgb,CanvasText 55%,transparent);' +
                        'background:Canvas;white-space:nowrap;';
                      document.body.appendChild(element);
                      entry = { key, candidate, anchor, element, signature: '', hovered: false };
                      labels.set(key, entry);
                    }
                    entry.candidate = candidate;
                    entry.anchor = anchor;
                    renderItems(entry, items);
                    position(entry);
                  }
                  for (const [key, entry] of labels) {
                    if (!seen.has(key)) {
                      entry.element.remove();
                      labels.delete(key);
                    }
                  }
                  updateHover();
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
                const pointerMove = (event) => {
                  pointer = { x: event.clientX, y: event.clientY };
                  queuePosition();
                };
                document.addEventListener('pointermove', pointerMove, true);
                document.addEventListener('pointerdown', pointerMove, true);
                document.addEventListener('pointerleave', () => {
                  pointer = { x: -1, y: -1 };
                  queuePosition();
                }, true);
                window.addEventListener('blur', () => {
                  pointer = { x: -1, y: -1 };
                  queuePosition();
                });
                document.addEventListener('visibilitychange', () => {
                  if (document.hidden) {
                    pointer = { x: -1, y: -1 };
                    queuePosition();
                  }
                });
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
