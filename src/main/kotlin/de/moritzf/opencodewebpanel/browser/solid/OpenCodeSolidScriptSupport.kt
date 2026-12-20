package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.ABSOLUTE_DIRECTORY_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.ENCODE_SERVER_KEY_JS
import org.intellij.lang.annotations.Language

/** Shared by Solid's navigation and path hover scripts. */
internal object OpenCodeSolidScriptSupport {
    /** OpenCode session-tab popover (`titlebar-tab-popover` `OPEN_DELAY`). */
    const val OPENCODE_TAB_POPOVER_OPEN_DELAY_MILLIS = 2_000

    /** Panel hover delay for that popover and the injected project-row path preview. */
    const val PATH_HOVER_PREVIEW_DELAY_MILLIS = 250

    /** A session on another server tab must never authorize a read on this origin. */
    @Language("JavaScript")
    val SESSION_ROUTE_JS =
        """
        $ABSOLUTE_DIRECTORY_JS
        $ENCODE_SERVER_KEY_JS
        const solidSession = (url = location) => {
          const route = /^\/server\/([\w-]+)\/session\/(ses_[\w-]+)\/?$/.exec(url.pathname);
          if (url.origin !== location.origin || !route || route[1] !== encodeServerKey(location.origin)) return '';
          const query = new URLSearchParams(url.search);
          const dirs = [...query.getAll('directory'), ...query.getAll('location[directory]')];
          if (query.has('session') || dirs.length > 1 || (dirs.length && !absoluteDirectory(dirs[0]))) return '';
          return route[2];
        };
        """
            .trimIndent()

    /** Observe the SPA's own GETs without consuming its body or treating a redirect as a match. */
    @Language("JavaScript")
    val OBSERVE_READS_JS =
        """
        const previousFetch = window.fetch.bind(window);
        const observeReads = observe => {
          let sequence = 0;
          window.fetch = function(input, init) {
            const pending = previousFetch.apply(window, arguments);
            try {
              const method = init?.method || input?.method || 'GET';
              if (method.toUpperCase() !== 'GET') return pending;
              const url = new URL(input?.url || input, document.baseURI);
              if (url.origin !== location.origin) return pending;
              url.hash = '';
              // Clone only the responses requested by this feature. Never block the SPA.
              observe(url, async () => {
                const response = await pending;
                if (!response.ok || response.redirected || response.url !== url.href ||
                    response.headers.get('content-type')?.includes('text/event-stream')) return null;
                return response.clone().json();
              }, ++sequence);
            } catch (_) {}
            return pending;
          };
        };
        """
            .trimIndent()

    /** Decodes a base64url route segment back to the project directory. */
    @Language("JavaScript")
    val DECODE_ROUTE_DIRECTORY_JS =
        """
        const decodeRouteDirectory = (value) => {
          try {
            const base64 = value.replace(/-/g, '+').replace(/_/g, '/');
            const padded = base64 + '='.repeat((4 - base64.length % 4) % 4);
            const binary = atob(padded);
            const bytes = new Uint8Array(binary.length);
            for (let index = 0; index < binary.length; index += 1) {
              bytes[index] = binary.charCodeAt(index);
            }
            return new TextDecoder().decode(bytes);
          } catch (_) {
            return '';
          }
        };
        """
            .trimIndent()

    /**
     * Hovered interactive elements get the pointer cursor; the cursor mirror reads computed styles,
     * so the embedded panel cursor follows automatically. Callers wire their own mouseover listener
     * that calls `markHovered(elementOrNull)`.
     */
    @Language("JavaScript")
    val POINTER_CURSOR_KIT_JS =
        """
        const POINTER_ATTR = 'data-opencode-intellij-pointer';
        const POINTER_STYLE_ID = 'opencode-intellij-pointer-cursor';
        const POINTER_CSS = '[' + POINTER_ATTR + '], [' + POINTER_ATTR + '] * { cursor: pointer !important; }';
        const ensurePointerCursorStyle = () => {
          const parent = document.head || document.documentElement;
          if (!parent) return;
          let style = document.getElementById(POINTER_STYLE_ID);
          if (!style) {
            style = document.createElement('style');
            style.id = POINTER_STYLE_ID;
          }
          if (style.textContent !== POINTER_CSS) style.textContent = POINTER_CSS;
          if (!style.isConnected) parent.appendChild(style);
        };
        let hoveredElement = null;
        const markHovered = (element) => {
          if (element === hoveredElement) return;
          if (hoveredElement) hoveredElement.removeAttribute(POINTER_ATTR);
          hoveredElement = element;
          if (hoveredElement) {
            ensurePointerCursorStyle();
            hoveredElement.setAttribute(POINTER_ATTR, '');
          }
        };
        document.addEventListener('mouseout', (event) => {
          if (!event.relatedTarget) markHovered(null);
        }, true);
        """
            .trimIndent()
}
