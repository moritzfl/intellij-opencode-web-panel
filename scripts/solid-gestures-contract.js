// Real transcript targets on 1.x and CLI Solid. Track native click delivery at the
// element, before the SPA can change tabs or replace the transcript under test.
async (first, { origin, workspace, authorization, serverKey, snippets, version, classicSessionID }) => {
  const context = await first.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, serviceWorkers: 'block',
  });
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
    await page.goto(`${origin}/server/${serverKey}/session/${id}`);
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
  } finally { await context.close(); }
}
