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
                // Each surface has its own persisted dismissal state. Give only this document
                // indefinitely snoozed views without writing history or matching translated labels.
                // The complete History shape also avoids Rune's firstSeen normalization write.
                const views = new Map([
                  ['opencode.global.dat:tips.queue', JSON.stringify({
                    current: '', shownAt: Number.MAX_SAFE_INTEGER, dismissed: [], dismissedAt: 0,
                    firstSeen: Number.MAX_SAFE_INTEGER,
                  })],
                  ['opencode.global.dat:new-session.provider-tip', JSON.stringify({
                    dismissedAt: Number.MAX_SAFE_INTEGER,
                  })],
                ]);
                const descriptors = {};
                const coerce = value => {
                  if (typeof value === 'symbol') throw new TypeError('Cannot convert a Symbol value to a string');
                  return String(value);
                };
                for (const method of ['getItem', 'setItem', 'removeItem']) {
                  const descriptor = Object.getOwnPropertyDescriptor(prototype, method);
                  if (!descriptor || !descriptor.configurable || typeof descriptor.value !== 'function') return;
                  const previous = descriptor.value;
                  descriptors[method] = Object.assign({}, descriptor, {
                    value: function(name) {
                      if (this !== storage) return previous.apply(this, arguments);
                      // Let native Web Storage reject missing required arguments before any view lookup.
                      if (method === 'setItem' ? arguments.length < 2 : arguments.length === 0) {
                        return previous.apply(this, arguments);
                      }
                      // Validate and coerce exactly once, including values for suppressed writes.
                      const key = coerce(name);
                      if (method === 'setItem') {
                        const value = coerce(arguments[1]);
                        if (views.has(key)) return undefined;
                        return previous.call(this, key, value);
                      }
                      if (views.has(key)) return method === 'getItem' ? views.get(key) : undefined;
                      return previous.call(this, key);
                    },
                  });
                }
                const nativeGetItem = Object.getOwnPropertyDescriptor(prototype, 'getItem').value;
                const nativeSetItem = Object.getOwnPropertyDescriptor(prototype, 'setItem').value;
                const keyDescriptor = Object.getOwnPropertyDescriptor(prototype, 'key');
                const lengthDescriptor = Object.getOwnPropertyDescriptor(prototype, 'length');
                if (!keyDescriptor || !keyDescriptor.configurable || typeof keyDescriptor.value !== 'function' ||
                    !lengthDescriptor || !lengthDescriptor.configurable || typeof lengthDescriptor.get !== 'function') return;
                const previousKey = keyDescriptor.value;
                const previousLength = lengthDescriptor.get;
                // Rune hydrates its state cache by enumerating storage at boot. Expose only the
                // missing synthetic keys after the real keys; never insert them into real storage.
                const missingKeys = () => [...views.keys()].filter(key => nativeGetItem.call(storage, key) === null);
                descriptors.key = Object.assign({}, keyDescriptor, {
                  value: function(index) {
                    if (this !== storage || arguments.length === 0) return previousKey.apply(this, arguments);
                    const normalized = index >>> 0;
                    const rawLength = previousLength.call(this);
                    if (normalized < rawLength) return previousKey.call(this, normalized);
                    return missingKeys()[normalized - rawLength] ?? null;
                  },
                });
                descriptors.length = Object.assign({}, lengthDescriptor, {
                  get: function() {
                    if (this !== storage) return previousLength.apply(this, arguments);
                    return previousLength.call(this) + missingKeys().length;
                  },
                });
                const clearDescriptor = Object.getOwnPropertyDescriptor(prototype, 'clear');
                if (!clearDescriptor || !clearDescriptor.configurable || typeof clearDescriptor.value !== 'function') return;
                const previousClear = clearDescriptor.value;
                descriptors.clear = Object.assign({}, clearDescriptor, {
                  value: function() {
                    if (this !== storage || window.__opencodeIntellijClearWebState === true) {
                      return previousClear.apply(this, arguments);
                    }
                    // clear() has no key argument. Preserve every real promotional value across it;
                    // an explicit Reset Web State still bypasses this safeguard and clears everything.
                    const saved = new Map();
                    for (const key of views.keys()) saved.set(key, nativeGetItem.call(this, key));
                    const result = previousClear.apply(this, arguments);
                    for (const [key, value] of saved) {
                      if (value !== null) nativeSetItem.call(this, key, value);
                    }
                    return result;
                  },
                });
                // Block write-back of the synthetic views too. Reloading with the safeguard off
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
