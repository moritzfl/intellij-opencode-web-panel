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
        const runeTargetElement = (target) => {
          const node = target?.startContainer || target;
          return node?.nodeType === 1 ? node : node?.parentElement || null;
        };
        const runeStyle = (element) => {
          try {
            if (window.getComputedStyle) return window.getComputedStyle(element);
            if (globalThis.getComputedStyle) return globalThis.getComputedStyle(element);
          } catch (_) {}
          return null;
        };
        const runeClipRect = (rect, clip) => {
          const left = Math.max(rect.left, clip.left);
          const top = Math.max(rect.top, clip.top);
          const right = Math.min(rect.right, clip.right);
          const bottom = Math.min(rect.bottom, clip.bottom);
          return { left, top, right, bottom, width: right - left, height: bottom - top };
        };
        // Range and inline-element bounding boxes cover gaps and clipped-out text. Use each
        // visible client rect and intersect it with every clipping ancestor instead.
        const runeVisibleRects = (target) => {
          const element = runeTargetElement(target);
          if (!element) return [];
          const style = runeStyle(element);
          if (style && (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse')) {
            return [];
          }
          let rects;
          try {
            rects = target.getClientRects ? Array.from(target.getClientRects()) :
              (target.getBoundingClientRect ? [target.getBoundingClientRect()] : []);
          } catch (_) {
            return [];
          }
          const clips = [];
          for (let ancestor = element; ancestor; ancestor = ancestor.parentElement) {
            const parentStyle = runeStyle(ancestor);
            if (parentStyle?.display === 'none') return [];
            if (!parentStyle || !/(?:auto|scroll|hidden|clip|overlay)/.test(
              [parentStyle.overflow, parentStyle.overflowX, parentStyle.overflowY].join(' '))) continue;
            if (ancestor.getBoundingClientRect) clips.push(ancestor.getBoundingClientRect());
          }
          return rects.map(rect => clips.reduce(runeClipRect, rect))
            .filter(rect => rect.width > 0 && rect.height > 0);
        };
        const runePointInTarget = (target, event) =>
          runeVisibleRects(target).some(rect => runePointInRect(rect, event));
        const runeAnchorAt = (event) => Array.from(document.querySelectorAll('[data-rune-a11y] a[href]'))
          .find(anchor => runePointInTarget(anchor, event)) || null;
        const runeClosestAnchor = (target) => {
          const element = target?.nodeType === 1 ? target : target?.parentElement;
          const anchor = element?.closest?.('a[href]');
          return anchor && anchor.closest('[data-rune-a11y]') ? anchor : null;
        };
        const runeControlSelector = 'button, a, input, textarea, select, [role="treeitem"], ' +
          '[role="button"], [role="link"], [role="textbox"], [contenteditable]:not([contenteditable="false"])';
        const runeControlAt = (event) => {
          const root = document.querySelector('[data-rune-a11y]');
          if (!root) return null;
          const target = event.target;
          const element = target?.nodeType === 1 ? target : target?.parentElement;
          const closest = element?.closest?.(runeControlSelector);
          if (closest && root.contains(closest)) return closest;
          // The mirror is click-through, so the event target is commonly the canvas.
          return Array.from(root.querySelectorAll(runeControlSelector))
            .find(control => runePointInTarget(control, event)) || null;
        };
        const runeAnchorHref = (anchor) => {
          const href = cleanRuneText(anchor.getAttribute('href'));
          const described = cleanRuneText(anchor.getAttribute('aria-description'));
          // Rune uses href="#" for both normalized Markdown links and opaque action IDs. Real
          // destinations always win; descriptions are only a fallback for local file grammar.
          const opaque = !href || href === '#' || /^(?:about:blank|javascript:\s*void\(0\)\s*;?)$/i.test(href);
          const raw = opaque ? (described || href) : href;
          let external = false;
          if (!opaque) {
            try {
              const url = new URL(raw, location.href);
              external = (url.protocol === 'http:' || url.protocol === 'https:') && url.origin !== location.origin;
            } catch (_) {}
          }
          return { href, described, external, raw, opaque };
        };
        const runeLocalHref = (anchor) => {
          const value = runeAnchorHref(anchor);
          const raw = value.raw.trim();
          if (value.external || !raw || raw === '#') return '';
          if (/^https?:/i.test(raw) || /^\/\//.test(raw)) return '';
          const windowsPath = /^(?:[A-Za-z]:[\\/]|\\\\)/.test(raw);
          const scheme = /^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$/.exec(raw);
          // A drive or a numeric suffix on a recognizable file path is path syntax, not a
          // scheme. Do not let javascript:123 or Step:2 through the locator exception.
          const locatorScheme = scheme && /^\d+(?::\d+)?(?:[-\u2013\u2014]L?\d+)?$/.test(scheme[2]) &&
            (/[\\/]/.test(scheme[1]) || /\.[A-Za-z0-9]{1,8}$/.test(scheme[1]));
          if (scheme && !windowsPath && !/^(?:file|sandbox):/i.test(raw) && !locatorScheme) return '';
          // Do not decode before splitting: %23 and %3F are filename data, not URL delimiters.
          const path = raw.split(/[?#]/, 1)[0];
          if (!path || path === '/' || /^\/(?:server|new-session|settings|chat)(?:\/|$)/.test(path)) return '';
          const withoutLocator = path.replace(/(?::\d+(?::\d+)?(?:[-\u2013\u2014]L?\d+)?)$/i, '');
          const last = withoutLocator.split(/[\\/]/).filter(Boolean).pop() || '';
          const hasLocator = withoutLocator !== path || /#L?\d/i.test(raw);
          const explicitRelative = /^\.{1,2}[\\/]/.test(raw);
          const explicitFileScheme = /^(?:file|sandbox):/i.test(raw);
          const fileName = /\.[A-Za-z0-9]{1,8}$/.test(last);
          // Opaque action help such as Retry, and/or, 24/7 or /chat/123 is not a file.
          // Explicit ./, ../, file: and sandbox: paths retain their positive file provenance,
          // including extensionless files. A bare src/Makefile remains prose.
          if (!fileName && !hasLocator && !explicitRelative && !explicitFileScheme) return '';
          if (raw.startsWith('/') && !fileName && !hasLocator) return '';
          return value.raw;
        };
        const runePrimaryEvent = (event) =>
          (event.type === 'click' || event.isPrimary !== false) &&
          (typeof event.button !== 'number' || event.button === 0);
        const runeRectOf = (value) => value?.getBoundingClientRect ? value.getBoundingClientRect() : value;
        const runeSameGeometry = (first, second) => {
          const a = runeRectOf(first);
          const b = runeRectOf(second);
          if (!a || !b || a.width <= 0 || a.height <= 0 || b.width <= 0 || b.height <= 0) return false;
          const overlapX = Math.min(a.right, b.right) - Math.max(a.left, b.left);
          const overlapY = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
          // Focus proxies include line-height/padding around the text rect. Match their centers
          // and overlap, not exact bounds; adjacent links remain distinguishable by their x center.
          return overlapX > 0 && overlapY > 0 &&
            Math.abs((a.left + a.width / 2) - (b.left + b.width / 2)) <= 8 &&
            Math.abs((a.top + a.height / 2) - (b.top + b.height / 2)) <= 8;
        };
        const runeAnchorCandidate = (anchor) => {
          const target = runeAnchorHref(anchor);
          return {
            anchor, rect: runeRectOf(anchor), name: cleanRuneText(anchor.getAttribute('aria-label') || anchor.textContent),
            description: target.described, raw: target.raw, opaque: target.opaque, external: target.external,
          };
        };
        const runeAnchorExpectations = new WeakMap();
        const runeRememberAnchor = (candidate) => {
          if (!candidate?.anchor || runeAnchorExpectations.has(candidate.anchor)) return candidate;
          runeAnchorExpectations.set(candidate.anchor, {
            raw: candidate.raw, description: candidate.description, name: candidate.name,
            opaque: candidate.opaque, external: candidate.external,
          });
          return candidate;
        };
        const runeAnchorFresh = (anchor) => {
          const expected = runeAnchorExpectations.get(anchor);
          if (!expected) return true;
          const current = runeAnchorCandidate(anchor);
          return current.raw === expected.raw && current.description === expected.description &&
            current.name === expected.name && current.opaque === expected.opaque &&
            current.external === expected.external;
        };
        const runeFocusCandidates = (candidates, proxy) => {
          const name = cleanRuneText(proxy.getAttribute('aria-label') || proxy.textContent);
          const description = cleanRuneText(proxy.getAttribute('aria-description'));
          // Description is destination evidence, not just a tie-breaker. A single geometric
          // match must not resurrect an older destination after the focused row changes.
          const matches = candidates.filter(candidate =>
            !description || candidate.description === description || candidate.raw === description);
          const named = name ? matches.filter(candidate => candidate.name === name) : [];
          const identity = named.length > 0 ? named : matches;
          // Geometry may choose between nodes for one destination, never between different
          // destinations hidden behind a shared or translated accessibility description.
          if (new Set(identity.map(candidate => candidate.raw)).size > 1) return identity;
          // Rune can scroll a focus proxy away from its anchor. Prefer real name/destination
          // identity, then use geometry only to disambiguate repeated identities.
          const geometric = identity.filter(candidate => runeSameGeometry(candidate.rect, proxy));
          return geometric.length > 0 ? geometric : identity;
        };
        // Rune can clear and rebuild the mirror between Tab and Enter. Retain only a one-second,
        // route-scoped mapping of real anchors; never use the proxy's help text as a destination.
        let runeAnchorCache = [];
        let runeAnchorCacheQueued = false;
        const rememberRuneAnchors = () => {
          const anchors = [...document.querySelectorAll('[data-rune-a11y] a[href]')];
          if (!anchors.length) return;
          const now = Date.now();
          const retained = runeAnchorCache.filter(candidate =>
            candidate.route === location.href && now - candidate.at < 1000);
          for (const anchor of anchors) {
            const candidate = {
              ...runeRememberAnchor(runeAnchorCandidate(anchor)), at: now, route: location.href,
            };
            const previous = retained.findIndex(item => item.anchor === candidate.anchor);
            if (previous >= 0) retained.splice(previous, 1);
            retained.push(candidate);
          }
          // Keep detached identities briefly so a replaced node cannot erase the old destination.
          runeAnchorCache = retained.slice(-256);
        };
        const queueRuneAnchorCache = () => {
          if (runeAnchorCacheQueued) return;
          runeAnchorCacheQueued = true;
          window.setTimeout(() => {
            runeAnchorCacheQueued = false;
            rememberRuneAnchors();
          }, 0);
        };
        const runeFocusedProxy = (event) => {
          const activeElement = document.activeElement;
          const id = activeElement?.getAttribute?.('aria-activedescendant') ||
            event.target?.getAttribute?.('aria-activedescendant');
          return id ? document.getElementById(id) : null;
        };
        const runeFocusedAnchor = (event) => {
          const target = runeClosestAnchor(event.target);
          const active = runeClosestAnchor(document.activeElement);
          if (active) return !target || target === active ? active : null;
          const activeElement = document.activeElement;
          const proxy = runeFocusedProxy(event);
          if (proxy) {
            const current = runeFocusCandidates(
              [...document.querySelectorAll('[data-rune-a11y] a[href]')]
                .map(anchor => runeRememberAnchor(runeAnchorCandidate(anchor))), proxy);
            const cached = runeFocusCandidates(runeAnchorCache.filter(candidate =>
              candidate.route === location.href && Date.now() - candidate.at < 1000 &&
              runeAnchorFresh(candidate.anchor)), proxy);
            if (current.length === 1 && runeAnchorFresh(current[0].anchor)) {
              // A rebuilt node is valid only while its raw destination is unchanged. Never let a
              // replacement with a new href inherit the focused proxy's old identity.
              if (cached.some(candidate => candidate.raw !== current[0].raw)) return null;
              return current[0].anchor;
            }
            if (current.length > 0 || document.querySelector('[data-rune-a11y] a[href]')) return null;
            return cached.length === 1 ? cached[0].anchor : null;
          }
          // Native browsers always have an activeElement; the fallback helps synthetic events.
          return document.activeElement == null ? target : null;
        };
        const installRuneWhenReady = (channel, install) => {
          const tryInstall = () => {
            const flags = window.__opencodeIntellijRuneLinkHandlers ||= {};
            if (flags[channel]) return true;
            // Never install a second handler on the Solid DOM.
            if (document.querySelector('[data-component="session-composer-dock"], [data-slot="titlebar-v2"]')) return true;
            if (!document.querySelector('canvas[data-rune-canvas]')) return false;
            install();
            flags[channel] = true;
            return true;
          };
          if (tryInstall()) return;
          const observer = new MutationObserver(() => {
            if (tryInstall()) observer.disconnect();
          });
          observer.observe(document.documentElement || document, { childList: true, subtree: true });
        };
        const installRuneActivation = (channel, handler, ownsPointer, onRejected) => {
          installRuneWhenReady(channel, () => {
            rememberRuneAnchors();
            const anchorCacheObserver = new MutationObserver(queueRuneAnchorCache);
            anchorCacheObserver.observe(document.documentElement || document, { childList: true, subtree: true });
            let gesture = null;
            let keyboardAnchor = null;
            let keyboardTimer = 0;
            const clearKeyboard = () => {
              if (keyboardTimer) window.clearTimeout(keyboardTimer);
              keyboardTimer = 0;
              keyboardAnchor = null;
            };
            const notePointer = (event) => {
              if (!gesture || (gesture.id != null && event.pointerId !== gesture.id)) return;
              if (Math.abs(event.clientX - gesture.x) > 8 || Math.abs(event.clientY - gesture.y) > 8) {
                gesture.moved = true;
              }
            };
            // Record intent only. Navigation waits for click after drag/pan recognition.
            window.addEventListener('pointerdown', (event) => {
              clearKeyboard();
              if (!runePrimaryEvent(event)) {
                gesture = { id: event.pointerId, anchor: null, moved: false, cancelled: true, owned: false };
                return;
              }
              const anchor = runeAnchorAt(event);
              const owned = anchor ? ownsPointer(anchor, event) : false;
              gesture = {
                id: event.pointerId, x: event.clientX, y: event.clientY,
                anchor, rects: anchor ? runeVisibleRects(anchor) : [], moved: false, cancelled: false,
                route: location.href, href: anchor ? runeAnchorHref(anchor).raw : '', owned,
              };
              if (owned) {
                // Rune may re-layout its mirror while handling pointerdown. Keep that canvas
                // handler from moving the owned link before the click-time guards run.
                event.preventDefault();
                event.stopPropagation();
              }
            }, true);
            window.addEventListener('pointermove', notePointer, true);
            window.addEventListener('pointerup', notePointer, true);
            window.addEventListener('pointercancel', (event) => {
              if (gesture && (gesture.id == null || event.pointerId === gesture.id)) gesture.cancelled = true;
            }, true);
            window.addEventListener('keydown', (event) => {
              if (event.key !== 'Tab') return;
              // Keep the short-lived real-anchor cache fresh while Rune moves the active
              // descendant. The post-event refresh also covers a mirror rebuilt by Tab.
              rememberRuneAnchors();
              queueRuneAnchorCache();
            }, true);
            window.addEventListener('click', (event) => {
              const current = gesture;
              gesture = null;
              if (event.defaultPrevented || !runePrimaryEvent(event)) return;
              const owned = current?.owned === true;
              if (owned) event.preventDefault();
              const reject = () => {
                if (owned) {
                  onRejected?.(current, event);
                  event.stopImmediatePropagation();
                }
              };
              const keyboardClick = !current && event.detail === 0 && !event.pointerType;
              let anchor;
              if (current && !keyboardClick) {
                if (current.cancelled || current.moved || current.route !== location.href) {
                  reject();
                  return;
                }
                if (current.id != null && event.pointerId != null && current.id !== event.pointerId) {
                  reject();
                  return;
                }
                // Re-hit-test at click time. A replaced mirror node, changed destination, or route
                // change cancels the gesture instead of resolving old intent in a new context.
                anchor = runeAnchorAt(event);
                if (anchor !== current.anchor) { reject(); return; }
                if (anchor && runeAnchorHref(anchor).raw !== current.href) { reject(); return; }
                if (anchor && current.rects.length > 0 &&
                    !current.rects.some(rect => runePointInRect(rect, event))) { reject(); return; }
              } else {
                anchor = keyboardClick
                  ? (runeFocusedAnchor(event) || runeClosestAnchor(event.target) || runeAnchorAt(event))
                  : runeAnchorAt(event);
              }
              // Enter is handled on keydown. Consume its native click if the browser emits one.
              if (keyboardAnchor && !current && anchor === keyboardAnchor) {
                clearKeyboard();
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
              }
              if (anchor && !runeAnchorFresh(anchor)) {
                onRejected?.(current, event);
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
              }
              handler(anchor, event);
              if (owned) event.stopImmediatePropagation();
            }, true);
            window.addEventListener('keydown', (event) => {
              if (event.defaultPrevented || event.key !== 'Enter' || event.repeat || !runePrimaryEvent(event)) return;
              const anchor = runeFocusedAnchor(event);
              if (!anchor) return;
              const owned = ownsPointer(anchor, event);
              if (owned) event.preventDefault();
              gesture = null;
              clearKeyboard();
              if (!runeAnchorFresh(anchor)) {
                onRejected?.(null, event);
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
              }
              handler(anchor, event);
              if (owned) event.stopImmediatePropagation();
              if (!event.defaultPrevented) return;
              keyboardAnchor = anchor;
              keyboardTimer = window.setTimeout(() => {
                if (keyboardAnchor === anchor) keyboardAnchor = null;
                keyboardTimer = 0;
              }, 0);
            }, true);
          });
        };
        """
            .trimIndent()

    fun buildFileLinkHandlerScript(openFileCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              $$KIT
              installRuneActivation('file', (anchor, event) => {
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
              }, (anchor, event) => !event.altKey && !event.ctrlKey && !event.metaKey &&
                !!runeLocalHref(anchor));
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
              const locator = /(?:[:#]L?\d+(?::\d+)?(?:[-\u2013\u2014]L?\d+)?|\(L?\d+(?:[ \t]*,[ \t]*L?\d+)?\))/i.source;
              const locatorAtEnd = new RegExp(locator + '$', 'i');
              const locatorAtStart = new RegExp('^[ \\t]*(' + locator + ')', 'i');
              const sourceExtension = /\.(?:kt|kts|java|ts|tsx|js|jsx|mjs|cjs|py|rb|go|rs|c|h|cc|cpp|hpp|cs|swift|m|mm|scala|groovy|gradle|xml|json|yml|yaml|md|txt|toml|properties|sql|sh|bash|zsh|xsd|xsl|xslt|wsdl|html|css|scss|vue|svelte|proto)$/i;
              const qualified = /^(?:[a-zA-Z_][a-zA-Z0-9_]*\.)+[A-Z][a-zA-Z0-9_]*(?:[.#][a-z_][a-zA-Z0-9_]*)?(?:\(.*\))?$/;
              const cleanReference = (value) => value.trim().replace(/^[\u0060\u00B4'"]+/, '')
                .replace(/[\u0060\u00B4'",;!?]+$/, '').replace(/\.$/, '');
              const referenceCandidate = (value, allowSpaces = false, inline = false) => {
                const cleaned = cleanReference(value);
                if (!cleaned || cleaned.length > 512 || /[\r\n]/.test(cleaned)) return '';
                if (!allowSpaces && /\s/.test(cleaned)) return '';
                if (/^[a-z][a-z0-9+.-]*:\/\//i.test(cleaned)) return '';
                const match = locatorAtEnd.exec(cleaned);
                const path = match ? cleaned.slice(0, match.index) : cleaned;
                if (!path || (allowSpaces && /\s[\\/]|[\\/]\s/.test(path))) return '';
                const located = !!match;
                const separated = /[\\/]/.test(path);
                const explicitPath = /^(?:[\\/]|[A-Za-z]:[\\/]|\\\\|\.{1,2}[\\/])/.test(path);
                const fileEvidence = sourceExtension.test(path) || explicitPath;
                const strongPath = separated && fileEvidence;
                // A locator is not enough by itself: Step:2 and and/or:2 are prose, not paths.
                // Bare filenames and slash-only prose (and/or, 24/7, src/Makefile) are not
                // references. Inline code is positive provenance and may name a bare file.
                const accepted = (located && fileEvidence) || strongPath || qualified.test(path) ||
                  (inline && sourceExtension.test(path));
                return accepted ? cleaned : '';
              };
              const pythonReference = (path, line) => {
                const cleaned = cleanReference(path);
                if (!cleaned || cleaned.length > 512 || /[\r\n]/.test(cleaned) ||
                    /^[a-z][a-z0-9+.-]*:\/\//i.test(cleaned) || !/[\\/]/.test(cleaned)) return '';
                const candidate = cleaned + ':' + line;
                return referenceCandidate(candidate) ? candidate : '';
              };
              const inlineSelector = 'code, [data-inline-code-kind]';
              const inlineContainer = (node) => {
                const inline = node.parentElement?.closest?.(inlineSelector);
                return inline && !inline.closest('pre') ? inline : null;
              };
              const adjacentLocator = (inline) => {
                let node = inline.nextSibling;
                while (node && node.nodeType === 3 && !/\S/.test(node.nodeValue || '')) node = node.nextSibling;
                if (!node || node.nodeType !== 3) return null;
                const match = locatorAtStart.exec(node.nodeValue || '');
                if (!match) return null;
                return {
                  node, value: match[1], start: match[0].length - match[1].length, length: match[1].length,
                };
              };
              const inlineReference = (inline) => {
                if (inline.closest('pre, a')) return '';
                const kind = inline.getAttribute('data-inline-code-kind');
                if (kind === 'url') return '';
                const text = cleanRuneText(inline.textContent);
                let value = referenceCandidate(text, true, true);
                // An explicit path marker is positive provenance, including extensionless paths.
                if (!value && kind === 'path') {
                  const cleaned = cleanReference(text);
                  if (cleaned && cleaned.length <= 512 && !/[\r\n]/.test(cleaned) &&
                      !/^[a-z][a-z0-9+.-]*:\/\//i.test(cleaned) && !/\s[\\/]|[\\/]\s/.test(cleaned)) {
                    value = cleaned;
                  }
                }
                if (!value || locatorAtEnd.test(value)) return value;
                const adjacent = adjacentLocator(inline);
                return adjacent ? value + adjacent.value : value;
              };
              const referenceAt = (event) => {
                const root = document.querySelector('[data-rune-a11y]');
                if (!root) return '';
                const handledInline = new Set();
                const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
                while (walker.nextNode()) {
                  const node = walker.currentNode;
                  if (node.parentElement?.closest?.(runeControlSelector)) continue;
                  const text = node.nodeValue || '';
                  const parent = node.parentElement;
                  const toolOutput = parent?.closest?.('[data-slot="bash-pre"], [data-component="tool-output"], [data-rune-tool-output]');
                  // Fenced code is not a navigation surface. Tool output keeps only strict
                  // stack-style references below, never arbitrary prose or qualified names.
                  if (parent?.closest?.('pre') && !toolOutput) continue;
                  const inline = inlineContainer(node);
                  if (inline) {
                    if (handledInline.has(inline)) continue;
                    handledInline.add(inline);
                    const value = inlineReference(inline);
                    if (!value || (toolOutput && !locatorAtEnd.test(value))) continue;
                    const range = document.createRange();
                    range.selectNodeContents(inline);
                    if (runePointInTarget(range, event)) return value;
                    const adjacent = adjacentLocator(inline);
                    if (adjacent && !locatorAtEnd.test(cleanRuneText(inline.textContent))) {
                      const locatorRange = document.createRange();
                      locatorRange.setStart(adjacent.node, adjacent.start);
                      locatorRange.setEnd(adjacent.node, adjacent.start + adjacent.length);
                      if (runePointInTarget(locatorRange, event)) return value;
                    }
                    continue;
                  }
                  const occupied = [];
                  const python = /\bFile\s+(["'])(.*?)\1,\s+line\s+(\d+)/gi;
                  let match;
                  while ((match = python.exec(text))) {
                    const start = match.index;
                    const end = start + match[0].length;
                    occupied.push({ start, end });
                    // Never let generic token fallback reinterpret prose as a path. Only a
                    // validated stack/tool-output match may navigate from this span.
                    if (!toolOutput) continue;
                    const ref = pythonReference(match[2], match[3]);
                    if (!ref) continue;
                    const range = document.createRange();
                    range.setStart(node, start);
                    range.setEnd(node, end);
                    if (runePointInTarget(range, event)) return ref;
                  }
                  const backticks = /`([^`\r\n]+)`/g;
                  while ((match = backticks.exec(text))) {
                    const start = match.index;
                    const after = start + match[0].length;
                    const adjacent = locatorAtStart.exec(text.slice(after));
                    const end = after + (adjacent ? adjacent[0].length : 0);
                    occupied.push({ start, end });
                    const value = referenceCandidate(match[1], true, true);
                    if (!value) continue;
                    const ref = value + (adjacent && !locatorAtEnd.test(value) ? adjacent[1] : '');
                    if (toolOutput && !locatorAtEnd.test(ref)) continue;
                    const range = document.createRange();
                    range.setStart(node, start);
                    range.setEnd(node, end);
                    if (runePointInTarget(range, event)) return ref;
                  }
                  const tokens = [...text.matchAll(/\S+/g)];
                  for (const token of tokens) {
                    const start = token.index;
                    const end = start + token[0].length;
                    if (occupied.some(range => start < range.end && end > range.start)) continue;
                    const value = referenceCandidate(token[0]);
                    if (!value || (toolOutput && !locatorAtEnd.test(value))) continue;
                    const range = document.createRange();
                    range.setStart(node, start);
                    range.setEnd(node, end);
                    if (runePointInTarget(range, event)) return value;
                  }
                }
                return '';
              };
              installRuneWhenReady('code', () => {
                window.addEventListener('click', (event) => {
                  if (event.defaultPrevented || !runePrimaryEvent(event)) return;
                  // Semantic controls keep native disclosure/edit behavior. Modified file
                  // clicks remain available to the pointerdown diff adapter.
                  if (event.altKey || event.ctrlKey || event.metaKey || runeControlAt(event)) return;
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
                }, true);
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
              const openState = {
                mode: 'neutral', event: null, pointerCandidate: null, keyboardProxy: null,
                generation: 0, blockedGeneration: 0, blockedAt: 0,
              };
              const externalTarget = (anchor) => {
                if (!anchor) return false;
                const target = runeAnchorHref(anchor);
                return !target.opaque && target.external && /^https?:\/\//i.test(target.raw);
              };
              const externalIdentity = (identity) => !!identity && !identity.opaque && identity.external &&
                /^https?:\/\//i.test(identity.raw);
              const externalCandidate = (candidate) => {
                const expected = candidate?.anchor
                  ? runeAnchorExpectations.get(candidate.anchor) : null;
                return externalIdentity(expected) || externalIdentity(candidate);
              };
              const modifiedOpenEvent = (event) => event.altKey || event.ctrlKey || event.metaKey;
              const clearOpenEvent = (event, clearProxy) => queueMicrotask(() => {
                if (openState.event !== event) return;
                openState.mode = 'neutral';
                openState.event = null;
                if (clearProxy) {
                  openState.pointerCandidate = null;
                  openState.keyboardProxy = null;
                }
              });
              const prepareOpenEvent = (event, clearProxy) => {
                openState.event = event;
                clearOpenEvent(event, clearProxy);
              };
              const noteExternalGesture = (event) => {
                if (modifiedOpenEvent(event)) return;
                const generation = ++openState.generation;
                openState.blockedGeneration = generation;
                openState.blockedAt = Date.now();
                openState.mode = 'block';
                // Cover opens queued during this event and the next few tasks. The generation
                // check prevents an older cleanup from erasing a newer gesture's guard.
                queueMicrotask(() => setTimeout(() => {
                  if (openState.blockedGeneration === generation) openState.blockedGeneration = 0;
                }, 250));
              };
              installRuneWhenReady('external-open-window', () => {
                const nativeWindowOpen = window.open;
                window.open = function(url, target, features) {
                  const raw = typeof url === 'string' ? url : String(url == null ? '' : url);
                  try {
                    const destination = new URL(raw, location.href);
                    if ((destination.protocol === 'http:' || destination.protocol === 'https:') &&
                        destination.origin !== location.origin) {
                      if (openState.mode === 'native') {
                        return nativeWindowOpen ? nativeWindowOpen.apply(window, arguments) : null;
                      }
                      const cooling = openState.blockedGeneration &&
                        Date.now() - openState.blockedAt < 250;
                      if ((openState.mode === 'block' && openState.event) || cooling) return null;
                      if (openState.blockedGeneration) openState.blockedGeneration = 0;
                      if (openState.mode === 'block') openState.mode = 'neutral';
                      const href = destination.href;
                      try {
                        $${openExternalCallback};
                      } catch (error) {
                        if (window.console && window.console.warn) {
                          window.console.warn('Failed to forward scripted Rune external link to IntelliJ', error);
                        }
                      }
                      return null;
                    }
                  } catch (_) {}
                  return nativeWindowOpen ? nativeWindowOpen.apply(window, arguments) : null;
                };
                window.addEventListener('click', event => prepareOpenEvent(event, true), true);
                window.addEventListener('keydown', event => {
                  if (event.key === 'Enter') prepareOpenEvent(event, false);
                }, true);
                window.addEventListener('keyup', event => {
                  if (event.key === 'Enter') prepareOpenEvent(event, true);
                }, true);
              });
              installRuneActivation('external', (anchor, event) => {
                if (!anchor || event.altKey || event.ctrlKey || event.metaKey) return;
                const target = runeAnchorHref(anchor);
                const href = target.raw;
                if (target.opaque || !target.external || !/^https?:\/\//i.test(href)) return;
                noteExternalGesture(event);
                event.preventDefault();
                event.stopImmediatePropagation();
                try {
                  $${openExternalCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune external link to IntelliJ', error);
                  }
                }
              }, (anchor, event) => {
                const target = runeAnchorHref(anchor);
                return !event.altKey && !event.ctrlKey && !event.metaKey &&
                  !target.opaque && target.external && /^https?:\/\//i.test(target.raw);
              }, (current, event) => noteExternalGesture(event));
              installRuneWhenReady('external-open-guard', () => {
                const beginOpenEvent = (event, candidate, proxy) => {
                  openState.event = event;
                  clearOpenEvent(event, false);
                  let external = externalCandidate(candidate);
                  if (!external && proxy) {
                    const candidates = [...document.querySelectorAll('[data-rune-a11y] a[href]')]
                      .map(runeAnchorCandidate)
                      .concat(runeAnchorCache.filter(item =>
                        item.route === location.href && Date.now() - item.at < 1000));
                    external = runeFocusCandidates(candidates, proxy).some(externalCandidate);
                  }
                  if (!external) {
                    openState.mode = 'neutral';
                    return;
                  }
                  if (!modifiedOpenEvent(event)) noteExternalGesture(event);
                  openState.mode = modifiedOpenEvent(event) ? 'native' : 'block';
                  if (!modifiedOpenEvent(event) && event.type !== 'pointerdown') {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                  }
                };
                window.addEventListener('pointerdown', event => {
                  const anchor = runeAnchorAt(event);
                  openState.keyboardProxy = null;
                  openState.pointerCandidate = externalTarget(anchor)
                    ? runeRememberAnchor(runeAnchorCandidate(anchor)) : null;
                  beginOpenEvent(event, openState.pointerCandidate, null);
                }, true);
                window.addEventListener('click', event => {
                  const current = openState.pointerCandidate ? null : runeAnchorAt(event);
                  const candidate = openState.pointerCandidate ||
                    (current ? runeAnchorCandidate(current) : null);
                  const keyboardClick = event.detail === 0 && !event.pointerType;
                  const proxy = keyboardClick ? (openState.keyboardProxy || runeFocusedProxy(event)) : null;
                  beginOpenEvent(event, candidate, proxy);
                }, true);
                window.addEventListener('keydown', event => {
                  if (event.key !== 'Enter' || event.repeat) return;
                  const proxy = runeFocusedProxy(event);
                  openState.keyboardProxy = proxy;
                  beginOpenEvent(event, null, proxy);
                }, true);
                window.addEventListener('pointercancel', () => {
                  openState.mode = 'neutral';
                  openState.event = null;
                  openState.pointerCandidate = null;
                  openState.keyboardProxy = null;
                }, true);
              });
            })();
            """
                .trimIndent()
        return script
    }
}
