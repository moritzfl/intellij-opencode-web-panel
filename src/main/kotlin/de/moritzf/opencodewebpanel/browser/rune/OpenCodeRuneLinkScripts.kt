package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneRows.RUNE_ROW_PATH_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.LINK_INTENT_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.SOURCE_LOCATOR_JS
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
            if (ancestor.inert || ancestor.getAttribute('aria-hidden') === 'true' ||
                ancestor.getAttribute('aria-disabled') === 'true' || parentStyle?.opacity === '0' ||
                parentStyle?.display === 'none' || parentStyle?.visibility === 'hidden' ||
                parentStyle?.visibility === 'collapse') return [];
            if (!parentStyle || !/(?:auto|scroll|hidden|clip|overlay)/.test(
              [parentStyle.overflow, parentStyle.overflowX, parentStyle.overflowY].join(' '))) continue;
            if (ancestor.getBoundingClientRect) clips.push(ancestor.getBoundingClientRect());
          }
          return rects.map(rect => clips.reduce(runeClipRect, rect))
            .filter(rect => rect.width > 0 && rect.height > 0);
        };
        const runePointInTarget = (target, event) =>
          runeVisibleRects(target).some(rect => runePointInRect(rect, event));
        $RUNE_ROW_PATH_JS
        const runeFileRowSelector = '#files-tree-rows button[role="treeitem"], ' +
          '#review-tree-rows button[role="treeitem"][aria-expanded], ' +
          '#files-filter-rows button[role="option"], #switcher-scroll button[role="option"]';
        const runeFileTreeRow = (target) => {
          const button = runeTargetElement(target)?.closest?.('button');
          return button && (button.matches(runeFileRowSelector) || runeNarrowPath(button, 's')) ? button : null;
        };
        const runeFileRows = () => [...document.querySelectorAll('[data-rune-a11y] button')]
          .filter(button => button.matches(runeFileRowSelector) || runeNarrowPath(button, 's'));
        const runeFileTreePathFromRow = (row) => {
          if (!row) return '';
          if (row.closest('#switcher-scroll')) return runeRowPath(row, 'sw-file');
          if (row.closest('#files-filter-rows')) return runeRowPath(row, 'ff');
          if (row.closest('#review-tree-rows')) return runeRowPath(row, 'rt');
          return runeRowPath(row, 'ft') || runeNarrowPath(row, 's');
        };
        const runeFileTreePath = (target) => runeFileTreePathFromRow(runeFileTreeRow(target));
        const runeFileTreeRowAt = (event) => {
          const direct = runeFileTreeRow(event.target);
          if (direct) return direct;
          const matches = runeFileRows().filter(row =>
            runePointInRect(row.getBoundingClientRect(), event) && runePointInTarget(row, event));
          if (matches.length !== 1) return null;
          const row = matches[0];
          const covered = [...document.querySelectorAll('[data-rune-a11y] button')].some(other =>
            other !== row && !row.contains(other) && !other.contains(row) && runePointInTarget(other, event));
          return covered ? null : row;
        };
        const runeAnchorAt = (event) => {
          const row = runeFileTreeRowAt(event);
          if (row) return row;
          const matches = [...document.querySelectorAll('[data-rune-a11y] a[href]')]
            .filter(anchor => runePointInRect(anchor.getBoundingClientRect(), event) && runePointInTarget(anchor, event));
          if (matches.length !== 1) return null;
          const anchor = matches[0];
          return [...document.querySelectorAll('[data-rune-a11y] button')].some(other =>
            !other.contains(anchor) && runePointInRect(other.getBoundingClientRect(), event) &&
            runePointInTarget(other, event)) ? null : anchor;
        };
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
          // A directory is sent separately with explicit trailing-slash intent.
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
          const directory = raw.endsWith('/') && !/\s/.test(raw);
          if (!fileName && !hasLocator && !explicitRelative && !explicitFileScheme && !directory) return '';
          if (raw.startsWith('/') && !fileName && !hasLocator && !directory) return '';
          return value.raw;
        };
        const runePrimaryEvent = (event) =>
          (event.type === 'click' || event.isPrimary !== false) &&
          (typeof event.button !== 'number' || event.button === 0);
        const runeModifiedEvent = (event) => event.altKey || event.ctrlKey || event.metaKey;
        // Modified clicks stay with OpenCode for every target. Unmodified file-browser rows
        // are owned by the IDE; ordinary links retain their existing default integrations.
        const runeNativeModifiedEvent = (event, anchor) => runeModifiedEvent(event);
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
            directory: !!runeFileTreeRow(anchor) && anchor.hasAttribute('aria-expanded'),
          };
        };
        const runeAnchorIdentity = (candidate) => ({
          href: candidate?.href || '', raw: candidate?.raw || '', description: candidate?.description || '',
          name: candidate?.name || '', opaque: !!candidate?.opaque, external: !!candidate?.external,
          directory: !!candidate?.directory,
        });
        const runeSameAnchorIdentity = (first, second) => {
          const a = runeAnchorIdentity(first);
          const b = runeAnchorIdentity(second);
          return a.href === b.href && a.raw === b.raw && a.description === b.description &&
            a.name === b.name && a.opaque === b.opaque && a.external === b.external &&
            a.directory === b.directory;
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
        const runeFocusState = window.__opencodeIntellijRuneFocusState ||= {
          proxy: null, route: '', installed: false, observer: null,
        };
        const rememberRuneFocusProxy = () => {
          const active = document.activeElement;
          const id = active?.getAttribute?.('aria-activedescendant') || '';
          if (!id) return;
          const proxy = document.getElementById(id);
          if (proxy) {
            runeFocusState.proxy = proxy;
            runeFocusState.route = location.href;
          }
        };
        if (!runeFocusState.installed) {
          runeFocusState.installed = true;
          window.addEventListener('focusin', rememberRuneFocusProxy, true);
          // Rune can clear the attribute during native Enter before later capture listeners run.
          // Tab/keydown and mutation delivery retain the last live proxy for that event sequence.
          window.addEventListener('keydown', rememberRuneFocusProxy, true);
          runeFocusState.observer = new MutationObserver((mutations) => {
            rememberRuneFocusProxy();
            const active = document.activeElement;
            if (active?.getAttribute?.('aria-activedescendant')) return;
            // Recover a cleared active descendant only from the currently focused element.
            for (const mutation of mutations) {
              if (mutation.target !== active) continue;
              const proxy = document.getElementById(mutation.oldValue || '');
              if (proxy?.isConnected) {
                runeFocusState.proxy = proxy;
                runeFocusState.route = location.href;
              }
            }
          });
          runeFocusState.observer.observe(document.documentElement || document, {
            subtree: true, attributes: true, attributeOldValue: true,
            attributeFilter: ['aria-activedescendant'],
          });
        }
        const runeFocusedProxy = (event) => {
          const activeElement = document.activeElement;
          const id = activeElement?.getAttribute?.('aria-activedescendant') ||
            event.target?.getAttribute?.('aria-activedescendant') || '';
          if (id) {
            const proxy = document.getElementById(id);
            if (proxy) {
              runeFocusState.proxy = proxy;
              runeFocusState.route = location.href;
            }
            return proxy;
          }
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          const focusOwned = activeElement === canvas || event.target === canvas ||
            activeElement?.hasAttribute?.('aria-activedescendant') ||
            event.target?.hasAttribute?.('aria-activedescendant');
          return focusOwned && runeFocusState.route === location.href &&
            runeFocusState.proxy?.isConnected ? runeFocusState.proxy : null;
        };
        const runeFocusedFileTreeRow = (event) => {
          const proxy = runeFocusedProxy(event);
          if (!proxy) {
            // Rune 2.6.0 exposes no active descendant in the switcher. Require its legacy
            // file key, exactly one selected option and the focused text caret in the dialog.
            const input = document.activeElement;
            const dialog = document.querySelector('#switcher[role="dialog"]');
            if (!dialog || event.target !== input || !input?.matches('textarea') ||
                input.hasAttribute('aria-activedescendant')) return null;
            const caret = input.getBoundingClientRect();
            if (!caret.width || !caret.height || !runePointInTarget(dialog, {
              clientX: caret.left + caret.width / 2, clientY: caret.top + caret.height / 2,
            })) return null;
            const selected = document.querySelectorAll('#switcher-scroll button[role="option"][aria-selected="true"]');
            const row = selected[0];
            return selected.length === 1 && /\/(?:#!)?palette-row-file:/.test(row._a11yPath || '') &&
              runeFileTreePathFromRow(row) && runeVisibleRects(row).length ? row : null;
          }
          const direct = runeFileTreeRow(proxy);
          if (direct) return runeFileTreePathFromRow(direct) ? direct : null;
          const role = proxy.getAttribute?.('role');
          const proxyPath = runeFileTreePathFromRow(proxy);
          if (role !== 'option' && role !== 'treeitem' && role !== 'button' && !proxyPath) return null;
          const name = cleanRuneText(proxy.getAttribute('aria-label') || proxy.textContent);
          const description = cleanRuneText(proxy.getAttribute('aria-description'));
          let candidates = runeFileRows()
            .filter(row => {
              const path = runeFileTreePathFromRow(row);
              if (!row.isConnected || !path || (proxyPath && path !== proxyPath) ||
                  (role && (row.getAttribute('role') || 'button') !== role) || !runeVisibleRects(row).length) return false;
              if (role === 'button' && (!runeNarrowPath(row, 's') || !name || !runeSameGeometry(row, proxy))) return false;
              // Switcher commands and file results share role=option. Only the selected, aligned
              // result under the actual active descendant can take Enter away from the input.
              if (role === 'option' && (!name || row.getAttribute('aria-selected') !== 'true' ||
                  proxy.getAttribute('aria-selected') !== 'true' || !runeSameGeometry(row, proxy))) return false;
              const rowName = cleanRuneText(row.getAttribute('aria-label') || row.textContent);
              const rowDescription = cleanRuneText(row.getAttribute('aria-description'));
              if (description && description !== rowDescription && description !== rowName &&
                  description !== path) return false;
              return !name || name === rowName || name === path || path.endsWith('/' + name);
            });
          // Identity establishes the destination; geometry only disambiguates repeated rows. A
          // scrolled proxy may no longer overlap its row, but ambiguous identity still fails closed.
          const geometric = candidates.filter(row =>
            runeVisibleRects(row).some(rect => runeSameGeometry(rect, proxy)));
          if (geometric.length > 0) candidates = geometric;
          return candidates.length === 1 ? candidates[0] : null;
        };
        const runeLinkProxy = (proxy) =>
          !!proxy && (proxy.tagName === 'A' || proxy.getAttribute?.('role') === 'link');
        const runeFocusedAnchor = (event) => {
          const target = runeClosestAnchor(event.target);
          const active = runeClosestAnchor(document.activeElement);
          if (active) return !target || target === active ? active : null;
          const treeRow = runeFocusedFileTreeRow(event);
          if (treeRow) return treeRow;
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
          keyboardReady: false, heldEnter: null,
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
        const installRuneActivation = (channel, handler, ownsTarget, onDirectory = null, markdown = null) => {
          installRuneWhenReady(channel, () => {
            const state = runeActivationState();
            rememberRuneAnchors();
            if (!runeAnchorState.observer) {
              runeAnchorState.observer = new MutationObserver(queueRuneAnchorCache);
              runeAnchorState.observer.observe(document.documentElement || document, { childList: true, subtree: true });
            }
            const notePointer = (event) => {
              const gesture = state.gesture;
              if (!gesture || gesture.kind !== 'pointer' ||
                  (gesture.pointerId != null && event.pointerId !== gesture.pointerId)) return;
              // File-browser rows preserve native intent through early modifier release. Ordinary
              // links retain their established click-time ownership contract.
              if (channel === 'file' && (gesture.markdown || (gesture.anchor &&
                  (runeFileTreeRow(gesture.anchor) || runeLocalHref(gesture.anchor))))) {
                gesture.modified = gesture.modified || runeModifiedEvent(event);
              }
              if (Math.abs(event.clientX - gesture.x) > 8 || Math.abs(event.clientY - gesture.y) > 8) {
                // Unmodified IDE-owned file rows use final route/identity/rectangle checks instead
                // of this blanket rejection. Ordinary links and native modified rows keep it.
                gesture.moved = true;
              }
            };
            const modifiedFor = (anchor, event, gesture) => {
              if (channel === 'file' && (gesture.markdown || (anchor &&
                  (runeFileTreeRow(anchor) || runeLocalHref(anchor))))) {
                // Local file gestures retain native intent through early modifier release. External
                // links keep their established click-time ownership contract.
                gesture.modified = gesture.modified || runeModifiedEvent(event);
                return gesture.modified;
              }
              return runeNativeModifiedEvent(event, anchor);
            };
            const nativeHeldEnter = (event, latch = true) => {
              const held = state.heldEnter;
              if (!held) return null;
              if (latch) {
                held.modified = true;
                held.gesture.modified = true;
                for (const owner of Object.keys(held.gesture.outcomes)) {
                  held.gesture.outcomes[owner] = 'native';
                }
              }
              const dispatch = runeDispatchFor(state, event, held.gesture);
              dispatch.mode = 'native';
              dispatch.outcomes[channel] = 'native';
              return held;
            };
            // File and external handlers share one gesture/dispatch record. The first owned
            // outcome wins propagation, so a local-to-external mutation cannot fall between them.
            window.addEventListener('pointerdown', (event) => {
              state.heldEnter = null;
              let dispatch = state.events.get(event);
              let gesture = dispatch?.gesture;
              if (!gesture) {
                const anchor = runePrimaryEvent(event) ? runeAnchorAt(event) : null;
                gesture = runeNewGesture(state, event, 'pointer', anchor, true);
                gesture.cancelled = !runePrimaryEvent(event);
                state.keyboardReady = false;
              }
              dispatch = runeDispatchFor(state, event, gesture);
              if (markdown && !gesture.cancelled && !event.defaultPrevented) {
                gesture.markdown = markdown.at(event, gesture.anchor);
              }
              const targetOwned = gesture.anchor ? ownsTarget(gesture.anchor, event, gesture) : false;
              gesture.owners[channel] = targetOwned;
              const modified = modifiedFor(gesture.anchor, event, gesture);
              runeRecordOutcome(dispatch, gesture, channel,
                !targetOwned ? 'neutral' : modified ? 'native' : 'pending');
              if (targetOwned && !modified && !runeFileTreeRow(gesture.anchor) && !gesture.markdown) {
                // Isolate ordinary plugin-owned links from Rune's canvas re-layout. File-browser
                // rows are claimed at pointerup/click instead: canceling pointerdown would prevent
                // a later modified click from returning to native preview or directory expansion.
                event.preventDefault();
                event.stopPropagation();
              }
            }, true);
            window.addEventListener('pointermove', notePointer, true);
            window.addEventListener('pointerup', (event) => {
              notePointer(event);
              const gesture = state.gesture;
              if (channel === 'file' && runePrimaryEvent(event) &&
                  gesture?.kind === 'pointer' && !gesture.modified &&
                  (gesture.pointerId == null || event.pointerId == null ||
                    gesture.pointerId === event.pointerId) &&
                  ((gesture.owners[channel] && runeFileTreeRow(gesture.anchor)) ||
                    (gesture.markdown && markdown.claim(gesture, event)))) {
                // Rune can open a file or toggle a directory from pointerup before the click.
                event.stopImmediatePropagation();
                // Normally Chromium releases capture after pointerup and Rune clears the
                // unfinished press. Dragging can release it earlier (buttons still down).
                // Finish that press now, or Rune can open this file on the *next* click.
                const canvas = event.target;
                if (canvas.matches?.('canvas[data-rune-canvas]') &&
                    (event.pointerType === 'mouse' || event.pointerType === 'pen') &&
                    !canvas.hasPointerCapture(event.pointerId)) {
                  canvas.dispatchEvent(new PointerEvent('lostpointercapture', {
                    pointerId: event.pointerId, pointerType: event.pointerType, isPrimary: true,
                    clientX: event.clientX, clientY: event.clientY, button: -1,
                  }));
                }
              }
            }, true);
            window.addEventListener('pointercancel', (event) => {
              state.heldEnter = null;
              const gesture = state.gesture;
              if (gesture?.kind === 'pointer' &&
                  (gesture.pointerId == null || event.pointerId === gesture.pointerId)) {
                gesture.cancelled = true;
              }
            }, true);
            window.addEventListener('blur', () => {
              state.heldEnter = null;
              if (state.gesture?.kind === 'pointer') state.gesture.cancelled = true;
            });
            window.addEventListener('keydown', (event) => {
              if (event.key !== 'Tab' && event.key !== 'Escape') return;
              state.heldEnter = null;
              if (state.gesture?.kind === 'keyboard') state.gesture = null;
              state.keyboardReady = false;
              if (event.key === 'Escape') {
                if (state.gesture) state.gesture.cancelled = true;
                return;
              }
              // A new focus cycle establishes fresh baselines. Mutation observers never rewrite
              // the active gesture's identity snapshot.
              rememberRuneAnchors();
              for (const anchor of document.querySelectorAll('[data-rune-a11y] a[href]')) {
                runeRebaselineAnchor(anchor);
              }
              queueRuneAnchorCache();
            }, true);
            window.addEventListener('click', (event) => {
              // A cancelled held gesture owns this event's native dispatch only. Other channel
              // listeners must not reclassify the same click after the owning listener returns.
              if (state.events.get(event)?.heldCancellation) return;
              if (state.heldEnter && state.heldEnter.channel !== channel) return;
              if (state.heldEnter && (event.detail !== 0 || event.pointerType)) {
                // A physical click is a new intent: cancel the held keyboard gesture before the
                // generic fresh-click path can deliver it, and before keyup can deliver it again.
                const held = state.heldEnter;
                const modified = held.modified || runeModifiedEvent(event) ||
                  (typeof event.button === 'number' && event.button !== 0);
                nativeHeldEnter(event, modified);
                state.events.get(event).heldCancellation = true;
                state.heldEnter = null;
                if (!modified) {
                  // Plain cancellation is not modifier latching. A following keyboard click is a
                  // fresh intent and must use its own click-time ownership, especially externally.
                  state.gesture = null;
                  state.keyboardReady = true;
                }
                return;
              }
              if (event.detail === 0 && !event.pointerType && state.heldEnter) {
                if (runeModifiedEvent(event) ||
                    (typeof event.button === 'number' && event.button !== 0) ||
                    state.heldEnter.modified) {
                  nativeHeldEnter(event);
                } else {
                  // Keep the pending file gesture until keyup; do not deliver or lose it on click.
                  event.preventDefault();
                  event.stopImmediatePropagation();
                }
                return;
              }
              if (event.defaultPrevented || !runePrimaryEvent(event)) return;
              const keyboardClick = event.detail === 0 && !event.pointerType;
              let dispatch = state.events.get(event);
              let current = dispatch?.gesture;
              if (!current && !state.gesture?.clickConsumed &&
                  (!keyboardClick || state.gesture?.kind === 'keyboard')) current = state.gesture;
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
              if (markdown && keyboardClick && current.anchor) {
                current.markdown = markdown.anchor(current.anchor);
                if (current.markdown) {
                  if (modifiedFor(current.anchor, event, current)) {
                    runeRecordOutcome(dispatch, current, channel, 'native');
                  } else {
                    event.preventDefault();
                    event.stopImmediatePropagation();
                    runeRecordOutcome(dispatch, current, channel, 'handled');
                    markdown.open(current, null, current.anchor).catch(() => {});
                  }
                  return;
                }
              }
              if (markdown && current.markdown && !keyboardClick) {
                const modified = modifiedFor(current.anchor, event, current);
                if (modified || (!current.markdown.claimed && !current.markdown.passive)) {
                  runeRecordOutcome(dispatch, current, channel, modified ? 'native' : 'neutral');
                  return;
                }
                if (current.markdown.claimed) {
                  event.preventDefault();
                  event.stopImmediatePropagation();
                  runeRecordOutcome(dispatch, current, channel, 'handled');
                } else {
                  runeRecordOutcome(dispatch, current, channel, 'neutral');
                }
                if (!current.cancelled && !current.moved && current.route === location.href &&
                    (event.pointerId == null || current.pointerId == null || current.pointerId === event.pointerId) &&
                    markdown.same(current.markdown, event)) {
                  markdown.open(current, event).catch(() => {});
                }
                return;
              }
              const anchor = current.kind === 'pointer' ? runeAnchorAt(event) :
                runeClickAnchor(event, keyboardClick);
              const targetOwned = current.unresolved || (anchor ? ownsTarget(anchor, event, current) : false);
              const downOwned = current.owners[channel] === true;
              const modified = modifiedFor(anchor, event, current);
              const reject = () => {
                const owned = downOwned || targetOwned || current.unresolved;
                runeRecordOutcome(dispatch, current, channel, owned ? 'rejected' : 'neutral');
                if (!owned) return;
                event.preventDefault();
                event.stopImmediatePropagation();
              };
              const allowIntermediateMotion = !modified && runeFileTreeRow(anchor);
              const valid = !current.unresolved && !current.cancelled &&
                (allowIntermediateMotion || !current.moved) &&
                current.route === location.href && anchor === current.anchor && anchor &&
                runeSameAnchorIdentity(current.identity, runeAnchorCandidate(anchor)) &&
                (current.kind !== 'pointer' || current.pointerId == null || event.pointerId == null ||
                  current.pointerId === event.pointerId) &&
                (keyboardClick || current.rects.length === 0 ||
                  current.rects.some(rect => runePointInRect(rect, event)));
              if (!valid) {
                if (modified) {
                  // A modified gesture returns to OpenCode even if its row moved or was rebuilt.
                  runeRecordOutcome(dispatch, current, channel,
                    downOwned || targetOwned ? 'native' : 'neutral');
                  return;
                }
                reject();
                return;
              }
              if (modified) {
                // File rows latch modifier intent; ordinary links use click-time ownership.
                // No directory callback or IDE delivery precedes this decision.
                runeRecordOutcome(dispatch, current, channel, targetOwned ? 'native' : 'neutral');
                return;
              }
              if (!targetOwned) {
                runeRecordOutcome(dispatch, current, channel, 'neutral');
                return;
              }
              if (onDirectory && runeFileTreeRow(anchor) && anchor.hasAttribute('aria-expanded')) {
                // Plain directory clicks reveal in Project View. The owned click path below
                // suppresses native expansion; modified directory clicks returned above.
                onDirectory(anchor, event);
              }
              runeRecordOutcome(dispatch, current, channel, 'pending');
              event.preventDefault();
              handler(anchor, event);
              const handled = event.defaultPrevented;
              runeRecordOutcome(dispatch, current, channel, handled ? 'handled' : 'neutral');
              if (handled) event.stopImmediatePropagation();
            }, true);
            window.addEventListener('keydown', (event) => {
              if (event.key === 'Enter' && event.repeat && state.heldEnter &&
                  state.heldEnter.channel === channel) {
                if (runeModifiedEvent(event) || state.heldEnter.modified) nativeHeldEnter(event);
                if (!state.heldEnter.modified) {
                  event.preventDefault();
                  event.stopImmediatePropagation();
                }
                return;
              }
              if (event.defaultPrevented || event.isComposing || event.key !== 'Enter' || event.repeat || !runePrimaryEvent(event)) return;
              if (state.heldEnter && state.heldEnter.channel !== channel) return;
              state.heldEnter = null;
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
              if (markdown && current.anchor) current.markdown = markdown.anchor(current.anchor);
              const targetOwned = current.unresolved ||
                (current.anchor ? ownsTarget(current.anchor, event, current) : false);
              current.owners[channel] = targetOwned;
              const modified = modifiedFor(current.anchor, event, current);
              if (current.unresolved) {
                runeRecordOutcome(dispatch, current, channel, 'rejected');
                event.preventDefault();
                event.stopImmediatePropagation();
                return;
              }
              if (modified) {
                runeRecordOutcome(dispatch, current, channel, targetOwned ? 'native' : 'neutral');
                return;
              }
              if (!targetOwned) {
                runeRecordOutcome(dispatch, current, channel, 'neutral');
                return;
              }
              state.heldEnter = {
                channel, anchor: current.anchor, gesture: current, modified: false,
                intent: window.__opencodeIntellijLinkIntent?.generation,
              };
              runeRecordOutcome(dispatch, current, channel, 'pending');
              // Hold delivery until keyup so a modified repeat can cancel it cleanly.
              event.preventDefault();
              event.stopImmediatePropagation();
            }, true);
            window.addEventListener('keyup', (event) => {
              if (event.key !== 'Enter') return;
              const held = state.heldEnter;
              if (held && held.channel !== channel) return;
              if (held && runeModifiedEvent(event)) nativeHeldEnter(event);
              state.heldEnter = null;
              if (held && !held.modified) {
                const current = held.gesture;
                const dispatch = runeDispatchFor(state, event, current);
                runeRecordOutcome(dispatch, current, channel, 'pending');
                if (held.intent !== window.__opencodeIntellijLinkIntent?.generation ||
                    current.route !== location.href || state.gesture !== current ||
                    runeFocusedAnchor(event) !== held.anchor ||
                    !runeSameAnchorIdentity(current.identity, runeAnchorCandidate(held.anchor)) ||
                    (runeFileTreeRow(held.anchor) && !held.anchor.isConnected) ||
                    (current.markdown && !markdown.same(current.markdown, null))) {
                  runeRecordOutcome(dispatch, current, channel, 'rejected');
                  event.preventDefault();
                  event.stopImmediatePropagation();
                } else if (current.markdown) {
                  event.preventDefault();
                  event.stopImmediatePropagation();
                  runeRecordOutcome(dispatch, current, channel, 'handled');
                  markdown.open(current, null, held.anchor).catch(() => {});
                } else if (onDirectory && runeFileTreeRow(held.anchor) &&
                    held.anchor.hasAttribute('aria-expanded')) {
                  onDirectory(held.anchor, event);
                  event.preventDefault();
                  runeRecordOutcome(dispatch, current, channel, 'handled');
                  event.stopImmediatePropagation();
                } else {
                  handler(held.anchor, event);
                  const handled = event.defaultPrevented;
                  runeRecordOutcome(dispatch, current, channel, handled ? 'handled' : 'neutral');
                  if (handled) event.stopImmediatePropagation();
                }
              }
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
              $$LINK_INTENT_JS
              $$KIT
              $$SOURCE_LOCATOR_JS
              const openRuneFile = (rawHref, partID = '', literal = false, markdown = false) => {
                const directory = new URLSearchParams(location.search).get('directory') || '';
                const payload = JSON.stringify({ href: rawHref, basePath: directory, partID, literal, markdown });
                try {
                  $${openFileCallback};
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to forward Rune file link to IntelliJ', error);
                  }
                }
              };
              $${OpenCodeRuneMarkdown.script}
              installRuneActivation('file', (anchor, event) => {
                if (!anchor || runeNativeModifiedEvent(event, anchor)) return;
                const rawHref = runeLocalHref(anchor);
                if (!rawHref) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                const row = runeFileTreeRow(anchor);
                openRuneFile(rawHref, '', !!row, !row);
              }, (anchor, event, gesture = null) => {
                const treeRow = runeFileTreeRow(anchor);
                if (treeRow) {
                  // Addressability is independent of modifiers. The shared gesture decision below
                  // chooses IDE delivery for plain clicks and native behavior for modified ones.
                  return !!runeFileTreePath(treeRow);
                }
                return !!gesture?.markdown || !!runeLocalHref(anchor);
              }, (anchor, event) => {
                const path = runeFileTreePath(anchor);
                if (path) openRuneFile(path + '/', '', true);
              }, { at: markdownAt, anchor: markdownAnchor, claim: claimMarkdown, same: sameMarkdown, open: openMarkdown });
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
              $$SOURCE_LOCATOR_JS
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
                const state = runeActivationState();
                state.inlineCandidate = text => !!referenceCandidate(text, true, true) ||
                  /^(?:Makefile|Dockerfile|LICENSE|README)$/.test(text) ||
                  /^(?:[\w.-]+\/)+(?:[A-Z][\w.-]*)?$/.test(text);
                state.textReferences = (text, spans) => {
                  // Plain stack references share a block with flattened code runs. Measure all
                  // offsets in that same layout so a nearby proportional token cannot steal a hit.
                  const occupied = spans.map(span =>
                    [span.start, span.start + span.value.length + (span.suffix?.length || 0)]);
                  for (const match of text.matchAll(/\S+/g)) {
                    const start = match.index;
                    const value = match[0];
                    if (occupied.some(([a, b]) => start < b && start + value.length > a)) continue;
                    const reference = referenceCandidate(value);
                    if (reference) spans.push({ start, value, reference });
                  }
                  spans.sort((a, b) => a.start - b.start);
                };
                state.inlineCode = (ref) => {
                  try {
                    $${openCodeCallback};
                  } catch (error) {
                    window.console?.warn('Failed to forward Rune code reference to IntelliJ', error);
                  }
                };
                window.addEventListener('click', (event) => {
                  if (event.defaultPrevented || !runePrimaryEvent(event)) return;
                  const gesture = state.events.get(event)?.gesture;
                  if (runeModifiedEvent(event) || runeControlAt(event) || window.getSelection()?.isCollapsed === false ||
                      (gesture?.kind === 'pointer' && (gesture.modified || gesture.cancelled ||
                        gesture.moved || gesture.route !== location.href || gesture.markdown))) return;
                  const ref = referenceAt(event);
                  if (!ref) return;
                  event.preventDefault();
                  event.stopImmediatePropagation();
                  state.inlineCode(ref);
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
              $$LINK_INTENT_JS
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
