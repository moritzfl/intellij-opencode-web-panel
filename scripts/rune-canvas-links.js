// Find Rune's actual painted link regions, in reading order. Its transparent accessibility
// text omits icons and monospace styling, so clicking the mirror's center can hit another link.
async (page, fragment, count, occurrence = 0) => {
  const points = await page.waitForFunction(({ fragment, count, occurrence }) => {
    const canvas = document.querySelector('canvas[data-rune-canvas]');
    const paragraph = [...document.querySelectorAll('[data-rune-a11y] p')]
      .filter(p => /(?:-markdown\/|\/bubble\/text-msg_)/.test(p._a11yPath || '') && !p._a11yPath.includes('/card/') &&
        p.textContent.includes(fragment))[occurrence];
    if (!canvas || !paragraph) return false;
    const rect = paragraph.getBoundingClientRect();
    const line = parseFloat(getComputedStyle(paragraph).lineHeight);
    if (!line || rect.top < 0 || rect.bottom > innerHeight) return false;
    const hits = [];
    for (let y = rect.top + line / 2; y < rect.bottom; y += line) {
      let start = null;
      for (let x = rect.left; x < rect.right + 2; x += 2) {
        if (x < rect.right) {
          canvas.dispatchEvent(new PointerEvent('pointermove', {
            pointerType: 'mouse', pointerId: 1, isPrimary: true, clientX: x, clientY: y,
            button: -1, bubbles: true, composed: true,
          }));
        }
        if (x < rect.right && canvas.style.cursor === 'pointer') {
          start ??= x;
        } else if (start !== null) {
          hits.push([(start + x) / 2, y]);
          start = null;
        }
      }
    }
    // Rune checks inline file existence asynchronously. Wait for all cursor regions.
    return hits.length === count && hits;
  }, { fragment, count, occurrence }, { polling: 150, timeout: 12000 });
  try { return await points.jsonValue(); } finally { await points.dispose(); }
}
