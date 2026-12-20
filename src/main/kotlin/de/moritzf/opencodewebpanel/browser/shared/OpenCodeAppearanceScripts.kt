package de.moritzf.opencodewebpanel.browser.shared

import org.intellij.lang.annotations.Language

internal object OpenCodeAppearanceScripts {
    fun awtCursorTypeForCss(cssCursor: String?): Int {
        val keyword =
            cssCursor
                ?.split(',')
                ?.map { it.trim().lowercase() }
                ?.lastOrNull { it.isNotBlank() && !it.startsWith("url(") }
                ?: return java.awt.Cursor.DEFAULT_CURSOR
        return when (keyword) {
            "pointer" -> java.awt.Cursor.HAND_CURSOR
            "text",
            "vertical-text" -> java.awt.Cursor.TEXT_CURSOR
            "wait",
            "progress" -> java.awt.Cursor.WAIT_CURSOR
            "crosshair",
            "cell" -> java.awt.Cursor.CROSSHAIR_CURSOR
            "move",
            "grab",
            "grabbing",
            "all-scroll" -> java.awt.Cursor.MOVE_CURSOR
            "n-resize" -> java.awt.Cursor.N_RESIZE_CURSOR
            "s-resize",
            "ns-resize",
            "row-resize" -> java.awt.Cursor.S_RESIZE_CURSOR
            "e-resize" -> java.awt.Cursor.E_RESIZE_CURSOR
            "w-resize",
            "ew-resize",
            "col-resize" -> java.awt.Cursor.W_RESIZE_CURSOR
            "ne-resize",
            "nesw-resize" -> java.awt.Cursor.NE_RESIZE_CURSOR
            "nw-resize",
            "nwse-resize" -> java.awt.Cursor.NW_RESIZE_CURSOR
            "se-resize" -> java.awt.Cursor.SE_RESIZE_CURSOR
            "sw-resize" -> java.awt.Cursor.SW_RESIZE_CURSOR
            else -> java.awt.Cursor.DEFAULT_CURSOR
        }
    }

    fun isInPlaceDialogRepaintEvent(type: String): Boolean {
        return type == "permission.asked" ||
            type == "permission.replied" ||
            type == "question.asked" ||
            type == "question.replied" ||
            type == "question.rejected"
    }

    fun buildViewportRasterNudgeScript(): String {
        @Language("JavaScript")
        val script =
            """
            (() => {
              const nudge = () => {
                const root = document.documentElement;
                if (!root) return;
                const style = root.style;
                const previous = style.getPropertyValue('transform');
                style.setProperty('transform', 'translate(1px, 0)');
                void root.offsetHeight;
                if (previous) style.setProperty('transform', previous);
                else style.removeProperty('transform');
                window.dispatchEvent(new Event('resize'));
              };
              requestAnimationFrame(() => requestAnimationFrame(nudge));
            })();
        """
        return script.trimIndent()
    }

    fun buildHidePromotionalTipsScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__opencodeIntellijHidePromotionalTipsInstalled) return;
              try {
                const storage = window.localStorage;
                const prototype = Object.getPrototypeOf(storage);
                const key = 'opencode.global.dat:tips.queue';
                // CLI 2.3's selectTip respects the queue cooldown once current is empty.
                // Give only this document an indefinitely snoozed view, without writing the
                // user's history or guessing translated toast labels / individual tool ids.
                const snoozed = JSON.stringify({
                  current: '', shownAt: Number.MAX_SAFE_INTEGER, dismissed: [], dismissedAt: 0,
                });
                const descriptors = {};
                for (const method of ['getItem', 'setItem', 'removeItem']) {
                  const descriptor = Object.getOwnPropertyDescriptor(prototype, method);
                  if (!descriptor || !descriptor.configurable || typeof descriptor.value !== 'function') return;
                  const previous = descriptor.value;
                  descriptors[method] = Object.assign({}, descriptor, {
                    value: function(name) {
                      if (this === storage && name === key) {
                        return method === 'getItem' ? snoozed : undefined;
                      }
                      return previous.apply(this, arguments);
                    },
                  });
                }
                const nativeGetItem = Object.getOwnPropertyDescriptor(prototype, 'getItem').value;
                const nativeSetItem = Object.getOwnPropertyDescriptor(prototype, 'setItem').value;
                const clearDescriptor = Object.getOwnPropertyDescriptor(prototype, 'clear');
                if (!clearDescriptor || !clearDescriptor.configurable || typeof clearDescriptor.value !== 'function') return;
                const previousClear = clearDescriptor.value;
                descriptors.clear = Object.assign({}, clearDescriptor, {
                  value: function() {
                    if (this !== storage || window.__opencodeIntellijClearWebState === true) {
                      return previousClear.apply(this, arguments);
                    }
                    // clear() has no key argument. Preserve the real queue across it instead of
                    // letting a settings reset erase history the safeguard promised to leave alone.
                    const saved = nativeGetItem.call(this, key);
                    const result = previousClear.apply(this, arguments);
                    if (saved !== null) nativeSetItem.call(this, key, saved);
                    return result;
                  },
                });
                // Block write-back of the synthetic view too. Reloading with the safeguard off
                // restores the original methods and the untouched saved history.
                Object.defineProperties(prototype, descriptors);
                window.__opencodeIntellijHidePromotionalTipsInstalled = true;
              } catch (_) {}
            })();
        """
        return script.trimIndent()
    }

    fun buildCursorMirrorScript(enabled: Boolean, cursorCallback: String?): String? {
        if (!enabled || cursorCallback == null) return null
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              if (window.__opencodeIntellijCursorMirrorInstalled) return;
              window.__opencodeIntellijCursorMirrorInstalled = true;
              let lastSent = '';
              let lastX = -1;
              let lastY = -1;
              const send = (cursor) => {
                if (!cursor || cursor === lastSent) return;
                lastSent = cursor;
                try {
                  const payload = cursor;
                  $${cursorCallback};
                } catch (_) {}
              };
              const effectiveCursor = (x, y, target) => {
                const el = target && target.nodeType === 1 ? target : (target && target.parentElement);
                if (!el) return 'default';
                const cursor = getComputedStyle(el).cursor;
                if (cursor !== 'auto') return cursor;
                if (el.isContentEditable) return 'text';
                const tag = el.tagName;
                if (tag === 'TEXTAREA') return 'text';
                if (tag === 'INPUT' && !/^(button|submit|reset|checkbox|radio|range|file|color|image)$/i.test(el.type)) return 'text';
                // Over selectable text, auto renders as the text I-beam. Point-to-caret APIs
                // snap to the nearest text, so require the point to be inside its element.
                if (document.caretPositionFromPoint || document.caretRangeFromPoint) {
                  const caret = document.caretPositionFromPoint
                    ? document.caretPositionFromPoint(x, y)
                    : document.caretRangeFromPoint(x, y);
                  const node = caret && (caret.offsetNode || caret.startContainer);
                  if (node && node.nodeType === 3 && node.parentElement) {
                    const rect = node.parentElement.getBoundingClientRect();
                    if (x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom) return 'text';
                  }
                }
                return 'default';
              };
              const recomputeAtPointer = () => {
                if (lastX < 0) return;
                const el = document.elementFromPoint(lastX, lastY);
                if (el) send(effectiveCursor(lastX, lastY, el));
              };
              let moveRecomputeQueued = false;
              document.addEventListener('pointermove', (event) => {
                lastX = event.clientX;
                lastY = event.clientY;
                if (event.buttons !== 0) return;
                send(effectiveCursor(event.clientX, event.clientY, event.target));
                // Rune updates the canvas cursor after hit-testing the event. Re-read once on
                // the next frame; send() deduplicates an unchanged cursor on every frontend.
                if (!moveRecomputeQueued) {
                  moveRecomputeQueued = true;
                  window.requestAnimationFrame(() => {
                    moveRecomputeQueued = false;
                    recomputeAtPointer();
                  });
                }
              }, true);
              document.addEventListener('pointerdown', (event) => {
                send(effectiveCursor(event.clientX, event.clientY, event.target));
              }, true);
              document.addEventListener('pointerup', (event) => {
                const el = document.elementFromPoint(event.clientX, event.clientY);
                send(effectiveCursor(event.clientX, event.clientY, el || event.target));
              }, true);
              document.addEventListener('mouseout', (event) => {
                if (!event.relatedTarget) send('default');
              }, true);
              // Content moving under a stationary pointer also changes the cursor in a browser.
              let scrollRecomputeQueued = false;
              window.addEventListener('scroll', () => {
                if (scrollRecomputeQueued) return;
                scrollRecomputeQueued = true;
                window.requestAnimationFrame(() => {
                  scrollRecomputeQueued = false;
                  recomputeAtPointer();
                });
              }, true);
            })();
        """
        return script.trimIndent()
    }
}
