// The mirror replaces anchors during layout and can arm them on hover. Settle both
// the link and its actual pointer target before sending a single press.
async (page, selector) => {
  const sample = async () => {
    const handle = await page.waitForFunction(selector => {
      const links = document.querySelectorAll(`[data-rune-a11y] ${selector}`);
      const link = links.length === 1 ? links[0] : null;
      // The initial transcript can expose a link at its final coordinates. Rune replaces
      // that node when the turn heading appears, cancelling any press on the old link.
      const turn = link?.closest('[id^="scroll-ses_"]')?.querySelector('#turn-heading');
      const rect = turn && [...link.getClientRects()].find(r => r.width && r.height);
      if (rect) {
        const x = rect.left + rect.width / 2, y = rect.top + rect.height / 2;
        const hit = document.elementFromPoint(x, y);
        if (hit?.matches('canvas[data-rune-canvas]') || link.contains(hit)) {
          const previous = window.__linkPoint;
          if (previous?.link === link && previous.hit === hit && previous.x === x && previous.y === y &&
              previous.width === rect.width && previous.height === rect.height) {
            if (++previous.frames < 4 || performance.now() - previous.since < 80) return false;
            delete window.__linkPoint;
            return { x, y };
          }
          window.__linkPoint = { link, hit, x, y, width: rect.width, height: rect.height,
            frames: 1, since: performance.now() };
          return false;
        }
      }
      delete window.__linkPoint;
      return false;
    }, selector, { timeout: 30000 }).catch(error => {
      throw new Error(`No stable Rune link for ${selector}: ${error.message}`, { cause: error });
    });
    try { return await handle.jsonValue(); } finally { await handle.dispose(); }
  };
  let point = await sample();
  for (let i = 0; i < 3; i++) {
    await page.mouse.move(point.x, point.y);
    const hovered = await sample();
    if (point.x === hovered.x && point.y === hovered.y) return hovered;
    point = hovered;
  }
  throw new Error(`Rune link moved on hover: ${selector}`);
}
