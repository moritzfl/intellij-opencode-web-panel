package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.MARKDOWN_SOURCE_JS
import org.intellij.lang.annotations.Language

/** Source and hit evidence for prompt and reply text flattened by Rune's accessibility mirror. */
internal object OpenCodeRuneMarkdown {
    @Language("JavaScript")
    val script =
        $$"""
        $$MARKDOWN_SOURCE_JS
        const markdownBlock = (node) => {
          const path = node?._a11yPath || '';
          if (path.includes('/card/')) return null;
          const reply = /\/timeline\/t-(msg_[\w-]+)-(\d+)\/#\d+\/t-\1-\2-markdown\/(?:g\d+\/c\d+\/)?b(\d+)(\/.*)?$/.exec(path);
          // A prompt has one text field. Its compact bubble drops the block suffix for
          // plain text; the nearby one-pixel turn heading also repeats the raw prompt.
          const prompt = !reply && /\/timeline\/u-(msg_[\w-]+)\/#\d+\/#\d+\/bubble\/text-\1(?:\/b(\d+)(\/.*)?)?$/.exec(path);
          if (!reply && !prompt) return null;
          const session = runeTranscriptSession(node);
          if (!session || !node.textContent || node.textContent.length > 16384) return null;
          // Early 2.6 flattens a whole task item into one read-only checkbox. Later
          // versions expose its text separately and key the small checkbox /control.
          const task = node.matches('button[role=checkbox][aria-readonly=true]');
          if (task && !/\/i\d+$/.test(path)) return null;
          const anchors = [...node.querySelectorAll('a[href]')];
          if (anchors.length > 512) return null;
          const owner = reply ?
            { type: 'assistant', message: reply[1], part: Number(reply[2]), index: reply[4] ? null : Number(reply[3]) } :
            { type: 'user', message: prompt[1], index: prompt[3] ? null : Number(prompt[2] || 0) };
          return { node, path, session, ...owner, task, text: node.textContent, signature: node._sig,
            anchors, identities: anchors.map(a => markdownIdentity(node, a)), rect: node.getBoundingClientRect() };
        };
        // Rune arms and disarms a link by changing its inline cursor and pointer-events.
        // Hover can move while the source is loading without changing the destination.
        const markdownIdentity = (node, a) => JSON.stringify([anchorOffset(node, a), a.textContent, a.getAttribute('href'),
          a.getAttribute('aria-description'), a.getAttribute('aria-disabled'), a._opaqueLink]);
        const localMarkdownLink = anchor => {
          if (!anchor?.matches?.('a[href]') || anchor.getAttribute('aria-disabled') === 'true') return false;
          const value = runeAnchorHref(anchor);
          return !value.external && (value.opaque ? !!anchor._opaqueLink :
            /^(?:\.{0,2}\/|[a-z]:[\\/])/i.test(value.href));
        };
        const markdownAnchor = anchor => localMarkdownLink(anchor) ?
          markdownBlock(anchor.closest('p,h1,h2,h3,h4,h5,h6')) : null;
        const markdownAt = (event, anchor) => {
          const state = runeActivationState();
          // An armed web anchor can cover a different canvas file. Settle the whole
          // paragraph through one hit test before choosing any enabled integration.
          const web = anchor && runeAnchorHref(anchor).external;
          if (!(event.target?.matches?.('canvas[data-rune-canvas]') || anchor?.contains(event.target)) ||
              (anchor && !web && !localMarkdownLink(anchor))) return null;
          const root = document.querySelector('[data-rune-a11y]');
          if (!root) return null;
          let found = null;
          for (const node of root.querySelectorAll('p,h1,h2,h3,h4,h5,h6,button[role=checkbox][aria-readonly=true]')) {
            if (!node._a11yPath || !runePointInRect(node.getBoundingClientRect(), event) ||
                !runePointInTarget(node, event)) continue;
            const block = markdownBlock(node);
            if (!block) continue;
            if (found || (anchor && !node.contains(anchor))) return null;
            found = block;
          }
          if (!found) return null;
          // A standalone web link has no competing file destination. Preserve its direct
          // click handling, including modifier transitions and scripted-open suppression.
          if (web && found.text === anchor.textContent) return null;
          if (!state.inlineCode && !found.anchors.some(localMarkdownLink)) return null;
          found.direct = found.anchors.indexOf(anchor);
          found.canvas = document.querySelector('canvas[data-rune-canvas]');
          return found.canvas && !coveredMarkdown(found, event) ? found : null;
        };
        // A modal, menu, or overlaid button takes precedence over the underlying transcript,
        // including one which appeared while the source was loading.
        const coveredMarkdown = (block, event) => {
          const root = block.node.closest('[data-rune-a11y]');
          if (!root || block.canvas !== document.querySelector('canvas[data-rune-canvas]')) return true;
          for (const control of root.querySelectorAll(runeControlSelector)) {
            if (block.node.contains(control) || !runePointInRect(control.getBoundingClientRect(), event)) continue;
            if (runePointInTarget(control, event)) return true;
          }
          return false;
        };
        // Rune's record of a paragraph's runs. 2.6.7 puts its font settings before the list.
        const markdownRuns = signature => {
          const match = /^(0:(?:[^[\]{}"]*::)?)(\[[\s\S]*\])$/.exec(signature || '');
          if (!match) return null;
          try {
            const runs = JSON.parse(match[2]);
            return Array.isArray(runs) ? { layout: match[1], runs } : null;
          } catch (_) { return null; }
        };
        // Rune checks inline paths asynchronously. Once verified they count toward the
        // action ordinals of subsequent explicit links. The bridge replaces every anchor
        // in that same paragraph even though the visible runs and URLs are unchanged.
        const reindexedMarkdown = block => {
          const before = markdownRuns(block.signature), after = markdownRuns(block.node._sig);
          if (!before || !after || before.layout !== after.layout) return false;
          const old = before.runs, runs = after.runs;
          let added = 0;
          if (runs.length !== old.length || !runs.every((run, i) => {
            const prior = old[i];
            if (run.p === block.path && Number.isSafeInteger(prior.i) && prior.i >= 0 &&
                Number.isSafeInteger(run.i) && run.i >= prior.i + added && run.i <= block.text.length) {
              added = run.i - prior.i;
              run.i = prior.i;
            }
            return JSON.stringify(run) === JSON.stringify(prior);
          })) return false;
          return added > 0;
        };
        const sameMarkdown = (block, event) => {
          const node = block.node;
          if (!node.isConnected || node._a11yPath !== block.path || node.textContent !== block.text ||
              node.closest('[id^="scroll-ses_"]')?.id !== 'scroll-' + block.session ||
              (event && (!runePointInTarget(node, event) || coveredMarkdown(block, event)))) return false;
          const rect = node.getBoundingClientRect();
          if (!['left', 'top', 'width', 'height'].every(key => Math.abs(rect[key] - block.rect[key]) < 1)) return false;
          const anchors = node.querySelectorAll('a[href]');
          const rebuilt = node._sig !== block.signature;
          if (rebuilt && (!event?.isTrusted || !anchors.length || block.anchors.some(a => a.isConnected) ||
              !reindexedMarkdown(block))) return false;
          if (anchors.length !== block.anchors.length || block.anchors.some((anchor, i) =>
              (!rebuilt && anchor !== anchors[i]) || markdownIdentity(node, anchors[i]) !== block.identities[i])) return false;
          if (rebuilt) {
            block.signature = node._sig;
            block.anchors = [...anchors];
          }
          return true;
        };
        // The canvas updates its cursor during pointerdown even for a press without a preceding
        // hover. Rune activates on pointerup. Let text selection and modified gestures through.
        const claimMarkdown = (gesture, event) => {
          const block = gesture.markdown;
          if (gesture.moved ||
              !(event.target.matches?.('canvas[data-rune-canvas]') || gesture.anchor?.contains(event.target)) ||
              window.getSelection()?.isCollapsed === false) return false;
          block.pointer = block.canvas.style.cursor === 'pointer';
          block.claimed = block.pointer || !!gesture.anchor;
          // A path may be plain text while Rune's own existence check is pending. For passive
          // clicks, check the source after click without taking pointerup from text selection.
          block.passive = !block.claimed && !block.task && !!runeActivationState().inlineCode &&
            (/[.\\/]/.test(block.text) || /\b(?:Makefile|Dockerfile|LICENSE|README)\b/.test(block.text));
          // Chromium omits click if Rune replaced the actual down target. Only accept
          // the verified ordinal refresh, and give any real click or new intent priority.
          if (block.claimed && block.armed && !block.armed.isConnected && !gesture.cancelled &&
              event.target === block.canvas && sameMarkdown(block, event)) {
            const intent = linkIntent.generation;
            setTimeout(() => {
              if (!gesture.clickConsumed && !gesture.cancelled && !gesture.modified &&
                  gesture.route === location.href && runeActivationState().gesture === gesture &&
                  intent === linkIntent.generation && sameMarkdown(block, event)) {
                openMarkdown(gesture, event).catch(() => {});
              }
            }, 0);
          }
          return block.claimed;
        };
        const anchorOffset = (node, anchor) => {
          const range = document.createRange();
          range.setStart(node, 0);
          range.setEndBefore(anchor);
          return range.toString().length;
        };
        // Compare the source spelling with Rune's display-only description. Rune shortens paths,
        // drops columns and directory slashes, and omits the description if it equals the label.
        // The description is never the source of a decoded file name.
        const matchesAnchor = (anchor, href, original) => {
          const raw = anchor.getAttribute('href');
          if (raw !== '#') return (original || raw) === href;
          if (!anchor._opaqueLink) return false;
          const description = cleanRuneText(anchor.getAttribute('aria-description') || anchor.textContent);
          let decoded;
          try { decoded = decodeURIComponent(href.replace(/%(?![\da-f]{2})/ig, '%25')); }
          catch (_) { return false; }
          if (description === cleanRuneText(decoded)) return true;
          const parts = [];
          for (const piece of decoded.replace(/\\/g, '/').split('/')) {
            if (!piece || piece === '.') continue;
            if (piece === '..' && parts.length && parts.at(-1) !== '..') parts.pop();
            else parts.push(piece);
          }
          const path = (decoded.startsWith('/') ? '/' : '') + parts.join('/');
          const short = path.replace(/[:#]L?(\d+)(?:[:C]\d+)?(?:-L?(\d+))?$/i,
            (_, start, end) => ':' + start + (end && end !== start ? '-' + end : ''));
          return description === cleanRuneText(path) || description === cleanRuneText(short);
        };
        // Only accept complete visible blocks. A substring in another paragraph (for example
        // "README.md" inside "nested/README.md") cannot contribute a destination.
        const markdownSpans = (source, block, direct) => {
          if (typeof source !== 'string' || source.length > 262144) return null;
          const { node, text } = block;
          const anchors = new Map(block.anchors.map(a => [anchorOffset(node, a), a]));
          if (anchors.size !== block.anchors.length) return null;
          // A fresh gesture can follow a changed href on the very same anchor. Its original
          // Rune run still determines the painted icon and source paragraph. Never relax
          // matching for a second paragraph with identical labels but different URLs.
          let original;
          if (direct && direct.getAttribute('href') !== '#') {
            let offset = 0;
            for (const run of markdownRuns(block.signature)?.runs || []) {
              if (anchors.get(offset) === direct && run.p === block.path && run.t === direct.textContent) {
                original = run.h;
                break;
              }
              offset += run.t.length;
            }
          }
          const paragraphs = [];
          let fence = '', lines = [], simple = block.index !== null;
          const flush = () => {
            if (lines.length) paragraphs.push(lines.join(' '));
            lines = [];
          };
          for (let line of source.split(/\r?\n/)) {
            const marker = /^\s*(`{3,}|~{3,})/.exec(line)?.[1];
            if (fence || marker) {
              simple = false;
              flush();
              if (!fence) fence = marker;
              else if (marker?.startsWith(fence)) fence = '';
              continue;
            }
            if (!line.trim()) { flush(); continue; }
            const prefix = /^(?:\s*>\s*)*(?:\s*(?:#{1,6}|[-+*]|\d+[.)])\s+(?:\[[ xX]\]\s+)?)?/.exec(line)[0];
            if (prefix) { simple = false; flush(); line = line.slice(prefix.length); }
            if (line.includes('|') && /\/(?:tbc\/r\d+|th)\/c\d+\//.test(block.path)) {
              flush();
              paragraphs.push(...line.split(/(?<!\\)\|/).map(cell => cell.trim()).filter(Boolean));
            } else {
              lines.push(line.trim());
            }
          }
          flush();
          let result = null;
          for (const paragraph of simple ? [paragraphs[block.index]] : paragraphs) {
            if (!paragraph || paragraph.length < text.length || paragraph.length > 65536) continue;
            const local = parseRuns(paragraph, text, anchors, direct, original);
            if (!local) continue;
            if (result && JSON.stringify(result) !== JSON.stringify(local)) return null;
            result = local;
          }
          return result;
        };
        const parseRuns = (source, text, anchors, direct, original) => {
          // Keep the content of links and code out of the emphasis parser, but match formatting
          // across a complete run (for example **`README.md`** and *see [doc](README.md)*).
          if (/[\x00-\x02]/.test(source)) return null;
          const format = value => value.replace(/(\*\*|__)(.+?)\1/g, '\x01$2\x01')
            .replace(/~~(.+?)~~/g, '$1')
            .replace(/(?<!\w)([*_])([^\s*_](?:[^*_]*?[^\s*_])?)\1(?!\w)/g, '\x02$2\x02')
            .replace(/\\([\\`*_[\]()|])/g, '$1');
          const spans = [];
          const tokens = /(?<!\\)`([^`\n]+)`|(?<![!\\])\[([^\[\]\n]+)\]\((<[^>\n]+>|(?:\\.|[^\\\s()]|\([^()\n]*\))+)(?:\s+"[^"\n]*")?\)|<(https?:\/\/[^\s<>]+)>/gi;
          const fragments = format(source.replace(tokens, (_, code, label, destination, url) => {
            const mono = !!code || /^`[^`]+`$/.test(label);
            const value = code || url || (mono ? label.slice(1, -1) : format(label));
            const href = url || destination?.replace(/^<(.+)>$/, '$1').replace(/\\([()])/g, '$1');
            spans.push({ value, href, mono });
            return '\0';
          })).split('\0');
          if (spans.length > 512 || fragments.length !== spans.length + 1) return null;
          const styles = [];
          let rendered = '', strong = false, italic = false;
          const append = fragment => {
            for (const part of fragment.split(/([\x01\x02])/)) {
              if (part === '\x01') strong = !strong;
              else if (part === '\x02') italic = !italic;
              else if (part) {
                if (strong || italic) styles.push({ start: rendered.length, end: rendered.length + part.length, strong, italic });
                rendered += part;
              }
            }
          };
          append(fragments[0]);
          for (const [i, span] of spans.entries()) {
            span.start = rendered.length;
            append(span.value);
            span.value = rendered.slice(span.start);
            const anchor = anchors.get(span.start);
            if (anchor && (span.value !== anchor.textContent ||
                !matchesAnchor(anchor, span.href || span.value, anchor === direct ? original : null))) return null;
            append(fragments[i + 1]);
            if (rendered.length > text.length) return null;
          }
          if (rendered !== text || strong || italic || styles.length > 512) return null;
          // Bare web URLs also have a real anchor and an icon. Allow no unaccounted
          // mirror links: even one missing icon can change every subsequent line break.
          for (const [start, anchor] of anchors) {
            const span = spans.find(item => item.start === start);
            if (span?.href) continue;
            const href = anchor.getAttribute('href');
            if (!/^https?:\/\//i.test(href) || href !== anchor.textContent ||
                !text.startsWith(href, start)) return null;
            if (span) span.href = href;
            else spans.push({ value: href, href, start });
          }
          spans.sort((a, b) => a.start - b.start);
          for (const [i, span] of spans.entries()) {
            const end = span.start + span.value.length;
            const next = spans[i + 1];
            if (next && next.start < end) return null;
            const adjacent = !locatorAtEnd.test(span.href || span.value) && locatorAtStart.exec(text.slice(end));
            if (adjacent && (!next || next.start >= end + adjacent[0].length)) {
              span.adjacent = adjacent[1];
              span.suffix = adjacent[0];
            }
          }
          return { spans, styles };
        };
        $${OpenCodeRuneMarkdownLayout.script}
        const openMarkdownHref = (href, adjacent) => {
          if (/^(?:[\\/]{2}|#|\?|\/(?:server|settings|new-session|chat)(?:[/?#]|$))/.test(href) ||
              (/^[a-z][\w.+-]*:/i.test(href) && !/^[a-z]:[\\/]/i.test(href) &&
                !/^[\w.-]+\.[\w-]+:L?\d+(?::\d+)?(?:-L?\d+)?$/i.test(href))) return;
          // Split locators and decode URL escapes exactly once on the JVM, as for Solid.
          openRuneFile(href + adjacent, '', false, true);
        };
        const openMarkdown = async (gesture, event, focused = null) => {
          const block = gesture.markdown;
          if (focused && !runeAnchorHref(focused).opaque) {
            // Rune preserves the actual URL on absolute and ./ or ../ links. A fresh activation
            // owns that exact href, including escapes, even if the description is out of date.
            if (!block.node.contains(focused) || !runeSameAnchorIdentity(gesture.identity, runeAnchorCandidate(focused))) return;
            const href = focused.getAttribute('href');
            const adjacent = !locatorAtEnd.test(href) && locatorAtStart.exec(focused.nextSibling?.nodeValue || '');
            openMarkdownHref(href, adjacent?.[1] || '');
            return;
          }
          const generation = linkIntent.generation;
          const source = await readMarkdownSource(block.session, block.message, block.type, block.part, AbortSignal.timeout(5000));
          if (typeof source !== 'string') return;
          const state = runeActivationState();
          if (generation !== linkIntent.generation || gesture.id !== state.generation ||
              gesture.route !== location.href || gesture.cancelled || !sameMarkdown(block, event) ||
              (!focused && window.getSelection()?.isCollapsed === false)) return;
          const anchor = focused || block.anchors[block.direct];
          const parsed = markdownSpans(source, block, anchor);
          if (!parsed) return;
          const { spans } = parsed;
          if (block.task) {
            // No text geometry or individual anchors on this mirror. The native link
            // cursor and one unique source run are both required.
            if (!block.pointer || spans.length !== 1) return;
            const [only] = spans;
            if (only.href) openMarkdownHref(only.href, only.adjacent || '');
            else if (only.value.length <= 512 && state.inlineCandidate?.(only.value)) {
              state.inlineCode(only.value + (only.adjacent || ''));
            }
            return;
          }
          if (!focused && !block.pointer && state.textReferences) {
            state.textReferences(block.text, spans);
          }
          const span = focused ? spans.find(item => item.start === anchorOffset(block.node, focused)) :
            markdownHit(block, parsed, { clientX: gesture.x, clientY: gesture.y }, event);
          if (!span) return;
          const adjacent = span.adjacent || '';
          if (!span.href) {
            if (!state.inlineCode) {
              // An explicit file link hid a clickable inline path. Return this verified
              // hit to the original live canvas, never to the overlapping HTML anchor.
              if (!focused && span.mono && block.pointer && event.isTrusted && event.pointerType === 'mouse') {
                const point = { pointerId: event.pointerId, pointerType: 'mouse', isPrimary: true,
                  clientX: event.clientX, clientY: event.clientY, button: 0, bubbles: true, cancelable: true };
                runeCanvasPointer(state, block.canvas, 'pointerdown', { ...point, buttons: 1 });
                runeCanvasPointer(state, block.canvas, 'pointerup', point);
              }
              return;
            }
            if (focused || span.value.length > 512 ||
                (!block.pointer && !span.reference && !state.inlineCandidate(span.value)) ||
                /^(?:[a-z][\w+.-]*:\/\/|[\\/]{2})/i.test(span.value)) return;
            const ref = (span.reference || span.value) + adjacent;
            if (ref.endsWith('/')) openRuneFile(ref, '', true, true);
            else state.inlineCode(ref);
            return;
          }
          const link = block.anchors.find(a => anchorOffset(block.node, a) === span.start && a.textContent === span.value);
          if (!link || (focused && focused !== link) || link.getAttribute('aria-disabled') === 'true') return;
          if (link === anchor && !runeSameAnchorIdentity(gesture.identity, runeAnchorCandidate(link))) return;
          if (state.externalTarget?.(link)) {
            state.openExternal(runeAnchorHref(link).raw);
          } else if (!state.openExternal && runeAnchorHref(link).external && event?.isTrusted) {
            // External integration is off. Activate only the exact live native web link.
            linkIntent.nativeDisclosure = link;
            try { link.click(); } finally { linkIntent.nativeDisclosure = null; }
          } else if (localMarkdownLink(link)) {
            openMarkdownHref(runeAnchorHref(link).opaque ? span.href : link.getAttribute('href'), adjacent);
          }
        };
        """
            .trimIndent()
}
