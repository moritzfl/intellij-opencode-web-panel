package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserScriptSupport.escapeJavaScript
import org.intellij.lang.annotations.Language

/** Keyboard dispatch for OpenCode 2.6 Rune's persisted keymap. */
internal object OpenCodeRuneShortcutScripts {
    /** Dispatches a command using Rune's live, namespaced keybind overrides. */
    fun buildShortcutDispatchScript(
        bindings: List<Pair<String?, String>>,
        requiredPageUrl: String? = null,
    ): String {
        val configs =
            bindings.joinToString(", ", prefix = "[", postfix = "]") { (commandID, default) ->
                "{id: '${escapeJavaScript(commandID.orEmpty())}', default: '${escapeJavaScript(default)}'}"
            }
        val guard =
            requiredPageUrl
                ?.let {
                    "if (location.href !== '${escapeJavaScript(it)}' || !document.querySelector('canvas[data-rune-canvas]')) return;"
                }
                .orEmpty()
        @Language("JavaScript")
        val script =
            $$"""
            (async () => {
              $$guard
              const configs = $${configs};
              const renames = {
                'prompt.stop': 'session.stop', 'session.new': 'new', 'config.reload': 'reload',
                'session.compact': 'compact', 'project.copyID': 'copy-project',
                'session.copyID': 'copy-session', 'session.export': 'export',
                'session.undo': 'undo', 'session.redo': 'redo', 'session.fork': 'fork',
              };
              const readOverride = (id) => {
                if (!id) return undefined;
                for (const key of ['opencode.global.dat:settings.v3', 'settings.v3']) {
                  const raw = localStorage.getItem(key);
                  if (!raw) continue;
                  try {
                    const parsed = JSON.parse(raw);
                    const settings = typeof parsed === 'string' ? JSON.parse(parsed) : parsed;
                    const keybinds = settings && settings.keybinds;
                    if (!keybinds || typeof keybinds !== 'object') continue;
                    if (Object.prototype.hasOwnProperty.call(keybinds, id)) return keybinds[id];
                    const old = renames[id];
                    if (old && Object.prototype.hasOwnProperty.call(keybinds, old)) return keybinds[old];
                  } catch (_) {}
                }
                return undefined;
              };
              const isMac = /(Mac|iPod|iPhone|iPad)/.test(navigator.platform);
              const namedKeys = {
                comma: ',', semicolon: ';', plus: '+', space: ' ', escape: 'Escape', esc: 'Escape',
                enter: 'Enter', return: 'Enter', tab: 'Tab', backspace: 'Backspace',
                delete: 'Delete', insert: 'Insert', home: 'Home', end: 'End',
                pageup: 'PageUp', pagedown: 'PageDown', arrowup: 'ArrowUp', up: 'ArrowUp',
                arrowdown: 'ArrowDown', down: 'ArrowDown', arrowleft: 'ArrowLeft', left: 'ArrowLeft',
                arrowright: 'ArrowRight', right: 'ArrowRight',
              };
              const codeFor = (key) => {
                if (/^[a-z]$/i.test(key)) return 'Key' + key.toUpperCase();
                if (/^[0-9]$/.test(key)) return 'Digit' + key;
                if (/^F(?:[1-9]|1[0-9]|2[0-4])$/i.test(key)) return key.toUpperCase();
                return ({
                  "'": 'Quote', '`': 'Backquote', '.': 'Period', ',': 'Comma', ';': 'Semicolon',
                  '/': 'Slash', '\\': 'Backslash', '-': 'Minus', '=': 'Equal',
                  '[': 'BracketLeft', ']': 'BracketRight', '+': 'NumpadAdd', ' ': 'Space',
                })[key] || key;
              };
              const parse = (chord) => {
                const binding = { key: '', ctrlKey: false, metaKey: false, altKey: false, shiftKey: false };
                for (const part of chord.trim().toLowerCase().split('+').filter(Boolean)) {
                  if (part === 'mod') {
                    if (isMac) binding.metaKey = true;
                    else binding.ctrlKey = true;
                  } else if (part === 'hyper') {
                    return null;
                  } else if (part === 'meta' || part === 'cmd' || part === 'command' || part === 'super') {
                    binding.metaKey = true;
                  } else if (part === 'ctrl' || part === 'control') {
                    binding.ctrlKey = true;
                  } else if (part === 'alt' || part === 'option') {
                    binding.altKey = true;
                  } else if (part === 'shift') {
                    binding.shiftKey = true;
                  } else if (!binding.key) {
                    const key = namedKeys[part] || (/^f(?:[1-9]|1[0-9]|2[0-4])$/.test(part) ? part.toUpperCase() : '');
                    if (!key && Array.from(part).length !== 1) return null;
                    binding.key = key || part;
                  } else {
                    return null;
                  }
                }
                if (!binding.key) return null;
                return { ...binding, code: codeFor(binding.key) };
              };
              const target = document.querySelector('canvas[data-rune-canvas]') ||
                (document.activeElement instanceof Element ? document.activeElement : document);
              const frame = () => new Promise(resolve => requestAnimationFrame(() => resolve()));
              if (target.matches?.('canvas[data-rune-canvas]') && document.activeElement !== target) {
                target.focus({ preventScroll: true });
              }
              for (const config of configs) {
                const override = readOverride(config.id);
                let keybind = override === undefined ? config.default : String(override);
                if (!keybind.trim() || keybind.trim().toLowerCase() === 'none') continue;
                const validAlternatives = (spec) => spec.split(',').filter(alternative => {
                  const sequence = alternative.trim().split(/\s+/).filter(Boolean);
                  return sequence.length > 0 && sequence.length <= 4 &&
                    sequence.every(chord => parse(chord) !== null);
                });
                let alternatives = validAlternatives(keybind);
                if (override !== undefined && alternatives.length === 0) {
                  keybind = config.default;
                  alternatives = validAlternatives(keybind);
                }
                for (const alternative of alternatives) {
                  const sequence = alternative.trim().split(/\s+/).filter(Boolean);
                  let handled = false;
                  for (const chord of sequence) {
                    const binding = parse(chord);
                    const event = new KeyboardEvent('keydown', {
                      ...binding, bubbles: true, cancelable: true, composed: true,
                      repeat: false, isComposing: false,
                    });
                    target.dispatchEvent(event);
                    handled = handled || event.defaultPrevented;
                    target.dispatchEvent(new KeyboardEvent('keyup', {
                      ...binding, bubbles: true, cancelable: true, composed: true,
                      repeat: false, isComposing: false,
                    }));
                    if (sequence.length > 1) await frame();
                  }
                  if (handled) return;
                }
              }
            })();
            """
                .trimIndent()
        return script
    }
}
