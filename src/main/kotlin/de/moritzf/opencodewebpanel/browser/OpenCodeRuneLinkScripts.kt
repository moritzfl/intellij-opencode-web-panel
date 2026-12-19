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
        const runeFileTreeRow = (target) => {
          const element = target?.nodeType === 1 ? target : target?.parentElement;
          return element?.closest?.('#files-tree-rows button[role="treeitem"]') || null;
        };
        const runeFileTreePath = (target) => {
          const row = runeFileTreeRow(target);
          const match = /(?:^|\/)(#!)?ft:([\s\S]+)$/.exec(row?._a11yPath || '');
          if (!match) return '';
          // Root ft: segments are verbatim. Only the nested #!ft: form is canonically encoded;
          // decode it once here, then keep the literal payload away from href parsing on the JVM.
          try {
            return match[1] === '#!' ? decodeURIComponent(match[2]) : match[2];
          } catch (_) {
            return '';
          }
        };
        const runeFileTreeRowAt = (event) => {
          const direct = runeFileTreeRow(event.target);
          if (direct) return direct;
          const matches = Array.from(document.querySelectorAll('#files-tree-rows button[role="treeitem"]'))
            .filter(row => runePointInTarget(row, event));
          return matches.length === 1 ? matches[0] : null;
        };
        const runeAnchorAt = (event) => runeFileTreeRowAt(event) ||
          Array.from(document.querySelectorAll('[data-rune-a11y] a[href]'))
            .find(anchor => runePointInTarget(anchor, event)) || null;
        const runeClosestAnchor = (target) => {
          const treeRow = runeFileTreeRow(target);
          if (treeRow) return treeRow;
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
          const treePath = runeFileTreePath(anchor);
          if (treePath) {
            return { href: treePath, described: treePath, external: false, raw: treePath, opaque: false };
          }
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
          const treeRow = runeFileTreeRow(anchor);
          // File-browser rows are positive file provenance, including extensionless files.
          // Directories keep their native expansion and use the separate reveal callback.
          if (treeRow) return treeRow.hasAttribute('aria-expanded') ? '' : runeFileTreePath(treeRow);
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
        const runeModifiedEvent = (event) => event.altKey || event.ctrlKey || event.metaKey;
        // Modified Markdown links stay native for diff navigation. File-browser rows instead
        // use the modifier to request IDE navigation; plain rows keep Rune's native behavior.
        const runeNativeModifiedEvent = (event, anchor) =>
          runeModifiedEvent(event) && !runeFileTreeRow(anchor);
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
            href: target.href, description: target.described, raw: target.raw,
            opaque: target.opaque, external: target.external,
          };
        };
        const runeAnchorIdentity = (candidate) => ({
          href: candidate?.href || '', raw: candidate?.raw || '', description: candidate?.description || '',
          name: candidate?.name || '', opaque: !!candidate?.opaque, external: !!candidate?.external,
        });
        const runeSameAnchorIdentity = (first, second) => {
          const a = runeAnchorIdentity(first);
          const b = runeAnchorIdentity(second);
          return a.href === b.href && a.raw === b.raw && a.description === b.description &&
            a.name === b.name && a.opaque === b.opaque && a.external === b.external;
        };
        const runeAnchorState = window.__opencodeIntellijRuneAnchorState ||= {
          expectations: new WeakMap(), cache: [], cacheQueued: false,
        };
        const runeAnchorExpectations = runeAnchorState.expectations;
        const runeAnchorCache = runeAnchorState.cache;
        const runeRememberAnchor = (candidate) => {
          if (!candidate?.anchor) return candidate;
          if (!runeAnchorExpectations.has(candidate.anchor)) {
            runeAnchorExpectations.set(candidate.anchor, runeAnchorIdentity(candidate));
          }
          return candidate;
        };
        // A new pointer/TAB intent establishes a new baseline. Mutations during that gesture do
        // not re-baseline it, so a reused node cannot inherit an older destination unnoticed.
        const runeRebaselineAnchor = (anchor) => {
          if (!anchor) return null;
          const candidate = runeAnchorCandidate(anchor);
          runeAnchorExpectations.set(anchor, runeAnchorIdentity(candidate));
          // Expectations and proxy-cache entries are one baseline. Update both synchronously so
          // an immediate pointer -> Enter sequence cannot resolve the previous destination.
          const entry = { ...candidate, at: Date.now(), route: location.href };
          const index = runeAnchorCache.findIndex(item =>
            item.anchor === anchor && item.route === location.href);
          if (index >= 0) runeAnchorCache.splice(index, 1, entry);
          else runeAnchorCache.push(entry);
          if (runeAnchorCache.length > 256) {
            runeAnchorCache.splice(0, runeAnchorCache.length - 256);
          }
          return candidate;
        };
        const runeAnchorFresh = (anchor) => {
          if (!anchor) return false;
          const expected = runeAnchorExpectations.get(anchor);
          if (!expected) return anchor.isConnected === true;
          return runeSameAnchorIdentity(expected, runeAnchorCandidate(anchor));
        };
        const runeFreshAnchorCandidate = (candidate) =>
          candidate?.anchor && runeAnchorFresh(candidate.anchor) ? runeAnchorCandidate(candidate.anchor) : null;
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
          runeAnchorCache.splice(0, runeAnchorCache.length, ...retained.slice(-256));
        };
        const queueRuneAnchorCache = () => {
          if (runeAnchorState.cacheQueued) return;
          runeAnchorState.cacheQueued = true;
          window.setTimeout(() => {
            runeAnchorState.cacheQueued = false;
            rememberRuneAnchors();
          }, 0);
        };
        const runeFocusedProxy = (event) => {
          const activeElement = document.activeElement;
          const id = activeElement?.getAttribute?.('aria-activedescendant') ||
            event.target?.getAttribute?.('aria-activedescendant');
          return id ? document.getElementById(id) : null;
        };
        const runeLinkProxy = (proxy) =>
          !!proxy && (proxy.tagName === 'A' || proxy.getAttribute?.('role') === 'link');
        const runeFocusedAnchor = (event) => {
          const target = runeClosestAnchor(event.target);
          const active = runeClosestAnchor(document.activeElement);
          if (active) return !target || target === active ? active : null;
          const activeElement = document.activeElement;
          const proxy = runeFocusedProxy(event);
          if (proxy && runeLinkProxy(proxy)) {
            const current = runeFocusCandidates(
              [...document.querySelectorAll('[data-rune-a11y] a[href]')]
                .map(anchor => runeRememberAnchor(runeAnchorCandidate(anchor))), proxy);
            const cached = runeFocusCandidates(runeAnchorCache.filter(candidate =>
              candidate.route === location.href && Date.now() - candidate.at < 1000 &&
              runeAnchorFresh(candidate.anchor)), proxy);
            if (current.length === 1 && runeAnchorFresh(current[0].anchor)) {
              // A rebuilt node is valid only while its raw destination is unchanged. Never let a
              // replacement with a new href inherit the focused proxy's old identity.
              if (cached.some(candidate => !runeSameAnchorIdentity(candidate, current[0]))) return null;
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
        const runeActivationState = () => window.__opencodeIntellijRuneActivationState ||= {
          generation: 0, dispatchID: 0, gesture: null, dispatch: null, events: new WeakMap(),
          keyboardReady: false,
        };
        const runeDispatchFor = (state, event, gesture) => {
          const existing = state.events.get(event);
          if (existing) return existing;
          const dispatch = {
            id: ++state.dispatchID, event, gesture, outcomes: {}, mode: 'neutral',
          };
          state.events.set(event, dispatch);
          state.dispatch = dispatch;
          // Keep ownership through bubble listeners and the default action. Microtasks can run
          // between capture listeners; a generation-checked task cannot erase a newer dispatch.
          window.setTimeout(() => {
            if (state.dispatch === dispatch) state.dispatch = null;
          }, 0);
          return dispatch;
        };
        const runeRecordOutcome = (dispatch, gesture, channel, outcome) => {
          dispatch.outcomes[channel] = outcome;
          if (gesture) gesture.outcomes[channel] = outcome;
          const outcomes = Object.values(dispatch.outcomes);
          dispatch.mode = outcomes.some(value =>
            value === 'pending' || value === 'handled' || value === 'rejected') ? 'block' :
            outcomes.some(value => value === 'native') ? 'native' : 'neutral';
        };
        const runeGestureOutcome = (gesture) => {
          const outcomes = Object.values(gesture?.outcomes || {});
          return outcomes.some(value =>
            value === 'pending' || value === 'handled' || value === 'rejected') ? 'block' :
            outcomes.some(value => value === 'native') ? 'native' : 'neutral';
        };
        const runeNewGesture = (state, event, kind, anchor, rebaseline) => {
          const candidate = anchor ? (rebaseline ? runeRebaselineAnchor(anchor) :
            runeRememberAnchor(runeAnchorCandidate(anchor))) : null;
          const gesture = {
            id: ++state.generation, kind, route: location.href, pointerId: event.pointerId,
            modified: runeModifiedEvent(event),
            x: event.clientX, y: event.clientY, anchor, identity: runeAnchorIdentity(candidate),
            rects: anchor ? runeVisibleRects(anchor) : [], owners: {}, outcomes: {},
            moved: false, cancelled: false, clickConsumed: false, unresolved: false,
          };
          state.gesture = gesture;
          return gesture;
        };
        const runePrepareIndependentKeyboard = (state, force = false) => {
          if (!force && !state.keyboardReady) return;
          // Enter/keyup completed the previous gesture, or a fresh click starts a new intent.
          // Only now may a same-node change become the next independent baseline; active Enter
          // resulting clicks keep their existing snapshot.
          const anchors = [...document.querySelectorAll('[data-rune-a11y] a[href]')];
          if (anchors.length) {
            const now = Date.now();
            const candidates = anchors.map(anchor => ({
              ...runeRebaselineAnchor(anchor), at: now, route: location.href,
            }));
            runeAnchorCache.splice(0, runeAnchorCache.length, ...candidates);
          }
          state.keyboardReady = false;
        };
        const runeClickAnchor = (event, keyboardClick) => {
          if (!keyboardClick) return runeAnchorAt(event);
          // A real click target is positive evidence. A stale active-descendant proxy is only a
          // fallback for canvas-originated keyboard clicks, never an override for a direct target.
          return runeClosestAnchor(event.target) || runeAnchorAt(event) || runeFocusedAnchor(event);
        };
        const installRuneActivation = (channel, handler, ownsTarget, onDirectory = null) => {
          installRuneWhenReady(channel, () => {
            const state = runeActivationState();
            rememberRuneAnchors();
            const anchorCacheObserver = new MutationObserver(queueRuneAnchorCache);
            anchorCacheObserver.observe(document.documentElement || document, { childList: true, subtree: true });
            const notePointer = (event) => {
              const gesture = state.gesture;
              if (!gesture || gesture.kind !== 'pointer' ||
                  (gesture.pointerId != null && event.pointerId !== gesture.pointerId)) return;
              if (Math.abs(event.clientX - gesture.x) > 8 || Math.abs(event.clientY - gesture.y) > 8) {
                // Modified file rows use final route/identity/rectangle checks instead of this
                // blanket rejection. Ordinary links retain the original drag protection.
                gesture.moved = true;
              }
            };
            // File and external handlers share one gesture/dispatch record. The first owned
            // outcome wins propagation, so a local-to-external mutation cannot fall between them.
            window.addEventListener('pointerdown', (event) => {
              let dispatch = state.events.get(event);
              let gesture = dispatch?.gesture;
              if (!gesture) {
                const anchor = runePrimaryEvent(event) ? runeAnchorAt(event) : null;
                gesture = runeNewGesture(state, event, 'pointer', anchor, true);
                gesture.cancelled = !runePrimaryEvent(event);
                state.keyboardReady = false;
              }
              dispatch = runeDispatchFor(state, event, gesture);
              const targetOwned = gesture.anchor ? ownsTarget(gesture.anchor, event, gesture) : false;
              gesture.owners[channel] = targetOwned;
              const modified = runeNativeModifiedEvent(event, gesture.anchor);
              runeRecordOutcome(dispatch, gesture, channel,
                !targetOwned ? 'neutral' : modified ? 'native' : 'pending');
              if (targetOwned && !modified) {
                // Isolate only plugin-owned, unmodified presses from Rune's canvas re-layout.
                event.preventDefault();
                event.stopPropagation();
              }
            }, true);
            window.addEventListener('pointermove', notePointer, true);
            window.addEventListener('pointerup', (event) => {
              notePointer(event);
              const gesture = state.gesture;
              if (channel === 'file' && runePrimaryEvent(event) &&
                  gesture?.kind === 'pointer' && gesture.modified &&
                  (gesture.pointerId == null || event.pointerId == null ||
                    gesture.pointerId === event.pointerId) &&
                  gesture.owners[channel] && runeFileTreeRow(gesture.anchor) &&
                  !gesture.anchor.hasAttribute('aria-expanded')) {
                // Rune can open a file from pointerup before the click reaches this handler.
                // Suppress only that native duplicate; the validated click still delivers the IDE request.
                event.stopImmediatePropagation();
              }
            }, true);
            window.addEventListener('pointercancel', (event) => {
              const gesture = state.gesture;
              if (gesture?.kind === 'pointer' &&
                  (gesture.pointerId == null || event.pointerId === gesture.pointerId)) {
                gesture.cancelled = true;
              }
            }, true);
            window.addEventListener('keydown', (event) => {
              if (event.key !== 'Tab') return;
              if (state.gesture?.kind === 'keyboard') state.gesture = null;
              state.keyboardReady = false;
              // A new focus cycle establishes fresh baselines. Mutation observers never rewrite
              // the active gesture's identity snapshot.
              rememberRuneAnchors();
              for (const anchor of document.querySelectorAll('[data-rune-a11y] a[href]')) {
                runeRebaselineAnchor(anchor);
              }
              queueRuneAnchorCache();
            }, true);
            window.addEventListener('click', (event) => {
              if (event.defaultPrevented || !runePrimaryEvent(event)) return;
              const keyboardClick = event.detail === 0 && !event.pointerType;
              let dispatch = state.events.get(event);
              let current = dispatch?.gesture;
              if (!current && !state.gesture?.clickConsumed) current = state.gesture;
              if (!current) {
                // A fresh click is a new intent even when keyboardReady is false. Prepare the
                // shared baseline before proxy/geometry resolution, never after it.
                runePrepareIndependentKeyboard(state, true);
                const proxy = keyboardClick ? runeFocusedProxy(event) : null;
                const anchor = runeClickAnchor(event, keyboardClick);
                current = runeNewGesture(state, event, keyboardClick ? 'keyboard' : 'pointer', anchor, true);
                current.unresolved = keyboardClick && runeLinkProxy(proxy) && !anchor;
              }
              dispatch = runeDispatchFor(state, event, current);
              if (!dispatch.clickRole) {
                const priorOutcomes = Object.keys(current.outcomes).length > 0;
                // Compute the role once before any channel marks the gesture consumed. Every
                // channel must interpret the same native click as resulting or fresh.
                dispatch.clickRole = current.kind === 'keyboard' && keyboardClick &&
                  priorOutcomes && !current.clickConsumed ? 'resulting' : 'fresh';
              }
              const resultingKeyboardClick = dispatch.clickRole === 'resulting';
              current.clickConsumed = true;
              if (resultingKeyboardClick) {
                // Enter ownership survives through its native click. Handled/rejected keydowns
                // consume that click; native keydowns keep native behavior without a second IDE open.
                const outcome = runeGestureOutcome(current);
                const anchor = runeClickAnchor(event, true);
                const valid = anchor === current.anchor && current.route === location.href && anchor &&
                  runeSameAnchorIdentity(current.identity, runeAnchorCandidate(anchor));
                for (const [owner, value] of Object.entries(current.outcomes)) {
                  runeRecordOutcome(dispatch, current, owner, value);
                }
                if (!valid) {
                  // Only the original keydown can own its resulting click. A mutated target or a
                  // failed hit-test must not turn a neutral Enter into a plugin-owned gesture.
                  // Originally owned native gestures still reject stale destinations.
                  const originallyOwned = Object.values(current.owners).some(Boolean);
                  const owned = outcome === 'block' || originallyOwned;
                  if (owned) {
                    for (const owner of Object.keys(current.owners)) {
                      if (current.owners[owner]) runeRecordOutcome(dispatch, current, owner, 'rejected');
                    }
                    runeRecordOutcome(dispatch, current, channel, 'rejected');
                    event.preventDefault();
                    event.stopImmediatePropagation();
                  } else {
                    runeRecordOutcome(dispatch, current, channel,
                      outcome === 'native' ? 'native' : 'neutral');
                  }
                  return;
                }
                if (outcome === 'block') {
                  event.preventDefault();
                  event.stopImmediatePropagation();
                }
                return;
              }
              const anchor = current.kind === 'pointer' ? runeAnchorAt(event) :
                runeClickAnchor(event, keyboardClick);
              const targetOwned = current.unresolved || (anchor ? ownsTarget(anchor, event, current) : false);
              const downOwned = current.owners[channel] === true;
              const modified = runeNativeModifiedEvent(event, anchor);
              const reject = () => {
                const owned = downOwned || targetOwned || current.unresolved;
                runeRecordOutcome(dispatch, current, channel, owned ? 'rejected' : 'neutral');
                if (!owned) return;
                event.preventDefault();
                event.stopImmediatePropagation();
              };
              const allowIntermediateMotion = current.modified && runeFileTreeRow(anchor);
              const valid = !current.unresolved && !current.cancelled &&
                (allowIntermediateMotion || !current.moved) &&
                current.route === location.href && anchor === current.anchor && anchor &&
                runeSameAnchorIdentity(current.identity, runeAnchorCandidate(anchor)) &&
                (current.kind !== 'pointer' || current.pointerId == null || event.pointerId == null ||
                  current.pointerId === event.pointerId) &&
                (keyboardClick || current.rects.length === 0 ||
                  current.rects.some(rect => runePointInRect(rect, event)));
              if (valid && onDirectory && runeFileTreeRow(anchor) &&
                  anchor.hasAttribute('aria-expanded') && current.modified) {
                // Directory reveal shares the original identity/rect/route checks, but deliberately
                // leaves the event untouched so Rune's native expansion still runs.
                onDirectory(anchor, event);
              }
              if (!valid) { reject(); return; }
              if (modified) {
                // Ordinary links decide modifier state at click time. File-browser ownership uses
                // the pointer-down intent captured in current.modified, so releasing Alt/Meta before
                // the click cannot silently turn an IDE request back into a native Rune action.
                runeRecordOutcome(dispatch, current, channel, targetOwned ? 'native' : 'neutral');
                return;
              }
              if (!targetOwned) {
                runeRecordOutcome(dispatch, current, channel, 'neutral');
                return;
              }
              runeRecordOutcome(dispatch, current, channel, 'pending');
              event.preventDefault();
              handler(anchor, event);
              const handled = event.defaultPrevented;
              runeRecordOutcome(dispatch, current, channel, handled ? 'handled' : 'neutral');
              if (handled) event.stopImmediatePropagation();
            }, true);
            window.addEventListener('keydown', (event) => {
              if (event.defaultPrevented || event.key !== 'Enter' || event.repeat || !runePrimaryEvent(event)) return;
              let dispatch = state.events.get(event);
              let current = dispatch?.gesture;
              if (!current) {
                runePrepareIndependentKeyboard(state);
                const proxy = runeFocusedProxy(event);
                const anchor = runeFocusedAnchor(event);
                // Remember neutral Enter as well. Its resulting click must not be reclassified as
                // a fresh owned gesture after the mirror or destination changes.
                current = runeNewGesture(state, event, 'keyboard', anchor, false);
                current.unresolved = !anchor && runeLinkProxy(proxy);
              }
              dispatch = runeDispatchFor(state, event, current);
              const targetOwned = current.unresolved ||
                (current.anchor ? ownsTarget(current.anchor, event, current) : false);
              current.owners[channel] = targetOwned;
              if (current.unresolved) {
                runeRecordOutcome(dispatch, current, channel, 'rejected');
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
              }
              if (runeNativeModifiedEvent(event, current.anchor)) {
                runeRecordOutcome(dispatch, current, channel, targetOwned ? 'native' : 'neutral');
                return;
              }
              if (!targetOwned) {
                runeRecordOutcome(dispatch, current, channel, 'neutral');
                return;
              }
              runeRecordOutcome(dispatch, current, channel, 'pending');
              event.preventDefault();
              handler(current.anchor, event);
              const handled = event.defaultPrevented;
              runeRecordOutcome(dispatch, current, channel, handled ? 'handled' : 'neutral');
              if (handled) event.stopImmediatePropagation();
            }, true);
            window.addEventListener('keyup', (event) => {
              if (event.key !== 'Enter') return;
              const gesture = state.gesture;
              if (gesture?.kind !== 'keyboard') return;
              window.setTimeout(() => {
                if (state.gesture !== gesture) return;
                // The next independent Enter establishes a fresh baseline. Until then, the
                // completed gesture's identity remains unchanged for its resulting native click.
                state.gesture = null;
                state.keyboardReady = true;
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
              const openRuneFile = (rawHref, partID = '', literalPath = false) => {
                const directory = new URLSearchParams(location.search).get('directory') || '';
                const payload = literalPath
                  ? JSON.stringify({ href: rawHref, basePath: directory, partID: partID, literal: true })
                  : null;
                try {
                  $${openFileCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune file link to IntelliJ', error);
                  }
                }
              };
              installRuneActivation('file', (anchor, event) => {
                if (!anchor || runeNativeModifiedEvent(event, anchor)) return;
                const rawHref = runeLocalHref(anchor);
                if (!rawHref) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                openRuneFile(rawHref, '', runeFileTreeRow(anchor) != null);
              }, (anchor, event, gesture = null) => {
                if (!runeLocalHref(anchor)) return false;
                return !runeFileTreeRow(anchor) ||
                  (gesture ? gesture.modified : runeModifiedEvent(event));
              }, (anchor, event) => {
                const path = runeFileTreePath(anchor);
                if (path) openRuneFile(path + '/', '', true);
              });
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
              const externalTarget = (anchor) => {
                if (!anchor) return false;
                const target = runeAnchorHref(anchor);
                return !target.opaque && target.external && /^https?:\/\//i.test(target.raw);
              };
              installRuneWhenReady('external-open-window', () => {
                const state = runeActivationState();
                const nativeWindowOpen = window.open;
                window.open = function(url, target, features) {
                  const raw = typeof url === 'string' ? url : String(url == null ? '' : url);
                  try {
                    const destination = new URL(raw, location.href);
                    if ((destination.protocol === 'http:' || destination.protocol === 'https:') &&
                        destination.origin !== location.origin) {
                      const mode = state.dispatch?.mode || 'neutral';
                      if (mode === 'native') {
                        return nativeWindowOpen ? nativeWindowOpen.apply(window, arguments) : null;
                      }
                      if (mode === 'block') return null;
                      // Neutral/no dispatch is an independent scripted open. Ownership ends after
                      // bubble/default action; untagged later async work is not retroactively owned.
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
              });
              installRuneActivation('external', (anchor, event) => {
                if (!anchor || runeModifiedEvent(event) || !externalTarget(anchor)) return;
                const href = runeAnchorHref(anchor).raw;
                event.preventDefault();
                event.stopImmediatePropagation();
                try {
                  $${openExternalCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune external link to IntelliJ', error);
                  }
                }
              }, (anchor) => externalTarget(anchor));
            })();
            """
                .trimIndent()
        return script
    }
}
