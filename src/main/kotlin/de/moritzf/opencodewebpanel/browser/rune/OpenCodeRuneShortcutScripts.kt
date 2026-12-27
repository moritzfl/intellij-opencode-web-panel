package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeCommandScope
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeShortcutScripts
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.net.URI
import org.intellij.lang.annotations.Language

/** Keyboard dispatch for OpenCode 2.6 Rune's persisted keymap. */
internal object OpenCodeRuneShortcutScripts : OpenCodeShortcutScripts {
    // Settings writes can be deferred by two seconds, even after the surface closes.
    override val autoAcceptPreviewMillis = 4_000
    override val verifyOwnedAutoAcceptSession = true

    private fun settingsOpen(parameters: List<Pair<String, String>>) =
        parameters.any { (key, value) ->
            // Rune's page_args compares these two literal values case-sensitively.
            key == "settings" && value != "0" && value != "false"
        }

    override fun isSettingsRoute(pageUrl: String?): Boolean = runCatching {
        settingsOpen(OpenCodeServerProtocol.queryParameters(URI(pageUrl)))
    }
        .getOrDefault(false)

    override fun isAvailable(
        command: OpenCodeBrowserCommand,
        pageUrl: String,
        settingsBarrier: Boolean,
    ): Boolean {
        // home.toggle opens session search in Rune. Settings retains the underlying session URL.
        if (settingsBarrier || command == OpenCodeBrowserCommand.TOGGLE_HOME) return false
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return false
        val parameters = OpenCodeServerProtocol.queryParameters(uri)
        if (settingsOpen(parameters)) return false
        val draft = uri.rawPath == "/new-session"
        if (!draft && !uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return false
        // A malformed or repeated session must never turn a project toggle into a global one.
        val route = OpenCodeServerProtocol.navigationRoute(uri, parameters) ?: return false
        val session = route.sessionID
        val directory = parameters.any { it.first == "directory" }
        when (command) {
            OpenCodeBrowserCommand.CHOOSE_MCP -> return true
            OpenCodeBrowserCommand.OPEN_FILE,
            OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL -> return session != null
            else -> Unit
        }
        return when (command.scope) {
            OpenCodeCommandScope.PANEL -> true
            OpenCodeCommandScope.COMPOSER -> session != null || draft || directory
            OpenCodeCommandScope.SESSION -> session != null
            // Rune 2.6 normally publishes only ?directory=… on New Session. The dispatcher
            // requires the live Git draft controls before sending any location shortcut.
            OpenCodeCommandScope.DRAFT ->
                session == null &&
                    (directory ||
                        draft ||
                        parameters.any { (key, value) ->
                            (key == "draft_id" || key == "draftId") && value.isNotBlank()
                        })
        }
    }

    @Language("JavaScript")
    private val draftGuard =
        """
        // The URL also fits Home. In 2.6.4 the underlying draft remains mounted in dialogs.
        if (runeDialog()) return;
        const forms = document.querySelectorAll('[data-rune-a11y] #composer[role="form"]');
        const path = forms[0]?._a11yPath;
        if (forms.length !== 1 || !path?.endsWith('/draft-composer/composer') ||
            forms[0].closest('[inert], [aria-hidden="true"]')) return;
        const picker = path.slice(0, -'composer'.length) + 'draft-location/location/location-pickers/location-branch';
        const buttons = [...document.querySelectorAll('[data-rune-a11y] button')]
          .filter(button => button._a11yPath === picker);
        if (buttons.length !== 1 || buttons[0].closest('[inert], [aria-hidden="true"], [aria-disabled="true"]') ||
            buttons[0].disabled || !buttons[0].getClientRects().length) return;
        """
            .trimIndent()

    @Language("JavaScript")
    private val narrowReview =
        """
        // Rune disables the side-panel shortcut in narrow sessions. Use the same Session
        // and Changes tabs as a pointer user; never fall through to a second toggle.
        const lists = document.querySelectorAll('[data-rune-a11y] #narrow-view-tabs[role="tablist"]');
        if (lists.length) {
          if (lists.length !== 1 || !alternatives?.length || runeDialog()) return;
          const tabs = [...lists[0].querySelectorAll('button[role="tab"]')];
          const uniqueTab = suffix => {
            const matches = tabs.filter(tab => tab._a11yPath?.endsWith('/narrow-view-tabs/' + suffix));
            return matches.length === 1 ? matches[0] : null;
          };
          const session = uniqueTab('narrow-view-session');
          const changes = uniqueTab('narrow-view-review:changes');
          const selected = tabs.filter(tab => tab.getAttribute('aria-selected') === 'true');
          if (!session || !changes || selected.length !== 1 ||
              (selected[0] !== session && selected[0] !== changes)) return;
          const next = selected[0] === changes ? session : changes;
          if (!next.disabled && next.getClientRects().length &&
              !next.closest('[inert], [aria-hidden="true"], [aria-disabled="true"]')) next.click();
          return;
        }
        """
            .trimIndent()

    @Language("JavaScript")
    private val composerFocus =
        """
        // Rune handles these commands after its text editor. Bare characters and macOS Option
        // never reach them there. Ctrl+Alt on Windows/Linux already reaches the app.
        const windowCommand = ['command.palette', 'file.open', 'sessions.search', 'mcp.toggle',
          'review.toggle'].includes(command);
        // Off macOS even Alt alone can redirect an unmatched canvas key into the draft.
        const mayType = b => !b.metaKey && (!b.ctrlKey || (!isMac && b.altKey)) &&
          Array.from(b.key).length === 1;
        const primary = b => !b.altKey && (isMac ? b.metaKey && !b.ctrlKey : b.ctrlKey && !b.metaKey);
        // Even an unfocused prompt accepts paste. Never synthesize clipboard reads or
        // ambiguous printable keys for which Rune has no physical-key fallback.
        const unsafe = b => (primary(b) && b.key === 'v') ||
          (!isMac && b.code === 'Insert' && b.shiftKey && !b.ctrlKey && !b.metaKey && !b.altKey) ||
          (mayType(b) && (b.code === b.key || b.code === 'NumpadAdd'));
        const editsField = b => b.code.startsWith('Arrow') ||
          ['Enter', 'Backspace', 'Delete', 'Tab', 'Insert', 'Home', 'End', 'PageUp', 'PageDown'].includes(b.code) ||
          (primary(b) && (b.key === 'z' || !b.shiftKey && /^[abciuxy]$/.test(b.key))) ||
          (isMac && b.ctrlKey && !b.altKey && !b.metaKey && /^[abdefhknp]$/.test(b.key));
        const needsCanvas = b => editsField(b) || (mayType(b) && (b.code === 'Space' ||
          windowCommand && !b.ctrlKey && (isMac || !b.altKey)));

        const watchInteraction = millis => {
          const controller = new AbortController();
          const options = { capture: true, signal: controller.signal };
          const stop = () => controller.abort();
          const timeout = setTimeout(stop, millis);
          controller.signal.addEventListener('abort', () => clearTimeout(timeout));
          for (const type of ['pointerdown', 'beforeinput', 'compositionstart', 'pagehide', 'popstate']) {
            window.addEventListener(type, stop, options);
          }
          window.addEventListener('blur', stop, { signal: controller.signal });
          window.navigation?.addEventListener('currententrychange', event => {
            if (event.from.url !== location.href) stop();
          }, options);
          return { options, stop };
        };
        // Preserve Rune's own selection: only activate its prompt mirror, never copy or rewrite
        // the textarea. The same proxy can belong to a picker until Escape dismisses it.
        const returnToComposer = ({ area, target: field }, route) => {
          const { options, stop } = watchInteraction(60000);
          window.addEventListener('focusin', e => {
            if (e.target !== target && e.target !== field) stop();
          }, options);
          const overlay = () => runeDialog() || (command === 'session.search' &&
            (document.querySelector('#find-split-loading') ||
              [...document.querySelectorAll('[data-rune-a11y] button')]
                .some(el => el._a11yPath?.endsWith('/find-actions/find-close'))));
          let dismissed = false;
          const restore = async afterEscape => {
            // Rune can remove the mirror during layout. Bound retries to this transition.
            for (let i = 0; i < 45; i++) {
              await frame();
              if (dismissed !== afterEscape) return;
              if (options.signal.aborted || !document.hasFocus() || location.href !== route ||
                  !area.isConnected || target !== document.querySelector('canvas[data-rune-canvas]')) break;
              if (overlay()) {
                if (!afterEscape) return;
                continue;
              }
              // Older Rune releases give the prompt proxy to the picker before mounting its mirror.
              if (document.activeElement === field && !field.enterKeyHint) continue;
              if (document.activeElement !== target) break;
              if (target.hasAttribute('aria-activedescendant')) continue;
              const editor = runePromptEditor(area);
              if (!editor) continue;
              stop();
              if (resolveComposer()?.area === area) editor.click();
              return;
            }
            stop();
          };
          window.addEventListener('keydown', event => {
            if (dismissed || event.repeat || event.key !== 'Escape' || event.isComposing ||
                event.ctrlKey || event.altKey || event.shiftKey || event.metaKey || !overlay()) return stop();
            dismissed = true;
            restore(true);
          }, options);
          restore(false);
        };
        """
            .trimIndent()

    /** Dispatches a command using Rune's live, namespaced keybind overrides. */
    override fun buildDispatchScript(
        command: OpenCodeBrowserCommand,
        requiredPageUrl: String?,
        snapshot: () -> String?,
    ): String? {
        if (command == OpenCodeBrowserCommand.TOGGLE_HOME) return null
        val id =
            if (command == OpenCodeBrowserCommand.CANCEL_OR_STOP) "prompt.stop"
            else command.commandID ?: return null
        val requireDraft = command.scope == OpenCodeCommandScope.DRAFT
        val guard =
            requiredPageUrl
                ?.let { "if (location.href !== '${escapeJavaScript(it)}') return;" }
                .orEmpty()
        @Language("JavaScript")
        val script =
            $$"""
            (async () => {
              $$guard
              const command = '$${escapeJavaScript(id)}';
              const fallback = '$${escapeJavaScript(command.defaultKeybind)}';
              const renames = {
                'prompt.stop': 'session.stop', 'session.new': 'new', 'config.reload': 'reload',
                'session.compact': 'compact', 'project.copyID': 'copy-project',
                'session.copyID': 'copy-session', 'session.export': 'export',
                'session.undo': 'undo', 'session.redo': 'redo', 'session.fork': 'fork',
              };
              $${OpenCodeRuneStorage.settingsReader}
              const { keybinds: overrides } = readRuneSettings();
              const keybinds = overrides && typeof overrides === 'object' && !Array.isArray(overrides)
                ? overrides : {};
              const readOverride = (id) => {
                for (const candidate of [id, renames[id]]) {
                  if (candidate && Object.prototype.hasOwnProperty.call(keybinds, candidate)) {
                    return keybinds[candidate];
                  }
                }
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
              const target = document.querySelector('canvas[data-rune-canvas]');
              if (!target) return;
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
              $${OpenCodeRuneMirror.composer}
              $${composerFocus}
              const override = readOverride(command);
              // An invalid binding falls back to the default. An explicit "none" parses as [].
              const remap = typeof override === 'string' ? parseAlternatives(override) : null;
              const alternatives = remap ?? parseAlternatives(fallback);
              $${if (command == OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL) narrowReview else ""}
              for (const sequence of alternatives || []) {
                // Rune matches non-ASCII text by physical code. U+0080 is also a control
                // character, so an unavailable command cannot insert it into a draft. Space
                // has no printable code fallback and never starts type-to-compose on canvas.
                if (sequence.some(unsafe)) continue;
                const inField = document.activeElement?.matches('textarea, input');
                const transfer = inField && remap && sequence.some(needsCanvas);
                // Enter and Space also activate the focused row, button or dialog.
                if (remap && sequence.some(b => b.code === 'Enter' || b.code === 'Space') &&
                    (runeDialog() || target.hasAttribute('aria-activedescendant') ||
                      document.activeElement?.hasAttribute('aria-activedescendant'))) return;
                const route = location.href;
                const origin = inField && (transfer || command === 'session.search')
                  ? resolveComposer() : null;
                if (transfer) {
                  $${if (requireDraft) draftGuard else ""}
                  if (!origin?.target || !document.hasFocus()) return;
                  target.focus({ preventScroll: true });
                  if (document.activeElement !== target || location.href !== route) return;
                }
                const active = document.activeElement;
                const hint = active?.enterKeyHint;
                const dialog = sequence.length > 1 ? runeDialog() : null;
                let handled = false;
                for (const binding of sequence) {
                  // Chords span animation frames. Recheck the page before every stroke.
                  $$guard
                  if (target !== document.querySelector('canvas[data-rune-canvas]') ||
                      document.activeElement !== active || active?.enterKeyHint !== hint ||
                      location.href !== route || (sequence.length > 1 && runeDialog() !== dialog)) return;
                  $${if (requireDraft) draftGuard else ""}
                  const event = new KeyboardEvent('keydown', {
                    ...binding, key: mayType(binding) && binding.code !== 'Space' && (inField || !binding.ctrlKey)
                      ? '\u0080' : eventKey(binding),
                    location: binding.location || 0,
                    bubbles: true, cancelable: true, composed: true, repeat: false, isComposing: false,
                  });
                  target.dispatchEvent(event);
                  handled = handled || event.defaultPrevented;
                  if (binding !== sequence.at(-1)) {
                    // A real key or pointer gesture can keep the exact same field focused.
                    const { options, stop } = watchInteraction(1000);
                    window.addEventListener('keydown', stop, options);
                    window.addEventListener('focusin', stop, options);
                    await frame();
                    if (options.signal.aborted) return;
                    stop();
                  }
                }
                // Review intentionally gives its side panel keyboard focus.
                if (origin?.target && command !== 'review.toggle' && location.href === route) {
                  returnToComposer(origin, route);
                }
                if (handled) return;
              }
            })();
            """
                .trimIndent()
        return script
    }
}
