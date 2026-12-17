package de.moritzf.opencodewebpanel.browser

import org.intellij.lang.annotations.Language

/** Link hit-testing for Rune's canvas UI using its semantic accessibility anchors. */
internal object OpenCodeRuneLinkScripts {
    @Language("JavaScript")
    private val KIT =
        """
        const cleanRuneText = (value) => (value || '').replace(/[\u202A-\u202E]/g, '').trim();
        const runePointInRect = (rect, event) => rect.width > 0 && rect.height > 0 &&
          event.clientX >= rect.left && event.clientX <= rect.right &&
          event.clientY >= rect.top && event.clientY <= rect.bottom;
        const runeAnchorAt = (event) => Array.from(document.querySelectorAll('[data-rune-a11y] a[href]'))
          .find(anchor => runePointInRect(anchor.getBoundingClientRect(), event)) || null;
        const runeAnchorHref = (anchor) => {
          const href = anchor.getAttribute('href') || '';
          const described = cleanRuneText(anchor.getAttribute('aria-description'));
          let external = false;
          try {
            const url = new URL(href, location.href);
            external = (url.protocol === 'http:' || url.protocol === 'https:') && url.origin !== location.origin;
          } catch (_) {}
          return { href, described, external, raw: external ? href : (described || href) };
        };
        const runeLocalHref = (anchor) => {
          const value = runeAnchorHref(anchor);
          if (value.external || !value.raw || value.raw === '#') return '';
          if (/^[a-zA][a-zA-Z0-9+.-]*:/.test(value.raw) && !/^(file|sandbox):/i.test(value.raw)) return '';
          const path = value.raw.split('#')[0].split('?')[0];
          if (!path || path === '/' || /^\/(?:server|new-session|settings)(?:\/|$)/.test(path)) return '';
          return value.raw;
        };
        const installRuneLinkHandler = (channel, handler, eventName = 'click') => {
          const flags = window.__opencodeIntellijRuneLinkHandlers ||= {};
          if (flags[channel]) return true;
          // Never install a second handler on the Solid DOM.
          if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return true;
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          if (!canvas) return false;
          flags[channel] = true;
          window.addEventListener(eventName, (event) => {
            if (event.defaultPrevented) return;
            const anchor = runeAnchorAt(event);
            handler(anchor, event);
          }, true);
          return true;
        };
        const installRuneLinkWhenReady = (channel, handler, eventName = 'click') => {
          if (installRuneLinkHandler(channel, handler, eventName)) return;
          const observer = new MutationObserver(() => {
            if (installRuneLinkHandler(channel, handler, eventName)) observer.disconnect();
          });
          observer.observe(document.documentElement || document, { childList: true, subtree: true });
        };
        """
            .trimIndent()

    fun buildFileLinkHandlerScript(openFileCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              $$KIT
              installRuneLinkWhenReady('file', (anchor, event) => {
                if (!anchor || event.altKey || event.ctrlKey || event.metaKey) return;
                const rawHref = runeLocalHref(anchor);
                if (!rawHref) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                const directory = new URLSearchParams(location.search).get('directory') || '';
                const partID = '';
                try {
                  $${openFileCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune file link to IntelliJ', error);
                  }
                }
              }, 'pointerdown');
            })();
            """
                .trimIndent()
        return script
    }

    fun buildCodeNavigationScript(openCodeCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              $$KIT
              const referenceCandidate = (value) => {
                const cleaned = value.trim().replace(/^[\u0060\u00B4'"]+/, '').replace(/[\u0060\u00B4'",;!?]+$/, '').replace(/\.$/, '');
                if (!cleaned || cleaned.length > 512) return '';
                const sourceExtension = /\.(?:kt|kts|java|ts|tsx|js|jsx|mjs|cjs|py|rb|go|rs|c|h|cc|cpp|hpp|cs|swift|m|mm|scala|groovy|gradle|xml|json|yml|yaml|md|txt|toml|properties|sql|sh|bash|zsh|xsd|xsl|xslt|wsdl|html|css|scss|vue|svelte|proto)(?::|$)/i;
                const qualified = /^(?:[a-zA-Z_][a-zA-Z0-9_]*\.)+[A-Z][a-zA-Z0-9_]*(?:[.#][a-z_][a-zA-Z0-9_]*)?(?:\(.*\))?$/;
                return cleaned.includes('/') || cleaned.includes('\\') || sourceExtension.test(cleaned) || qualified.test(cleaned) ? cleaned : '';
              };
              const referenceAt = (event) => {
                const root = document.querySelector('[data-rune-a11y]');
                if (!root) return '';
                const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
                while (walker.nextNode()) {
                  const node = walker.currentNode;
                  const text = node.nodeValue || '';
                  const tokens = [...text.matchAll(/\S+/g)];
                  for (let index = 0; index < tokens.length; index++) {
                    const token = tokens[index];
                    const start = token.index;
                    // Include a following locator/token for Python's `File "…", line N` form.
                    const end = index + 1 < tokens.length && /^File$/.test(token[0])
                      ? tokens[Math.min(index + 3, tokens.length - 1)].index + tokens[Math.min(index + 3, tokens.length - 1)][0].length
                      : start + token[0].length;
                    const value = referenceCandidate(text.slice(start, end));
                    if (!value) continue;
                    const range = document.createRange();
                    range.setStart(node, start);
                    range.setEnd(node, end);
                    if (runePointInRect(range.getBoundingClientRect(), event)) return value;
                  }
                }
                return '';
              };
              installRuneLinkWhenReady('code', (anchor, event) => {
                // Anchors are handled by the file/external adapters. This listener is only for
                // plain text references; the anchor argument is intentionally unused.
                const ref = referenceAt(event);
                if (!ref) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                try {
                  $${openCodeCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune code reference to IntelliJ', error);
                  }
                }
              });
            })();
            """
                .trimIndent()
        return script
    }

    fun buildExternalLinkHandlerScript(openExternalCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              $$KIT
              installRuneLinkWhenReady('external', (anchor, event) => {
                if (!anchor) return;
                const target = runeAnchorHref(anchor);
                if (!target.external || !/^https?:\/\//i.test(target.href)) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                const href = target.href;
                try {
                  $${openExternalCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune external link to IntelliJ', error);
                  }
                }
              }, 'pointerdown');
            })();
            """
                .trimIndent()
        return script
    }
}
