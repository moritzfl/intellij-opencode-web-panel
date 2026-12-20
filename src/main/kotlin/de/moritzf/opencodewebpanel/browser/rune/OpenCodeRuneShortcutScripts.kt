package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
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
              // Rune migrates the bare key only when the namespaced key is absent. Once it
              // exists, even an empty or malformed namespaced value is authoritative.
              const namespacedKey = 'opencode.global.dat:settings.v3';
              const runeKey = 'opencode.global.dat:rune.settings';
              const readJson = (key) => {
                const raw = localStorage.getItem(key);
                if (raw === null) return undefined;
                try {
                  const parsed = JSON.parse(raw);
                  return typeof parsed === 'string' ? JSON.parse(parsed) : parsed;
                } catch (_) { return undefined; }
              };
              const objectValue = (value) => value && typeof value === 'object' && !Array.isArray(value) ? value : {};
              const rune = objectValue(readJson(runeKey));
              const v3 = objectValue(localStorage.getItem(namespacedKey) === null
                ? readJson('settings.v3') : readJson(namespacedKey));
              const beforeSplit = Object.prototype.hasOwnProperty.call(rune, 'showAgentPicker');
              // Upstream uses the complete flat pre-split document when showAgentPicker is
              // present. After the split, shared V3 fields overlay Rune's own fields.
              const settings = beforeSplit ? rune : Object.assign({}, rune, v3);
              if (!beforeSplit && v3.keybinds == null && rune.keybinds != null) {
                settings.keybinds = rune.keybinds;
              }
              const keybinds = settings && settings.keybinds && typeof settings.keybinds === 'object' &&
                !Array.isArray(settings.keybinds) ? settings.keybinds : {};
              const readOverride = (id) => {
                if (!id) return { present: false };
                for (const candidate of [id, renames[id]]) {
                  if (candidate && Object.prototype.hasOwnProperty.call(keybinds, candidate)) {
                    return { present: true, value: keybinds[candidate] };
                  }
                }
                return { present: false };
              };
              const platform = (navigator.userAgentData?.platform || navigator.platform || '').trim();
              const isMac = /^(?:mac|iphone|ipad|ipod|ios)/i.test(platform);
              const modifierAliases = {
                mod: 'primary', primary: 'primary', ctrl: 'ctrl', control: 'ctrl',
                alt: 'alt', option: 'alt', opt: 'alt', shift: 'shift',
                super: 'super', cmd: 'super', command: 'super', meta: 'super', win: 'super', logo: 'super',
                hyper: 'hyper',
              };
              const namedKeys = {
                enter: ['Enter', 'Enter'], return: ['Enter', 'Enter'], tab: ['Tab', 'Tab'],
                escape: ['Escape', 'Escape'], esc: ['Escape', 'Escape'],
                backspace: ['Backspace', 'Backspace'], delete: ['Delete', 'Delete'], del: ['Delete', 'Delete'],
                insert: ['Insert', 'Insert'], ins: ['Insert', 'Insert'], home: ['Home', 'Home'], end: ['End', 'End'],
                pageup: ['PageUp', 'PageUp'], pgup: ['PageUp', 'PageUp'],
                pagedown: ['PageDown', 'PageDown'], pgdn: ['PageDown', 'PageDown'],
                left: ['ArrowLeft', 'ArrowLeft'], arrowleft: ['ArrowLeft', 'ArrowLeft'],
                right: ['ArrowRight', 'ArrowRight'], arrowright: ['ArrowRight', 'ArrowRight'],
                up: ['ArrowUp', 'ArrowUp'], arrowup: ['ArrowUp', 'ArrowUp'],
                down: ['ArrowDown', 'ArrowDown'], arrowdown: ['ArrowDown', 'ArrowDown'],
                contextmenu: ['ContextMenu', 'ContextMenu'], menu: ['ContextMenu', 'ContextMenu'],
                printscreen: ['PrintScreen', 'PrintScreen'], prtsc: ['PrintScreen', 'PrintScreen'],
                capslock: ['CapsLock', 'CapsLock'], numlock: ['NumLock', 'NumLock'],
                scrolllock: ['ScrollLock', 'ScrollLock'], modechange: ['ModeChange', 'ModeChange'],
                groupnext: ['GroupNext', 'GroupNext'], pause: ['Pause', 'Pause'], break: ['Pause', 'Pause'],
                mediaplaypause: ['MediaPlayPause', 'MediaPlayPause'], playpause: ['MediaPlayPause', 'MediaPlayPause'],
                mediaplay: ['MediaPlay', 'MediaPlay'], mediapause: ['MediaPause', 'MediaPause'],
                mediatracknext: ['MediaTrackNext', 'MediaTrackNext'], medianext: ['MediaTrackNext', 'MediaTrackNext'],
                mediatrackprevious: ['MediaTrackPrevious', 'MediaTrackPrevious'],
                mediaprevious: ['MediaTrackPrevious', 'MediaTrackPrevious'], mediaprev: ['MediaTrackPrevious', 'MediaTrackPrevious'],
                mediastop: ['MediaStop', 'MediaStop'], mediafastforward: ['MediaFastForward', 'MediaFastForward'],
                fastforward: ['MediaFastForward', 'MediaFastForward'], mediarewind: ['MediaRewind', 'MediaRewind'],
                rewind: ['MediaRewind', 'MediaRewind'], browserback: ['BrowserBack', 'BrowserBack'],
                browserforward: ['BrowserForward', 'BrowserForward'],
              };
              const punctuation = {
                minus: '-', equal: '=', comma: ',', period: '.', slash: '/', semicolon: ';',
                quote: "'", bracketleft: '[', bracketright: ']', backslash: '\\', backquote: '`',
                space: ' ', plus: '+',
              };
              const punctuationCodes = {
                '-': 'Minus', '=': 'Equal', ',': 'Comma', '.': 'Period', '/': 'Slash', ';': 'Semicolon',
                "'": 'Quote', '[': 'BracketLeft', ']': 'BracketRight', '\\': 'Backslash', '`': 'Backquote',
                ' ': 'Space', '+': 'NumpadAdd',
              };
              const own = (object, key) => Object.prototype.hasOwnProperty.call(object, key);
              const isModifierToken = (word) => {
                if (!/^[\x00-\x7F]{1,8}$/.test(word)) return false;
                return own(modifierAliases, word.toLowerCase());
              };
              // Port of Rune's separator scanner: a comma immediately after a modifier '+' is
              // a key, not an alternative separator. Other commas split alternatives.
              const splitSeparatorCommas = (input) => {
                const chars = Array.from(input);
                const out = [];
                let start = 0;
                let state = 'ready';
                for (let i = 0; i < chars.length; i++) {
                  const ch = chars[i];
                  if (/\s/.test(ch)) {
                    if (state === 'afterOther') state = 'ready';
                  } else if (ch === '+') {
                    state = state === 'afterMod' || state === 'afterOther' ? 'expectPart' : 'ready';
                  } else if (ch === ',') {
                    if (state === 'expectPart') {
                      state = 'ready';
                    } else {
                      out.push(chars.slice(start, i).join('').trim());
                      start = i + 1;
                      state = 'ready';
                    }
                  } else {
                    let end = i + 1;
                    while (end < chars.length && !/\s/.test(chars[end]) && chars[end] !== '+' && chars[end] !== ',') end++;
                    const word = chars.slice(i, end).join('');
                    state = isModifierToken(word) ? 'afterMod' : 'afterOther';
                    i = end - 1;
                  }
                }
                out.push(chars.slice(start).join('').trim());
                return out;
              };
              // Port of Rune's stroke tokenizer. Spaces around '+' stay in one chord; whitespace
              // between complete chords separates strokes. Commas here are always errors unless
              // they are literal keys consumed after a modifier '+'.
              const tokenizeSpaceStrokes = (input) => {
                const chars = Array.from(input);
                const tokens = [];
                let state = 'ready';
                let hadSpace = true;
                const append = (value) => {
                  if (tokens.length) tokens[tokens.length - 1] += value;
                  else tokens.push(value);
                };
                for (let i = 0; i < chars.length; i++) {
                  const ch = chars[i];
                  if (/\s/.test(ch)) {
                    hadSpace = true;
                    if (state === 'afterOther') state = 'ready';
                  } else if (ch === '+') {
                    if (state === 'afterMod' || state === 'afterOther') {
                      append('+');
                      state = 'expectPart';
                    } else if (state === 'expectPart') {
                      append('+');
                      state = 'ready';
                    } else {
                      if (!hadSpace && tokens.length) append('+');
                      else tokens.push('+');
                      state = 'ready';
                    }
                    hadSpace = false;
                  } else if (ch === ',') {
                    if (state !== 'expectPart') return null;
                    append(',');
                    state = 'ready';
                    hadSpace = false;
                  } else {
                    let end = i + 1;
                    while (end < chars.length && !/\s/.test(chars[end]) && chars[end] !== '+' && chars[end] !== ',') end++;
                    const word = chars.slice(i, end).join('');
                    if ((state === 'expectPart' || !hadSpace) && tokens.length) append(word);
                    else tokens.push(word);
                    state = isModifierToken(word) ? 'afterMod' : 'afterOther';
                    hadSpace = false;
                    i = end - 1;
                  }
                }
                return tokens;
              };
              const keyNamed = (name) => {
                const lower = name.toLowerCase();
                if (own(namedKeys, lower)) return { key: namedKeys[lower][0], code: namedKeys[lower][1] };
                if (own(punctuation, lower)) {
                  const key = punctuation[lower];
                  return { key, code: punctuationCodes[key] || key };
                }
                const functionMatch = /^f([1-9]|1[0-9]|2[0-4])$/.exec(lower);
                if (functionMatch) {
                  const key = 'F' + functionMatch[1];
                  return { key, code: key };
                }
                if (Array.from(lower).length !== 1) return null;
                const key = lower;
                if (/^[a-z]$/i.test(key)) return { key, code: 'Key' + key.toUpperCase() };
                if (/^[0-9]$/.test(key)) return { key, code: 'Digit' + key };
                return { key, code: punctuationCodes[key] || key };
              };
              const parseChord = (input) => {
                // Rune treats a trailing pair of '+' characters as the literal plus key.
                let plus = false;
                let rest = input;
                const trimmed = input.replace(/\s+$/, '');
                if (trimmed.endsWith('+')) {
                  const beforeLast = trimmed.slice(0, -1).replace(/\s+$/, '');
                  if (!beforeLast) {
                    plus = true;
                    rest = null;
                  } else if (beforeLast.endsWith('+')) {
                    const beforeTwo = beforeLast.slice(0, -1);
                    if (!beforeTwo.includes('+') && !beforeTwo.trim()) {
                      plus = true;
                      rest = null;
                    } else {
                      plus = true;
                      rest = beforeTwo;
                    }
                  }
                }
                const mods = new Set();
                let key = null;
                if (rest !== null) {
                  for (const raw of rest.split('+').map(part => part.trim())) {
                    const part = raw.toLowerCase();
                    const modifier = own(modifierAliases, part) ? modifierAliases[part] : null;
                    if (modifier) {
                      if (key || mods.has(modifier) || modifier === 'hyper') return null;
                      mods.add(modifier);
                      continue;
                    }
                    if (key || plus) return null;
                    key = keyNamed(part);
                    if (!key) return null;
                  }
                }
                if (plus) {
                  if (key) return null;
                  key = { key: '+', code: 'NumpadAdd' };
                }
                if (!key) return null;
                const binding = {
                  key: key.key, code: key.code, ctrlKey: false, metaKey: false, altKey: false, shiftKey: false,
                };
                for (const modifier of mods) {
                  if (modifier === 'primary') {
                    if (isMac) binding.metaKey = true;
                    else binding.ctrlKey = true;
                  } else if (modifier === 'ctrl') binding.ctrlKey = true;
                  else if (modifier === 'alt') binding.altKey = true;
                  else if (modifier === 'shift') binding.shiftKey = true;
                  else if (modifier === 'super') binding.metaKey = true;
                  else return null;
                }
                // Rune reads braces as Shift with their unshifted bracket key.
                if (binding.key === '{' || binding.key === '}') {
                  binding.shiftKey = true;
                  binding.key = binding.key === '{' ? '[' : ']';
                  binding.code = binding.key === '[' ? 'BracketLeft' : 'BracketRight';
                }
                if (binding.code === 'NumpadAdd') binding.location = 3;
                return binding;
              };
              const parseAlternatives = (spec) => {
                const trimmed = spec.trim();
                if (!trimmed || trimmed.toLowerCase() === 'none') return [];
                const parts = splitSeparatorCommas(trimmed);
                if (parts.some(part => !part)) return null;
                const sequences = [];
                for (const part of parts) {
                  const strokes = tokenizeSpaceStrokes(part);
                  if (!strokes || strokes.length === 0 || strokes.length > 4) return null;
                  const sequence = strokes.map(parseChord);
                  if (sequence.some(binding => binding === null)) return null;
                  sequences.push(sequence);
                }
                return sequences;
              };
              // Dispatch on the canvas without moving DOM focus. Rune's canvas key listener
              // receives these events while the active text proxy and its selection stay intact.
              const target = document.querySelector('canvas[data-rune-canvas]') ||
                (document.activeElement instanceof Element ? document.activeElement : document);
              const shiftedKeys = {
                '`': '~', '1': '!', '2': '@', '3': '#', '4': '$', '5': '%', '6': '^', '7': '&',
                '8': '*', '9': '(', '0': ')', '-': '_', '=': '+', '[': '{', ']': '}', '\\': '|',
                ';': ':', "'": '"', ',': '<', '.': '>', '/': '?',
              };
              const eventKey = (binding) => {
                if (!binding.shiftKey) return binding.key;
                if (/^[a-z]$/i.test(binding.key)) return binding.key.toUpperCase();
                return shiftedKeys[binding.key] || binding.key;
              };
              const frame = () => new Promise(resolve => requestAnimationFrame(() => resolve()));
              for (const config of configs) {
                const override = readOverride(config.id);
                let keybind = override.present && typeof override.value === 'string' ? override.value : config.default;
                let alternatives = parseAlternatives(keybind);
                if (override.present && typeof override.value === 'string' && alternatives === null) {
                  // Native settings reject the whole malformed override and retain the default.
                  keybind = config.default;
                  alternatives = parseAlternatives(keybind);
                }
                if (!alternatives) continue;
                for (const sequence of alternatives) {
                  let handled = false;
                  for (const binding of sequence) {
                    const event = new KeyboardEvent('keydown', {
                      ...binding, key: eventKey(binding), location: binding.location || 0,
                      bubbles: true, cancelable: true, composed: true, repeat: false, isComposing: false,
                    });
                    target.dispatchEvent(event);
                    handled = handled || event.defaultPrevented;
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
