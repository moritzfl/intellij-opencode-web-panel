package de.moritzf.opencodewebpanel.browser.rune

import org.intellij.lang.annotations.Language

/** Reconstruct Rune's painted Markdown runs without changing the live accessibility mirror. */
internal object OpenCodeRuneMarkdownLayout {
    @Language("JavaScript")
    val script =
        $$"""
        // Rune implements each side of a code pill as two narrow no-break spaces.
        // It sizes them at body weight, then applies surrounding bold to the spaces
        // (but not the code). Even a fractional difference can wrap the next file.
        const strongCodePadding = (style, size, weight, padding) => {
          const context = document.createElement('canvas').getContext('2d');
          const width = weight => {
            context.font = weight + ' ' + size + 'px ' + style.fontFamily;
            return context.measureText('\u202f\u202f').width;
          };
          // As in Rune, refine once for fonts whose optical size changes the glyph advance.
          for (let i = 0; i < 2; i++) size *= padding / width(style.fontWeight);
          return width(weight);
        };
        const markdownHit = (block, { spans, styles }, down, up) => {
          if (!spans.length || spans.length > 512) return null;
          const { node, text, rect } = block;
          const style = runeStyle(node);
          const font = parseFloat(style?.fontSize);
          const line = parseFloat(style?.lineHeight);
          if (!(font > 0 && line > 0)) return null;
          const readable = [13.5, 14.5, 15.5, 16, 18].includes(font);
          const bold = readable ? '600' : '670';
          const padding = readable ? 3.5 : 4;
          const sample = node.cloneNode(false);
          sample.removeAttribute('id');
          sample.inert = true;
          sample.style.cssText += ';position:fixed;left:0;top:0;visibility:hidden;pointer-events:none;' +
            'width:' + rect.width + 'px;height:auto;';
          // Rune 2.6.7 overrides one longhand of a var() font shorthand. Chromium then serializes
          // the other longhands as empty, so the clone silently loses the paragraph's font.
          for (const key of ['fontFamily', 'fontSize', 'fontStyle', 'fontWeight', 'lineHeight']) {
            sample.style[key] = style[key];
          }
          // A single painted line has no wrap points. Chromium's fractional glyph
          // rounding must not move its last word to a nonexistent second line.
          if (Math.abs(rect.height - line) < 1) sample.style.whiteSpace = 'pre';
          if (readable) sample.style.fontFeatureSettings = '"cv05" 1';
          let start = 0, index = 0, boldPadding;
          const appendUntil = (parent, end, mono = false) => {
            while (start < end) {
              const mark = styles[index];
              if (!mark || mark.start > start) {
                const next = mark ? Math.min(mark.start, end) : end;
                parent.append(text.slice(start, next));
                start = next;
              } else {
                const part = document.createElement('span');
                if (mark.strong && !mono) part.style.fontWeight = bold;
                if (mark.italic) part.style.fontStyle = 'italic';
                part.textContent = text.slice(start, Math.min(mark.end, end));
                parent.append(part);
                start += part.textContent.length;
                if (start === mark.end) index++;
              }
            }
          };
          const runs = spans.map(span => {
            appendUntil(sample, span.start);
            const run = document.createElement('span');
            const value = document.createElement('span');
            if (span.mono) {
              // Keep punctuation attached to inline code. An inline-block introduces
              // an extra line break before a trailing comma or colon.
              // Keep the body line box. In readable mode the smaller code font's
              // different baseline otherwise adds an extra pixel per line.
              value.style.cssText = 'font-family:var(--rune-mono,monospace);unicode-bidi:isolate;direction:ltr;line-height:1;' +
                (readable ? 'font-size:92%;font-weight:400;' : 'font-weight:530;');
              if (!span.href) {
                const strong = styles[index]?.start === start && styles[index].strong;
                if (strong) boldPadding ??= strongCodePadding(style, font, bold, padding);
                value.style.paddingInline = (strong ? boldPadding : padding) + 'px';
              }
            } else if (/^https?:\/\//i.test(span.href)) {
              run.style.marginInlineStart = '18px'; // 14px site icon plus 4px gap
            }
            appendUntil(value, span.start + span.value.length, span.mono);
            run.append(value);
            appendUntil(run, start + (span.suffix?.length || 0));
            sample.append(run);
            return run;
          });
          appendUntil(sample, text.length);
          node.parentNode.append(sample);
          try {
            const bounds = sample.getBoundingClientRect();
            if (Math.abs(bounds.height - rect.height) > 2) return null;
            const matches = spans.filter((span, i) => [...runs[i].getClientRects()].some(box => {
              if (box.width <= 0) return false;
              const left = rect.left + box.left - bounds.left;
              // A link occupies the full painted line, including its leading.
              const row = Math.floor((box.top - bounds.top + box.height / 2) / line);
              const top = rect.top + row * line;
              return [down, up].every(point => point.clientX >= left && point.clientX < left + box.width &&
                point.clientY >= top && point.clientY < top + line);
            }));
            return matches.length === 1 ? matches[0] : null;
          } finally {
            sample.remove();
          }
        };
        """
            .trimIndent()
}
