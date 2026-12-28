async (openContext, { origin, workspace, snippets }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const setup = await openContext();
  let id;
  try {
    const created = await setup.request.post(`${origin}/api/session`, {
      data: { title: 'Rune open contract', location: { directory: workspace } },
    });
    assert(created.ok(), `Rune open session creation failed: ${created.status()}`);
    const session = (await created.json()).data;
    const suffix = Date.now().toString(36);
    id = session.id + 'open' + suffix;
    const now = Date.now();
    const imported = await setup.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id, title: 'Rune open contract' }, messages: [
        { id: `msg_open_user_${suffix}`, type: 'user', text: 'Open fixture', time: { created: now } },
        { id: `msg_open_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, finish: 'stop',
          time: { created: now + 1, completed: now + 2 },
          content: [{ type: 'text', text: '[external](https://example.com)' }] },
        { id: `msg_open_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
      ] },
    });
    assert(imported.ok(), `Rune open transcript import failed: ${await imported.text()}`);
  } finally {
    await setup.close();
  }

  const evidence = [];
  for (const scenario of ['pointerup-after-cleanup', 'microtask-owned-open']) {
    const context = await openContext({ viewport: { width: 1500, height: 1000 } });
    await context.addInitScript(() => {
      window.__nativeOpenCalls = [];
      window.open = (...args) => {
        window.__nativeOpenCalls.push(args);
        return 'native';
      };
    });
    await context.route('https://example.com/**', route => route.fulfill({
      status: 200, contentType: 'text/html', body: 'external',
    }));
    const pointer = await context.newPage();
    try {
      await pointer.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await pointer.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      const anchor = pointer.locator('[data-rune-a11y] a[href="https://example.com"]').first();
      await anchor.waitFor({ timeout: 30000 });
      await pointer.evaluate(() => {
        window.__externalCalls = [];
        window.__fileCalls = [];
        window.__eventTypes = [];
        for (const type of ['pointerdown', 'pointerup', 'click']) {
          window.addEventListener(type, () => window.__eventTypes.push(type), true);
        }
      });
      await pointer.evaluate(snippets.runeFiles);
      await pointer.evaluate(snippets.runeExternal);
      await pointer.evaluate(() => {
        const pluginOpen = window.open;
        window.__openAttempts = [];
        window.open = (...args) => {
          window.__openAttempts.push(args[0]);
          return pluginOpen.apply(window, args);
        };
      });
      if (scenario === 'microtask-owned-open') {
        await pointer.evaluate(() => {
          window.addEventListener('pointerdown', () => {
            queueMicrotask(() => window.open('https://example.com/microtask', '_blank'));
          }, { capture: true, once: true });
        });
      }
      // The mirror can rebuild the link, which leaves it without a box for a moment.
      let box = await anchor.boundingBox();
      for (let attempt = 0; !box && attempt < 50; attempt++) {
        await pointer.waitForTimeout(100);
        box = await anchor.boundingBox();
      }
      assert(box, `Rune link never had a position: ${scenario}`);
      // A rebuilt mirror can consume a gesture without producing a click (the rebuilt
      // node replaces the one under the pointer between down and up). Retry the whole
      // gesture a bounded number of times instead of failing the suite on CI hiccups.
      let clicked = false;
      for (let attempt = 0; attempt < 3 && !clicked; attempt++) {
        const fresh = await anchor.boundingBox();
        if (!fresh) break;
        await pointer.mouse.move(fresh.x + fresh.width / 2, fresh.y + fresh.height / 2);
        await pointer.mouse.down();
        if (scenario === 'pointerup-after-cleanup') {
          await pointer.waitForFunction(() =>
            window.__opencodeIntellijRuneActivationState?.dispatch === null,
            null, { timeout: 30000 }).catch(error => { throw new Error(`rune-open ${scenario} wait 1: ${error.message}`); });
        } else {
          await pointer.waitForFunction(() =>
            window.__openAttempts.includes('https://example.com/microtask'),
            null, { timeout: 30000 }).catch(error => { throw new Error(`rune-open ${scenario} wait 2: ${error.message}`); });
        }
        await pointer.mouse.up();
        try {
          await pointer.waitForFunction(() =>
            window.__eventTypes.includes('click') &&
            window.__externalCalls.includes('https://example.com'),
            null, { timeout: 15000 });
          clicked = true;
        } catch (error) {
          if (attempt === 2) {
            throw new Error(`rune-open ${scenario} wait 3: ${error.message}`);
          }
          await pointer.evaluate(() => {
            window.__eventTypes = [];
            window.__externalCalls = [];
          });
        }
      }
      assert(clicked, `Rune ${scenario} gesture never produced a click`);
      // Finish the click task, its default action, and pending microtasks before exact totals.
      await pointer.evaluate(() => new Promise(resolve =>
        requestAnimationFrame(() => requestAnimationFrame(resolve))));
      if (scenario === 'pointerup-after-cleanup') {
        await pointer.evaluate(() => window.open('https://example.com/independent', '_blank'));
        await pointer.waitForFunction(() =>
          window.__externalCalls.includes('https://example.com/independent') &&
          window.__openAttempts.includes('https://example.com/independent'),
          null, { timeout: 30000 }).catch(error => { throw new Error(`rune-open ${scenario} wait 4: ${error.message}`); });
      }
      const outcome = await pointer.evaluate(() => ({
        calls: window.__externalCalls.slice(),
        files: window.__fileCalls.map(call => call.href),
        native: window.__nativeOpenCalls.map(args => args[0]),
        attempts: window.__openAttempts.slice(),
        events: window.__eventTypes.slice(),
      }));
      outcome.pages = context.pages().filter(candidate => candidate !== pointer)
        .map(candidate => candidate.url());
      const expected = scenario === 'pointerup-after-cleanup' ? {
        calls: ['https://example.com', 'https://example.com/independent'],
        files: [],
        native: [],
        attempts: ['https://example.com/independent'],
        events: ['pointerdown', 'pointerup', 'click'],
        pages: [],
      } : {
        calls: ['https://example.com'],
        files: [],
        native: [],
        attempts: ['https://example.com/microtask'],
        events: ['pointerdown', 'pointerup', 'click'],
        pages: [],
      };
      assert(JSON.stringify(outcome) === JSON.stringify(expected),
        `Rune ${scenario} ownership was wrong: ${JSON.stringify({ outcome, expected })}`);
      evidence.push({ scenario, outcome });
    } finally {
      await context.close();
    }
  }
  return ['OCWP_BROWSER_CONTRACT_OK', JSON.stringify(evidence)];
}
