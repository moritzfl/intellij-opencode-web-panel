package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeLayoutScripts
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
     * SPA starts, then match the text part's timeline id. Only a newly completed turn may need a
     * single-message request. CLI 1.x already shows the model at every width.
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
              const MESSAGE_PATH = /^\/api\/session\/[^/]+\/message(?:\/[^/]+)?$/;
              const nativeFetch = window.fetch;
              const previousFetch = nativeFetch.bind(window);
              const messages = new Map();
              const names = new Map();
              const requested = new Set();
              const watched = new WeakSet();
              let capturing = 0;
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
              const modelLabel = (info) => {
                const name = names.get(info.providerID + '/' + info.modelID) || info.modelID;
                return !info.variant || info.variant === 'default' ? name : name + ' (' + capitalize(info.variant) + ')';
              };
              const rememberMessage = (message) => {
                if (!message || message.type !== 'assistant' || typeof message.id !== 'string') return;
                const model = message.model;
                const time = message.time;
                // The line belongs to a finished turn; a record captured mid-turn is refetched.
                if (!model || typeof model.id !== 'string' || !model.id || !time || time.completed == null) return;
                messages.set(message.id, {
                  agent: typeof message.agent === 'string' ? message.agent : '',
                  providerID: typeof model.providerID === 'string' ? model.providerID : '',
                  modelID: model.id,
                  variant: typeof model.variant === 'string' ? model.variant : '',
                });
              };
              const messageIDOf = (meta) => {
                const part = meta.closest('[data-component="text-part"]');
                const id = (part && part.getAttribute('data-timeline-part-id')) || '';
                const index = id.indexOf(':text:');
                return index > 0 ? id.slice(0, index) : '';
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
              const requestMessage = (messageID) => {
                if (requested.has(messageID)) return;
                const route = location.pathname.match(/\/session\/(ses_[^/]+)\/?$/);
                if (!route) return;
                requested.add(messageID);
                const path = '/api/session/' + route[1] + '/message/' + encodeURIComponent(messageID);
                previousFetch(path, { headers: { accept: 'application/json' } })
                  .then((response) => (response && response.ok ? response.json() : null))
                  .then((json) => {
                    ingest(path, json);
                    refresh();
                  })
                  .catch(() => {});
              };
              const decorate = (meta) => {
                const messageID = messageIDOf(meta);
                const info = messageID ? messages.get(messageID) : null;
                let label = '';
                if (info) {
                  const model = modelLabel(info);
                  const segments = metaSegments(meta);
                  // The wide layout already names the model; never repeat it.
                  if (segments.indexOf(model) === -1 && segments.indexOf(info.modelID) === -1) {
                    label = [capitalize(info.agent), model].filter(Boolean).join(SEPARATOR) + SEPARATOR;
                  }
                } else if (messageID && capturing === 0 && narrow()) {
                  // The page's own history response may still be parsing; ask only after it settled.
                  requestMessage(messageID);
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
                ensureStyle();
                document.querySelectorAll(META).forEach(watch);
              };
              const ingest = (path, json) => {
                const data = json && typeof json === 'object' ? json.data : null;
                if (!data) return;
                if (path === '/api/model') {
                  if (!Array.isArray(data)) return;
                  data.forEach((model) => {
                    if (!model || typeof model.id !== 'string' || typeof model.providerID !== 'string') return;
                    if (typeof model.name !== 'string' || !model.name || model.status === 'deprecated') return;
                    names.set(model.providerID + '/' + model.id, model.name);
                  });
                } else {
                  (Array.isArray(data) ? data : [data]).forEach(rememberMessage);
                }
              };
              const requestUrl = (input) => {
                if (typeof input === 'string') return input;
                if (input && typeof input.url === 'string') return input.url;
                if (input && typeof input.href === 'string') return input.href;
                return '';
              };
              const observeFetch = (input, init, pending) => {
                const method = (init && init.method) || (input && typeof input === 'object' && input.method) || 'GET';
                if (String(method).toUpperCase() !== 'GET') return;
                let path = '';
                try { path = new URL(requestUrl(input), location.href).pathname; } catch (_) { return; }
                if (path !== '/api/model' && !MESSAGE_PATH.test(path)) return;
                // Reuse the page's own catalog and history responses instead of requesting them again.
                capturing += 1;
                const settle = (json) => {
                  capturing -= 1;
                  ingest(path, json);
                  refresh();
                };
                Promise.resolve(pending)
                  .then((response) => (response && response.ok && typeof response.clone === 'function'
                    ? response.clone().json() : null))
                  .then(settle, () => settle(null))
                  .catch(() => {});
              };
              window.fetch = function(input, init) {
                const pending = previousFetch.apply(window, arguments);
                try { observeFetch(input, init, pending); } catch (_) {}
                return pending;
              };
              if (typeof globalThis === 'object' && globalThis.fetch === nativeFetch) {
                globalThis.fetch = window.fetch;
              }
              const scan = (node) => {
                if (!node || node.nodeType !== 1) return;
                if (node.matches(META)) watch(node);
                else if (node.firstElementChild) node.querySelectorAll(META).forEach(watch);
              };
              const observer = new MutationObserver((records) => {
                ensureStyle();
                for (const record of records) record.addedNodes.forEach(scan);
              });
              observer.observe(document, { childList: true, subtree: true });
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
