// Rune updates aria-expanded before the following rows finish sliding. Sample each press
// independently, even when clicking a disclosure twice or after the mirror was rebuilt.
async (page, key) => {
  const handle = await page.waitForFunction(key => {
    const nodes = [...document.querySelectorAll('[data-rune-a11y] button')]
      .filter(b => b._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith(key));
    if (nodes.length !== 1) return false;
    const row = nodes[0], r = row.getBoundingClientRect();
    const x = r.left + r.width / 2, y = r.top + r.height / 2;
    if (!r.width || !r.height || !document.elementFromPoint(x, y)?.matches('canvas[data-rune-canvas]')) return false;
    const current = [key, x, y, r.width, r.height, row.getAttribute('aria-expanded')].join('|');
    const previous = window.__buttonPoint;
    if (previous?.key !== current || previous.node !== row) {
      window.__buttonPoint = { key: current, node: row, time: performance.now(), frames: 1 };
      return false;
    }
    if (++previous.frames < 4 || performance.now() - previous.time < 80) return false;
    delete window.__buttonPoint;
    return { x, y, expanded: row.getAttribute('aria-expanded') };
  }, key, { timeout: 10000 }).catch(async error => {
    const buttons = await page.evaluate(() => [...document.querySelectorAll(
      '[id^="scroll-ses_"] button, #review-tree-rows button',
    )].slice(0, 24).map(b => [b._a11yPath?.slice(-80), Math.round(b.getBoundingClientRect().y)]));
    throw new Error(`No stable Rune button for ${key}: ${JSON.stringify(buttons)}`, { cause: error });
  });
  try { return await handle.jsonValue(); } finally { await handle.dispose(); }
}
