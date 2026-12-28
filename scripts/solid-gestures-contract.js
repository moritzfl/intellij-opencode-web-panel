// Real transcript targets on 1.x and CLI Solid. Track native click delivery at the
// element, before the SPA can change tabs or replace the transcript under test.
async (openContext, { origin, workspace, serverKey, snippets, version, classicSessionID }) => {
  const context = await openContext({ viewport: { width: 1540, height: 920 } });
  const page = await context.newPage();
  page.setDefaultTimeout(15000);
  const assert = (ok, text) => { if (!ok) throw new Error(text); };
  try {
    let id = classicSessionID;
    if (!id) {
      const location = { directory: workspace };
      const result = await page.request.post(origin + '/api/session', { data: { location, title: 'Local gestures' } });
      assert(result.ok(), `Session creation failed: ${result.status()}`);
      const { data } = await result.json();
      id = data.id + 'gestures';
      const endpoint = version[1] === 0 && version[2] < 4 ? '/api/session/import' : '/api/experimental/session/import';
      const now = Date.now();
      const imported = await page.request.post(origin + endpoint, { data: {
        location, info: { ...data, id }, messages: [
          { id: 'msg_pointer_user', type: 'user', text: 'Review', time: { created: now } },
          { id: 'msg_pointer_answer', type: 'assistant', agent: 'build', model: { providerID: 'fixture', id: 'test' },
            finish: 'stop', time: { created: now + 1, completed: now + 2 },
            content: [{ type: 'text', text: 'See `src/Main.kt`:L1 and [README](README.md).' }] },
          { id: 'msg_pointer_idle', type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
        ],
      } });
      assert(imported.ok(), `Gesture import failed: ${imported.status()}`);
    }
    // A queued JCEF injection can land in the next document before <html> exists.
    // Exercise that installation and the normal post-load retry on the same real gestures.
    await page.addInitScript({ content: `
      if (window === window.top && location.origin === ${JSON.stringify(origin)}) {
        ${snippets.diffs}
        ${snippets.files}
        window.__navigationReady = true;
      }
    ` });
    await page.goto(`${origin}/server/${serverKey}/session/${id}`);
    assert(await page.evaluate(() => window.__navigationReady), 'Solid navigation failed at document start');
    const user = classicSessionID ? 'msg_review_2_user' : 'msg_pointer_user';
    const markdown = page.locator(`[data-message-id="${user}"] [data-component="markdown"]`);
    await markdown.locator('code').waitFor();
    await page.evaluate(() => {
      window.__codeCalls = []; window.__fileCalls = []; window.__diffCalls = [];
      window.__sourceReads = 0; window.__nativeClicks = 0;
      const fetch = window.fetch;
      window.fetch = function(url, init) {
        if (init?.redirect === 'error' && String(url).includes('/message/')) window.__sourceReads++;
        return fetch.apply(this, arguments);
      };
    });
    for (const script of [snippets.diffs, snippets.files, snippets.code]) await page.evaluate(script);
    for (const selector of ['code', 'a']) {
      const target = markdown.locator(selector).first();
      await target.evaluate(node => node.addEventListener('click', event => {
        window.__nativeClicks++;
        event.preventDefault();
        event.stopImmediatePropagation();
      }, true));
      const state = () => page.evaluate(() => [
        window.__nativeClicks, window.__sourceReads, window.__codeCalls.length, window.__fileCalls.length, window.__diffCalls.length,
      ]);
      const before = await state();
      for (const key of ['Alt', 'Control', 'Meta', 'Escape']) {
        await target.hover();
        await page.mouse.down();
        await page.keyboard.press(key);
        await page.mouse.up();
      }
      const cases = ['modified click', 'no release', 'cancel', 'drag', 'changed owner', 'changed label', 'changed line'];
      await target.evaluate((node, cases) => {
        const owner = node.closest('[data-message-id]'), message = owner.getAttribute('data-message-id');
        const label = node.firstChild, adjacent = node.nextSibling;
        const init = { pointerId: 55, pointerType: 'mouse', isPrimary: true, button: 0,
          bubbles: true, composed: true, cancelable: true };
        for (const test of cases) {
          node.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1, altKey: test === 'modified click' }));
          if (test === 'modified click') { node.click(); continue; }
          if (test === 'changed owner') owner.setAttribute('data-message-id', 'msg_another');
          const edit = test === 'changed label' ? label : test === 'changed line' ? adjacent : null;
          if (edit && edit.nodeType !== Node.TEXT_NODE) throw new Error(`Missing ${test} fixture`);
          const saved = edit?.data;
          if (edit) edit.data = test === 'changed line' ? ':L77' : 'other.kt';
          if (test === 'drag') node.dispatchEvent(new DragEvent('dragstart', init));
          if (test !== 'no release') node.dispatchEvent(new PointerEvent(test === 'cancel' ? 'pointercancel' : 'pointerup', init));
          node.dispatchEvent(new PointerEvent('click', { ...init, detail: 1 }));
          if (edit) edit.data = saved;
          if (test === 'changed owner') owner.setAttribute('data-message-id', message);
        }
      }, cases);
      const after = await state();
      assert(after[0] === before[0] + 4 + cases.length && after.slice(1).join() === before.slice(1).join(),
        `Solid ${selector} press lost native delivery or reached the IDE: ${before} → ${after}`);
      // pointercancel must never contaminate the next independent detail-zero activation.
      await target.evaluate(node => {
        const init = { bubbles: true, cancelable: true, pointerId: 54, pointerType: 'mouse', isPrimary: true };
        node.dispatchEvent(new PointerEvent('pointerdown', init));
        node.dispatchEvent(new PointerEvent('pointercancel', init));
        node.click();
      });
      await page.waitForFunction(selector => selector === 'a' ? window.__fileCalls.length : window.__codeCalls.length, selector);
      await target.click();
      await page.waitForFunction(selector => (selector === 'a' ? window.__fileCalls : window.__codeCalls).length === 2, selector);
    }
    // The file listener can stop propagation before code's capture listener. The next
    // independent activation must not inherit anything from the last physical click.
    await markdown.locator('code').first().evaluate(node => node.click());
    assert(await page.evaluate(() => window.__codeCalls.length === 3 && window.__fileCalls.length === 2),
      'Solid file click contaminated the next code activation');
    assert(await page.evaluate(() => window.__fileCalls.every(call => call.href === 'README.md' && call.markdown) &&
      window.__codeCalls.every(ref => ref === 'src/Main.kt:L1') && !window.__diffCalls.length),
    'Solid gesture changed its original destination');

    const sidebar = page.locator('[data-slot="session-review-v2-sidebar"]:visible');
    const changes = sidebar.locator('[data-component="select-v2"]');
    const review = page.locator('[role="tabpanel"]:visible button:has(use[href="#opencode-v2-icon-review"])');
    if (!await changes.count() && !await review.count()) {
      await page.locator(classicSessionID ? 'button[aria-controls="review-panel"]:visible' :
        '[data-slot="session-review-toggle"]:visible').first().click();
    }
    await changes.or(review).first().waitFor();
    if (!await changes.count()) await review.first().click();
    const file = 'x\u202especial.md';
    const special = sidebar.locator(`[data-item-path="${file}"], [data-slot="file-tree-v2-row"][data-path="${file}"]`);
    await special.click({ modifiers: ['Alt'] });
    const name = page.locator('[data-slot="session-review-v2-file-name"]:visible').filter({ hasText: 'special.md' });
    await name.waitFor();
    assert(await name.textContent() === file, 'Native Review changed the literal title');
    // A selected row can change a frame before the preview. Neither handler may
    // reinterpret a conflicting title, an unmounted selection or two selected rows.
    const native = await special.evaluate(row => {
      const title = document.querySelector('[data-slot="session-review-v2-file-name"]');
      const root = row.getRootNode();
      const pierre = row.hasAttribute('data-item-path');
      const other = root.querySelector(pierre ? '[data-item-path="README.md"]' :
        '[data-slot="file-tree-v2-row"][data-path="README.md"]');
      const key = pierre ? 'aria-selected' : 'data-selected';
      const select = (el, active) => {
        if (pierre) el.setAttribute(key, String(active));
        else el.toggleAttribute(key, active);
      };
      let native = 0;
      const count = event => { native++; event.preventDefault(); event.stopImmediatePropagation(); };
      title.addEventListener('click', count, true);
      const text = title.firstChild, label = text.data;
      text.data = 'README.md';
      title.click();
      text.data = label;
      select(row, false);
      title.click();
      select(row, true);
      select(other, true);
      title.click();
      select(other, false);
      title.removeEventListener('click', count, true);
      return native;
    });
    assert(native === 3, 'Solid claimed a conflicting wide preview');
    await name.click();
    await page.waitForFunction(() => window.__diffCalls.length > 0);
    assert(await page.evaluate(file => window.__diffCalls.length === 1 && window.__fileCalls.length === 2 &&
      window.__diffCalls[0].filePath === file && window.__diffCalls[0].vcsMode === 'working', file),
    'Review preview lost a literal direction mark or delivered duplicate navigation');
  } finally { await context.close(); }
}
