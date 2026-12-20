package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeLayoutScripts
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidScriptSupport.OBSERVE_READS_JS
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidScriptSupport.SESSION_ROUTE_JS
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.intellij.lang.annotations.Language

internal object OpenCodeSolidLayoutScripts : OpenCodeLayoutScripts {
    /** CLI 2.x can use the full width. On 1.x select mobile layout before the first media query. */
    override fun buildCompactLayoutScript(
        enabled: Boolean,
        wireProtocol: OpenCodeWireProtocol,
    ): String? =
        when (wireProtocol) {
            OpenCodeWireProtocol.V2_CLI -> buildFullWidthLayoutScript(enabled)
            OpenCodeWireProtocol.V1_18,
            OpenCodeWireProtocol.V1_18_EMBEDDED_V2 -> buildMobileLayoutScript(enabled)
            OpenCodeWireProtocol.UNKNOWN -> null
        }

    override fun buildPathHoverPreviewScript(
        enabled: Boolean,
        wireProtocol: OpenCodeWireProtocol,
    ): String? =
        OpenCodePathHoverScripts.buildPathHoverPreviewScript(
            enabled,
            clampTabPreviewDelay = wireProtocol != OpenCodeWireProtocol.V2_CLI,
        )

    private fun buildFullWidthLayoutScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__opencodeIntellijFullWidthInstalled) return;
              const sheet = new CSSStyleSheet();
              sheet.replaceSync(`
                /* Timeline, composer and drag target share this cap in recent CLI 2.x. */
                :root { --container-session: 100% !important; }
                /* Early 2.x hard-codes the row and dock caps. The draft has its own cap. */
                [data-message-id][data-timeline-row],
                [data-component="session-composer-dock"] > div,
                [data-component="session-preparing"] > div:has([data-component="user-message"]),
                [data-component="new-session"] div:has(> [data-component="new-session-wordmark"]),
                div:has(> section [data-component="home-session-search"]) {
                  max-width: none !important;
                }
                @media (min-width: 64rem) {
                  /* Span the capped list track and a final auto-sized track. Keep the native projects track. */
                  div:has(> aside) > section:has([data-component="home-session-search"]) {
                    grid-column: 2 / span 2;
                  }
                  div:has(> section [data-component="home-session-search"]):not(:has(> aside)) {
                    grid-template-columns: minmax(0, 1fr) !important;
                  }
                }
              `);
              // Document-owned CSS survives head replacement and disappears on toggle-off reload.
              document.adoptedStyleSheets.push(sheet);
              window.__opencodeIntellijFullWidthInstalled = true;
            })();
        """
        return script.trimIndent()
    }

    /**
     * Solid hides agent/model below 768px. Capture its own message and model responses before the
     * SPA starts, then match the text part's timeline id. Newly completed turns and cached tabs can
     * need a single-message request. CLI 1.x already shows the model at every width.
     */
    fun buildResponseModelLabelScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__opencodeIntellijResponseModelInstalled) return;
              if (typeof window.fetch !== 'function' || typeof window.MutationObserver !== 'function') return;
              window.__opencodeIntellijResponseModelInstalled = true;
              const ATTR = 'data-opencode-intellij-response-model';
              const STYLE_ID = 'opencode-intellij-response-model';
              const META = '[data-slot="text-part-meta"]';
              const SEPARATOR = ' \u00B7 ';
              const CSS = META + '[' + ATTR + ']::before { content: attr(' + ATTR + '); }';
              $SESSION_ROUTE_JS
              $OBSERVE_READS_JS
              // Solid can start and finish session and history reads before committing a tab
              // switch. Only the immediately following visit can adopt its own prefetched data.
              const incoming = new Map();
              const catalogs = new Map();
              const remember = (map, key, value) => {
                map.delete(key);
                map.set(key, value);
                if (map.size > 4) map.delete(map.keys().next().value);
                return value;
              };
              const newVisit = id => ({ id, messages: new Map(), requested: new Set(), capturing: 0, sessionRead: 0 });
              let active;
              const scope = () => {
                if (active?.route !== location.href) {
                  const id = solidSession();
                  if (active?.id !== id) {
                    active = incoming.get(id) || newVisit(id);
                    incoming.clear();
                  }
                  active.route = location.href;
                }
                return active;
              };
              const watched = new WeakSet();
              let style = null;
              const ensureStyle = () => {
                if (style && style.isConnected) return;
                const parent = document.head || document.documentElement;
                if (!parent) return;
                if (!style) {
                  style = document.createElement('style');
                  style.id = STYLE_ID;
                  style.textContent = CSS;
                }
                parent.appendChild(style);
              };
              const capitalize = (value) => (value ? value[0].toUpperCase() + value.slice(1) : '');
              // Mirrors OpenCode's own label: catalog name (else id), plus a non-default variant.
              const modelLabel = (owner, info) => {
                const names = catalogs.get(owner.directory)?.names;
                const name = names?.get(info.providerID + '\0' + info.modelID) || info.modelID;
                return !info.variant || info.variant === 'default' ? name : name + ' (' + capitalize(info.variant) + ')';
              };
              const rememberMessage = (owner, message, sequence = 0) => {
                if (message?.type !== 'assistant' || typeof message.id !== 'string' || !/^msg_[\w-]+$/.test(message.id)) return;
                if (Object.hasOwn(message, 'sessionID') && message.sessionID !== owner.id) return;
                if (owner.messages.get(message.id)?.sequence > sequence) return;
                const model = message.model;
                const time = message.time;
                // The line belongs to a finished turn; a record captured mid-turn is refetched.
                if (!model || typeof model.id !== 'string' || !model.id || !time || time.completed == null) return;
                owner.messages.set(message.id, {
                  sequence,
                  agent: typeof message.agent === 'string' ? message.agent : '',
                  providerID: typeof model.providerID === 'string' ? model.providerID : '',
                  modelID: model.id,
                  variant: typeof model.variant === 'string' ? model.variant : '',
                });
              };
              const messageIDOf = (meta) => {
                const part = meta.closest('[data-component="text-part"]');
                const id = (part && part.getAttribute('data-timeline-part-id')) || '';
                return /^(msg_[\w-]+):text:(?:0|[1-9]\d*)$/.exec(id)?.[1] || '';
              };
              const narrow = () => {
                try { return window.matchMedia('(max-width: 767px)').matches === true; }
                catch (_) { return false; }
              };
              // OpenCode 2.2.5 renders each value as its own `text-part-meta-item` span with an
              // aria-hidden `·` separator, so the joined text has no ` · ` gaps. Older
              // generations keep one text node; fall back to splitting that.
              const metaSegments = (meta) => {
                const items = meta.querySelectorAll('[data-slot="text-part-meta-item"]');
                if (items.length) {
                  return Array.from(items, (item) => (item.textContent || '').trim());
                }
                return (meta.textContent || '').split(SEPARATOR).map((segment) => segment.trim());
              };
              const requestMessage = (owner, messageID) => {
                if (owner.requested.has(messageID)) return;
                owner.requested.add(messageID);
                const path = '/api/session/' + owner.id + '/message/' + messageID;
                previousFetch(path, {
                  headers: { accept: 'application/json' }, redirect: 'error', signal: AbortSignal.timeout(4000),
                })
                  .then(response => response.ok && !response.redirected && response.url === location.origin + path
                    ? response.json() : null)
                  .then((json) => {
                    if (owner !== scope() || json?.data?.id !== messageID || owner.messages.has(messageID)) return;
                    rememberMessage(owner, json.data);
                    refresh();
                  })
                  .catch(() => {});
              };
              const decorate = (meta) => {
                if (!meta.isConnected) return;
                const owner = scope();
                const messageID = messageIDOf(meta);
                const info = owner.messages.get(messageID);
                let label = '';
                if (info && narrow()) {
                  const model = modelLabel(owner, info);
                  const segments = metaSegments(meta);
                  // The wide layout already names the model; never repeat it.
                  if (segments.indexOf(model) === -1 && segments.indexOf(info.modelID) === -1) {
                    label = [capitalize(info.agent), model].filter(Boolean).join(SEPARATOR) + SEPARATOR;
                  }
                } else if (owner.id && messageID && !owner.capturing && !owner.requested.has(messageID) && narrow()) {
                  // Solid can mount a cached transcript just before it commits the new URL.
                  // Give the router and any in-flight history capture a chance to settle.
                  requestAnimationFrame(() => {
                    if (owner === scope() && meta.isConnected && messageIDOf(meta) === messageID &&
                        !owner.capturing && !owner.messages.has(messageID) && narrow()) requestMessage(owner, messageID);
                  });
                }
                if (label) {
                  if (meta.getAttribute(ATTR) !== label) meta.setAttribute(ATTR, label);
                } else if (meta.hasAttribute(ATTR)) {
                  meta.removeAttribute(ATTR);
                }
              };
              // OpenCode rewrites the line in place (duration, interruption, breakpoint changes).
              const textObserver = new MutationObserver((records) => {
                const changed = new Set();
                records.forEach((record) => {
                  const node = record.target.nodeType === 1 ? record.target : record.target.parentElement;
                  const meta = node && node.closest ? node.closest(META) : null;
                  if (meta) changed.add(meta);
                });
                changed.forEach(decorate);
              });
              const watch = (meta) => {
                if (!watched.has(meta)) {
                  watched.add(meta);
                  textObserver.observe(meta, { characterData: true, childList: true, subtree: true });
                }
                decorate(meta);
              };
              const refresh = () => {
                scope();
                ensureStyle();
                document.querySelectorAll(META).forEach(watch);
              };
              observeReads((url, read, sequence) => {
                const path = url.pathname;
                const session = /^\/api\/session\/(ses_[\w-]+)$/.exec(path)?.[1];
                const messages = /^\/api\/session\/(ses_[\w-]+)\/message(?:\/(msg_[\w-]+))?$/.exec(path);
                const id = session || messages?.[1];
                if (path !== '/api/model' && !id) return;
                const current = scope();
                const owner = !id || current.id === id ? current :
                  incoming.get(id) || remember(incoming, id, newVisit(id));
                if (messages) owner.capturing++;
                read().then(json => {
                  if (!json?.data) return;
                  if (id && owner !== scope() && owner !== incoming.get(id)) return;
                  const data = json.data;
                  if (messages) {
                    if (messages[2]) {
                      if (data.id === messages[2]) rememberMessage(owner, data, sequence);
                    } else if (Array.isArray(data)) data.forEach(message => rememberMessage(owner, message, sequence));
                  } else if (session) {
                    if (data.id !== session || sequence <= owner.sessionRead ||
                        !absoluteDirectory(data.location?.directory)) return;
                    owner.sessionRead = sequence;
                    owner.directory = data.location.directory;
                  } else {
                    const dirs = url.searchParams.getAll('location[directory]');
                    const directory = json.location?.directory;
                    if (dirs.length !== 1 || dirs[0] !== directory || !absoluteDirectory(directory) ||
                        !Array.isArray(data) || catalogs.get(directory)?.sequence > sequence) return;
                    const names = new Map();
                    data.forEach((model) => {
                      if (!model || typeof model.id !== 'string' || typeof model.providerID !== 'string') return;
                      if (typeof model.name !== 'string' || !model.name || model.status === 'deprecated') return;
                      names.set(model.providerID + '\0' + model.id, model.name);
                    });
                    // Catalogs survive tab switches, but names are only applied once a
                    // matching session.get has confirmed the exact Location.
                    remember(catalogs, directory, { names, sequence });
                  }
                }).finally(() => {
                  if (messages) owner.capturing--;
                  if (!id || owner === scope()) refresh();
                }).catch(() => {});
              });
              const scan = (node) => {
                if (!node || node.nodeType !== 1) return;
                if (node.matches(META)) watch(node);
                else if (node.firstElementChild) node.querySelectorAll(META).forEach(watch);
              };
              const observer = new MutationObserver((records) => {
                if (active?.route !== location.href) return refresh();
                ensureStyle();
                for (const record of records) {
                  if (record.type === 'attributes') scan(record.target);
                  else record.addedNodes.forEach(scan);
                }
              });
              observer.observe(document, { childList: true, subtree: true, attributes: true,
                attributeFilter: ['data-timeline-part-id'] });
              // History writes can change tabs without a DOM mutation or popstate. Invalidate
              // synchronously, including a round trip to a tab with identical message IDs.
              const routeChanged = () => { if (active?.route !== location.href) refresh(); };
              window.navigation?.addEventListener('currententrychange', routeChanged);
              window.addEventListener('popstate', routeChanged);
              window.matchMedia('(max-width: 767px)').addEventListener('change', refresh);
              refresh();
              document.addEventListener('DOMContentLoaded', refresh, { once: true });
            })();
        """
        return script.trimIndent()
    }

    private fun buildMobileLayoutScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__opencodeIntellijCompactInstalled || typeof window.matchMedia !== 'function') return;
              const original = window.matchMedia.bind(window);
              const WIDE_KEY = '(min-width:768px)';
              const NARROW_KEY = '(max-width:767px)';
              const keyOf = (q) => String(q || '').replace(/\s+/g, '').toLowerCase();
              const stub = (media, matches) => ({ matches, media, onchange: null, addEventListener: () => {}, removeEventListener: () => {}, addListener: () => {}, removeListener: () => {}, dispatchEvent: () => false });
              window.matchMedia = (q) => {
                const key = keyOf(q);
                if (key === WIDE_KEY) return stub(q, false);
                if (key === NARROW_KEY) return stub(q, true);
                return original(q);
              };
              window.__opencodeIntellijCompactInstalled = true;
            })();
        """
        return script.trimIndent()
    }

    override fun buildHideWebsiteButtonScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__opencodeIntellijHideWebsiteButtonInstalled) return;
              window.__opencodeIntellijHideWebsiteButtonInstalled = true;
              const STYLE_ID = 'opencode-intellij-hide-website-button';
              // Prefer href + durable chrome role over locale labels and Tailwind layout classes.
              const SELECTOR = [
                'a[href^="https://opencode.ai"][data-component*="icon-button"]',
                'a[href^="http://opencode.ai"][data-component*="icon-button"]',
              ].join(', ');
              const CSS = SELECTOR + ' { display: none !important; visibility: hidden !important; pointer-events: none !important; }';
              const ensureStyle = () => {
                const parent = document.head || document.documentElement;
                if (!parent) return false;
                let style = document.getElementById(STYLE_ID);
                if (!style) {
                  style = document.createElement('style');
                  style.id = STYLE_ID;
                  style.textContent = CSS;
                }
                if (!style.isConnected) parent.appendChild(style);
                else if (style.textContent !== CSS) style.textContent = CSS;
                return true;
              };
              // The stylesheet alone does the hiding; the observer only re-attaches it if the SPA
              // replaces <head>. Reattachment checks are debounced to one per animation frame so
              // chat streaming (which mutates the DOM constantly) costs nothing measurable.
              ensureStyle();
              let ensureQueued = false;
              const queueEnsureStyle = () => {
                if (ensureQueued) return;
                ensureQueued = true;
                window.requestAnimationFrame(() => {
                  ensureQueued = false;
                  ensureStyle();
                });
              };
              const observer = new MutationObserver(queueEnsureStyle);
              const root = document.documentElement || document;
              observer.observe(root, { childList: true, subtree: true });
              document.addEventListener('DOMContentLoaded', ensureStyle, { once: true });
            })();
        """
        return script.trimIndent()
    }

    override fun buildProjectSwitchPromptSuppressionScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__opencodeIntellijProjectSwitchPromptSuppressionInstalled) return;
              window.__opencodeIntellijProjectSwitchPromptSuppressionInstalled = true;
              // Structural match, no locale-dependent label text: the permission/question toast is
              // the only toast rendered with the "checklist" (permission) or "bubble-5" (question)
              // sprite icon, and it always carries an action row (go-to-session/dismiss buttons).
              // The Icon component renders the sprite name in the DOM as use[href="#opencode-icon-…"],
              // in both the legacy toast and the redesigned toast-v2.
              const toastSelector = '[data-component="toast"], [data-component="toast-v2"]';
              const iconSlotSelector = '[data-slot="toast-icon"], [data-slot="toast-v2-icon"]';
              // Cover both icon sprites: toasts currently use the v1 sprite even inside v2 toast
              // chrome; if icons migrate to the v2 sprite the same names keep matching.
              const promptIconSelector = [
                'use[href="#opencode-icon-checklist"]',
                'use[href="#opencode-icon-bubble-5"]',
                'use[href="#opencode-v2-icon-checklist"]',
                'use[href="#opencode-v2-icon-bubble-5"]',
              ].join(', ');
              const actionSelector = '[data-slot="toast-action"], [data-slot="toast-v2-actions"] button';
              const closeSelector = '[data-slot="toast-close-button"], [data-slot="toast-v2-close-button"]';
              // Bound auto-dismissals per page load: this feature acts on the user's behalf, so a
              // matcher gone wrong after an OpenCode redesign must not silently eat an unbounded
              // stream of toasts. Legit use dismisses a handful per load; hitting the cap disables
              // suppression for this page load and logs once.
              const MAX_DISMISSALS = 20;
              let dismissals = 0;
              let observer = null;
              const dismissIfProjectSwitchPrompt = (toast) => {
                const iconSlot = toast.querySelector(iconSlotSelector);
                if (!iconSlot || !iconSlot.querySelector(promptIconSelector)) return;
                if (!toast.querySelector(actionSelector)) return;
                if (dismissals >= MAX_DISMISSALS) {
                  if (observer) {
                    observer.disconnect();
                    observer = null;
                    if (window.console && window.console.warn) {
                      window.console.warn('OpenCode toast suppression cap reached; disabled until the next page load');
                    }
                  }
                  return;
                }
                dismissals += 1;
                const close = toast.querySelector(closeSelector);
                if (close && typeof close.click === 'function') {
                  close.click();
                } else {
                  toast.remove();
                }
              };
              const scan = (root) => {
                if (!root || root.nodeType !== Node.ELEMENT_NODE) return;
                if (root.matches && root.matches(toastSelector)) dismissIfProjectSwitchPrompt(root);
                if (root.querySelectorAll) root.querySelectorAll(toastSelector).forEach(dismissIfProjectSwitchPrompt);
              };
              const install = () => {
                const target = document.body || document.documentElement;
                if (!target) return;
                observer = new MutationObserver((mutations) => {
                  for (const mutation of mutations) {
                    mutation.addedNodes.forEach(scan);
                  }
                });
                observer.observe(target, { childList: true, subtree: true });
                scan(target);
              };
              if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', install, { once: true });
              } else {
                install();
              }
            })();
        """
        return script.trimIndent()
    }
}
