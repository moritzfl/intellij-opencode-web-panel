package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

/** Shared literal fragments and escaping for feature-specific script builders. */
internal object OpenCodeBrowserScriptSupport {

    /**
     * How long the embedded page's event stream may stay byte-silent before it is treated as dead.
     * OpenCode emits `server.heartbeat` every 10 seconds, so this allows three to four missed beats
     * — the same budget the JVM-side reader uses for its read timeout.
     */
    const val EVENT_STREAM_STALL_TIMEOUT_MILLIS = 45_000

    /** Page-side heartbeat cadence; the JVM watchdog treats several missed beats as a stall. */
    const val RENDERER_HEARTBEAT_INTERVAL_MILLIS = 5_000

    /**
     * Floor that keeps a misconfigured timeout from reconnect-looping through normal heartbeats.
     */
    const val MIN_EVENT_STREAM_STALL_TIMEOUT_MILLIS = 15_000

    /**
     * Diff capture can stop propagation before the file listener sees a newer gesture. Register
     * once, ahead of either handler, so pending Markdown reads cannot reopen an older target.
     */
    @Language("JavaScript")
    val LINK_INTENT_JS =
        """
        const linkIntent = window.__opencodeIntellijLinkIntent ||= { generation: 0 };
        if (!linkIntent.installed) {
          linkIntent.installed = true;
          const invalidate = () => { linkIntent.generation++; linkIntent.enter = null; };
          // A session can move without an address change. The JVM event reader also
          // signals a reconnect, when the browser may have missed that move.
          linkIntent.sessionRevision = 0;
          linkIntent.invalidateSession = () => { invalidate(); linkIntent.sessionRevision++; };
          // pushState and replaceState can switch sessions and back before a pending
          // lookup or a pointer press finishes. Same-URL state writes keep the gesture.
          window.navigation?.addEventListener('currententrychange', event => {
            if (event.from.url !== location.href) linkIntent.invalidateSession();
          });
          for (const type of ['popstate', 'hashchange', 'pagehide']) {
            window.addEventListener(type, linkIntent.invalidateSession, true);
          }
          window.addEventListener('pointerdown', invalidate, true);
          window.addEventListener('pointercancel', invalidate, true);
          window.addEventListener('click', event => {
            // Chromium can send a detail-zero PointerEvent (pointerId -1) after Enter.
            // Its duplicate must not cancel the original keyup's asynchronous lookup.
            if (!linkIntent.enter || event.detail !== 0 || event.pointerType) invalidate();
          }, true);
          window.addEventListener('keydown', event => {
            if (event.key === 'Enter' && !event.repeat) {
              invalidate();
              linkIntent.enter = linkIntent.generation;
            } else if (['Tab', ' ', 'Escape'].includes(event.key)) invalidate();
          }, true);
          window.addEventListener('keyup', event => {
            if (event.key !== 'Enter' || !linkIntent.enter) return;
            const current = linkIntent.enter;
            setTimeout(() => { if (linkIntent.enter === current) linkIntent.enter = null; }, 0);
          }, true);
          window.addEventListener('blur', invalidate);
        }
        """
            .trimIndent()

    /** Keep source references and adjacent Markdown coordinates aligned across both frontends. */
    @Language("JavaScript")
    val SOURCE_LOCATOR_JS =
        """
        const locator = /(?:[:#]L?\d+(?::\d+)?(?:[-\u2013\u2014]L?\d+)?|\(L?\d+(?:[ \t]*,[ \t]*L?\d+)?\))/i.source;
        const locatorAtStart = new RegExp('^[ \\t]*(' + locator + ')', 'i');
        const locatorAtEnd = new RegExp(locator + '$', 'i');
        """
            .trimIndent()

    @Language("JavaScript")
    val ABSOLUTE_DIRECTORY_JS =
        """
        const absoluteDirectory = path => typeof path === 'string' && !path.includes('\0') &&
          /^(?:\/|[a-z]:[\\/]|\\\\)/i.test(path);
        """
            .trimIndent()

    /** CLI 2.x session stores belong to the session's Location, even on a restored route. */
    @Language("JavaScript")
    val SESSION_DIRECTORY_JS =
        """
        const readSessionDirectory = async (session, signal) => {
          const response = await fetch('/api/session/' + encodeURIComponent(session), {
            signal, redirect: 'error', headers: { accept: 'application/json' },
          });
          if (!response.ok) return '';
          const { data } = await response.json();
          const path = data?.location?.directory;
          return data?.id === session && absoluteDirectory(path) ? path : '';
        };
        """
            .trimIndent()

    /** Both 2.x renderers number text parts independently of tool and reasoning parts. */
    @Language("JavaScript")
    val MARKDOWN_SOURCE_JS =
        """
        const readMarkdownSource = async (session, id, type, part, signal) => {
          const response = await fetch('/api/session/' + session + '/message/' + id, {
            signal, redirect: 'error', headers: { accept: 'application/json' },
          });
          if (!response.ok) return;
          const json = await response.json();
          const message = Object.hasOwn(json, 'data') ? json.data : json;
          if (message?.id !== id || message.type !== type) return;
          if (type === 'user') return message.text;
          if (!Array.isArray(message.content)) return;
          return message.content.filter(item => item?.type === 'text')[part]?.text;
        };
        """
            .trimIndent()

    @Language("JavaScript")
    val ENCODE_SERVER_KEY_JS =
        """
        const encodeServerKey = (value) => {
          const bytes = new TextEncoder().encode(value);
          let binary = '';
          bytes.forEach((byte) => binary += String.fromCharCode(byte));
          return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
        };
        """
            .trimIndent()

    /** Initial scan once; MutationObservers pass only added subtrees thereafter. */
    @Language("JavaScript")
    val VISIT_MATCHING_ELEMENTS_JS =
        """
        const visitMatchingElements = (root, selector, visit) => {
          if (!root || (root.nodeType !== 1 && root.nodeType !== 9)) return;
          if (root.nodeType === 1 && root.matches(selector)) visit(root);
          root.querySelectorAll(selector).forEach(visit);
        };
        """
            .trimIndent()

    /**
     * OpenCode localStorage keys mirrored into the IDE-side settings store.
     *
     * Isolated serve processes (one per IDE project) do not share sessions, so only user
     * settings/prefs are restored: `settings.v3` without permissions, theme, language, and model
     * favorites. Permissions, tabs, layout, workspace, and notification lists stay with the origin.
     */
    @Language("JavaScript")
    val PERSISTED_STORAGE_KEY_FILTER_JS =
        $$"""
        const exactKeys = new Set([
          '$${OpenCodeServerProtocol.OPEN_CODE_THEME_ID_STORAGE_KEY}',
          '$${OpenCodeServerProtocol.OPEN_CODE_COLOR_SCHEME_STORAGE_KEY}',
          'opencode-theme-css-light',
          'opencode-theme-css-dark',
          'settings.v3',
          'opencode.global.dat:settings.v3',
          'opencode.global.dat:rune.settings',
        ]);
        const globalKeys = /^opencode\.global\.dat:(language|model)$/;
        const shouldPersistKey = (key) => typeof key === 'string' && (exactKeys.has(key) || globalKeys.test(key));
        // Settings values should not embed server origins; keep the rewrite so a
        // leftover loopback URL in an older snapshot cannot pin a dead port.
        const LOOPBACK_ORIGIN_RE = /^https?:\/\/(?:127\.0\.0\.1|localhost)(?::\d+)?$/i;
        const LOOPBACK_ORIGIN_IN_TEXT_RE = /https?:\/\/(?:127\.0\.0\.1|localhost)(?::\d+)?/gi;
        $$ENCODE_SERVER_KEY_JS
        const decodeServerKey = (value) => {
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
        const rewriteLoopbackServerRefs = (text) => {
          if (typeof text !== 'string' || !text) return text;
          const origin = window.location.origin;
          if (!LOOPBACK_ORIGIN_RE.test(origin)) return text;
          let next = text.replace(LOOPBACK_ORIGIN_IN_TEXT_RE, origin);
          const currentKey = encodeServerKey(origin);
          next = next.replace(/[A-Za-z0-9_-]{16,64}/g, (token) => {
            const decoded = decodeServerKey(token);
            if (!decoded || !LOOPBACK_ORIGIN_RE.test(decoded)) return token;
            return currentKey;
          });
          return next;
        };
    """
            .trimIndent()

    fun escapeJavaScript(value: String): String {
        val builder = StringBuilder(value.length + 8)
        for (char in value) {
            when (char) {
                '\\' -> builder.append("\\\\")
                '\'' -> builder.append("\\'")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                // Escape '<' so an interpolated value can never break out of an inline <script>
                // context.
                '<' -> builder.append("\\u003C")
                // U+2028/U+2029 are valid line terminators inside JS string literals and must be
                // escaped.
                '\u2028' -> builder.append("\\u2028")
                '\u2029' -> builder.append("\\u2029")
                else ->
                    if (char.code < 0x20) {
                        builder.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        builder.append(char)
                    }
            }
        }
        return builder.toString()
    }
}
