package de.moritzf.opencodewebpanel.browser.rune

import org.intellij.lang.annotations.Language

/**
 * Source and hit evidence for assistant Markdown flattened by Rune's canvas accessibility mirror.
 */
internal object OpenCodeRuneMarkdown {
    @Language("JavaScript")
    val script =
        $$"""
        const markdownBlock = (node) => {
          const path = node?._a11yPath || '';
          const match = /\/timeline\/t-(msg_[\w-]+)-(\d+)\/#\d+\/t-\1-\2-markdown\/(?:g\d+\/c\d+\/)?b(\d+)(\/.*)?$/.exec(path);
          if (!match || path.includes('/card/')) return null;
          const session = node.closest('section[id^="scroll-ses_"]')?.id.slice(7);
          const query = new URLSearchParams(location.search);
          if (!/^ses_[\w-]+$/.test(session || '') ||
              query.getAll('session').length > 1 || (query.has('session') && query.get('session') !== session) ||
              !node.textContent || node.textContent.length > 16384) return null;
          // Early 2.6 flattens a whole task item into one read-only checkbox. Later
          // versions expose its text separately and key the small checkbox /control.
          const task = node.matches('button[role=checkbox][aria-readonly=true]');
          if (task && !/\/i\d+$/.test(path)) return null;
          return { node, path, session, message: match[1], part: Number(match[2]), task,
            index: match[4] ? null : Number(match[3]), text: node.textContent, markup: node.innerHTML,
            rect: node.getBoundingClientRect() };
        };
        const markdownAnchor = anchor => {
          if (!anchor?.matches?.('a[href]') || anchor.getAttribute('aria-disabled') === 'true') return null;
          const value = runeAnchorHref(anchor);
          if (value.external || (value.opaque && !anchor._opaqueLink) ||
              (!value.opaque && !/^(?:\.{0,2}\/|[a-z]:[\\/])/i.test(value.href))) return null;
          return markdownBlock(anchor.closest('p,h1,h2,h3,h4,h5,h6'));
        };
        const markdownAt = (event, anchor) => {
          if (!(event.target?.matches?.('canvas[data-rune-canvas]') || anchor?.contains(event.target)) ||
              (anchor && !markdownAnchor(anchor)) ||
              (!anchor && !runeActivationState().inlineCode)) return null;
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
          // A modal, menu, or overlaid button takes precedence over the underlying transcript.
          for (const control of root.querySelectorAll(runeControlSelector)) {
            if (found.node.contains(control) || !runePointInRect(control.getBoundingClientRect(), event)) continue;
            if (runePointInTarget(control, event)) return null;
          }
          return found;
        };
        const sameMarkdown = (block, event) => {
          const node = block.node;
          if (!node.isConnected || node._a11yPath !== block.path || node.innerHTML !== block.markup ||
              node.closest('section[id^="scroll-ses_"]')?.id !== 'scroll-' + block.session ||
              (event && !runePointInTarget(node, event))) return false;
          const rect = node.getBoundingClientRect();
          return ['left', 'top', 'width', 'height'].every(key => Math.abs(rect[key] - block.rect[key]) < 1);
        };
        // The canvas updates its cursor during pointerdown even for a press without a preceding
        // hover. Rune activates on pointerup. Let text selection and modified gestures through.
        const claimMarkdown = (gesture, event) => {
          const block = gesture.markdown;
          if (gesture.moved ||
              !(event.target.matches?.('canvas[data-rune-canvas]') || gesture.anchor?.contains(event.target)) ||
              window.getSelection()?.isCollapsed === false) return false;
          block.pointer = event.target.style.cursor === 'pointer';
          block.claimed = block.pointer || !!gesture.anchor;
          // A path may be plain text while Rune's own existence check is pending. For passive
          // clicks, check the source after click without taking pointerup from text selection.
          block.passive = !block.claimed && !block.task && !!runeActivationState().inlineCode &&
            (/[.\\/]/.test(block.text) || /\b(?:Makefile|Dockerfile|LICENSE|README)\b/.test(block.text));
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
        const matchesAnchor = (anchor, href) => {
          const raw = anchor.getAttribute('href');
          if (raw !== '#') return raw === href;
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
        const markdownSpans = (source, block) => {
          if (typeof source !== 'string' || source.length > 262144) return null;
          const { node, text } = block;
          const anchors = new Map([...node.querySelectorAll('a[href]')].map(a => [anchorOffset(node, a), a]));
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
          const plain = value => value.replace(/(\*\*|~~|__)(.+?)\1/g, '$2')
            .replace(/(?<!\w)([*_])([^\s*_](?:[^*_]*?[^\s*_])?)\1(?!\w)/g, '$2')
            .replace(/\\([\\`*_[\]()|])/g, '$1');
          let result = null;
          for (const paragraph of simple ? [paragraphs[block.index]] : paragraphs) {
            if (!paragraph || paragraph.length < text.length || paragraph.length > 65536) continue;
            const local = parseRuns(paragraph, plain, text, anchors);
            if (!local) continue;
            if (result && JSON.stringify(result) !== JSON.stringify(local)) return null;
            result = local;
          }
          return result;
        };
        const parseRuns = (source, plain, text, anchors) => {
          // Keep the content of links and code out of the emphasis parser, but match formatting
          // across a complete run (for example **`README.md`** and *see [doc](README.md)*).
          if (source.includes('\0')) return null;
          const spans = [];
          const tokens = /(?<!\\)`([^`\n]+)`|(?<![!\\])\[([^\[\]\n]+)\]\((<[^>\n]+>|(?:\\.|[^\\\s()]|\([^()\n]*\))+)(?:\s+"[^"\n]*")?\)/g;
          const fragments = plain(source.replace(tokens, (_, code, label, destination) => {
            const value = code || plain(label).replace(/`([^`]+)`/g, '$1');
            const href = destination?.replace(/^<(.+)>$/, '$1').replace(/\\([()])/g, '$1');
            spans.push({ value, href, mono: !href || /^`[^`]+`$/.test(label) });
            return '\0';
          })).split('\0');
          if (spans.length > 512 || fragments.length !== spans.length + 1) return null;
          let rendered = fragments[0];
          for (const [i, span] of spans.entries()) {
            span.start = rendered.length;
            const anchor = anchors.get(span.start);
            if (anchor && (!span.href || span.value !== anchor.textContent || !matchesAnchor(anchor, span.href))) return null;
            rendered += span.value + fragments[i + 1];
            if (rendered.length > text.length) return null;
          }
          if (rendered !== text) return null;
          for (const span of spans) {
            const end = span.start + span.value.length;
            const adjacent = !locatorAtEnd.test(span.href || span.value) && locatorAtStart.exec(text.slice(end));
            if (adjacent && !spans.some(next => next.start >= end && next.start < end + adjacent[0].length)) {
              span.adjacent = adjacent[1];
              span.suffix = adjacent[0];
            }
          }
          return spans;
        };
        // Rune draws padded monospace runs but the mirror uses the paragraph's proportional
        // font for everything. A DOM Range on the original text can hit the neighboring file.
        // Measure the source-confirmed runs in an inert copy using Rune's own loaded fonts.
        const markdownHit = (block, spans, down, up) => {
          const { node, text, rect } = block;
          const sample = node.cloneNode(false);
          sample.removeAttribute('id');
          sample.inert = true;
          sample.style.cssText += ';position:fixed;left:0;top:0;visibility:hidden;pointer-events:none;' +
            'width:' + rect.width + 'px;height:auto;';
          const font = parseFloat(runeStyle(node)?.fontSize);
          const readable = font === 14.5 || font === 13.5;
          let start = 0;
          for (const span of spans) {
            const run = document.createElement('span');
            const value = document.createElement('span');
            if (span.mono) value.style.cssText = 'font-family:var(--rune-mono,monospace);' +
              (readable ? 'font-size:92%;font-weight:400;padding-inline:3.5px;' : 'font-weight:530;padding-inline:4px;') +
              'display:inline-block;max-width:100%;overflow-wrap:anywhere;';
            value.textContent = span.value;
            run.append(value, span.suffix || '');
            sample.append(text.slice(start, span.start), run);
            start = span.start + span.value.length + (span.suffix?.length || 0);
          }
          sample.append(text.slice(start));
          node.parentNode.append(sample);
          try {
            const bounds = sample.getBoundingClientRect();
            if (Math.abs(bounds.height - rect.height) > 2) return null;
            const matches = spans.filter((span, i) => [...sample.children[i].getClientRects()].some(box => {
              const left = rect.left + box.left - bounds.left;
              const top = rect.top + box.top - bounds.top;
              return [down, up].every(point => point.clientX >= left && point.clientX <= left + box.width &&
                point.clientY >= top && point.clientY <= top + box.height);
            }));
            return matches.length === 1 ? matches[0] : null;
          } finally {
            sample.remove();
          }
        };
        const openMarkdownHref = (href, adjacent) => {
          if (/^(?:[\\/]{2}|#|\?|\/(?:server|settings|new-session|chat)(?:[/?#]|$))/.test(href) ||
              (/^[a-z][\w.+-]*:/i.test(href) && !/^[a-z]:[\\/]/i.test(href) &&
                !/^[\w.-]+\.[\w-]+:L?\d+(?::\d+)?(?:-L?\d+)?$/i.test(href))) return;
          // Split locators and decode URL escapes exactly once on the JVM, as for Solid.
          openRuneFile(href + adjacent, '', false, true);
        };
        const openMarkdown = async (gesture, event, focused = null) => {
          const block = gesture.markdown;
          const anchor = focused || gesture.anchor;
          if (anchor && !runeAnchorHref(anchor).opaque) {
            // Rune preserves the actual URL on absolute and ./ or ../ links. A fresh activation
            // owns that exact href, including escapes, even if the description is out of date.
            if (!block.node.contains(anchor) || !runeSameAnchorIdentity(gesture.identity, runeAnchorCandidate(anchor)) ||
                (event && !runePointInTarget(anchor, event))) return;
            const href = anchor.getAttribute('href');
            const adjacent = !locatorAtEnd.test(href) && locatorAtStart.exec(anchor.nextSibling?.nodeValue || '');
            openMarkdownHref(href, adjacent?.[1] || '');
            return;
          }
          const generation = linkIntent.generation;
          const response = await fetch('/api/session/' + block.session + '/message/' + block.message,
            { signal: AbortSignal.timeout(5000), redirect: 'error', headers: { accept: 'application/json' } });
          if (!response.ok) return;
          const json = await response.json();
          const message = json.data || json;
          if (message.id !== block.message || message.type !== 'assistant') return;
          const state = runeActivationState();
          if (generation !== linkIntent.generation || gesture.id !== state.generation ||
              gesture.route !== location.href || gesture.cancelled || !sameMarkdown(block, event) ||
              (!focused && window.getSelection()?.isCollapsed === false)) return;
          const part = message.content?.filter(part => part.type === 'text')[block.part];
          const spans = markdownSpans(part?.text, block);
          if (!spans) return;
          if (block.task) {
            // No text geometry or individual anchors on this mirror. The native link
            // cursor and one unique source run are both required.
            if (!block.pointer || spans.length !== 1) return;
            const [only] = spans;
            if (only.href) openMarkdownHref(only.href, only.adjacent || '');
            else if (only.value.length <= 512 && state.inlineCandidate(only.value)) {
              state.inlineCode(only.value + (only.adjacent || ''));
            }
            return;
          }
          if (!focused && !block.pointer && state.textReferences) {
            state.textReferences(block.text, spans);
          }
          const span = focused ? spans.find(item => item.start === anchorOffset(block.node, focused)) :
            markdownHit(block, spans, { clientX: gesture.x, clientY: gesture.y }, event);
          if (!span) return;
          const adjacent = span.adjacent || '';
          if (!span.href) {
            if (focused || !state.inlineCode || span.value.length > 512 ||
                (!block.pointer && !span.reference && !state.inlineCandidate(span.value)) ||
                /^(?:[a-z][\w+.-]*:\/\/|[\\/]{2})/i.test(span.value)) return;
            const ref = (span.reference || span.value) + adjacent;
            if (ref.endsWith('/')) openRuneFile(ref, '', true, true);
            else state.inlineCode(ref);
            return;
          }
          const anchors = [...block.node.querySelectorAll('a[href]')].filter(anchor =>
            anchorOffset(block.node, anchor) === span.start && anchor.textContent === span.value);
          if (anchors.length !== 1 || (focused && focused !== anchors[0]) || !markdownAnchor(anchors[0])) return;
          openMarkdownHref(span.href, adjacent);
        };
        """
            .trimIndent()
}
