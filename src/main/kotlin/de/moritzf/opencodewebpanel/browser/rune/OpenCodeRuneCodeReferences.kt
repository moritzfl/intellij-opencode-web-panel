package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.SOURCE_LOCATOR_JS
import org.intellij.lang.annotations.Language

/** Optional code destinations on the file handler's existing Rune gesture. */
internal object OpenCodeRuneCodeReferences {
    fun buildScript(openCodeCallback: String): String {
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              $${OpenCodeRuneMirror.linkState}
              $${OpenCodeRuneMirror.geometry}
              $$SOURCE_LOCATOR_JS
              const sourceExtension = /\.(?:kt|kts|java|ts|tsx|js|jsx|mjs|cjs|py|rb|go|rs|c|h|cc|cpp|hpp|cs|swift|m|mm|scala|groovy|gradle|xml|json|yml|yaml|md|txt|toml|properties|sql|sh|bash|zsh|xsd|xsl|xslt|wsdl|html|css|scss|vue|svelte|proto)$/i;
              const qualified = /^(?:[a-zA-Z_][a-zA-Z0-9_]*\.)+[A-Z][a-zA-Z0-9_]*(?:[.#][a-z_][a-zA-Z0-9_]*)?(?:\(.*\))?$/;
              const candidate = (value, kind) => {
                if (!value || value.length > 512 || /[\r\n]/.test(value)) return '';
                const cleaned = value.trim().replace(/^[`´'"]+/, '').replace(/[`´'",;!?]+$/, '').replace(/\.$/, '');
                if (/^(?:[a-z][\w+.-]*:\/\/|\/\/)/i.test(cleaned)) return '';
                const match = locatorAtEnd.exec(cleaned);
                const path = match ? cleaned.slice(0, match.index) : cleaned;
                if (!path || /\s[\\/]|[\\/]\s/.test(path)) return '';
                const file = sourceExtension.test(path) || /^(?:[\\/]|[a-z]:[\\/]|\.{1,2}[\\/])/i.test(path);
                if (kind === 'output') return match && file ? cleaned : '';
                // A locator alone (Step:2, and/or:2) isn't enough. Only inline code
                // supplies positive evidence for a bare, unlocated filename.
                return (file && (match || /[\\/]/.test(path) || kind === 'inline')) ||
                  qualified.test(path) ? cleaned : '';
              };
              // Consume a whole traceback field even in prose. Its quoted path must
              // never reappear as an independent unlocated reference.
              const tokens = text => text.matchAll(/\bFile[ \t]+(["'])([^\r\n]{1,512}?)\1,[ \t]+line[ \t]+(\d+)|\S+/gi);
              const textReferences = (text, spans) => {
                // Measure plain references with the surrounding Markdown runs.
                const occupied = spans.map(span =>
                  [span.start, span.start + span.value.length + (span.suffix?.length || 0)]);
                for (const match of tokens(text)) {
                  const start = match.index;
                  const value = match[0];
                  if (match[1] || occupied.some(([a, b]) => start < b && start + value.length > a)) continue;
                  const reference = candidate(value, 'prose');
                  if (reference) spans.push({ start, value, reference });
                }
                spans.sort((a, b) => a.start - b.start);
              };
              // Rune exposes commands, fenced examples, headings and shell results
              // as paragraphs. Only a result in the current timeline is output.
              const outputHit = event => {
                const root = document.querySelector('[data-rune-a11y]');
                if (!root || !event.target.matches?.('canvas[data-rune-canvas]')) return null;
                let hit = null;
                for (const paragraph of root.querySelectorAll('section[id^="scroll-ses_"] p')) {
                  const key = paragraph._a11yPath;
                  if (!key?.endsWith('/console/scroll/bash-body/result/text/#0') ||
                      !runePointInTarget(paragraph, event) || !runeTranscriptSession(paragraph) ||
                      paragraph.textContent.length > 65536) continue;
                  // URLs have their own anchor. Only inspect the direct monospace text.
                  for (const node of paragraph.childNodes) {
                    if (node.nodeType !== Node.TEXT_NODE) continue;
                    const text = node.data;
                    for (const match of tokens(text)) {
                      const raw = match[1] ? (/[\\/]/.test(match[2]) ? match[2] + ':' + match[3] : '') :
                        match[0].replace(/:$/, '');
                      const ref = candidate(raw, 'output');
                      if (!ref) continue;
                      const range = document.createRange();
                      range.setStart(node, match.index);
                      range.setEnd(node, match.index + match[0].length);
                      if (!runePointInTarget(range, event)) continue;
                      if (hit) return null;
                      hit = { node, key, text, ref, offset: match.index };
                    }
                  }
                }
                if (hit && [...root.querySelectorAll(runeControlSelector)].some(control =>
                    runePointInTarget(control, event))) return null;
                return hit;
              };
              installRuneWhenReady('code', () => {
                const state = runeActivationState();
                state.inlineCandidate = text => !!candidate(text, 'inline') ||
                  /^(?:Makefile|Dockerfile|LICENSE|README)$/.test(text) ||
                  /^(?:[\w.-]+\/)+(?:[A-Z][\w.-]*)?$/.test(text);
                state.textReferences = textReferences;
                state.outputAt = down => {
                  const first = outputHit(down);
                  return first && { ref: first.ref, matches: click => {
                    const last = click.target === down.target && outputHit(click);
                    return last && last.node === first.node && last.key === first.key &&
                      last.text === first.text && last.offset === first.offset && last.ref === first.ref;
                  }};
                };
                state.inlineCode = ref => {
                  try {
                    $${openCodeCallback};
                  } catch (error) {
                    window.console?.warn('Failed to forward Rune code reference to IntelliJ', error);
                  }
                };
              });
            })();
            """
                .trimIndent()
        return script
    }
}
