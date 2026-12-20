package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneRows.RUNE_ROW_PATH_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.LINK_INTENT_JS
import org.intellij.lang.annotations.Language

/** Match one plain Rune gesture to one live Review or timeline row. */
internal object OpenCodeRuneNavigationScripts {
    fun buildDiffNavigationScript(openDiffCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              if (window.__opencodeIntellijRuneDiffNavInstalled) return;
              $$LINK_INTENT_JS
              $${OpenCodeRuneMirror.route}
              $$RUNE_ROW_PATH_JS
              $${OpenCodeRuneMirror.ready}
              $${OpenCodeRuneMirror.geometry}
              $${OpenCodeRuneMirror.focus}
              $${OpenCodeRuneMirror.release}
              // Restored Rune routes can omit the directory or retain a previous draft's.
              // Like Rune, use the session's Location for storage and Location-scoped reads.
              const readSessionDirectory = async (session, signal) => {
                const response = await fetch('/api/session/' + encodeURIComponent(session), {
                  signal, redirect: 'error', headers: { accept: 'application/json' },
                });
                if (!response.ok) return '';
                const { data } = await response.json();
                const path = data?.location?.directory;
                return data?.id === session && absoluteDirectory(path) ? path : '';
              };
              const contains = runePointInTarget;
              const rows = () => [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')];
              $${OpenCodeRuneReview.script}
              $${OpenCodeRuneTimeline.script}
              const hitTest = point => {
                const hit = reviewHit(point) || timelineTargetAt(point);
                return hit && !runeCovered(hit.node, point) ? hit : null;
              };
              const timelineTargetAt = point => {
                for (const button of rows()) {
                  if (contains(button, point)) return timelineTarget(button);
                }
                return null;
              };
              const sameHit = (first, second) => !!first && !!second &&
                first.node === second.node && first.key === second.key && first.kind === second.kind &&
                first.path === second.path && first.scope === second.scope &&
                (first.mode === second.mode || first.mode === null) &&
                first.label === second.label && first.expanded === second.expanded;
              const center = node => {
                const rect = node.getBoundingClientRect();
                return { clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2 };
              };
              const proxyButton = proxy => {
                if (!proxy?.isConnected) return null;
                const direct = proxy.closest('[data-rune-a11y] button');
                if (direct) return direct;
                const role = proxy.getAttribute('role');
                if (!['button', 'treeitem', 'option'].includes(role)) return null;
                const rect = proxy.getBoundingClientRect();
                if (!rect.width || !rect.height) return null;
                const name = cleanRuneText(proxy.getAttribute('aria-label') || proxy.textContent);
                const description = cleanRuneText(proxy.getAttribute('aria-description'));
                if (!name && !description) return null;
                const candidates = [...document.querySelectorAll(
                  '[data-rune-a11y] button[aria-expanded], #review-tree-rows button[role="treeitem"], #review-filter-rows button[role="option"]'
                )].filter(button => {
                  if ((button.getAttribute('role') || 'button') !== role || !runeVisibleRects(button).length) return false;
                  if (role === 'option' && (proxy.getAttribute('aria-selected') !== 'true' ||
                      button.getAttribute('aria-selected') !== 'true')) return false;
                  const path = runeRowPath(button, 'rt') || runeRowPath(button, 'rf') ||
                    runeNarrowPath(button, 'h') || timelineTarget(button)?.path || '';
                  const label = cleanRuneText(button.getAttribute('aria-label') || button.textContent);
                  if (description && description !== cleanRuneText(button.getAttribute('aria-description')) &&
                      description !== label && description !== path) return false;
                  return !name || name === label || name === path || path.endsWith('/' + name);
                });
                const aligned = candidates.filter(button => contains(button, center(proxy)));
                if (aligned.length || role === 'option') return aligned.length === 1 ? aligned[0] : null;
                return candidates.length === 1 ? candidates[0] : null;
              };
              const keyboardHit = event => {
                const target = runeTargetElement(event.target);
                // A direct activation must never inherit an unrelated canvas focus proxy.
                const button = target?.matches('canvas[data-rune-canvas], [aria-activedescendant]')
                  ? proxyButton(runeFocusedProxy(event)) : target?.closest('[data-rune-a11y] button');
                if (!button?.isConnected || button.closest('#files-tree-rows, a[href], code, input, textarea, select')) return null;
                const hit = hitTest(center(button));
                return hit?.node === button ? hit : null;
              };
              const install = () => {
                if (window.__opencodeIntellijRuneDiffNavInstalled) return true;
                if (!document.querySelector('canvas[data-rune-canvas]')) return false;
                window.__opencodeIntellijRuneDiffNavInstalled = true;
                installReviewScope();
                let pointer = null, held = null, duplicate = null;
                const reset = () => { pointer = held = duplicate = null; };
                const modified = event => event.altKey || event.ctrlKey || event.metaKey ||
                  (event.type !== 'click' && event.isPrimary === false) ||
                  (event.type !== 'pointermove' && typeof event.button === 'number' && event.button !== 0);
                const claim = event => { event.preventDefault(); event.stopImmediatePropagation(); };
                const deliver = (hit, route, point = center(hit.node)) => {
                  const intent = linkIntent.generation;
                  const current = () => intent === linkIntent.generation && route === location.href;
                  const finish = diffTarget => {
                    if (!current()) return;
                    try {
                      $${openDiffCallback};
                    } catch (error) {
                      window.console?.warn('Failed to forward Rune diff target to IntelliJ', error);
                    }
                  };
                  if (hit.kind === 'review') {
                    const { scope } = hit;
                    const open = mode => {
                      if (!mode || !scope.directory) return;
                      // Rune's Last turn requests the session diff without `from`.
                      finish({ messageID: '', filePath: hit.path, partID: '', frontend: 'rune-review',
                        reviewLocation: { sessionID: scope.session, directory: scope.directory },
                        vcsMode: mode === 'turn' ? '' : mode });
                    };
                    // Keep the normal keyup and click path synchronous. On first use hold
                    // only this action until the session's persisted scope is known.
                    // A previous lookup can also finish while this key or pointer is held.
                    if (scope.directory) open(hit.mode ?? reviewMode(scope));
                    else resolveReviewScope(scope).then(() => {
                      if (!current() || !scope.directory || !hit.node.isConnected) return;
                      const live = hitTest(point);
                      if (sameHit(hit, live)) open(live.mode);
                    });
                    return;
                  }
                  const session = sessionFromLocation();
                  if (!session) return;
                  resolveTimeline(session, hit, current).catch(() => null).then(target => {
                    if (!target || !current() || !hit.node.isConnected || !sameHit(hit, hitTest(point))) return;
                    if (!target.native) {
                      finish({ ...target, filePath: hit.path || '', vcsMode: '' });
                    } else if (hit.kind === 'summary') {
                      // Rune gives explorations and edits identical disclosure keys. A group
                      // without a verified edit stays a native disclosure. Activate that exact
                      // mirror button once, without reinterpreting it as a new keyboard gesture.
                      linkIntent.nativeDisclosure = hit.node;
                      try { hit.node.click(); } finally { linkIntent.nativeDisclosure = null; }
                    }
                  });
                };
                // Let Rune start the press. This keeps a modifier added after pointerdown
                // native. For a still-plain gesture, intercept the activation at pointerup.
                window.addEventListener('pointerdown', event => {
                  reset();
                  if (event.defaultPrevented || modified(event)) return;
                  const hit = hitTest(event);
                  if (hit && (event.target.matches?.('canvas[data-rune-canvas]') || hit.node.contains(event.target))) {
                    pointer = { id: event.pointerId, route: location.href, hit, modified: false,
                      revision: linkIntent.sessionRevision,
                      rects: runeVisibleRects(hit.node) };
                  }
                }, true);
                const track = event => {
                  if (!pointer || (pointer.id != null && event.pointerId != null && pointer.id !== event.pointerId)) return false;
                  pointer.modified ||= modified(event);
                  return !pointer.modified;
                };
                window.addEventListener('pointermove', track, true);
                window.addEventListener('pointerup', event => {
                  if (!track(event)) return;
                  pointer.released = sameHit(pointer.hit, hitTest(event));
                  runeSuppressRelease(event);
                }, true);
                window.addEventListener('pointercancel', reset, true);
                window.addEventListener('blur', reset);
                window.addEventListener('pagehide', reset);
                window.addEventListener('keydown', event => {
                  if (event.key === 'Tab' || event.key === 'Escape') { reset(); return; }
                  if (event.key !== 'Enter') return;
                  if (event.repeat) {
                    if (held) {
                      held.modified ||= modified(event);
                      if (!held.modified) claim(event);
                    }
                    return;
                  }
                  reset();
                  if (event.defaultPrevented || event.isComposing) return;
                  const hit = keyboardHit(event);
                  if (!hit) return;
                  held = { hit, target: event.target, intent: linkIntent.generation,
                    route: location.href, modified: modified(event) };
                  if (!held.modified) claim(event);
                }, true);
                window.addEventListener('keyup', event => {
                  if (event.key !== 'Enter' || !held) return;
                  const press = held;
                  held = null;
                  press.modified ||= modified(event);
                  duplicate = press;
                  setTimeout(() => { if (duplicate === press) duplicate = null; }, 0);
                  if (!press.modified && !event.defaultPrevented && !event.isComposing &&
                      press.intent === linkIntent.generation && press.route === location.href &&
                      sameHit(press.hit, keyboardHit(event))) deliver(press.hit, press.route);
                }, true);
                window.addEventListener('click', event => {
                  if (event.target === linkIntent.nativeDisclosure) return;
                  if (event.detail === 0 && !event.pointerType) {
                    if (held) {
                      held.modified ||= modified(event);
                      if (!held.modified) claim(event);
                      return;
                    }
                    if (duplicate && (event.target === duplicate.target || duplicate.hit.node.contains(event.target))) {
                      const press = duplicate;
                      duplicate = null;
                      if (!press.modified && !modified(event) && press.route === location.href &&
                          press.intent === linkIntent.generation) claim(event);
                      return;
                    }
                    if (event.defaultPrevented || modified(event)) return;
                    const hit = keyboardHit(event);
                    if (!hit) return;
                    claim(event);
                    deliver(hit, location.href);
                    return;
                  }
                  held = duplicate = null;
                  const press = pointer;
                  const owned = track(event);
                  pointer = null;
                  if (!owned || event.defaultPrevented) return;
                  claim(event);
                  if (press.released && press.route === location.href && press.revision === linkIntent.sessionRevision &&
                      press.rects.some(rect => runePointInRect(rect, event)) && sameHit(press.hit, hitTest(event))) {
                    deliver(press.hit, press.route, { clientX: event.clientX, clientY: event.clientY });
                  }
                }, true);
                return true;
              };
              whenRuneReady(install);
            })();
            """
                .trimIndent()
        return script
    }
}
