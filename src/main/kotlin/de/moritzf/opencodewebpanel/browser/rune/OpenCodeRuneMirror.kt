package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.ABSOLUTE_DIRECTORY_JS
import org.intellij.lang.annotations.Language

/** Canvas coordinates and focus evidence shared by the Rune handlers. */
internal object OpenCodeRuneMirror {
    @Language("JavaScript")
    val composer =
        """
        const runeDialog = () => document.querySelector('[data-rune-a11y] [role="dialog"], [aria-modal="true"]');
        const runePromptEditor = area => {
          const editors = [...area.querySelectorAll('#editor-scroll [role]')]
            .filter(el => el._a11yPath?.endsWith('/prompt-clip/prompt'));
          return editors.length === 1 ? editors[0] : null;
        };
        const resolveComposer = (activate = false) => {
          const dropTarget = document.querySelector('canvas[data-rune-canvas]');
          const forms = document.querySelectorAll('[data-rune-a11y] #composer[role="form"]');
          if (!dropTarget || forms.length !== 1 || runeDialog()) return null;
          const area = forms[0];
          const rect = area.getBoundingClientRect();
          if (!rect.width || !rect.height || area.closest('[inert], [aria-hidden="true"]')) return null;
          // The same DOM textarea can serve the composer, a palette and unrelated dialogs.
          // Rune assigns the send hint only while the prompt owns this proxy.
          const prompt = () => document.querySelector('textarea[enterkeyhint="send"]:not([inert])');
          let target = prompt();
          if (!target) {
            if (![dropTarget, document.body, document.documentElement].includes(document.activeElement)) return null;
            if (activate) {
              // Native mirror activation installs the real prompt proxy synchronously on 2.6.
              const editor = runePromptEditor(area);
              if (!editor) return null;
              editor.click();
              target = prompt();
              if (!target || !area.isConnected) return null;
            }
          }
          if (target && document.activeElement !== target) return null;
          return { target, dropTarget, area };
        };
        """
            .trimIndent()

    @Language("JavaScript")
    val ready =
        """
        // The Wasm application creates the canvas and its mirror after document load.
        // A failed boot or an unrelated page must not leave a document observer running.
        const whenRuneReady = install => {
          if (install()) return;
          const observer = new MutationObserver(() => { if (install()) stop(); });
          const stop = () => {
            observer.disconnect();
            clearTimeout(timeout);
          };
          const timeout = setTimeout(stop, 60000);
          observer.observe(document.documentElement || document, { childList: true, subtree: true });
        };
        """
            .trimIndent()

    @Language("JavaScript")
    val route =
        """
        $ABSOLUTE_DIRECTORY_JS
        const runeRoute = () => {
          const query = new URLSearchParams(location.search);
          const ids = query.getAll('session');
          const dirs = [...query.getAll('directory'), ...query.getAll('location[directory]')];
          if (ids.length > 1 || (ids.length && (location.pathname !== '/' || !/^ses_[\w-]+$/.test(ids[0]))) ||
              dirs.length > 1 || (dirs.length && !absoluteDirectory(dirs[0]))) return null;
          return { session: ids[0] || '', directory: dirs[0] || '' };
        };
        const sessionFromLocation = () => runeRoute()?.session || '';
        """
            .trimIndent()

    @Language("JavaScript")
    val linkState =
        """
        $ready
        $route
        const installRuneWhenReady = (channel, install) => whenRuneReady(() => {
          const flags = window.__opencodeIntellijRuneLinkHandlers ||= {};
          if (flags[channel]) return true;
          if (!document.querySelector('canvas[data-rune-canvas]')) return false;
          install();
          flags[channel] = true;
          return true;
        });
        const runeActivationState = () => window.__opencodeIntellijRuneActivationState ||= {
          generation: 0, dispatchID: 0, gesture: null, dispatch: null, events: new WeakMap(),
          keyboardReady: false, heldEnter: null,
        };
        const runeControlSelector = 'button, a, input, textarea, select, [role="treeitem"], ' +
          '[role="button"], [role="link"], [role="textbox"], [contenteditable]:not([contenteditable="false"])';
        const runeTranscriptSession = node => {
          const session = node.closest('[id^="scroll-ses_"]')?.id.slice(7);
          return session && session === sessionFromLocation() &&
            node._a11yPath?.includes('/scroll-' + session + '/timeline/') ? session : '';
        };
        """
            .trimIndent()

    @Language("JavaScript")
    val geometry =
        """
        const cleanRuneText = (value) => (value || '').replace(/[\u202A-\u202E]/g, '').trim();
        const runePointInRect = (rect, event) => rect.width > 0 && rect.height > 0 &&
          event.clientX >= rect.left && event.clientX <= rect.right &&
          event.clientY >= rect.top && event.clientY <= rect.bottom;
        const runeTargetElement = (target) => {
          const node = target?.startContainer || target;
          return node?.nodeType === 1 ? node : node?.parentElement || null;
        };
        const runeStyle = (element) => {
          try { return window.getComputedStyle(element); } catch (_) { return null; }
        };
        const runeClipRect = (rect, clip) => {
          const left = Math.max(rect.left, clip.left);
          const top = Math.max(rect.top, clip.top);
          const right = Math.min(rect.right, clip.right);
          const bottom = Math.min(rect.bottom, clip.bottom);
          return { left, top, right, bottom, width: right - left, height: bottom - top };
        };
        // Bounding boxes can cover gaps between wrapped lines and clipped-out text.
        const runeVisibleRects = (target) => {
          const element = runeTargetElement(target);
          if (!element) return [];
          let rects;
          try {
            rects = target.getClientRects ? Array.from(target.getClientRects()) :
              (target.getBoundingClientRect ? [target.getBoundingClientRect()] : []);
          } catch (_) { return []; }
          const clips = [];
          for (let ancestor = element; ancestor; ancestor = ancestor.parentElement) {
            const style = runeStyle(ancestor);
            if (ancestor.inert || ancestor.getAttribute('aria-hidden') === 'true' ||
                ancestor.getAttribute('aria-disabled') === 'true' || style?.opacity === '0' ||
                style?.display === 'none' || style?.visibility === 'hidden' ||
                style?.visibility === 'collapse') return [];
            if (!style || !/(?:auto|scroll|hidden|clip|overlay)/.test(
              [style.overflow, style.overflowX, style.overflowY].join(' '))) continue;
            if (ancestor.getBoundingClientRect) clips.push(ancestor.getBoundingClientRect());
          }
          return rects.map(rect => clips.reduce(runeClipRect, rect))
            .filter(rect => rect.width > 0 && rect.height > 0);
        };
        const runePointInTarget = (target, event) =>
          runePointInRect(target.getBoundingClientRect(), event) &&
          runeVisibleRects(target).some(rect => runePointInRect(rect, event));
        const runeCovered = (node, event) => [...document.querySelectorAll('[data-rune-a11y] button')]
          .some(other => other !== node && !node.contains(other) && !other.contains(node) &&
            runePointInTarget(other, event));
        """
            .trimIndent()

    @Language("JavaScript")
    val release =
        """
        const runeSuppressRelease = event => {
          event.stopImmediatePropagation();
          // Normally Chromium releases capture after pointerup and Rune clears the
          // unfinished press. Dragging can release it earlier (buttons still down).
          // Finish that press now, or Rune can apply it to the next click.
          const canvas = event.target;
          if (canvas.matches?.('canvas[data-rune-canvas]') &&
              (event.pointerType === 'mouse' || event.pointerType === 'pen') &&
              !canvas.hasPointerCapture(event.pointerId)) {
            canvas.dispatchEvent(new PointerEvent('lostpointercapture', {
              pointerId: event.pointerId, pointerType: event.pointerType, isPrimary: true,
              clientX: event.clientX, clientY: event.clientY, button: -1,
            }));
          }
        };
        """
            .trimIndent()

    @Language("JavaScript")
    val focus =
        """
        // Rune can remove aria-activedescendant during Enter. Keep the last connected proxy
        // briefly, and only for that same focused control on that same page.
        const runeFocusState = window.__opencodeIntellijRuneFocusState ||= {};
        const clearRuneFocus = () => { runeFocusState.last = null; };
        const rememberRuneFocus = (owner, id) => {
          const proxy = document.getElementById(id);
          runeFocusState.last = proxy && { proxy, owner, route: location.href, at: performance.now() };
          return proxy;
        };
        if (!runeFocusState.observer) {
          for (const type of ['focusin', 'pointerdown', 'pagehide', 'popstate']) {
            window.addEventListener(type, clearRuneFocus, true);
          }
          window.addEventListener('blur', clearRuneFocus);
          window.addEventListener('keydown', event => {
            if (event.key !== 'Enter') clearRuneFocus();
          }, true);
          runeFocusState.observer = new MutationObserver(mutations => {
            const active = document.activeElement;
            const change = mutations.findLast(mutation => mutation.target === active);
            if (!change) return;
            const id = active.getAttribute('aria-activedescendant') || change.oldValue;
            if (id) rememberRuneFocus(active, id);
            else clearRuneFocus();
          });
          runeFocusState.observer.observe(document.documentElement || document, {
            subtree: true, attributes: true, attributeOldValue: true,
            attributeFilter: ['aria-activedescendant'],
          });
        }
        const runeFocusedProxy = (event) => {
          const active = document.activeElement;
          const id = active?.getAttribute?.('aria-activedescendant');
          if (id) return rememberRuneFocus(active, id);
          const direct = event.target?.getAttribute?.('aria-activedescendant');
          if (direct) return rememberRuneFocus(event.target, direct);
          const last = runeFocusState.last;
          return last && last.owner === active && last.route === location.href &&
            last.proxy.isConnected && performance.now() - last.at < 1000 ? last.proxy : null;
        };
        """
            .trimIndent()
}
