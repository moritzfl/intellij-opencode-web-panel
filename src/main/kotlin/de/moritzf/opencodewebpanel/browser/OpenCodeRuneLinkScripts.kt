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
            if (anchor) handler(anchor, event);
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
                if (event.altKey || event.ctrlKey || event.metaKey) return;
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
