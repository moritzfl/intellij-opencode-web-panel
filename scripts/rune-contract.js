async (openContext, { origin, workspace, fileWorkspace, fileSpecialNames, fileNestedSpecialName, snippets, paintedLinks, buttonPoint, hoverLink, suite }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  let step = 'setup';
  // Rows are re-keyed and move while the page is still loading; a press held across that is rejected.
  const settled = target => target.waitForFunction(() => {
    const rows = [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded]')]
      .map(b => b._a11yPath + '@' + Math.round(b.getBoundingClientRect().top)).join();
    const seen = window.__layout ||= { rows: '', since: 0 };
    if (seen.rows !== rows) Object.assign(seen, { rows, since: performance.now() });
    return performance.now() - seen.since > 750;
  });
  const visibleTextPoint = async (page, search, length = search.length) => page.evaluate(({ search, length }) => {
    const root = document.querySelector('[data-rune-a11y]');
    if (!root) throw new Error('Rune accessibility mirror is missing');
    if (!search) throw new Error('Visible text search must not be empty');
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      const node = walker.currentNode;
      const text = node.nodeValue || '';
      const parent = node.parentElement;
      const style = parent ? getComputedStyle(parent) : null;
      if (style && (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse')) {
        continue;
      }
      const clips = [{ left: 0, top: 0, right: innerWidth, bottom: innerHeight }];
      let hidden = false;
      for (let ancestor = parent; ancestor; ancestor = ancestor.parentElement) {
        const parentStyle = getComputedStyle(ancestor);
        if (parentStyle.display === 'none') { hidden = true; break; }
        if (!/(?:auto|scroll|hidden|clip|overlay)/.test(
          [parentStyle.overflow, parentStyle.overflowX, parentStyle.overflowY].join(' '))) continue;
        clips.push(ancestor.getBoundingClientRect());
      }
      if (hidden) continue;
      let at = text.indexOf(search);
      while (at >= 0) {
        const range = document.createRange();
        range.setStart(node, at); range.setEnd(node, at + length);
        const rect = Array.from(range.getClientRects()).map(current => clips.reduce((result, clip) => ({
          left: Math.max(result.left, clip.left), top: Math.max(result.top, clip.top),
          right: Math.min(result.right, clip.right), bottom: Math.min(result.bottom, clip.bottom),
          width: Math.min(result.right, clip.right) - Math.max(result.left, clip.left),
          height: Math.min(result.bottom, clip.bottom) - Math.max(result.top, clip.top),
        }), current)).find(current => current.width > 0 && current.height > 0);
        if (rect) return [rect.left + rect.width / 2, rect.top + rect.height / 2];
        at = text.indexOf(search, at + search.length);
      }
    }
    throw new Error(`Visible text not found: ${search}`);
  }, { search, length });
  const wideContext = () => openContext({ viewport: { width: 1500, height: 1000 } });
  const clickLink = async (page, selector, modifier) => {
    if (modifier) await page.keyboard.down(modifier);
    try {
      await hoverLink(page, selector);
      await page.mouse.down();
      await page.mouse.up();
    } finally {
      if (modifier) await page.keyboard.up(modifier);
    }
  };
  const context = await openContext();
  const errors = [];
  try {
    const rune = await context.newPage();
    rune.on('pageerror', error => errors.push(error.message));
    const created = await rune.request.post(`${origin}/api/session`, {
      data: { title: 'Rune contract', location: { directory: workspace } },
    });
    assert(created.ok(), `Rune session creation failed: ${created.status()}`);
    const session = (await created.json()).data;
    const suffix = Date.now().toString(36);
    const id = session.id + 'rune' + suffix;
    const userID = `msg_rune_user_${suffix}`;
    const editID = `call_rune_edit_${suffix}`;
    const writeID = `call_rune_write_${suffix}`;
    const patchID = `call_rune_patch_${suffix}`;
    const now = Date.now();
    const patch = (file, text) => `--- a/${file}\n+++ b/${file}\n@@ -1 +1 @@\n-old\n+${text}\n`;
    const tool = (toolID, name, path, text) => ({
      type: 'tool', id: toolID, name, time: { created: now + 1, completed: now + 2 },
      state: { status: 'completed', input: { path }, content: [{ type: 'text', text: 'Updated.' }],
        metadata: { files: [{ file: path, additions: 1, deletions: 1, status: 'modified', patch: patch(path, text) }] } },
    });
    const imported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { location: { directory: workspace }, info: { ...session, id, title: 'Rune diff contract' }, messages: [
        { id: userID, type: 'user', text: 'Rune fixture', time: { created: now } },
        { id: `msg_rune_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test', variant: 'high' }, finish: 'stop',
          time: { created: now + 1, completed: now + 2 }, snapshot: { files: ['src/Main.kt', 'README.md'] },
          content: [tool(editID, 'edit', 'src/Main.kt', 'edit'), tool(writeID, 'write', 'README.md', 'write'),
            tool(patchID, 'patch', 'src/Main.kt', 'patch'), { type: 'text', text: 'Rune complete. [Main.kt](src/Main.kt) [absolute](/src/Main.kt) [external](https://example.com) [lines](src/Main.kt#L2-L3), and src/Main.kt:L1.' },
            { type: 'text', text: 'Plain response.' }] },
        { id: `msg_rune_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
      ] },
    });
    assert(imported.ok(), `Rune transcript import failed: ${await imported.text()}`);
    // Each group uses a fresh transcript and only imports the fixtures it needs. Keep
    // commands bounded on CI machines that compile Rune's Wasm for every context.
    const modifierID = session.id + 'modifier' + suffix;
    const modifierUserID = `msg_modifier_user_${suffix}`;
    const modifierEditID = `call_modifier_edit_${suffix}`;
    const modifierWriteID = `call_modifier_write_${suffix}`;
    const modifierPatchID = `call_modifier_patch_${suffix}`;
    if (suite === 'rune-modifiers' || suite === 'rune-keyboard') {
      const modifierImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
        data: { location: { directory: workspace }, info: { ...session, id: modifierID, title: 'Rune modifier contract' }, messages: [
          { id: modifierUserID, type: 'user', text: 'Modifier fixture', time: { created: now + 50 } },
          { id: `msg_modifier_assistant_${suffix}`, type: 'assistant', agent: 'build',
            model: { providerID: 'test', id: 'test' }, time: { created: now + 51, completed: now + 52 },
            snapshot: { files: ['src/Edit.kt', 'README.md', 'src/Patch.kt'] },
            content: [tool(modifierEditID, 'edit', 'src/Edit.kt', 'edit'),
              tool(modifierWriteID, 'write', 'README.md', 'write'),
              tool(modifierPatchID, 'patch', 'src/Patch.kt', 'patch'),
              { type: 'text', text: 'Modifier response. [Edit.kt](src/Edit.kt)' }] },
          { id: `msg_modifier_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 53 } },
        ] },
      });
      assert(modifierImported.ok(), `Rune modifier transcript import failed: ${await modifierImported.text()}`);
      if (suite === 'rune-keyboard') {
        await runDispatchContractSuite();
        await runHeldPhysicalExternalSuite();
        await runHeldPhysicalKeyboardTransitionSuite();
        await runKeyboardLinkSuite();
        await runKeyboardMirrorSuite();
        await runKeyboardEdgeSuite();
        await runComposerKeyboardSuite();
        return;
      }
      await runModifierSuite('MacIntel', 'Meta', 'Control');
      await runModifierSuite('Linux x86_64', 'Control', 'Meta');
      await runModifierLinkSuite('MacIntel', 'Meta', 'Control');
      await runModifierLinkSuite('Linux x86_64', 'Control', 'Meta');
      await runLinkProvenanceSuite();
      await runScriptedExternalSuite();
      await runExternalGestureSuite();
      return;
    }
    const busyID = session.id + 'busy' + suffix;
    const busyImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: busyID, title: 'Rune busy fixture',
        time: { ...session.time, busy: now + 20, idle: undefined } }, messages: [
        { id: `msg_busy_user_${suffix}`, type: 'user', text: 'Busy start', time: { created: now + 21 } },
        { id: `msg_busy_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 22, completed: now + 23 },
          content: [{ type: 'text', text: 'Busy response' }] },
        { id: `msg_busy_latest_${suffix}`, type: 'user', text: 'Busy fixture', time: { created: now + 24 } },
      ] },
    });
    assert(busyImported.ok(), `Rune busy transcript import failed: ${await busyImported.text()}`);
    const busyInfoResponse = await rune.request.get(`${origin}/api/session/${busyID}`);
    assert(busyInfoResponse.ok(), `Rune busy session was not readable: ${busyInfoResponse.status()}`);
    const busyMessagesResponse = await rune.request.get(`${origin}/api/session/${busyID}/message`);
    const busyMessagesBody = await busyMessagesResponse.text();
    assert(busyMessagesResponse.ok() && busyMessagesBody.includes('Busy fixture'),
      `Rune busy messages were not imported: ${busyMessagesBody}`);
    const turnsID = session.id + 'turns' + suffix;
    const turnEditA = `call_turn_a_${suffix}`;
    const turnEditOld = `call_turn_old_${suffix}`;
    const turnEditNew = `call_turn_new_${suffix}`;
    const turnsImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { location: { directory: workspace }, info: { ...session, id: turnsID, title: 'Rune turn ownership' }, messages: [
        { id: `msg_turn_user_a_${suffix}`, type: 'user', text: 'First turn', time: { created: now + 70 } },
        { id: `msg_turn_assistant_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 71, completed: now + 72 },
          content: [tool(turnEditA, 'edit', 'src/Main.kt', 'first'), { type: 'text', text: 'First turn response.' }] },
        { id: `msg_turn_idle_a_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 73 } },
        { id: `msg_turn_user_b_${suffix}`, type: 'user', text: 'Second turn', time: { created: now + 80 } },
        { id: `msg_turn_assistant_b_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 81, completed: now + 82 },
          content: [tool(turnEditOld, 'edit', 'src/Main.kt', 'old'), tool(turnEditNew, 'edit', `${workspace}/src/Main.kt`, 'new'),
            { type: 'text', text: 'Second turn response.' }] },
        { id: `msg_turn_idle_b_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 83 } },
      ] },
    });
    assert(turnsImported.ok(), `Rune turn-ownership transcript import failed: ${await turnsImported.text()}`);
    step = 'boot';
    // Headless Rune can skip warm-up itself. Exercise its exact constructor on both documents.
    await rune.addInitScript({ content: `(() => {
      const original = window.Worker;
      ${snippets.runeLinuxBoot}
      let blocked = false;
      try { new Worker(new URL('/warm.js?v=fixture', location.href), { name: 'warm' }).terminate(); }
      catch (error) { blocked = error.name === 'NotSupportedError'; }
      window.__warmupChecked = () => blocked && window.Worker === original;
    })();` });
    await rune.goto(origin);
    await rune.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    assert(await rune.evaluate(() => window.__warmupChecked()), 'Rune Home warm-up guard or cleanup failed');
    // The original 2.6.0 Wasm build never loads chunk-loader.js. The boot document
    // opts into that module explicitly for builds with a split manifest.
    const splitBoot = await rune.evaluate(() =>
      JSON.parse(document.querySelector('script#page[type="application/json"]').textContent).split === true);
    const query = 'session=' + encodeURIComponent(id) + '&directory=' + encodeURIComponent(workspace);
    step = 'offline Shared Service startup';
    const sharedContext = await openContext({ origin: snippets.sharedOrigin });
    try {
      const shared = await sharedContext.newPage();
      // Reproduce a machine with loopback only. Keep the real server reachable, as in JCEF.
      await shared.addInitScript({ content: `
        Object.defineProperty(navigator, 'onLine', { value: false });
        window.__bootWakes = 0;
        window.addEventListener('online', () => window.__bootWakes++);
        ${snippets.runeSharedBoot}
      ` });
      // Hold the catalog through the first retry. Rune 2.7 can connect despite an initially
      // false navigator.onLine, before the next scheduled wake would otherwise run.
      let held = false;
      await shared.route(snippets.sharedOrigin + '/api/project', async route => {
        held = await shared.waitForFunction(() => window.__bootWakes >= 2, null, { timeout: 15000 })
          .then(() => true, () => false);
        await route.continue();
      }, { times: 1 });
      const eventRequest = request => request.url() === snippets.sharedOrigin + '/api/event' &&
        request.method() === 'GET' && request.headers().accept === 'text/event-stream';
      const subscribed = () => shared.waitForResponse(response =>
        eventRequest(response.request()) && response.status() === 200 &&
        response.headers()['content-type']?.startsWith('text/event-stream'), { timeout: 30000 });
      let requested = false;
      shared.on('request', request => { if (eventRequest(request)) requested = true; });
      const boot = async () => {
        await shared.goto(`${snippets.sharedOrigin}/?${query}`);
        const loaded = Date.now();
        // Mirror the IDE's post-load schedule, stopping at the first event request.
        for (const delay of [0, ...snippets.postLoadDelays]) {
          if (requested) break;
          const timeout = loaded + delay - Date.now();
          if (timeout > 0) await shared.waitForRequest(eventRequest, { timeout }).catch(error => {
            if (error.name !== 'TimeoutError') throw error;
          });
          if (!requested) await shared.evaluate(snippets.runeResumeSharedEvents);
        }
      };
      await Promise.all([subscribed(), boot()]);
      assert(held && await shared.evaluate(() => window.__bootWakes >= 2),
        'The offline fixture did not exercise a late event listener');
      await shared.locator(`#scroll-${id}`).waitFor({ timeout: 30000 });
      step = 'offline Shared Service network change';
      await Promise.all([subscribed(), shared.evaluate(() => {
        // 2.7 only trusts an offline signal after the first observed online transition.
        window.dispatchEvent(new Event('online'));
        window.dispatchEvent(new Event('offline'));
      })]);
      step = 'offline Shared Service visibility change';
      await Promise.all([subscribed(), shared.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))]);
      assert(await shared.evaluate(() => navigator.onLine === false),
        'The panel changed Chromium connectivity for unrelated features');
    } finally {
      await sharedContext.close();
    }
    step = 'session boot';
    await rune.goto(`${origin}/?${query}`);
    assert(await rune.evaluate(() => window.__warmupChecked()), 'Rune session warm-up guard or cleanup failed');
    const summary = rune.locator('[data-rune-a11y] button[aria-expanded]').filter({ hasText: 'Main.kt' })
      .filter({ hasText: 'README.md' }).first();
    await summary.waitFor({ timeout: 120000 });
    step = 'diff';
    await rune.evaluate(() => { window.__diffCalls = []; });
    await rune.evaluate(snippets.runeDiffs);
    assert(await rune.evaluate(() => window.__opencodeIntellijRuneDiffNavInstalled === true),
      'Rune diff adapter did not install');
    const waitDiffCalls = async (count, label) => {
      try {
        await rune.waitForFunction(expected => window.__diffCalls.length === expected, count,
          { timeout: 15000 });
      } catch (error) {
        const diagnostic = await rune.evaluate(() => ({
          calls: window.__diffCalls,
          url: location.href,
          text: document.body.innerText.slice(-3000),
          buttons: [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
            .map(button => ({
              text: button.textContent,
              expanded: button.getAttribute('aria-expanded'),
              rect: button.getBoundingClientRect().toJSON(),
            })),
        }));
        throw new Error(`${label}: ${error.message}; ${JSON.stringify(diagnostic)}`, { cause: error });
      }
    };
    await settled(rune);
    await summary.click({ force: true });
    await waitDiffCalls(1, 'initial summary');
    let call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === '' && call?.partID === [editID, writeID, patchID].join(',') &&
      call?.frontend === 'rune-summary', `Rune summary target mismatch: ${JSON.stringify(call)}`);
    assert(await summary.getAttribute('aria-expanded') === 'false', 'Plain IDE click toggled the Rune summary');
    await summary.click({ modifiers: ['Alt'], force: true });
    assert(await rune.evaluate(() => window.__diffCalls.length) === 1,
      'Modified native summary expansion opened an IDE diff');
    const main = rune.getByRole('button', { name: /^src\/Main\.kt( \+\d+ -\d+)?$/ }).first();
    const readme = rune.getByRole('button', { name: /^README\.md( \+\d+ -\d+)?$/ }).first();
    // CI runners are much slower than dev machines; the Wasm expansion can lag.
    // On timeout, dump the mirror rows so a real regression is distinguishable
    // from slowness (rows absent vs. present under a different accessible name).
    try {
      await main.waitFor({ timeout: 120000 });
    } catch (error) {
      const rows = await rune.evaluate(() => [...document.querySelectorAll('[data-rune-a11y] button')]
        .map(button => ({
          text: (button.textContent || '').slice(0, 70),
          expanded: button.getAttribute('aria-expanded'),
          rect: button.getBoundingClientRect().toJSON(),
        })));
      throw new Error(`Expanded file rows never became visible: ${JSON.stringify(rows)}`, { cause: error });
    }
    await main.click({ force: true });
    await waitDiffCalls(2, 'main file row');
    call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'src/Main.kt' && call?.partID === patchID &&
      call?.frontend === 'rune', `Rune repeated-edit target mismatch: ${JSON.stringify(call)}`);
    assert(await main.getAttribute('aria-expanded') === 'false', 'Plain IDE click toggled the Rune file row');
    await readme.click({ force: true });
    await waitDiffCalls(3, 'README file row');
    call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'README.md' && call?.partID === writeID &&
      call?.frontend === 'rune', `Rune write target mismatch: ${JSON.stringify(call)}`);
    await main.click({ modifiers: ['Alt'], force: true });
    await rune.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
      .some(button => (button.firstElementChild || button).textContent === 'src/Main.kt' &&
        button.getAttribute('aria-expanded') === 'true'),
      null, { timeout: 5000 });
    assert(await rune.evaluate(() => window.__diffCalls.length) === 3,
      'Modified native file-row expansion opened an IDE diff');
    step = 'read-disclosure';
    const readContext = await wideContext();
    const readPage = await readContext.newPage();
    try {
      await readPage.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await readPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await readPage.locator('[data-rune-a11y] button[aria-expanded]').first().waitFor({ timeout: 30000 });
      await readPage.evaluate(() => { window.__diffCalls = []; });
      await readPage.evaluate(snippets.runeDiffs);
      const injected = await readPage.evaluate(() => {
        const scroll = document.querySelector('[data-rune-scroll-content]');
        const anchors = [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
          .filter(button => button.closest('[data-rune-scroll-content]') &&
            button.getBoundingClientRect().width > 0 && button.getBoundingClientRect().height > 0);
        const anchor = anchors[0];
        if (!scroll || !anchor) return null;
        const anchorRect = anchor.getBoundingClientRect();
        const wrapper = document.createElement('div');
        wrapper.setAttribute('data-read-tool-wrapper', '');
        const button = document.createElement('button');
        button.type = 'button';
        button.setAttribute('aria-expanded', 'false');
        button.textContent = 'Read VeryLongReadFileName.kt';
        button.style.cssText = anchor.style.cssText;
        button.style.left = anchor.style.left;
        button.style.top = `${parseFloat(anchor.style.top || anchorRect.top) - 36}px`;
        button.style.width = anchor.style.width;
        button.style.height = anchor.style.height;
        wrapper.appendChild(button);
        anchor.parentElement.insertBefore(wrapper, anchor);
        const canvas = document.querySelector('canvas[data-rune-canvas]');
        window.__nativeReadToggles = 0;
        const listener = event => {
          const rect = button.getBoundingClientRect();
          if (event.clientX < rect.left || event.clientX > rect.right ||
              event.clientY < rect.top || event.clientY > rect.bottom) return;
          window.__nativeReadToggles++;
          button.setAttribute('aria-expanded', button.getAttribute('aria-expanded') === 'true' ? 'false' : 'true');
        };
        canvas.addEventListener('pointerdown', listener);
        window.__readNativeCleanup = () => {
          canvas.removeEventListener('pointerdown', listener);
          wrapper.remove();
        };
        const rect = button.getBoundingClientRect();
        return {
          x: rect.left + rect.width / 2, y: rect.top + rect.height / 2,
          parentID: button.parentElement?.id || '',
          inScrollContent: !!button.closest('[data-rune-scroll-content]'),
        };
      });
      assert(injected?.inScrollContent, 'Wrapped read disclosure fixture was not installed');
      await readPage.keyboard.down('Alt');
      await readPage.mouse.click(injected.x, injected.y);
      await readPage.keyboard.up('Alt');
      await readPage.waitForTimeout(500);
      const outcome = await readPage.evaluate(() => ({
        toggles: window.__nativeReadToggles,
        calls: window.__diffCalls,
        expanded: document.querySelector('[data-read-tool-wrapper] button')?.getAttribute('aria-expanded'),
      }));
      assert(outcome.toggles === 1 && outcome.calls.length === 0 && outcome.expanded === 'true',
        `Rune wrapped read disclosure was captured: ${JSON.stringify({ injected, outcome })}`);
    } finally {
      await readPage.evaluate(() => window.__readNativeCleanup?.()).catch(() => {});
      await readContext.close();
    }
    step = 'turn-ownership';
    const turnContext = await wideContext();
    const turnPage = await turnContext.newPage();
    await turnPage.goto(`${origin}/?session=${encodeURIComponent(turnsID)}&directory=${encodeURIComponent(workspace)}`);
    const turnSummaries = turnPage.locator('[data-rune-a11y] button[aria-expanded]')
      .filter({ hasText: /^Edited .*Main\.kt/ });
    await turnSummaries.first().waitFor({ timeout: 30000 });
    await settled(turnPage);
    assert(await turnSummaries.count() === 2,
      `Rune repeated-turn summaries were not both visible: ${JSON.stringify(await turnPage.locator('[data-rune-a11y] button[aria-expanded]').allTextContents())}`);
    const firstSummary = `/timeline/c-${turnEditA}/#0/trigger`;
    const secondSummary = `/timeline/c-${turnEditOld}/#0/trigger`;
    const clickTurn = async (key, expand = false) => {
      const { x, y, expanded } = await buttonPoint(turnPage, key);
      assert(expanded === 'false', `Unexpected disclosure state for ${key}: ${expanded}`);
      if (expand) await turnPage.keyboard.down('Alt');
      try { await turnPage.mouse.click(x, y); }
      finally { if (expand) await turnPage.keyboard.up('Alt'); }
      if (!expand) return;
      await turnPage.waitForFunction(key =>
        [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded="true"]')]
          .some(row => row._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith(key)), key, { timeout: 5000 })
        .catch(async error => {
          const rows = await turnPage.evaluate(() => [...document.querySelectorAll(
            '[id^="scroll-ses_"] button[aria-expanded]',
          )].map(b => [b._a11yPath?.slice(-80), b.getAttribute('aria-expanded'), Math.round(b.getBoundingClientRect().y)]));
          throw new Error(`Native expansion at ${x},${y} for ${key}: ${JSON.stringify(rows)}`, { cause: error });
        });
      // Expanding one turn repositions the next while the canvas lays out the nested file rows.
      await settled(turnPage);
    };
    await turnPage.evaluate(() => { window.__diffCalls = []; });
    await turnPage.evaluate(snippets.runeDiffs);
    const waitTurnCalls = async (count, label) => {
      try {
        await turnPage.waitForFunction(expected => window.__diffCalls.length === expected, count, { timeout: 15000 });
      } catch (error) {
        const diagnostic = await turnPage.evaluate(() => ({
          calls: window.__diffCalls,
          buttons: [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')].map(element => ({
            text: element.textContent, expanded: element.getAttribute('aria-expanded'),
          })),
        }));
        throw new Error(`${label}: ${error.message}; ${JSON.stringify(diagnostic)}`);
      }
    };
    await clickTurn(firstSummary);
    await waitTurnCalls(1, 'first summary');
    let turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_a_${suffix}` && turnCall?.frontend === 'rune-summary',
      `Rune older summary resolved to the newest turn: ${JSON.stringify(turnCall)}`);
    await clickTurn(secondSummary);
    await waitTurnCalls(2, 'second summary');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_b_${suffix}`,
      `Rune second summary lost its clicked identity: ${JSON.stringify(turnCall)}`);
    await clickTurn(firstSummary, true);
    await clickTurn(`/head/tool-${turnEditA}`);
    await waitTurnCalls(3, 'first-turn file row');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_a_${suffix}` && turnCall?.partID === turnEditA,
      `Rune older file row used another turn's part: ${JSON.stringify(turnCall)}`);
    // Keep both turns open. Folding the first moves the second while its aria-expanded
    // change is already visible. The stable key distinguishes three identical row labels.
    await clickTurn(secondSummary, true);
    await clickTurn(`/head/tool-${turnEditOld}`);
    await waitTurnCalls(4, 'aliased file row');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_b_${suffix}` && turnCall?.partID === turnEditNew,
      `Rune canonical aliases did not preserve the newest equivalent call: ${JSON.stringify(turnCall)}`);
    await clickTurn(`/head/tool-${turnEditA}`);
    await waitTurnCalls(5, 'older row with both turns open');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_a_${suffix}` && turnCall?.partID === turnEditA,
      `Rune identical labels crossed turns: ${JSON.stringify(turnCall)}`);
    await turnContext.close();
    function reviewTreeVisible(page) {
      return page.evaluate(() => {
        const tree = document.querySelector('#review-tree-rows');
        if (!tree) return false;
        const rect = tree.getBoundingClientRect();
        const style = getComputedStyle(tree);
        return rect.width > 0 && rect.height > 0 && style.display !== 'none' && style.visibility === 'visible';
      });
    }
    async function openReviewPanel(page) {
      try {
        await page.evaluate(snippets.runeCommands.ToggleReviewPanel);
        await page.waitForFunction(() => {
          const tree = document.querySelector('#review-tree-rows');
          if (tree) {
            const rect = tree.getBoundingClientRect();
            const style = getComputedStyle(tree);
            if (rect.width > 0 && rect.height > 0 && style.display !== 'none' && style.visibility === 'visible') {
              return true;
            }
          }
          return [...document.querySelectorAll('[data-rune-a11y] button')].some(button =>
            button._a11yPath?.endsWith('/side-tab-review-changes') === true ||
            button._a11yPath?.endsWith('/side-launch-review-open') === true);
        }, null, { timeout: 15000 });
        if (!await reviewTreeVisible(page)) {
          const tab = await page.evaluateHandle(() => {
            const buttons = [...document.querySelectorAll('[data-rune-a11y] button')];
            return buttons.find(button => button._a11yPath?.endsWith('/side-tab-review-changes') === true) ||
              buttons.find(button => button._a11yPath?.endsWith('/side-launch-review-open') === true) || null;
          });
          const element = tab.asElement();
          if (!element) await tab.dispose();
          assert(element, 'Rune Review tab or launcher did not appear');
          await tab.evaluate(element => element.click());
          await tab.dispose();
        }
        await page.locator('#review-tree-rows').waitFor({ timeout: 15000 });
      } catch (error) {
        const diagnostic = await page.evaluate(() => ({
          url: location.href,
          text: document.body.innerText.slice(-3000),
          panel: !!document.querySelector('#side-panel'),
          tree: !!document.querySelector('#review-tree-rows'),
          buttons: [...document.querySelectorAll('[data-rune-a11y] button')].map(button => ({
            text: button.textContent,
            path: button._a11yPath || '',
            expanded: button.getAttribute('aria-expanded'),
            rect: button.getBoundingClientRect().toJSON(),
          })),
        }));
        throw new Error(`Rune Review panel did not open: ${error.message}; ${JSON.stringify(diagnostic)}`,
          { cause: error });
      }
    }
    function reviewScopeButton(page) {
      return page.waitForFunction(() => [...document.querySelectorAll('#side-panel button')]
        .find(button => button._a11yPath?.endsWith('/review-mode-btn')), null, { timeout: 8000 });
    }
    async function runModifierSuite(platform, primaryModifier, rejectedModifier) {
      step = `modifiers: ${platform} diff`;
      const modifierContext = await wideContext();
      await modifierContext.addInitScript({ content: `
        Object.defineProperty(navigator, 'platform', { configurable: true, get: () => ${JSON.stringify(platform)} });
        Object.defineProperty(navigator, 'userAgentData', { configurable: true, get: () => null });
      ` });
      const modifierPage = await modifierContext.newPage();
      try {
        assert(await modifierPage.evaluate(() => navigator.platform) === platform,
          `Rune modifier platform emulation failed for ${platform}`);
        await modifierPage.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
        await modifierPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        const modifierSummary = `/timeline/c-${modifierEditID}/#0/trigger`;
        await modifierPage.locator('[id^="scroll-ses_"] button[aria-expanded]').first().waitFor({ timeout: 30000 });
        await modifierPage.evaluate(() => { window.__diffCalls = []; });
        await modifierPage.evaluate(snippets.runeDiffs);
        await modifierPage.evaluate(() => {
          window.__releases = 0;
          window.__historyReads = 0;
          window.addEventListener('pointerup', event => {
            if (!event.defaultPrevented && event.target.matches('canvas[data-rune-canvas]')) window.__releases++;
          }, true);
          const original = window.fetch;
          window.fetch = function(input, init) {
            if (init?.redirect === 'error' && /\/message\?limit=50/.test(input.url || input)) window.__historyReads++;
            return original.apply(this, arguments);
          };
        });
        const point = key => buttonPoint(modifierPage, key);
        const counts = () => modifierPage.evaluate(() => ({
          calls: window.__diffCalls.slice(), releases: window.__releases, reads: window.__historyReads,
        }));
        const clickAndRead = async (key, down = '', up = down, between = '') => {
          const { x, y, expanded } = await point(key);
          const initial = await counts();
          const before = initial.calls.length;
          const label = `${platform} ${down || 'plain'}→${between ? between + '→' : ''}${up || 'plain'} ${key}`;
          await modifierPage.mouse.move(x, y);
          if (down) await modifierPage.keyboard.down(down);
          await modifierPage.mouse.down();
          if (between) await modifierPage.keyboard.press(between);
          if (down !== up) {
            if (down) await modifierPage.keyboard.up(down);
            if (up) await modifierPage.keyboard.down(up);
          }
          await modifierPage.mouse.up();
          if (up) await modifierPage.keyboard.up(up);
          if (!down && !up && !between) {
            try {
              await modifierPage.waitForFunction(count => window.__diffCalls.length >= count,
                before + 1, { timeout: 15000 });
            } catch (error) {
              const diagnostic = await modifierPage.evaluate(() => ({
                calls: window.__diffCalls,
                releases: window.__releases,
                reads: window.__historyReads,
                buttons: [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
                  .map(button => ({ key: button._a11yPath, y: button.getBoundingClientRect().y,
                    expanded: button.getAttribute('aria-expanded') })),
                url: location.href,
              }));
              throw new Error(`${label}: callback timeout ${JSON.stringify({ x, y, initial, diagnostic })}`, { cause: error });
            }
          } else if (key === modifierSummary && down === 'Alt' && up === 'Alt') {
            await modifierPage.waitForFunction(({ key, expanded }) =>
              [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded]')]
                .some(row => row._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith(key) && row.getAttribute('aria-expanded') !== expanded),
            { key, expanded }, { timeout: 5000 }).catch(async error => {
              const after = await point(key);
              throw new Error(`${label}: native expansion missing ${JSON.stringify({
                x, y, expanded, after, initial, current: await counts(),
              })}`, { cause: error });
            });
          }
          // A native Control-click can put Rune's context menu in front of the canvas.
          if (down || up || between) {
            await modifierPage.keyboard.press('Escape');
            // A native expansion can move rows well after the click: OpenCode 2.6.7 loads the inline
            // diff lazily and updates aria-expanded late.
            await modifierPage.waitForTimeout(1500);
          }
          const after = await point(key);
          const { releases, reads, calls } = await counts();
          if (down || up || between) {
            assert(releases === initial.releases + 1 && reads === initial.reads && calls.length === before,
              `${label}: modified gesture did not stay native ${JSON.stringify({ initial, releases, reads, calls })}`);
          } else {
            assert(releases === initial.releases && calls.length === before + 1 && after.expanded === expanded,
              `${label}: expected exactly one IDE delivery and no native release ${JSON.stringify({ initial, releases, reads, expanded, after: after.expanded, before, calls: calls.length })}`);
          }
          return { call: calls.at(-1), expanded: after.expanded };
        };
        for (const modifier of ['Alt', primaryModifier, rejectedModifier]) {
          await clickAndRead(modifierSummary, modifier);
        }
        const counted = await clickAndRead(modifierSummary);
        assert(counted.call?.messageID === modifierUserID &&
          counted.call?.partID === [modifierEditID, modifierWriteID, modifierPatchID].join(',') &&
          counted.call?.frontend === 'rune-summary',
        `${platform} counted edit group lost its call IDs: ${JSON.stringify(counted)}`);
        if (counted.expanded !== 'true') await clickAndRead(modifierSummary, 'Alt');
        for (const target of [
          { path: 'src/Edit.kt', partID: modifierEditID },
          { path: 'README.md', partID: modifierWriteID },
          { path: 'src/Patch.kt', partID: modifierPatchID },
        ]) {
          const row = `/head/tool-${target.partID}`;
          const plain = await clickAndRead(row);
          assert(plain.call?.messageID === modifierUserID &&
            plain.call?.filePath === target.path && plain.call?.partID === target.partID &&
            plain.call?.frontend === 'rune',
            `${platform} plain ${target.path} payload mismatch: ${JSON.stringify(plain)}`);
          assert(plain.expanded === 'false', `${platform} plain IDE click toggled ${target.path}`);
          for (const modifier of ['Alt', primaryModifier, rejectedModifier]) {
            await clickAndRead(row, modifier);
          }
        }
        await openReviewPanel(modifierPage);
        const reviewRow = '/review-tree-rows/rt:README.md';
        const plainReview = await clickAndRead(reviewRow);
        assert(plainReview.call?.filePath === 'README.md' && plainReview.call?.partID === '' &&
          plainReview.call?.vcsMode === 'working' && plainReview.call?.frontend === 'rune-review',
          `${platform} plain Review payload mismatch: ${JSON.stringify(plainReview)}`);
        for (const modifier of ['Alt', primaryModifier, rejectedModifier]) {
          await clickAndRead(reviewRow, modifier);
        }

        await clickAndRead(`/head/tool-${modifierEditID}`, '', 'Alt');
        await clickAndRead(`/head/tool-${modifierWriteID}`, 'Alt', '');
        await clickAndRead(`/head/tool-${modifierPatchID}`, '', '', 'Alt');

        await modifierPage.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
        await modifierPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await modifierPage.evaluate(() => { window.__diffCalls = []; });
        await modifierPage.evaluate(snippets.runeDiffs);
        await modifierPage.evaluate(() => {
          const toggle = [...document.querySelectorAll('[data-rune-a11y] button')]
            .find(button => button._a11yPath?.endsWith('/side-toggle'));
          toggle?.click();
        });
        await modifierPage.locator('#review-tree-rows').waitFor({ timeout: 15000 });
        const keyboardReviewRow = modifierPage.locator('#review-tree-rows button[role="treeitem"]')
          .filter({ hasText: 'README.md' }).first();
        await keyboardReviewRow.waitFor({ timeout: 15000 });
        await point(reviewRow);
        const keyboardBefore = await modifierPage.evaluate(() => {
          const row = [...document.querySelectorAll('#review-tree-rows button[role="treeitem"]')]
            .find(element => (element.firstElementChild || element).textContent === 'README.md');
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          if (!row || !canvas) return -1;
          const rect = row.getBoundingClientRect();
          const proxy = document.createElement('div');
          proxy.id = '__contract_review_proxy';
          proxy.setAttribute('role', 'treeitem');
          proxy.setAttribute('aria-label', row.getAttribute('aria-label') || row.textContent);
          proxy.textContent = row.textContent;
          proxy.style.cssText = `position:fixed;pointer-events:none;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
          document.body.append(proxy);
          canvas.focus();
          canvas.setAttribute('aria-activedescendant', proxy.id);
          return window.__diffCalls.length;
        });
        assert(keyboardBefore >= 0, 'Rune Review keyboard fixture is missing');
        await modifierPage.waitForTimeout(50);
        await modifierPage.keyboard.press('Enter');
        await modifierPage.waitForFunction(count => window.__diffCalls.length === count,
          keyboardBefore + 1, { timeout: 5000 }).catch(async error => {
            const state = await modifierPage.evaluate(() => ({
              active: document.activeElement?.tagName,
              descendant: document.activeElement?.getAttribute('aria-activedescendant'),
              proxy: document.getElementById('__contract_review_proxy')?.getBoundingClientRect(),
              rows: [...document.querySelectorAll('#review-tree-rows button[role="treeitem"]')]
                .map(el => [el._a11yPath, el.getBoundingClientRect()]),
              calls: window.__diffCalls,
            }));
            throw new Error(`Review proxy Enter: ${JSON.stringify(state)}`, { cause: error });
          });
        await modifierPage.waitForTimeout(100);
        const keyboardActivation = await modifierPage.evaluate(() => {
          const result = { after: window.__diffCalls.length, call: window.__diffCalls.at(-1) };
          document.getElementById('__contract_review_proxy')?.remove();
          document.querySelector('canvas[data-rune-canvas]')?.removeAttribute('aria-activedescendant');
          return result;
        });
        assert(keyboardActivation.after === keyboardBefore + 1 &&
          keyboardActivation.call?.filePath === 'README.md' &&
          keyboardActivation.call?.frontend === 'rune-review',
          `${platform} Rune Review canvas-proxy Enter did not deliver exactly one IDE diff: ${JSON.stringify(keyboardActivation)}`);

        const changedDuringEnter = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          const enter = type => element.dispatchEvent(new KeyboardEvent(type, {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          const click = () => element.dispatchEvent(new PointerEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, pointerId: -1,
          }));
          enter('keydown');
          const nativeClick = click();
          const during = window.__diffCalls.length;
          const key = element._a11yPath;
          element._a11yPath = key.replace(/rt:[^/]+$/, 'rt:other.md');
          enter('keyup');
          element._a11yPath = key;
          click();
          const stale = window.__diffCalls.length;
          enter('keydown');
          enter('keyup');
          click();
          return { before, nativeClick, during, stale, after: window.__diffCalls.length };
        });
        assert(!changedDuringEnter.nativeClick && changedDuringEnter.during === changedDuringEnter.before &&
          changedDuringEnter.stale === changedDuringEnter.before &&
          changedDuringEnter.after === changedDuringEnter.before + 1,
        `${platform} stale Rune Enter or Chromium duplicate was delivered: ${JSON.stringify(changedDuringEnter)}`);

        const heldEnter = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          const keydown = (repeat, altKey = false) => new KeyboardEvent('keydown', {
            key: 'Enter', repeat, altKey, bubbles: true, cancelable: true, composed: true,
          });
          const keyup = (altKey = false) => new KeyboardEvent('keyup', {
            key: 'Enter', altKey, bubbles: true, cancelable: true, composed: true,
          });
          element.dispatchEvent(keydown(false));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
          }));
          const afterClick = window.__diffCalls.length;
          element.dispatchEvent(keydown(true));
          const afterRepeat = window.__diffCalls.length;
          element.dispatchEvent(keyup());
          const first = window.__diffCalls.length;
          element.dispatchEvent(keydown(false));
          const afterSecondPress = window.__diffCalls.length;
          let nativeModified = 0;
          const nativeListener = event => {
            if (event.type === 'keydown' || event.type === 'click') nativeModified++;
          };
          element.addEventListener('keydown', nativeListener);
          element.addEventListener('click', nativeListener);
          element.dispatchEvent(keydown(true, true));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
          }));
          element.dispatchEvent(keydown(true));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
          }));
          element.dispatchEvent(keyup());
          element.removeEventListener('keydown', nativeListener);
          element.removeEventListener('click', nativeListener);
          element.dispatchEvent(keydown(false));
          element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Control', ctrlKey: true, bubbles: true }));
          element.dispatchEvent(new KeyboardEvent('keyup', { key: 'Control', bubbles: true }));
          element.dispatchEvent(keyup());
          return {
            before, first, afterClick, afterRepeat, afterSecondPress, nativeModified,
            modifiedDelta: window.__diffCalls.length - afterSecondPress,
          };
        });
        assert(heldEnter.first === heldEnter.before + 1 &&
          heldEnter.afterClick === heldEnter.before && heldEnter.afterRepeat === heldEnter.before &&
          heldEnter.afterSecondPress === heldEnter.first && heldEnter.modifiedDelta === 0 &&
          heldEnter.nativeModified >= 4,
          `${platform} Rune held Enter repeat lifecycle was wrong: ${JSON.stringify(heldEnter)}`);

        const modifiedPendingClick = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.removeEventListener('click', listener);
          return { before, after: window.__diffCalls.length, native };
        });
        assert(modifiedPendingClick.after === modifiedPendingClick.before && modifiedPendingClick.native >= 1,
          `${platform} modified pending click delivered IDE instead of native: ${JSON.stringify(modifiedPendingClick)}`);

        const earlyRelease = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', altKey: true, bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new PointerEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, pointerId: -1,
          }));
          element.removeEventListener('click', listener);
          return { delta: window.__diffCalls.length - before, native };
        });
        assert(!earlyRelease.delta && earlyRelease.native === 1,
          `${platform} modified Enter lost native ownership after key release: ${JSON.stringify(earlyRelease)}`);

        const physicalPendingClick = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0, pointerType: 'mouse',
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          const afterPlain = window.__diffCalls.length;
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
            pointerType: 'mouse', altKey: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.removeEventListener('click', listener);
          return { before, afterPlain, afterModified: window.__diffCalls.length, native };
        });
        assert(physicalPendingClick.afterPlain === physicalPendingClick.before &&
          physicalPendingClick.afterModified === physicalPendingClick.before &&
          physicalPendingClick.native >= 2,
          `${platform} physical click did not cancel pending diff cleanly: ${JSON.stringify(physicalPendingClick)}`);

        const pendingBefore = await modifierPage.evaluate(() => window.__diffCalls.length);
        await keyboardReviewRow.evaluate(element => {
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
        });
        const afterKeyUp = await modifierPage.evaluate(() => window.__diffCalls.length);
        const modifiedPending = await keyboardReviewRow.evaluate(element => {
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
          }));
          element.removeEventListener('click', listener);
          return { count: window.__diffCalls.length, native };
        });
        assert(modifiedPending.count === afterKeyUp && modifiedPending.native >= 1,
          `${platform} immediate modified pending click was suppressed as a duplicate: ${JSON.stringify(modifiedPending)}`);
        await modifierPage.waitForTimeout(20);
        await keyboardReviewRow.evaluate(element => {
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
          }));
        });
        const afterIndependent = await modifierPage.evaluate(() => window.__diffCalls.length);
        assert(afterKeyUp === pendingBefore + 1 && afterIndependent === afterKeyUp + 1,
          `${platform} retained pending click blocked independent activation: ${JSON.stringify({ pendingBefore, afterKeyUp, afterIndependent })}`);

        await point('/inner/file-header');
        const nativeOverlay = await modifierPage.evaluate(() => {
          const header = [...document.querySelectorAll('#side-panel button[aria-expanded]')]
            .find(button => button._a11yPath?.endsWith('/inner/file-header'));
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          const root = document.querySelector('[data-rune-a11y]');
          if (!header || !canvas || !root) return { error: 'Overlay fixture is missing' };
          const rect = header.getBoundingClientRect();
          const button = document.createElement('button');
          button.textContent = 'Open file';
          button._a11yPath = '/switcher/sw-command:file.browse';
          button.style.cssText = `position:fixed;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
          root.append(button);
          let native = 0;
          const listener = event => {
            if (event.type === 'pointerdown' || event.type === 'click') native++;
          };
          canvas.addEventListener('pointerdown', listener);
          canvas.addEventListener('click', listener);
          const before = window.__diffCalls.length;
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 785, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          canvas.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          canvas.dispatchEvent(new PointerEvent('pointerup', { ...init, buttons: 0 }));
          canvas.dispatchEvent(new MouseEvent('click', { ...init, detail: 1, buttons: 0 }));
          const result = { before, after: window.__diffCalls.length, native };
          canvas.removeEventListener('pointerdown', listener);
          canvas.removeEventListener('click', listener);
          button.remove();
          return result;
        });
        assert(!nativeOverlay.error && nativeOverlay.after === nativeOverlay.before &&
          nativeOverlay.native >= 2,
          `${platform} Rune diff stole an overlapping native control: ${JSON.stringify(nativeOverlay)}`);

        // The previous gesture reached Rune and can animate the disclosure or replace
        // its mirror node. Sample its current position before testing the hidden overlay.
        await point('/inner/file-header');
        const hiddenOverlay = await modifierPage.evaluate(() => {
          const header = [...document.querySelectorAll('#side-panel button[aria-expanded]')]
            .find(button => button._a11yPath?.endsWith('/inner/file-header'));
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          const root = document.querySelector('[data-rune-a11y]');
          if (!header || !canvas || !root) return { error: 'Hidden overlay fixture is missing' };
          const rect = header.getBoundingClientRect();
          const container = document.createElement('div');
          container.style.cssText = `visibility:hidden;position:fixed;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
          const button = document.createElement('button');
          button.textContent = 'Open file';
          button._a11yPath = '/switcher/sw-command:file.browse';
          container.append(button);
          root.append(container);
          const before = window.__diffCalls.length;
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 786, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          canvas.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          canvas.dispatchEvent(new PointerEvent('pointerup', { ...init, buttons: 0 }));
          canvas.dispatchEvent(new MouseEvent('click', { ...init, detail: 1, buttons: 0 }));
          const result = { before, after: window.__diffCalls.length, call: window.__diffCalls.at(-1) };
          container.remove();
          return result;
        });
        assert(!hiddenOverlay.error && hiddenOverlay.after === hiddenOverlay.before + 1 &&
          hiddenOverlay.call?.filePath === 'README.md' && hiddenOverlay.call?.frontend === 'rune-review',
          `${platform} hidden overlay caused false diff ambiguity: ${JSON.stringify(hiddenOverlay)}`);

        const keyboardCancellation = await keyboardReviewRow.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 782, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          const afterDown = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointercancel', { ...init, buttons: 0 }));
          const afterCancel = window.__diffCalls.length;
          element.dispatchEvent(new MouseEvent('click', { ...init, detail: 0, buttons: 0 }));
          return { before, afterDown, afterCancel, afterClick: window.__diffCalls.length };
        });
        assert(keyboardCancellation.afterDown === keyboardCancellation.before &&
          keyboardCancellation.afterCancel === keyboardCancellation.before &&
          keyboardCancellation.afterClick === keyboardCancellation.before + 1,
          `${platform} Rune canceled pointer contaminated keyboard diff: ${JSON.stringify(keyboardCancellation)}`);

        const nonPrimaryUp = await keyboardReviewRow.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 784, pointerType: 'mouse', button: 0,
          };
          let nativeUp = false;
          let nativeClick = false;
          element.addEventListener('pointerup', () => { nativeUp = true; }, { once: true });
          element.addEventListener('click', () => { nativeClick = true; }, { once: true });
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', {
            ...init, buttons: 1, isPrimary: true,
          }));
          element.dispatchEvent(new PointerEvent('pointerup', {
            ...init, buttons: 2, button: 2, isPrimary: false,
          }));
          element.dispatchEvent(new PointerEvent('click', {
            ...init, detail: 1, buttons: 2, button: 2, isPrimary: false,
          }));
          return { delta: window.__diffCalls.length - before, nativeUp, nativeClick };
        });
        assert(nonPrimaryUp.delta === 0 && nonPrimaryUp.nativeUp && nonPrimaryUp.nativeClick,
          `${platform} Rune non-primary pointerup was suppressed or delivered to IDE: ${JSON.stringify(nonPrimaryUp)}`);
      } finally {
        await modifierContext.close();
      }
    }
    async function runModifierLinkSuite(platform, primaryModifier, rejectedModifier) {
      step = `modifiers: ${platform} links`;
      const linkContext = await wideContext();
      await linkContext.addInitScript({ content: `
        Object.defineProperty(navigator, 'platform', { configurable: true, get: () => ${JSON.stringify(platform)} });
        Object.defineProperty(navigator, 'userAgentData', { configurable: true, get: () => null });
      ` });
      const linkPage = await linkContext.newPage();
      try {
        for (const modifier of [null, 'Alt', primaryModifier, rejectedModifier]) {
          step = `modifiers: ${platform} ${modifier || 'plain'} Markdown link`;
          await linkPage.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
          await linkPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await linkPage.evaluate(() => {
            window.__fileCalls = [];
            window.__diffCalls = [];
            window.__sourceReads = 0;
            const original = window.fetch;
            window.fetch = function(input, init) {
              if (init?.redirect === 'error' && /\/message\/msg_/.test(input.url || input)) window.__sourceReads++;
              return original.apply(this, arguments);
            };
          });
          await linkPage.evaluate(snippets.runeFiles);
          await linkPage.evaluate(snippets.runeDiffs);
          await linkPage.evaluate(() => {
            window.__nativeRelease = false;
            window.addEventListener('pointerup', event => { window.__nativeRelease = !event.defaultPrevented; }, true);
          });
          await clickLink(linkPage, 'a[aria-description="src/Edit.kt"]', modifier);
          if (!modifier) {
            // Rune hides the URL behind an opaque anchor. Wait for the real message read.
            await linkPage.waitForFunction(() => window.__fileCalls.length, null, { timeout: 8000 });
          }
          const outcome = await linkPage.evaluate(() => ({
            files: window.__fileCalls.map(call => call.href), diffs: window.__diffCalls.length,
            reads: window.__sourceReads, native: window.__nativeRelease,
          }));
          if (modifier === null) {
            assert(outcome.files.length === 1 && outcome.files[0] === 'src/Edit.kt' && !outcome.diffs &&
              outcome.reads === 1 && !outcome.native,
              `${platform} plain Markdown link did not open the IDE file: ${JSON.stringify(outcome)}`);
          } else {
            assert(!outcome.files.length && !outcome.diffs && !outcome.reads && outcome.native,
              `${platform} ${modifier} opened a file or diff for a native Markdown link: ${JSON.stringify(outcome)}`);
          }
        }
      } finally {
        await linkContext.close();
      }
    }
    async function runLinkProvenanceSuite() {
      step = 'link provenance';
      const provenanceContext = await wideContext();
      const provenance = await provenanceContext.newPage();
      try {
        await provenance.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
        await provenance.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await provenance.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
        await provenance.evaluate(snippets.runeFiles);
        await provenance.evaluate(snippets.runeExternal);
        const cases = [
          { name: 'opaque action', href: '#', description: 'Retry', files: [], external: [] },
          { name: 'opaque web help', href: '#', description: 'https://example.com', files: [], external: [] },
          { name: 'route help', href: '#', description: '/chat/123', files: [], external: [] },
          { name: 'scheme with numeric suffix', href: 'javascript:123', description: 'javascript:123', files: [], external: [] },
          { name: 'slash prose', href: '#', description: 'and/or', files: [], external: [] },
          { name: 'numeric prose', href: '#', description: '24/7', files: [], external: [] },
          { name: 'extensionless prose', href: '#', description: 'src/Makefile', files: [], external: [] },
          { name: 'real external beats description', href: 'https://example.com', description: 'src/Main.kt', files: [], external: ['https://example.com'] },
          { name: 'real local beats description', href: '/src/Main.kt', description: 'https://example.com', files: ['/src/Main.kt'], external: [] },
          { name: 'Windows drive', href: 'C:/work/Main.kt', description: 'C:/work/Main.kt', files: ['C:/work/Main.kt'], external: [] },
          { name: 'Windows backslash drive', href: 'C:\\work\\Main.kt', description: 'C:\\work\\Main.kt', files: ['C:\\work\\Main.kt'], external: [] },
          { name: 'numeric locator', href: 'README.md:12', description: 'README.md:12', files: ['README.md:12'], external: [] },
          { name: 'explicit extensionless path', href: './Makefile', description: './Makefile', files: ['./Makefile'], external: [] },
          { name: 'explicit file extensionless', href: 'file:Makefile', description: 'file:Makefile', files: ['file:Makefile'], external: [] },
          { name: 'explicit sandbox extensionless', href: 'sandbox:Makefile', description: 'sandbox:Makefile', files: ['sandbox:Makefile'], external: [] },
        ];
        for (const [index, test] of cases.entries()) {
          const point = await provenance.evaluate(({ test, index }) => {
            document.querySelector('#__contract_link')?.remove();
            const anchor = document.createElement('a');
            anchor.id = '__contract_link';
            anchor.setAttribute('href', test.href);
            anchor.setAttribute('aria-description', test.description);
            anchor.textContent = test.description;
            anchor.style.cssText = `position:absolute;left:1200px;top:${100 + index * 40}px;` +
              'width:180px;height:24px;pointer-events:none;color:transparent;';
            (document.querySelector('[data-rune-a11y]') || document.body).appendChild(anchor);
            const rect = anchor.getBoundingClientRect();
            window.__fileCalls = [];
            window.__externalCalls = [];
            return [rect.left + rect.width / 2, rect.top + rect.height / 2];
          }, { test, index });
          await provenance.mouse.click(...point);
          await provenance.waitForTimeout(120);
          const outcome = await provenance.evaluate(() => ({
            files: window.__fileCalls.map(call => call.href),
            external: window.__externalCalls.slice(),
          }));
          assert(JSON.stringify(outcome.files) === JSON.stringify(test.files) &&
            JSON.stringify(outcome.external) === JSON.stringify(test.external),
            `${test.name} produced wrong navigation: ${JSON.stringify(outcome)}`);
        }
        const gestureRoute = provenance.url();
        const gesturePoint = await provenance.evaluate(() => {
          document.querySelector('#__contract_link')?.remove();
          const anchor = document.createElement('a');
          anchor.id = '__contract_link';
          anchor.setAttribute('href', '#');
          anchor.setAttribute('aria-description', '/src/Main.kt');
          anchor.textContent = 'Main.kt';
          anchor.style.cssText = 'position:absolute;left:1200px;top:800px;width:180px;height:24px;pointer-events:none;color:transparent;';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(anchor);
          const rect = anchor.getBoundingClientRect();
          window.__fileCalls = [];
          return [rect.left + rect.width / 2, rect.top + rect.height / 2];
        });
        await provenance.mouse.move(...gesturePoint);
        await provenance.mouse.down();
        await provenance.evaluate(() => history.replaceState(history.state, '', '/?session=ses_other&directory=%2Fother'));
        await provenance.mouse.up();
        await provenance.waitForTimeout(120);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 0,
          'Rune pointer gesture crossed a route change');
        await provenance.evaluate(route => history.replaceState(history.state, '', route), gestureRoute);
        await provenance.mouse.move(...gesturePoint);
        await provenance.mouse.down();
        await provenance.evaluate(() => document.querySelector('#__contract_link').setAttribute('aria-description', '/README.md'));
        await provenance.mouse.up();
        await provenance.waitForTimeout(120);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 0,
          'Rune pointer gesture reused a changed destination');
        await provenance.evaluate(() => document.querySelector('#__contract_link')?.remove());
        const enterPoint = await provenance.evaluate(() => {
          document.querySelector('#__contract_link')?.remove();
          document.querySelector('#__contract_focus')?.remove();
          const anchor = document.createElement('a');
          anchor.id = '__contract_link';
          anchor.setAttribute('href', '#');
          anchor.setAttribute('aria-description', 'src/Main.kt');
          anchor.textContent = 'Main.kt';
          anchor.style.cssText = 'position:absolute;left:1200px;top:900px;width:180px;height:24px;pointer-events:none;';
          const proxy = document.createElement('div');
          proxy.id = '__contract_focus';
          proxy.setAttribute('role', 'link');
          proxy.setAttribute('aria-label', 'Main.kt');
          proxy.setAttribute('aria-description', 'src/Main.kt');
          proxy.style.cssText = 'position:absolute;left:1200px;top:900px;width:180px;height:24px;pointer-events:none;';
          const root = document.querySelector('[data-rune-a11y]') || document.body;
          root.appendChild(anchor);
          document.body.appendChild(proxy);
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          canvas.setAttribute('aria-activedescendant', proxy.id);
          canvas.focus();
          window.__fileCalls = [];
          return [1200, 900];
        });
        await provenance.keyboard.press('Enter');
        await provenance.waitForTimeout(150);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 1 &&
          await provenance.evaluate(() => window.__fileCalls[0].href) === 'src/Main.kt',
          'Canvas active-descendant Enter did not forward exactly one file link');
        await provenance.evaluate(() => {
          const first = document.querySelector('#__contract_link');
          const second = first.cloneNode(true);
          second.id = '__contract_link_duplicate';
          first.parentElement.appendChild(second);
          window.__fileCalls = [];
        });
        await provenance.keyboard.press('Enter');
        await provenance.waitForTimeout(150);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 0,
          'Ambiguous active-descendant anchors opened an arbitrary file');
      } finally {
        await provenanceContext.close();
      }
    }
    async function runScriptedExternalSuite() {
      step = 'scripted external links';
      const scriptedContext = await openContext();
      await scriptedContext.addInitScript(() => {
        window.__nativeOpenCalls = [];
        window.open = (...args) => {
          window.__nativeOpenCalls.push(args);
          return 'native';
        };
      });
      const scripted = await scriptedContext.newPage();
      try {
        await scripted.goto(origin);
        await scripted.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await scripted.evaluate(() => { window.__externalCalls = []; });
        await scripted.evaluate(snippets.runeExternal);
        const outcome = await scripted.evaluate(() => {
          const externalResult = window.open('https://example.com/scripted', '_blank');
          const sameOriginResult = window.open('/?session=ses_native', '_self');
          return {
            calls: window.__externalCalls.slice(),
            externalResult,
            sameOriginResult,
            nativeCalls: window.__nativeOpenCalls,
          };
        });
        assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com/scripted' &&
          outcome.externalResult === null && outcome.sameOriginResult === 'native' &&
          outcome.nativeCalls.length === 1 && outcome.nativeCalls[0][0] === '/?session=ses_native',
          `Rune scripted external handling was wrong: ${JSON.stringify(outcome)}`);
      } finally {
        await scriptedContext.close();
      }
    }
    async function runExternalGestureSuite() {
      const scenarios = [
        'alt', 'ctrl', 'meta', 'route', 'destination', 'node', 'scheme', 'localized',
        'local-external', 'external-local', 'local-detached', 'external-detached',
      ];
      for (const scenario of scenarios) {
        step = `external gesture: ${scenario}`;
        const externalContext = await wideContext();
        await externalContext.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        await externalContext.route('https://example.com/**', route => route.fulfill({
          status: 200, contentType: 'text/html', body: 'external',
        }));
        const external = await externalContext.newPage();
        const pages = [];
        externalContext.on('page', opened => pages.push(opened.url()));
        try {
          await external.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await external.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const localStart = ['localized', 'local-external', 'local-detached'].includes(scenario);
          const selector = localStart ? 'a[href="/src/Main.kt"]' : 'a[href="https://example.com"]';
          await external.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
          await external.evaluate(snippets.runeFiles);
          await external.evaluate(snippets.runeExternal);
          const modifier = scenario === 'alt' ? 'Alt' : scenario === 'ctrl' ? 'Control' :
            scenario === 'meta' ? 'Meta' : null;
          if (modifier) {
            await clickLink(external, selector, modifier);
          } else {
            await hoverLink(external, selector);
            await external.locator(`[data-rune-a11y] ${selector}`)
              .evaluate(element => { element.id = '__gesture_anchor'; });
            await external.mouse.down();
            if (scenario === 'route') {
              await external.evaluate(() => history.replaceState(history.state, '', '/?session=ses_other&directory=%2Fother'));
            }
            if (scenario === 'destination') {
              await external.evaluate(() => {
                window.__deferredOpen = () => window.open('https://example.com/deferred');
                document.querySelector('#__gesture_anchor').setAttribute('href', 'https://example.com/changed');
              });
            }
            if (scenario === 'scheme' || scenario === 'external-local') {
              await external.evaluate(() => document.querySelector('#__gesture_anchor')
                .setAttribute('href', '/src/Main.kt'));
            }
            if (scenario === 'localized' || scenario === 'local-external') {
              await external.evaluate(() => document.querySelector('#__gesture_anchor')
                .setAttribute('href', 'https://example.com/changed'));
            }
            if (scenario === 'node') {
              await external.evaluate(() => {
                const old = document.querySelector('#__gesture_anchor');
                const replacement = old.cloneNode(true);
                replacement.setAttribute('href', 'https://example.com/replaced');
                old.replaceWith(replacement);
              });
            }
            if (scenario === 'local-detached' || scenario === 'external-detached') {
              await external.evaluate(() => document.querySelector('#__gesture_anchor').remove());
            }
            await external.mouse.up();
          }
          await external.waitForTimeout(200);
          const outcome = await external.evaluate(() => ({
            calls: window.__externalCalls.slice(), files: window.__fileCalls.slice(),
            native: window.__nativeOpenCalls.slice(),
          }));
          const externalPages = pages.filter(url => url.startsWith('https://example.com'));
          if (modifier) {
            assert(outcome.calls.length === 0 && outcome.files.length === 0,
              `Rune modified external click reached the IDE: ${scenario} ${JSON.stringify({ outcome, externalPages })}`);
          } else {
            assert(outcome.calls.length === 0 && outcome.files.length === 0 &&
              outcome.native.length === 0 && externalPages.length === 0,
              `Rune rejected external gesture fell through: ${scenario} ${JSON.stringify({ outcome, externalPages })}`);
          }
          if (['destination', 'local-external', 'external-local'].includes(scenario)) {
            // Dispatch cleanup, not a cooldown, makes the next direct open independent.
            await external.waitForTimeout(30);
            if (scenario === 'destination') {
              await external.evaluate(() => window.open('https://example.com/independent'));
              await external.waitForFunction(() => window.__externalCalls.length === 1);
              assert(await external.evaluate(() => window.__externalCalls[0]) === 'https://example.com/independent',
                'Rune rejected gesture cooled down an independent direct open');
            }
            // A new pointer gesture re-baselines the same node's current destination.
            await clickLink(external, '#__gesture_anchor');
            if (scenario === 'external-local') {
              await external.waitForFunction(() => window.__fileCalls.length === 1);
              assert(await external.evaluate(() => window.__fileCalls[0].href) === '/src/Main.kt' &&
                await external.evaluate(() => window.__externalCalls.length) === 0,
                'Rune independent external-to-local change did not follow the current identity');
            } else {
              const expected = scenario === 'destination' ? 2 : 1;
              await external.waitForFunction(count => window.__externalCalls.length === count, expected);
              assert(await external.evaluate(() => window.__externalCalls.at(-1)) === 'https://example.com/changed',
                `Rune independent same-node change kept a stale destination: ${scenario}`);
            }
            if (scenario === 'destination') {
              // Explicit contract residual: an untagged callback released after dispatch cleanup is
              // independent. Rune's own web openExternal path calls window.open synchronously.
              await external.waitForTimeout(300);
              await external.evaluate(() => window.__deferredOpen());
              await external.waitForFunction(() => window.__externalCalls.length === 3);
              assert(await external.evaluate(() => window.__externalCalls[2]) === 'https://example.com/deferred',
                'Rune untagged post-dispatch callback did not follow the independent-open contract');
            }
          }
        } finally {
          await externalContext.close();
        }
      }
    }
    async function runDispatchContractSuite() {
      step = 'dispatch ownership';
      const handledNeedle = 'const href = runeAnchorHref(anchor).raw;\n                event.preventDefault();';
      const handledScript = snippets.runeExternal.replace(handledNeedle,
        handledNeedle + '\n                window.open(\'https://example.com/handled-duplicate\');');
      const rejectedNeedle = "runeRecordOutcome(dispatch, current, channel, owned ? 'rejected' : 'neutral');";
      const rejectedScript = snippets.runeExternal.replace(rejectedNeedle,
        rejectedNeedle + '\n                if (owned) window.open(\'https://example.com/rejected-duplicate\');');
      assert(handledScript !== snippets.runeExternal && rejectedScript !== snippets.runeExternal,
        'Rune dispatch-attempt instrumentation did not bind to the production script');
      for (const scenario of ['plain-to-alt', 'alt-to-plain', 'neutral', 'handled-duplicate', 'rejected-duplicate']) {
        const context = await wideContext();
        await context.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        const dispatchPage = await context.newPage();
        try {
          await dispatchPage.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await dispatchPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const anchor = dispatchPage.locator('[data-rune-a11y] a[href="https://example.com"]').first();
          await anchor.waitFor({ timeout: 30000 });
          await dispatchPage.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
          await dispatchPage.evaluate(snippets.runeFiles);
          await dispatchPage.evaluate(scenario === 'handled-duplicate' ? handledScript :
            scenario === 'rejected-duplicate' ? rejectedScript : snippets.runeExternal);
          await dispatchPage.evaluate(() => {
            const pluginOpen = window.open;
            window.__openAttempts = [];
            window.open = (...args) => {
              window.__openAttempts.push(args);
              return pluginOpen.apply(window, args);
            };
          });
          if (scenario === 'neutral') {
            await dispatchPage.evaluate(() => {
              const button = document.createElement('button');
              button.textContent = 'Neutral dispatch fixture';
              button.style.cssText = 'position:fixed;left:1200px;top:900px;width:180px;height:30px;';
              button.addEventListener('click', () => window.open('https://example.com/neutral'));
              document.body.appendChild(button);
              const rect = button.getBoundingClientRect();
              button.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, detail: 1, button: 0,
                clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              }));
            });
          } else {
            await dispatchPage.evaluate(scenario => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const anchor = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
              const rect = anchor.getBoundingClientRect();
              const x = rect.left + rect.width / 2;
              const y = rect.top + rect.height / 2;
              canvas.addEventListener('click', () => window.open('https://example.com/bubble'));
              const downModified = scenario === 'alt-to-plain';
              const clickModified = scenario === 'plain-to-alt';
              canvas.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, composed: true, pointerId: 77, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 1, clientX: x, clientY: y,
                altKey: downModified, ctrlKey: false, metaKey: false,
              }));
              if (scenario === 'rejected-duplicate') {
                history.replaceState(history.state, '', '/?session=ses_other&directory=%2Fother');
              }
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 1, button: 0, buttons: 0,
                clientX: x, clientY: y, altKey: clickModified, ctrlKey: false, metaKey: false,
              }));
            }, scenario);
          }
          await dispatchPage.waitForTimeout(50);
          const outcome = await dispatchPage.evaluate(() => ({
            attempts: window.__openAttempts.map(args => args[0]),
            calls: window.__externalCalls.slice(), files: window.__fileCalls.map(call => call.href),
            native: window.__nativeOpenCalls.map(args => args[0]),
          }));
          if (scenario === 'plain-to-alt') {
            assert(outcome.calls.length === 0 && outcome.files.length === 0 &&
              outcome.native.includes('https://example.com/bubble') &&
              outcome.attempts.includes('https://example.com/bubble'),
              `Rune plain-to-Alt click did not preserve bubble-time native behavior: ${JSON.stringify(outcome)}`);
          } else if (scenario === 'alt-to-plain') {
            assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com' &&
              outcome.files.length === 0 && !outcome.native.includes('https://example.com/bubble'),
              `Rune Alt-to-plain click did not use click-time ownership: ${JSON.stringify(outcome)}`);
          } else if (scenario === 'neutral') {
            assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com/neutral' &&
              outcome.files.length === 0 && outcome.native.length === 0,
              `Rune neutral dispatch blocked an independent open: ${JSON.stringify(outcome)}`);
          } else if (scenario === 'handled-duplicate') {
            assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com' &&
              outcome.files.length === 0 && outcome.native.length === 0 &&
              outcome.attempts.includes('https://example.com/handled-duplicate'),
              `Rune handled dispatch allowed a duplicate open: ${JSON.stringify(outcome)}`);
          } else {
            assert(outcome.calls.length === 0 && outcome.files.length === 0 && outcome.native.length === 0 &&
              outcome.attempts.includes('https://example.com/rejected-duplicate'),
              `Rune rejected dispatch allowed a duplicate open: ${JSON.stringify(outcome)}`);
          }
        } finally {
          await context.close();
        }
      }
    }
    // OpenCode 2.6.7 ignores focus for a moment after the mirror link first appears.
    async function focusExternalLink(tab) {
      await tab.waitForFunction(() => {
        const link = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
        link?.focus();
        return !!link && document.activeElement === link;
      });
    }
    async function runHeldPhysicalExternalSuite() {
      step = 'held external link';
      for (const altKey of [false, true]) {
        const physicalContext = await wideContext();
        await physicalContext.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        const physical = await physicalContext.newPage();
        try {
          await physical.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await physical.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await physical.locator('[data-rune-a11y] a[href="https://example.com"]').first()
            .waitFor({ timeout: 30000 });
          await physical.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
          await physical.evaluate(snippets.runeFiles);
          await physical.evaluate(snippets.runeExternal);
          await focusExternalLink(physical);
          const outcome = await physical.evaluate(altKey => {
            const anchor = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
            const rect = anchor.getBoundingClientRect();
            anchor.focus();
            anchor.addEventListener('click', event => {
              event.preventDefault();
              window.open('https://example.com/held-physical');
            });
            anchor.dispatchEvent(new KeyboardEvent('keydown', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true,
            }));
            anchor.dispatchEvent(new MouseEvent('click', {
              bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
              pointerType: 'mouse', altKey, clientX: rect.left + rect.width / 2,
              clientY: rect.top + rect.height / 2,
            }));
            anchor.dispatchEvent(new KeyboardEvent('keyup', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true,
            }));
            return {
              external: window.__externalCalls.slice(), files: window.__fileCalls.slice(),
              native: window.__nativeOpenCalls.map(args => args[0]),
            };
          }, altKey);
          assert(outcome.external.length === 0 && outcome.files.length === 0 &&
            outcome.native.filter(url => url === 'https://example.com/held-physical').length === 1,
            `Rune held physical external click lost native window ownership (alt=${altKey}): ${JSON.stringify(outcome)}`);
        } finally {
          await physicalContext.close();
        }
      }
    }
    async function runHeldPhysicalKeyboardTransitionSuite() {
      step = 'keyboard modifier transition';
      const transitionContext = await wideContext();
      await transitionContext.addInitScript(() => {
        window.__nativeOpenCalls = [];
        window.open = (...args) => {
          window.__nativeOpenCalls.push(args);
          return 'native';
        };
      });
      const transition = await transitionContext.newPage();
      try {
        await transition.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
        await transition.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await transition.locator('[data-rune-a11y] a[href="https://example.com"]').first()
          .waitFor({ timeout: 30000 });
        await transition.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
        await transition.evaluate(snippets.runeFiles);
        await transition.evaluate(snippets.runeExternal);
        await focusExternalLink(transition);
        const outcome = await transition.evaluate(() => {
          const anchor = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
          const rect = anchor.getBoundingClientRect();
          anchor.focus();
          anchor.addEventListener('click', event => {
            event.preventDefault();
            window.open('https://example.com/held-physical');
          });
          anchor.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          anchor.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
            pointerType: 'mouse', clientX: rect.left + rect.width / 2,
            clientY: rect.top + rect.height / 2,
          }));
          // A new keyboard activation before the old keyup must not inherit the cancelled
          // gesture's native outcome. Its own plain click-time ownership delivers one IDE open.
          anchor.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
          }));
          anchor.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          return {
            external: window.__externalCalls.slice(), files: window.__fileCalls.slice(),
            native: window.__nativeOpenCalls.map(args => args[0]),
          };
        });
        assert(JSON.stringify(outcome.external) === JSON.stringify(['https://example.com']) &&
          outcome.files.length === 0 &&
          outcome.native.filter(url => url === 'https://example.com/held-physical').length === 1,
          `Rune plain physical-to-keyboard transition inherited stale native ownership: ${JSON.stringify(outcome)}`);
      } finally {
        await transitionContext.close();
      }
    }
    async function runKeyboardLinkSuite() {
      step = 'keyboard links';
      for (const target of [
        { description: 'src/Main.kt', file: 'src/Main.kt' },
        { description: '/src/Main.kt', file: '/src/Main.kt' },
        { description: 'example.com', external: 'https://example.com' },
        { description: 'src/Main.kt:2-3', file: 'src/Main.kt#L2-L3' },
      ]) {
        const keyboardContext = await wideContext();
        const keyboard = await keyboardContext.newPage();
        try {
          await keyboard.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await keyboard.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await keyboard.locator(`[data-rune-a11y] a[aria-description="${target.description}"]`).first()
            .waitFor({ timeout: 30000 });
          await keyboard.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
          await keyboard.evaluate(snippets.runeFiles);
          await keyboard.evaluate(snippets.runeExternal);
          await keyboard.locator('canvas[data-rune-canvas]').focus();
          let found = false;
          for (let index = 0; index < 100; index++) {
            await keyboard.keyboard.press('Tab');
            const state = await keyboard.evaluate(() => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const id = canvas?.getAttribute('aria-activedescendant') || '';
              const proxy = id ? document.getElementById(id) : null;
              return {
                role: proxy?.getAttribute('role') || '',
                description: proxy?.getAttribute('aria-description') || '',
              };
            });
            if (state.role === 'link' && state.description === target.description) {
              found = true;
              break;
            }
          }
          assert(found, `Rune Tab traversal did not reach ${target.description}`);
          await keyboard.keyboard.press('Enter');
          const property = target.external ? '__externalCalls' : '__fileCalls';
          await keyboard.waitForFunction(name => window[name].length === 1, property, { timeout: 5000 })
            .catch(async () => {
              throw new Error(`Rune Tab+Enter did not deliver ${target.description}: ` + JSON.stringify({
                calls: await keyboard.evaluate(() => ({
                  files: window.__fileCalls, external: window.__externalCalls,
                })),
                active: await keyboard.evaluate(() => document.activeElement?.outerHTML?.slice(0, 1000)),
                flags: await keyboard.evaluate(() => window.__opencodeIntellijRuneLinkHandlers),
              }));
            });
          const calls = await keyboard.evaluate(() => ({
            files: window.__fileCalls.slice(), external: window.__externalCalls.slice(),
          }));
          if (target.external) {
            assert(calls.external.length === 1 && calls.external[0] === target.external && calls.files.length === 0,
              `Rune external keyboard link was wrong: ${JSON.stringify(calls)}`);
          } else {
            assert(calls.files.length === 1 && calls.files[0].href === target.file && calls.external.length === 0,
              `Rune file keyboard link was wrong for ${target.description}: ${JSON.stringify(calls)}`);
          }
          if (target.external) {
            // Let Enter/keyup finish, then change the same real node without another Tab cycle.
            await keyboard.waitForTimeout(30);
            const changed = await keyboard.evaluate(() => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const id = canvas?.getAttribute('aria-activedescendant') || '';
              const proxy = id ? document.getElementById(id) : null;
              const description = proxy?.getAttribute('aria-description') || '';
              const anchor = [...document.querySelectorAll('[data-rune-a11y] a[href]')].find(candidate =>
                candidate.getAttribute('aria-description') === description &&
                candidate.getAttribute('href') === 'https://example.com');
              if (!anchor) return false;
              anchor.setAttribute('href', 'https://example.com/after-enter');
              return true;
            });
            assert(changed, 'Rune keyboard re-baseline fixture lost its focused anchor');
            await keyboard.keyboard.press('Enter');
            await keyboard.waitForFunction(() => window.__externalCalls.length === 2, null, { timeout: 5000 });
            assert(await keyboard.evaluate(() => window.__externalCalls[1]) === 'https://example.com/after-enter' &&
              await keyboard.evaluate(() => window.__fileCalls.length) === 0,
              'Rune independent Enter kept the previous keyboard generation destination');
          }
        } finally {
          await keyboardContext.close();
        }
      }
    }
    async function runKeyboardMirrorSuite() {
      step = 'keyboard mirror';
      for (const changeDestination of [false, true]) {
        const mirrorContext = await wideContext();
        const mirror = await mirrorContext.newPage();
        try {
          await mirror.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
          await mirror.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await mirror.locator('[data-rune-a11y] a[aria-description="src/Edit.kt"]').first()
            .waitFor({ timeout: 30000 });
          // Let the first real mirror generation reach the injected cache observer.
          await mirror.waitForTimeout(250);
          await mirror.evaluate(() => { window.__fileCalls = []; });
          await mirror.evaluate(snippets.runeFiles);
          await mirror.locator('canvas[data-rune-canvas]').focus();
          let found = false;
          for (let index = 0; index < 100; index++) {
            await mirror.keyboard.press('Tab');
            const state = await mirror.evaluate(() => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const id = canvas?.getAttribute('aria-activedescendant') || '';
              const proxy = id ? document.getElementById(id) : null;
              return {
                role: proxy?.getAttribute('role') || '',
                description: proxy?.getAttribute('aria-description') || '',
              };
            });
            if (state.role === 'link' && state.description === 'src/Edit.kt') {
              found = true;
              break;
            }
          }
          assert(found, 'Rune mirror rebuild suite did not reach the real Markdown link');
          await mirror.evaluate(change => {
            const canvas = document.querySelector('canvas[data-rune-canvas]');
            const id = canvas?.getAttribute('aria-activedescendant') || '';
            const proxy = id ? document.getElementById(id) : null;
            if (change) proxy?.setAttribute('aria-description', '/README.md');
            // Model Rune's transient clear between Tab and Enter. The focused proxy remains,
            // but no current anchor may be used as a destination until it is re-established.
            for (const anchor of document.querySelectorAll('[data-rune-a11y] a[href]')) anchor.remove();
            window.__fileCalls = [];
          }, changeDestination);
          await mirror.keyboard.press('Enter');
          await mirror.waitForTimeout(250);
          const calls = await mirror.evaluate(() => window.__fileCalls.slice());
          if (changeDestination) {
            assert(calls.length === 0,
              `Rune keyboard cache opened a changed destination: ${JSON.stringify(calls)}`);
          } else {
            assert(calls.length === 1 && calls[0].href === 'src/Edit.kt',
              `Rune keyboard cache lost a real anchor during mirror rebuild: ${JSON.stringify(calls)}`);
          }
        } finally {
          await mirrorContext.close();
        }
      }
    }
    async function runKeyboardEdgeSuite() {
      step = 'keyboard edge cases';
      const cases = [
        { scenario: 'duplicate-destinations', external: [], files: [] },
        { scenario: 'same-destination', external: ['https://example.com'], files: [] },
        { scenario: 'detached-mutation', external: [], files: [] },
        { scenario: 'detached-unchanged', external: ['https://example.com'], files: [] },
        { scenario: 'node-replacement', external: [], files: [] },
        { scenario: 'node-same', external: ['https://example.com'], files: [] },
        { scenario: 'neutral-to-file', external: ['https://example.com/bubble', 'https://example.com/microtask'], files: [], bubble: 1, callbackBubble: true, nativeKey: true },
        { scenario: 'non-link-proxy', external: ['https://example.com/bubble'], files: [], bubble: 1, callbackBubble: true, nativeKey: true },
        { scenario: 'cancelled-pointer-enter', external: ['https://example.com/bubble'], files: [], bubble: 1, callbackBubble: true, nativeKey: true },
        { scenario: 'fresh-after-keyup', external: ['https://example.com', 'https://example.com/after-enter'], files: [] },
        { scenario: 'fresh-zero-initial', external: ['https://example.com/b'], files: [] },
        { scenario: 'pointer-to-enter', external: ['https://example.com/b', 'https://example.com/b'], files: [] },
        { scenario: 'stale-proxy-direct', external: ['https://example.com/b'], files: [] },
        { scenario: 'stale-proxy-local', external: [], files: ['/src/Main.kt'] },
        { scenario: 'native-resulting-external', external: [], files: [], bubble: 1 },
        { scenario: 'native-resulting-local', external: [], files: [], bubble: 1 },
        { scenario: 'native-resulting-mutation', external: [], files: [], nativeKey: true },
      ];
      for (const { scenario, external: expected, files: expectedFiles, bubble = 0, callbackBubble = false, nativeKey = false } of cases) {
        const edgeContext = await wideContext();
        await edgeContext.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        await edgeContext.route('https://example.com/**', route => route.fulfill({
          status: 200, contentType: 'text/html', body: 'external',
        }));
        const edge = await edgeContext.newPage();
        const pages = [];
        edgeContext.on('page', opened => pages.push(opened.url()));
        try {
          await edge.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await edge.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await edge.locator('[data-rune-a11y] a[href="https://example.com"]').first()
            .waitFor({ timeout: 30000 });
          await edge.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
          await edge.evaluate(snippets.runeFiles);
          await edge.evaluate(snippets.runeExternal);
          await edge.evaluate(() => {
            const pluginOpen = window.open;
            window.__openAttempts = [];
            window.open = (...args) => {
              window.__openAttempts.push(args);
              return pluginOpen.apply(window, args);
            };
          });
          await edge.evaluate(scenario => {
            for (const id of ['__edge_a', '__edge_b', '__edge_proxy']) document.getElementById(id)?.remove();
            const root = document.querySelector('[data-rune-a11y]');
            const makeAnchor = (id, top, href) => {
              const anchor = document.createElement('a');
              anchor.id = id;
              anchor.setAttribute('href', href);
              anchor.setAttribute('aria-description', 'shared');
              anchor.textContent = 'shared';
              anchor.style.cssText = `position:absolute;left:1200px;top:${top}px;width:100px;height:24px;` +
                'pointer-events:none;color:transparent;';
              root.appendChild(anchor);
              return anchor;
            };
            const firstHref = scenario === 'duplicate-destinations' ? 'https://example.com/a' :
              scenario === 'neutral-to-file' ? '/settings' :
              scenario === 'native-resulting-local' ? '/src/Main.kt' : 'https://example.com';
            const first = makeAnchor('__edge_a', 800, firstHref);
            const withSecond = ['duplicate-destinations', 'same-destination',
              'stale-proxy-direct', 'stale-proxy-local'].includes(scenario);
            const secondHref = scenario === 'stale-proxy-local' ? '/src/Main.kt' :
              scenario === 'duplicate-destinations' || scenario === 'stale-proxy-direct'
                ? 'https://example.com/b' : 'https://example.com';
            const second = withSecond ? makeAnchor('__edge_b', 850, secondHref) : null;
            const rect = first.getBoundingClientRect();
            const proxy = document.createElement('div');
            proxy.id = '__edge_proxy';
            const nonLink = scenario === 'non-link-proxy';
            proxy.setAttribute('role', nonLink ? 'combobox' : 'link');
            proxy.setAttribute('aria-label', nonLink ? 'Prompt' :
              scenario === 'duplicate-destinations' || scenario === 'same-destination' ? 'translated' : 'shared');
            proxy.setAttribute('aria-description', nonLink ? 'prompt' : 'shared');
            proxy.style.cssText = `position:absolute;left:${rect.left}px;top:${rect.top}px;` +
              `width:${rect.width}px;height:${rect.height}px;pointer-events:none;color:transparent;`;
            document.body.appendChild(proxy);
            window.__edgeFixture = { first, second, proxy };
            const canvas = document.querySelector('canvas[data-rune-canvas]');
            canvas.setAttribute('aria-activedescendant', proxy.id);
            canvas.focus();
          }, scenario);
          await edge.waitForTimeout(150);
          await edge.evaluate(scenario => {
            const fixture = window.__edgeFixture;
            const root = document.querySelector('[data-rune-a11y]');
            const detached = scenario === 'detached-mutation' || scenario === 'detached-unchanged';
            if (!detached) {
              if (!fixture.first.isConnected) root.appendChild(fixture.first);
              if (fixture.second && !fixture.second.isConnected) root.appendChild(fixture.second);
            }
            if (!fixture.proxy.isConnected) document.body.appendChild(fixture.proxy);
            if (detached) {
              for (const current of document.querySelectorAll('[data-rune-a11y] a[href]')) current.remove();
              if (scenario === 'detached-mutation') {
                fixture.first.setAttribute('href', 'https://example.com/changed');
              }
            } else if (scenario === 'node-replacement' || scenario === 'node-same') {
              const old = fixture.first;
              const replacement = old.cloneNode(true);
              if (scenario === 'node-replacement') replacement.setAttribute('href', 'https://example.com/replaced');
              if (old.isConnected) old.replaceWith(replacement);
              else root.appendChild(replacement);
              fixture.first = replacement;
            }
            const canvas = document.querySelector('canvas[data-rune-canvas]');
            canvas.setAttribute('aria-activedescendant', '__edge_proxy');
            canvas.focus();
            if (scenario === 'cancelled-pointer-enter') {
              const rect = fixture.first.getBoundingClientRect();
              const x = rect.left + rect.width / 2;
              const y = rect.top + rect.height / 2;
              canvas.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, composed: true, pointerId: 89, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 1, clientX: x, clientY: y,
              }));
              canvas.dispatchEvent(new PointerEvent('pointercancel', {
                bubbles: true, cancelable: true, composed: true, pointerId: 89, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 0, clientX: x, clientY: y,
              }));
              // Enter now has no link proxy or anchor. The cancelled pointer must not own it.
              canvas.removeAttribute('aria-activedescendant');
              fixture.proxy.remove();
              canvas.focus();
            }
            window.__edgeKeyEvents = [];
            document.addEventListener('keydown', event => window.__edgeKeyEvents.push({
              key: event.key, prevented: event.defaultPrevented,
            }), false);
            document.addEventListener('click', () => window.open('https://example.com/bubble'));
            if (scenario === 'fresh-zero-initial') {
              fixture.first.setAttribute('href', 'https://example.com/b');
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: 0, clientY: 0,
              }));
              return;
            }
            if (scenario === 'pointer-to-enter') {
              fixture.first.setAttribute('href', 'https://example.com/b');
              const rect = fixture.first.getBoundingClientRect();
              const x = rect.left + rect.width / 2;
              const y = rect.top + rect.height / 2;
              canvas.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, composed: true, pointerId: 88, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 1, clientX: x, clientY: y,
              }));
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
                clientX: x, clientY: y,
              }));
              canvas.dispatchEvent(new KeyboardEvent('keydown', {
                key: 'Enter', bubbles: true, cancelable: true, composed: true,
              }));
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: 0, clientY: 0,
              }));
              canvas.dispatchEvent(new KeyboardEvent('keyup', {
                key: 'Enter', bubbles: true, cancelable: true, composed: true,
              }));
              return;
            }
            const direct = scenario === 'stale-proxy-direct' || scenario === 'stale-proxy-local';
            if (direct) {
              const rect = fixture.second.getBoundingClientRect();
              fixture.second.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              }));
              return;
            }
            const modified = ['native-resulting-external', 'native-resulting-local',
              'native-resulting-mutation'].includes(scenario);
            canvas.dispatchEvent(new KeyboardEvent('keydown', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true, altKey: modified,
            }));
            if (scenario === 'neutral-to-file') fixture.first.setAttribute('href', '/src/Main.kt');
            if (scenario === 'native-resulting-mutation') {
              fixture.first.setAttribute('href', 'https://example.com/changed');
            }
            if (scenario !== 'fresh-after-keyup') {
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: 0, clientY: 0,
              }));
            }
            canvas.dispatchEvent(new KeyboardEvent('keyup', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true,
            }));
            if (scenario === 'neutral-to-file') {
              // Independent work still uses the callback path during a neutral dispatch.
              queueMicrotask(() => window.open('https://example.com/microtask'));
            }
          }, scenario);
          if (scenario === 'fresh-after-keyup') {
            await edge.waitForTimeout(30);
            await edge.evaluate(() => {
              const fixture = window.__edgeFixture;
              fixture.first.setAttribute('href', 'https://example.com/after-enter');
              const rect = fixture.first.getBoundingClientRect();
              fixture.first.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              }));
            });
          }
          await edge.waitForTimeout(100);
          const outcome = await edge.evaluate(() => ({
            calls: window.__externalCalls.slice(), files: window.__fileCalls.map(call => call.href),
            attempts: window.__openAttempts.map(args => args[0]),
            native: window.__nativeOpenCalls.map(args => args[0]),
            keys: window.__edgeKeyEvents.slice(),
          }));
          const externalPages = pages.filter(url => url.startsWith('https://example.com'));
          const bubbleAttempts = outcome.attempts.filter(url => url === 'https://example.com/bubble').length;
          const bubbleNative = outcome.native.filter(url => url === 'https://example.com/bubble').length;
          const bubbleCallbacks = outcome.calls.filter(url => url === 'https://example.com/bubble').length;
          const expectedNativeBubble = callbackBubble ? 0 : bubble;
          assert(JSON.stringify(outcome.calls) === JSON.stringify(expected) &&
            JSON.stringify(outcome.files) === JSON.stringify(expectedFiles) &&
            bubbleAttempts === bubble && bubbleNative === expectedNativeBubble &&
            bubbleCallbacks === (callbackBubble ? bubble : 0) &&
            outcome.native.length === expectedNativeBubble && externalPages.length === 0 &&
            (!nativeKey || outcome.keys.some(event => event.key === 'Enter')),
            `Rune keyboard edge ${scenario} was wrong: ${JSON.stringify({
              outcome, externalPages, expected, expectedFiles, bubble, callbackBubble, bubbleAttempts,
              bubbleNative, bubbleCallbacks, expectedNativeBubble, nativeKey,
            })}`);
        } finally {
          await edgeContext.close();
        }
      }
    }
    async function runComposerKeyboardSuite() {
      step = 'composer keyboard';
      const run = async inject => {
        const composerContext = await wideContext();
        const promptRequests = [];
        try {
          const created = await composerContext.request.post(`${origin}/api/session`, {
            data: { title: 'Rune keyboard contract', location: { directory: workspace } },
          });
          assert(created.ok(), `Rune keyboard session creation failed: ${created.status()}`);
          const sessionID = (await created.json()).data.id;
          const composer = await composerContext.newPage();
          composer.on('request', request => {
            if (/\/api\/session\/[^/]+\/prompt/.test(request.url())) promptRequests.push(request.url());
          });
          await composer.route(/\/api\/session\/[^/]+\/prompt(?:_async)?(?:\?|$)/, route => route.fulfill({
            status: 200, contentType: 'application/json', body: '{}',
          }));
          // The textarea can accept input before Rune has a model. In that window Enter
          // opens the picker, so two otherwise identical runs can submit different counts.
          const catalog = `${origin}/api/model?location%5Bdirectory%5D=${encodeURIComponent(workspace)}`;
          const [models] = await Promise.all([
            composer.waitForResponse(r => r.url() === catalog && r.ok()),
            composer.goto(`${origin}/?session=${encodeURIComponent(sessionID)}&directory=${encodeURIComponent(workspace)}`),
          ]);
          await models.finished();
          await composer.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const field = composer.locator('textarea[enterkeyhint="send"]:not([inert])');
          await field.waitFor({ timeout: 15000 });
          await composer.evaluate(() => {
            window.__composerKeyLog = [];
            const record = phase => event => window.__composerKeyLog.push({
              phase, key: event.key, shift: event.shiftKey, prevented: event.defaultPrevented,
            });
            window.__composerRecord = record;
            window.addEventListener('keydown', record('window-pre'), true);
            document.addEventListener('keydown', record('document'), false);
          });
          if (inject) {
            await composer.evaluate(snippets.runeFiles);
            await composer.evaluate(snippets.runeExternal);
          }
          await composer.evaluate(() =>
            window.addEventListener('keydown', window.__composerRecord('window-post'), true));
          await field.focus();
          await composer.keyboard.type('abc');
          const typed = await field.inputValue();
          const beforeShift = promptRequests.length;
          await composer.keyboard.press('Shift+Enter');
          await composer.waitForTimeout(80);
          const shifted = await field.inputValue();
          const shiftRequests = promptRequests.length - beforeShift;
          const beforeEnter = promptRequests.length;
          // The request follows asynchronous work, so await it before counting duplicates.
          await Promise.all([
            composer.waitForRequest(request => request.url().startsWith(`${origin}/api/session/${sessionID}/prompt`),
              { timeout: 5000 }),
            composer.keyboard.press('Enter'),
          ]);
          await composer.waitForTimeout(120);
          const enterRequests = promptRequests.length - beforeEnter;
          await composer.keyboard.press('Escape');
          await composer.waitForTimeout(80);
          return {
            typed, shifted, shiftRequests, enterRequests,
            keys: await composer.evaluate(() => window.__composerKeyLog.slice()),
          };
        } finally {
          await composerContext.close();
        }
      };
      const baseline = await run(false);
      const injected = await run(true);
      assert(injected.typed === baseline.typed && injected.typed.includes('abc') &&
        injected.shifted === baseline.shifted && injected.shiftRequests === baseline.shiftRequests &&
        injected.enterRequests === baseline.enterRequests && baseline.enterRequests === 1 &&
        JSON.stringify(injected.keys) === JSON.stringify(baseline.keys),
        `Rune composer keyboard behavior changed with injections: ${JSON.stringify({ baseline, injected })}`);
    }
    step = 'links';
    await rune.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
    await rune.evaluate(snippets.runeFiles);
    await rune.evaluate(snippets.runeExternal);
    const fileLink = 'a[aria-description="src/Main.kt"]';
    await clickLink(rune, fileLink);
    await rune.waitForFunction(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt', null, { timeout: 5000 });
    await clickLink(rune, 'a[aria-description="/src/Main.kt"]');
    await rune.waitForFunction(() => window.__fileCalls.at(-1)?.href === '/src/Main.kt', null, { timeout: 5000 });
    // The mirror puts the center of "lines" in the gap after the preceding web link.
    // Use the fourth painted target, with only file and external navigation enabled.
    await rune.mouse.click(...(await paintedLinks(rune, 'Rune complete.', 4))[3]);
    await rune.waitForFunction(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt#L2-L3', null, { timeout: 5000 });
    await rune.waitForFunction(() => window.__opencodeIntellijRuneLinkHandlers?.external === true,
      null, { timeout: 5000 });
    await rune.mouse.click(...(await paintedLinks(rune, 'Rune complete.', 4))[2]);
    await rune.waitForFunction(() => window.__externalCalls.length > 0, null, { timeout: 5000 })
      .catch(async () => { throw new Error('Rune external link was not forwarded: ' +
        JSON.stringify({url:rune.url(), calls:await rune.evaluate(() => window.__externalCalls), flags:await rune.evaluate(() => window.__opencodeIntellijRuneLinkHandlers), errors})); });
    assert(await rune.evaluate(() => window.__externalCalls.at(-1)) === 'https://example.com',
      'Rune external link was not forwarded');
    // The modified file click can open a side panel, moving the remaining inline targets.
    const fileCalls = await rune.evaluate(() => window.__fileCalls.length);
    const diffCalls = await rune.evaluate(() => window.__diffCalls.length);
    await clickLink(rune, fileLink, 'Alt');
    assert(await rune.evaluate(() => window.__fileCalls.length) === fileCalls &&
      await rune.evaluate(() => window.__diffCalls.length) === diffCalls,
      'Modified Rune Markdown link did not keep native file-link behavior');

    // Ordinary links retain drag rejection; only modified file-tree rows tolerate intermediate motion.
    const dragContext = await wideContext();
    try {
      const dragPage = await dragContext.newPage();
      await dragPage.goto(rune.url());
      await dragPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await dragPage.evaluate(() => { window.__fileCalls = []; window.__diffCalls = []; });
      await dragPage.evaluate(snippets.runeFiles);
      const { x: dragX, y: dragY } = await hoverLink(dragPage, fileLink);
      await dragPage.mouse.down();
      await dragPage.mouse.move(dragX + 20, dragY, { steps: 4 });
      await dragPage.mouse.move(dragX, dragY, { steps: 4 });
      await dragPage.mouse.up();
      await dragPage.waitForTimeout(250);
      assert(await dragPage.evaluate(() => window.__fileCalls.length) === 0 &&
        await dragPage.evaluate(() => window.__diffCalls.length) === 0,
      'Ordinary Rune link drag-away/back opened a destination');
    } finally {
      await dragContext.close();
    }
    step = 'code';
    await rune.evaluate(() => { window.__codeCalls = []; });
    await rune.evaluate(snippets.runeCode);
    await rune.waitForFunction(() => document.body.innerText.includes('src/Main.kt:L1'), null, { timeout: 10000 });
    await rune.waitForTimeout(250);
    const codePoint = await visibleTextPoint(rune, 'src/Main.kt:L1');
    await rune.mouse.click(...codePoint);
    await rune.waitForFunction(() => window.__codeCalls.length > 0, null, { timeout: 5000 })
      .catch(async () => {
        const diagnostic = await rune.evaluate(({ x, y }) => {
          const base = {
            url: location.href,
            calls: window.__codeCalls,
            files: window.__fileCalls,
            external: window.__externalCalls,
            text: document.body.innerText.slice(-2500),
            element: document.elementFromPoint(x, y)?.outerHTML?.slice(0, 1200) || null,
          };
          const walker = document.createTreeWalker(document.querySelector('[data-rune-a11y]'), NodeFilter.SHOW_TEXT);
          let node = null;
          let at = -1;
          while (walker.nextNode()) {
            at = (walker.currentNode.nodeValue || '').indexOf('src/Main.kt:L1');
            if (at >= 0) { node = walker.currentNode; break; }
          }
          if (!node) return base;
          const range = document.createRange();
          range.setStart(node, at); range.setEnd(node, at + 'src/Main.kt:L1'.length);
          const ancestors = [];
          for (let element = node.parentElement; element && ancestors.length < 4; element = element.parentElement) {
            ancestors.push({
              tag: element.tagName, id: element.id, role: element.getAttribute('role'),
              href: element.getAttribute('href'), text: element.textContent.slice(0, 300),
            });
          }
          return {
            ...base,
            node: node.parentElement?.outerHTML?.slice(0, 2000),
            ancestors,
            range: range.getBoundingClientRect().toJSON(),
            clientRects: Array.from(range.getClientRects()).map(rect => rect.toJSON()),
          };
        }, { x: codePoint[0], y: codePoint[1] });
        throw new Error('Rune code reference was not forwarded: ' + JSON.stringify({
          diagnostic,
          flags: await rune.evaluate(() => window.__opencodeIntellijRuneLinkHandlers),
        }));
      });
    assert(await rune.evaluate(() => window.__codeCalls.at(-1)) === 'src/Main.kt:L1',
      'Rune inline code reference was not forwarded');
    const codeCalls = await rune.evaluate(() => window.__codeCalls.length);
    const prosePoint = await visibleTextPoint(rune, 'Rune complete', 'Rune'.length);
    await rune.mouse.click(...prosePoint);
    await rune.waitForTimeout(250);
    assert(await rune.evaluate(() => window.__codeCalls.length) === codeCalls,
      'Rune prose triggered code navigation');
    step = 'input';
    const clipboard = snippets.runeClipboard;
    // The composer and file picker share both a URL and a textarea. A delayed IDE read
    // may complete only while that same logical field owns the proxy.
    const inputContext = await openContext({ locale: 'de-DE', viewport: { width: 1200, height: 900 } });
    try {
      const input = await inputContext.newPage();
      await input.goto(rune.url());
      await input.waitForFunction(() => document.activeElement?.matches('textarea[enterkeyhint="send"]:not([inert])'));
      await input.keyboard.type('Test');
      await input.evaluate(() => {
        window.__prompt = document.activeElement;
        window.__route = location.href;
        window.__pastes = 0;
        window.addEventListener('paste', () => window.__pastes++, true);
      });
      await input.evaluate(clipboard.capturePaste);
      await input.evaluate(snippets.runeCommands.OpenFile);
      await input.waitForFunction(() => document.activeElement === window.__prompt &&
        !window.__prompt.enterKeyHint && document.querySelector('#switcher[role="dialog"]'), null, { timeout: 5000 });
      await input.evaluate(clipboard.paste);
      await input.evaluate(clipboard.chat);
      assert(await input.evaluate(() => window.__pasteResult === 'stale' && window.__dropResult === false &&
        !window.__prompt.value && !window.__pastes && window.__route === location.href),
      'Delayed composer paste or IDE text landed in the Rune switcher');
      await input.evaluate(clipboard.capturePaste);
      await input.evaluate(clipboard.paste);
      assert(await input.evaluate(() => window.__pasteResult === 'accepted' && window.__prompt.value === 'NEW'),
        'An intentional paste into the Rune switcher was lost');
      await input.keyboard.press('Escape');
      await input.locator('#switcher[role="dialog"]').waitFor({ state: 'detached' });
      await input.mouse.click(...await visibleTextPoint(input, 'Rune complete', 'Rune'.length));
      // 2.6.0 restores the prompt mirror a frame after releasing the textarea.
      await input.waitForFunction(() => document.activeElement?.matches('canvas[data-rune-canvas]') &&
        window.__prompt.inert && [...document.querySelectorAll('#composer #editor-scroll [role]')]
          .some(el => el._a11yPath?.endsWith('/prompt-clip/prompt')), null, { timeout: 5000 });
      await input.evaluate(clipboard.chat);
      await input.waitForFunction(() => window.__dropResult === true && document.activeElement === window.__prompt &&
        window.__prompt.value === 'Testfrom IDE', null, { timeout: 5000 });
      step = 'draft location shortcuts';
      await input.evaluate(() => {
        window.__draftKeys = [];
        window.addEventListener('keydown', e => window.__draftKeys.push(e.code), true);
      });
      const { NewSession, SelectWorktree, CycleLocation, ChooseBranch } = snippets.runeCommands;
      for (const command of [SelectWorktree, CycleLocation, ChooseBranch]) await input.evaluate(command);
      assert(await input.evaluate(() => !window.__draftKeys.length), 'Location keys reached a conversation');
      await input.evaluate(NewSession);
      const draftReady = () => input.waitForFunction(() => {
        const query = new URLSearchParams(location.search);
        return query.get('directory') && !query.has('session') &&
          !document.querySelector('[data-rune-a11y] [role="dialog"]') &&
          document.querySelector('#composer[role="form"]')?._a11yPath?.endsWith('/draft-composer/composer') &&
          [...document.querySelectorAll('[data-rune-a11y] button')].some(b =>
            b._a11yPath?.endsWith('/draft-location/location/location-pickers/location-branch'));
      }, null, { timeout: 8000 });
      await draftReady();
      await input.evaluate(SelectWorktree);
      await input.locator('#project-switcher[role="dialog"]').waitFor({ timeout: 5000 });
      await input.evaluate(() => { window.__draftKeys.length = 0; });
      await input.evaluate(CycleLocation);
      assert(await input.evaluate(() => !window.__draftKeys.length), 'Location key reached the open picker');
      await input.keyboard.press('Escape');
      await draftReady();
      // Only a new worktree has a branch picker, and the remembered location decides where a
      // cycle lands. A local checkout shows the fixture's current branch as its plain label.
      const branchLabel = () => input.evaluate(() => [...document.querySelectorAll('[data-rune-a11y] button')]
        .find(b => b._a11yPath?.endsWith('/location-pickers/location-branch'))?.textContent);
      const cycle = async () => {
        const before = await branchLabel();
        await input.evaluate(CycleLocation);
        await input.waitForFunction(before => [...document.querySelectorAll('[data-rune-a11y] button')]
          .some(b => b._a11yPath?.endsWith('/location-pickers/location-branch') && b.textContent !== before),
        before, { timeout: 5000 });
      };
      await cycle();
      assert(await input.evaluate(() => window.__draftKeys.includes('KeyL')), 'Location key was not sent');
      if (await branchLabel() === 'fixture-branch') await cycle();
      await input.evaluate(ChooseBranch);
      await input.locator('#branch-picker[role="dialog"]').waitFor({ timeout: 5000 });
    } finally { await inputContext.close(); }
    step = 'input';
    await rune.locator('#composer').waitFor({ timeout: 15000 });
    const composerPoint = await rune.evaluate(() => {
      const rect = document.querySelector('#composer').getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + 20];
    });
    await rune.mouse.click(...composerPoint);
    await rune.waitForFunction(() => document.activeElement?.matches('textarea[enterkeyhint="send"]:not([inert])'),
      null, { timeout: 5000 });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.paste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'accepted',
      'Rune plain-text paste was not accepted');
    assert(await rune.evaluate(() => document.activeElement?.value.includes('NEW')),
      'Rune plain-text paste did not reach the Prompt proxy');
    await rune.evaluate(() => {
      window.__pasteResult = null;
      window.addEventListener('drop', event => event.stopImmediatePropagation(), { capture: true, once: true });
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.mixedPaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'rejected',
      'Rune rejected the first project reference but requested native clipboard access');
    await rune.evaluate(() => {
      window.__pasteResult = null;
      const canvas = document.querySelector('canvas[data-rune-canvas]');
      const field = document.activeElement;
      window.__acceptReference = event => {
        if (event.dataTransfer?.getData('text/plain') === 'file:src/Main.kt') event.preventDefault();
      };
      window.__rejectFilePaste = event => event.stopImmediatePropagation();
      canvas.addEventListener('drop', window.__acceptReference, true);
      field.addEventListener('paste', window.__rejectFilePaste, true);
      window.__cleanupMixedPaste = () => {
        canvas.removeEventListener('drop', window.__acceptReference, true);
        field.removeEventListener('paste', window.__rejectFilePaste, true);
      };
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.mixedPaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'rejected',
      'Rune mixed reference/rejected-file paste reported acceptance or native fallback');
    await rune.evaluate(() => window.__cleanupMixedPaste());
    await rune.evaluate(() => {
      window.__pasteResult = null;
      const field = document.activeElement;
      window.__rejectFileOnlyPaste = event => event.stopImmediatePropagation();
      field.addEventListener('paste', window.__rejectFileOnlyPaste, true);
      window.__cleanupFileOnlyPaste = () =>
        field.removeEventListener('paste', window.__rejectFileOnlyPaste, true);
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.filePaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'native',
      'Rune unhandled file-only paste did not retain native fallback');
    await rune.evaluate(() => window.__cleanupFileOnlyPaste());
    await rune.evaluate(() => {
      window.__pasteResult = null;
      const canvas = document.querySelector('canvas[data-rune-canvas]');
      const field = document.activeElement;
      window.__acceptTextReference = event => {
        if (event.dataTransfer?.getData('text/plain') === 'file:src/Main.kt') event.preventDefault();
      };
      window.__stopTextPaste = event => event.stopImmediatePropagation();
      canvas.addEventListener('drop', window.__acceptTextReference, true);
      field.addEventListener('paste', window.__stopTextPaste, true);
      window.__cleanupTextFallback = () => {
        canvas.removeEventListener('drop', window.__acceptTextReference, true);
        field.removeEventListener('paste', window.__stopTextPaste, true);
      };
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.referenceTextPaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'accepted' &&
      await rune.evaluate(() => document.activeElement?.value.includes('NEW')),
      'Rune successful text fallback after an accepted reference reported rejection');
    await rune.evaluate(() => window.__cleanupTextFallback());
    await rune.evaluate(() => { window.__dropResult = null; });
    await rune.evaluate(clipboard.drop);
    assert(await rune.evaluate(() => window.__dropResult) === true,
      'Rune file/reference drop was not acknowledged');
    const capturedRoute = rune.url();
    const staleRoute = `${origin}/?session=ses_stale`;
    const guardedDrop = clipboard.guardedDrop.split('FIXTURE_URL').join(capturedRoute);
    await rune.evaluate(() => {
      window.__dropResult = null;
      window.__guardedDropEvents = 0;
      document.querySelector('canvas[data-rune-canvas]').addEventListener('drop', () => {
        window.__guardedDropEvents++;
      }, true);
    });
    await rune.evaluate(() => history.replaceState(history.state, '', '/?session=ses_stale'));
    await rune.evaluate(guardedDrop);
    const staleDrop = await rune.evaluate(() => ({
      result: window.__dropResult, events: window.__guardedDropEvents,
    }));
    await rune.evaluate(route => history.replaceState(history.state, '', route), capturedRoute);
    assert(staleDrop.result === false && staleDrop.events === 0,
      `Rune stale drop crossed its captured route: ${JSON.stringify(staleDrop)}`);
    await rune.locator('textarea[enterkeyhint="send"]:not([inert])').focus();
    const guardedCapture = clipboard.guardedCapturePaste.split('FIXTURE_URL').join(capturedRoute);
    const guardedPaste = clipboard.guardedPaste.split('FIXTURE_URL').join(capturedRoute);
    await rune.evaluate(() => {
      window.__pasteResult = null;
      window.__guardedPasteEvents = 0;
      document.activeElement.addEventListener('paste', () => { window.__guardedPasteEvents++; }, true);
    });
    await rune.evaluate(guardedCapture);
    await rune.evaluate(() => history.replaceState(history.state, '', '/?session=ses_stale'));
    await rune.evaluate(guardedPaste);
    const stalePaste = await rune.evaluate(() => ({
      result: window.__pasteResult, events: window.__guardedPasteEvents,
    }));
    await rune.evaluate(route => history.replaceState(history.state, '', route), capturedRoute);
    assert(stalePaste.result === 'stale' && stalePaste.events === 0,
      `Rune stale paste crossed its captured route: ${JSON.stringify(stalePaste)}`);
    await rune.evaluate(() => {
      const field = document.activeElement;
      window.__focusProxy = field;
      field.setSelectionRange(1, 2);
    });
    await rune.waitForTimeout(100);
    await rune.evaluate(() => {
      const field = window.__focusProxy;
      window.__focusBefore = { value: field.value, start: field.selectionStart, end: field.selectionEnd };
    });
    await rune.evaluate(snippets.runeCommands.CancelOrStop);
    await rune.waitForTimeout(100);
    const focusAfter = await rune.evaluate(() => ({
      same: document.activeElement === window.__focusProxy,
      value: document.activeElement?.value,
      start: document.activeElement?.selectionStart,
      end: document.activeElement?.selectionEnd,
      before: window.__focusBefore,
    }));
    assert(focusAfter.same && focusAfter.value === focusAfter.before.value &&
      focusAfter.start === focusAfter.before.start && focusAfter.end === focusAfter.before.end,
      `Rune Cancel/Stop moved the composer caret: ${JSON.stringify(focusAfter)}`);
    step = 'busy-stop';
    const busyContext = await openContext();
    const busyPage = await busyContext.newPage();
    await busyPage.route('**/api/session/active', route => route.fulfill({
      contentType: 'application/json',
      body: JSON.stringify({ data: { [busyID]: { type: 'running' } } }),
    }));
    const interruptRequest = busyPage.waitForEvent('request', {
      predicate: request => request.url().includes(`/api/session/${busyID}/interrupt`) && request.method() === 'POST',
      timeout: 8000,
    }).catch(() => null);
    try {
      await busyPage.goto(`${origin}/?session=${encodeURIComponent(busyID)}&directory=${encodeURIComponent(workspace)}`,
        { waitUntil: 'domcontentloaded' });
      await busyPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await busyPage.locator('[id^="scroll-ses_"]').waitFor({ timeout: 15000 });
      await busyPage.getByText(/Busy fixture/).first().waitFor({ state: 'attached', timeout: 15000 });
      await busyPage.locator('#composer').waitFor({ timeout: 15000 });
      const busyComposerPoint = await busyPage.evaluate(() => {
        const rect = document.querySelector('#composer').getBoundingClientRect();
        return [rect.left + rect.width / 2, rect.top + 20];
      });
      await busyPage.mouse.click(...busyComposerPoint);
      await busyPage.locator('textarea[enterkeyhint="send"]:not([inert])').focus();
      await busyPage.evaluate(() => {
        window.__busyKeys = [];
        document.addEventListener('keydown', event => window.__busyKeys.push({
          key: event.key, code: event.code, target: event.target?.tagName,
          active: document.activeElement?.tagName,
        }), true);
      });
      await busyPage.evaluate(snippets.runeCommands.CancelOrStop);
      const stopped = await interruptRequest;
      assert(stopped, 'Rune Cancel/Stop did not emit the busy-session interrupt request: ' + JSON.stringify({
        url: busyPage.url(), text: (await busyPage.locator('body').innerText()).slice(-2500),
        keys: await busyPage.evaluate(() => window.__busyKeys),
        active: await busyPage.evaluate(() => document.activeElement?.outerHTML?.slice(0, 500)),
      }));
      assert(await busyPage.evaluate(() => document.activeElement?.matches('textarea')),
        'Rune busy Stop moved focus out of the composer');
    } finally {
      await busyContext.close();
    }
    step = 'commands';
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    await rune.waitForFunction(() => location.search.includes('settings'), null, { timeout: 8000 });
    await rune.keyboard.press('Escape');
    await rune.waitForFunction(() => !location.search.includes('settings'), null, { timeout: 5000 });
    await rune.evaluate(snippets.runeCommands.NewSession);
    await rune.waitForFunction(oldID => !location.href.includes(oldID), id, { timeout: 8000 });
    const existing = await rune.request.get(`${origin}/api/session/${id}`);
    const existingJson = await existing.json();
    const existingInfo = existingJson.data || existingJson;
    assert(existing.ok() && existingInfo.time?.archived !== true,
      'New Session archived the existing Rune conversation');
    const closeSettings = async () => {
      if (!rune.url().includes('settings')) return;
      await rune.keyboard.press('Escape');
      await rune.waitForFunction(() => !location.search.includes('settings'), null, { timeout: 5000 });
    };
    step = 'keybinds';
    const reload = async () => {
      await rune.reload();
      await rune.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await rune.waitForTimeout(400);
      await rune.evaluate(() => {
        window.__keyEvents = [];
        document.addEventListener('keydown', event => window.__keyEvents.push({
          key: event.key, code: event.code, location: event.location,
          ctrlKey: event.ctrlKey, metaKey: event.metaKey,
          altKey: event.altKey, shiftKey: event.shiftKey,
          inField: !!document.activeElement?.matches('textarea, input'),
        }), true);
      });
    };
    const setKeybind = async spec => {
      await closeSettings();
      await rune.evaluate(value => {
        const key = 'opencode.global.dat:settings.v3';
        let settings = {};
        try { settings = JSON.parse(localStorage.getItem(key) || '{}'); } catch (_) {}
        settings.keybinds = { ...(settings.keybinds || {}), 'settings.open': value };
        // mod++ is also Rune's default zoom-in chord; remove that competing owner for this case.
        if (value === 'mod++') settings.keybinds['view.zoomIn'] = 'none';
        localStorage.setItem(key, JSON.stringify(settings));
      }, spec);
      await reload();
    };
    const setRawStorage = async (namespacedRaw, bareRaw, reloadAfter = true) => {
      await closeSettings();
      await rune.evaluate(({ namespacedRaw, bareRaw }) => {
        const set = (key, raw) => raw === null ? localStorage.removeItem(key) : localStorage.setItem(key, raw);
        set('opencode.global.dat:settings.v3', namespacedRaw);
        set('settings.v3', bareRaw);
      }, { namespacedRaw, bareRaw });
      if (reloadAfter) await reload();
    };
    const primary = await rune.evaluate(() => {
      const platform = (navigator.userAgentData?.platform || navigator.platform || '').trim();
      return /^(?:mac|iphone|ipad|ipod|ios)/i.test(platform) ? 'metaKey' : 'ctrlKey';
    });
    const expectedEvent = (key, code, mods = {}) => ({
      key, code, location: 0, ctrlKey: false, metaKey: false, altKey: false, shiftKey: false,
      ...mods,
      ...(mods.alt ? { altKey: true } : {}),
      ...(mods.shift ? { shiftKey: true } : {}),
      ...(mods.primary ? { [primary]: true } : {}),
    });
    const assertEvent = (actual, expected, label) => {
      assert(actual, `${label}: no key event dispatched`);
      // Physical-key matching must never supply printable input to the prompt.
      const layout = expected.altKey && !expected.metaKey &&
        (!expected.ctrlKey || (actual.inField && primary === 'ctrlKey'));
      for (const field of ['key', 'code', 'location', 'ctrlKey', 'metaKey', 'altKey', 'shiftKey']) {
        assert(actual[field] === (layout && field === 'key' ? '\u0080' : expected[field]),
          `${label}: ${field} was ${actual[field]}, expected ${expected[field]} (${JSON.stringify(actual)})`);
      }
    };
    const openSettings = async label => {
      await rune.evaluate(snippets.runeCommands.OpenSettings);
      await rune.waitForFunction(() => location.search.includes('settings'), null, { timeout: 8000 })
        .catch(async () => {
          throw new Error(`Rune shortcut did not open Settings for ${label}: ` + JSON.stringify({
            url: rune.url(), events: await rune.evaluate(() => window.__keyEvents),
          }));
        });
      return rune.evaluate(() => window.__keyEvents);
    };
    const validCases = [
      ['mod+alt+shift+j', [expectedEvent('J', 'KeyJ', { primary: true, alt: true, shift: true })]],
      ['alt+semicolon', [expectedEvent(';', 'Semicolon', { alt: true })]],
      ['mod+alt+j mod+alt+k', [
        expectedEvent('j', 'KeyJ', { primary: true, alt: true }),
        expectedEvent('k', 'KeyK', { primary: true, alt: true }),
      ]],
      ['alt+,', [expectedEvent(',', 'Comma', { alt: true })]],
      ['mod++', [expectedEvent('+', 'NumpadAdd', { primary: true, location: 3 })]],
      ['ctrl + j', [expectedEvent('j', 'KeyJ', { ctrlKey: true })]],
      ['mod+period', [expectedEvent('.', 'Period', { primary: true })]],
      ['primary+j', [expectedEvent('j', 'KeyJ', { primary: true })]],
      ['opt+j', [expectedEvent('j', 'KeyJ', { alt: true })]],
      ['alt+shift+=', [expectedEvent('+', 'Equal', { alt: true, shift: true })]],
      ['alt+shift+[', [expectedEvent('{', 'BracketLeft', { alt: true, shift: true })]],
    ];
    for (const [spec, expected] of validCases) {
      await setKeybind(spec);
      const events = await openSettings(spec);
      assert(events.length === expected.length, `${spec}: expected ${expected.length} events, got ${events.length}`);
      expected.forEach((event, index) => assertEvent(events[index], event, spec));
      await closeSettings();
    }
    await setKeybind('none');
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    await rune.waitForTimeout(500);
    assert(!rune.url().includes('settings'), 'Unbound Rune command still dispatched');
    assert(await rune.evaluate(() => window.__keyEvents.length) === 0, 'Unbound Rune command emitted a key');
    for (const spec of ['mod+notakey', 'mod+alt+j,mod+notakey', 'mod+k+shift', 'mod+mod+k', ['mod+alt+j']]) {
      await setKeybind(spec);
      const events = await openSettings(`malformed ${JSON.stringify(spec)}`);
      assert(events.length === 1, `Malformed ${JSON.stringify(spec)} dispatched extra events`);
      assertEvent(events[0], expectedEvent(',', 'Comma', { primary: true }), `malformed ${JSON.stringify(spec)}`);
      await closeSettings();
    }
    const bareCustom = JSON.stringify({ keybinds: { 'settings.open': 'alt+j' } });
    await setRawStorage(JSON.stringify({ keybinds: {} }), bareCustom);
    let events = await openSettings('namespaced empty beats bare');
    assertEvent(events[0], expectedEvent(',', 'Comma', { primary: true }), 'namespaced empty beats bare');
    await closeSettings();
    await setRawStorage('{', bareCustom);
    events = await openSettings('namespaced malformed beats bare');
    assertEvent(events[0], expectedEvent(',', 'Comma', { primary: true }), 'namespaced malformed beats bare');
    await closeSettings();
    await setRawStorage(null, bareCustom, false);
    await rune.evaluate(() => { window.__keyEvents = []; });
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    events = await rune.evaluate(() => window.__keyEvents);
    assertEvent(events[0], expectedEvent('j', 'KeyJ', { alt: true }), 'bare fallback without namespaced key');
    await closeSettings();
    step = 'features';
    await rune.evaluate(() => { window.__cursors = []; window.__heartbeats = []; window.__chunkCalls = []; });
    await rune.evaluate(snippets.cursor);
    await rune.evaluate(snippets.heartbeat);
    await rune.evaluate(snippets.runeChunks);
    await rune.locator('#composer').waitFor({ timeout: 15000 });
    const cursorPoint = await rune.evaluate(() => {
      const rect = document.querySelector('#composer').getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + 20];
    });
    await rune.mouse.move(...cursorPoint);
    await rune.waitForFunction(() => window.__cursors.includes('text'), null, { timeout: 5000 });
    assert(await rune.evaluate(() => window.__heartbeats.includes('visible')),
      'Rune renderer heartbeat did not fire');
    await rune.evaluate(() => {
      const reason = new Error('Failed to fetch https://example.com/snippets/session-view/inline0.js');
      window.dispatchEvent(new PromiseRejectionEvent('unhandledrejection', {
        promise: Promise.resolve(), reason,
      }));
    });
    await rune.waitForFunction(() => window.__chunkCalls.length === 1, null, { timeout: 5000 });
    await rune.evaluate(() => {
      const reason = new Error('Failed to fetch https://example.com/snippets/other/inline1.js');
      window.dispatchEvent(new PromiseRejectionEvent('unhandledrejection', {
        promise: Promise.resolve(), reason,
      }));
    });
    await rune.waitForTimeout(150);
    assert(await rune.evaluate(() => window.__chunkCalls.length) === 1,
      'Rune chunk recovery notified more than once');
    const mirror = await context.newPage();
    await mirror.goto(origin);
    await mirror.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await mirror.evaluate(() => { window.__storageReports = []; });
    await mirror.evaluate(snippets.syncStorage);
    // Running the installed script again reports at once. Seeding and reporting in one task keeps
    // Rune's own settings writes from replacing the seed before it is read.
    const mirrored = await mirror.evaluate(`localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
      general: { locale: 'en' }, permissions: { autoApprove: true },
    }));
    ${snippets.syncStorage};
    window.__storageReports.at(-1)`);
    const mirroredSettings = JSON.parse(mirrored['opencode.global.dat:settings.v3']);
    assert(mirroredSettings.general.locale === 'en' && mirroredSettings.permissions === undefined,
      'Rune settings mirror leaked permissions or lost preferences');
    await mirror.close();
    step = 'promotions';
    const promo = await context.newPage();
    const queueKey = 'opencode.global.dat:tips.queue';
    const providerKey = 'opencode.global.dat:new-session.provider-tip';
    const savedTips = JSON.stringify({ current: 'browse', shownAt: 123, dismissed: ['hex'], dismissedAt: 456, firstSeen: 789 });
    const savedProvider = '{"dismissedAt":123}';
    await promo.addInitScript(({ queueKey, providerKey, savedTips, savedProvider, script }) => {
      if (sessionStorage.getItem('promo-seeded') !== 'yes') {
        sessionStorage.setItem('promo-seeded', 'yes');
        localStorage.setItem(queueKey, savedTips);
        localStorage.setItem(providerKey, savedProvider);
        localStorage.setItem('promo-other', 'kept');
      }
      if (sessionStorage.getItem('hide-tips-test') === null) sessionStorage.setItem('hide-tips-test', 'on');
      window.__nativeGet = Storage.prototype.getItem;
      if (sessionStorage.getItem('hide-tips-test') === 'on') (0, eval)(script);
    }, { queueKey, providerKey, savedTips, savedProvider, script: snippets.promotions });
    await promo.goto(origin);
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForTimeout(1500);
    const readPromo = () => promo.evaluate(({ queueKey, providerKey }) => {
      const paths = [...document.querySelectorAll('[data-rune-a11y] *')].map(element => element._a11yPath || '');
      const keys = [];
      for (let index = 0; index < localStorage.length; index++) keys.push(localStorage.key(index));
      const raw = key => window.__nativeGet.call(localStorage, key);
      return {
        installed: window.__opencodeIntellijHidePromotionalTipsInstalled === true,
        hasProvider: paths.some(path => path.includes('/home-tip-place/home-tip/home-tip-open')),
        enumeration: keys,
        queueView: localStorage.getItem(queueKey),
        providerView: localStorage.getItem(providerKey),
        queueRaw: raw(queueKey),
        providerRaw: raw(providerKey),
        other: raw('promo-other'),
      };
    }, { queueKey, providerKey });
    const suppressed = await readPromo();
    const queueView = JSON.parse(suppressed.queueView);
    const providerView = JSON.parse(suppressed.providerView);
    assert(suppressed.installed && !suppressed.hasProvider,
      `Rune provider tip remained visible: ${JSON.stringify(suppressed)}`);
    assert(queueView.current === '' && queueView.shownAt === Number.MAX_SAFE_INTEGER &&
      queueView.firstSeen === Number.MAX_SAFE_INTEGER && providerView.dismissedAt === Number.MAX_SAFE_INTEGER,
      `Rune promotional views were incomplete: ${JSON.stringify(suppressed)}`);
    assert(suppressed.queueRaw === savedTips && suppressed.providerRaw === savedProvider && suppressed.other === 'kept',
      `Rune promotional suppression changed saved history: ${JSON.stringify(suppressed)}`);
    const writes = await promo.evaluate(({ queueKey, providerKey }) => {
      localStorage.setItem(queueKey, '{"current":"hex"}');
      localStorage.setItem(providerKey, '{"dismissedAt":999}');
      localStorage.removeItem(queueKey);
      localStorage.removeItem(providerKey);
      return {
        queue: window.__nativeGet.call(localStorage, queueKey),
        provider: window.__nativeGet.call(localStorage, providerKey),
      };
    }, { queueKey, providerKey });
    assert(writes.queue === savedTips && writes.provider === savedProvider,
      `Rune setItem/removeItem changed promotional history: ${JSON.stringify(writes)}`);
    const semantics = await promo.evaluate(({ queueKey, providerKey }) => {
      const queueView = localStorage.getItem(queueKey);
      const arrayQueue = localStorage.getItem([queueKey]);
      localStorage.setItem([providerKey], '{"dismissedAt":999}');
      const first = localStorage.key(0);
      let noArgThrew = false;
      try { localStorage.key(); } catch (_) { noArgThrew = true; }
      let coercions = 0;
      const changingKey = { toString() { return ++coercions === 1 ? 'promo-other' : queueKey; } };
      const ordinary = localStorage.getItem(changingKey);
      let writeCoercions = 0;
      const changingWriteKey = { toString() { return ++writeCoercions === 1 ? 'promo-other' : providerKey; } };
      localStorage.setItem(changingWriteKey, 'kept');
      let missingValueThrew = false;
      try { localStorage.setItem(queueKey); } catch (_) { missingValueThrew = true; }
      let symbolValueThrew = false;
      try { localStorage.setItem(queueKey, Symbol('invalid')); } catch (_) { symbolValueThrew = true; }
      return {
        queueView, arrayQueue, first, noArgThrew, ordinary, coercions, writeCoercions,
        missingValueThrew, symbolValueThrew,
        nan: localStorage.key(NaN), infinity: localStorage.key(Infinity),
        queueRaw: window.__nativeGet.call(localStorage, queueKey),
        providerRaw: window.__nativeGet.call(localStorage, providerKey),
      };
    }, { queueKey, providerKey });
    assert(semantics.arrayQueue === semantics.queueView && semantics.providerRaw === savedProvider &&
      semantics.queueRaw === savedTips && semantics.first !== null &&
      semantics.nan === semantics.first && semantics.infinity === semantics.first && semantics.noArgThrew &&
      semantics.ordinary === 'kept' && semantics.coercions === 1 && semantics.writeCoercions === 1 &&
      semantics.missingValueThrew && semantics.symbolValueThrew,
      `Rune storage coercion/index semantics changed: ${JSON.stringify(semantics)}`);
    const cleared = await promo.evaluate(({ queueKey, providerKey }) => {
      localStorage.clear();
      return {
        queue: window.__nativeGet.call(localStorage, queueKey),
        provider: window.__nativeGet.call(localStorage, providerKey),
        other: localStorage.getItem('promo-other'),
      };
    }, { queueKey, providerKey });
    assert(cleared.queue === savedTips && cleared.provider === savedProvider && cleared.other === null,
      `Rune clear() did not preserve promotional history: ${JSON.stringify(cleared)}`);
    await promo.evaluate(() => localStorage.setItem('promo-other', 'kept'));
    await promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'off'));
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] *')].some(element =>
      (element._a11yPath || '').includes('/home-tip-place/home-tip/home-tip-open')), null, { timeout: 15000 });
    const restored = await readPromo();
    assert(!restored.installed && restored.hasProvider && restored.queueRaw === savedTips &&
      restored.providerRaw === savedProvider && restored.other === 'kept',
      `Rune toggle-off did not restore native state: ${JSON.stringify(restored)}`);
    await promo.evaluate(snippets.clearStorage);
    const reset = await promo.evaluate(({ queueKey, providerKey }) => ({
      queue: window.__nativeGet.call(localStorage, queueKey),
      provider: window.__nativeGet.call(localStorage, providerKey),
    }), { queueKey, providerKey });
    assert(reset.queue === null && reset.provider === null,
      `Explicit Reset Web State did not clear promotional history: ${JSON.stringify(reset)}`);

    // Default-gate absent-key boot coverage with a native visible control.
    await promo.evaluate(({ queueKey, providerKey, savedTips }) => {
      localStorage.setItem(queueKey, savedTips);
      localStorage.removeItem(providerKey);
      localStorage.setItem('promo-other', 'kept');
      sessionStorage.setItem('promo-seeded', 'yes');
      sessionStorage.setItem('hide-tips-test', 'off');
    }, { queueKey, providerKey, savedTips });
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const absentStarted = Date.now();
    await promo.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] *')].some(element =>
      (element._a11yPath || '').includes('/home-tip-place/home-tip/home-tip-open')), null, { timeout: 15000 });
    const absentDelay = Date.now() - absentStarted;
    const nativeAbsent = await readPromo();
    assert(!nativeAbsent.installed && nativeAbsent.hasProvider && nativeAbsent.providerRaw === null &&
      nativeAbsent.queueRaw === savedTips && nativeAbsent.other === 'kept',
      `Rune native absent-key control was not visible: ${JSON.stringify(nativeAbsent)}`);
    await promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'on'));
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForTimeout(Math.max(1500, absentDelay + 1500));
    const absent = await readPromo();
    assert(absent.installed && !absent.hasProvider && absent.queueRaw === savedTips &&
      absent.providerRaw === null && absent.other === 'kept' && absent.enumeration.includes(providerKey) &&
      JSON.parse(absent.providerView).dismissedAt === Number.MAX_SAFE_INTEGER,
      `Rune absent-key boot suppression failed: ${JSON.stringify(absent)}`);
    await promo.close();
    step = 'permission-owner';
    const ownerContext = await openContext();
    const owner = await ownerContext.newPage();
    await owner.goto(origin);
    await owner.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const sameOwner = await owner.evaluate(({ guard, directory }) => {
      const key = 'opencode.global.dat:settings.v3';
      const bareKey = 'settings.v3';
      const value = JSON.stringify({ permissions: { autoApprove: true }, general: { locale: 'en' } });
      localStorage.setItem(key, value);
      localStorage.setItem(bareKey, value);
      localStorage.setItem('opencode.global.dat:rune.settings', value);
      localStorage.setItem('opencode-intellij-permission-owner',
        JSON.stringify({ backend: 'native:browser-contract', directory }));
      localStorage.removeItem('opencode-intellij-project');
      eval(guard);
      return {
        namespaced: JSON.parse(localStorage.getItem(key)),
        bare: JSON.parse(localStorage.getItem(bareKey)),
        solidMarker: localStorage.getItem('opencode-intellij-project'),
      };
    }, { guard: snippets.runePermissionOwnerGuard, directory: workspace });
    assert(sameOwner.namespaced.permissions?.autoApprove === true &&
      sameOwner.bare.permissions?.autoApprove === true && sameOwner.solidMarker === null,
      `Rune same-owner guard changed permissions or wrote Solid state: ${JSON.stringify(sameOwner)}`);
    await ownerContext.addInitScript({ content: snippets.runePermissionOwnerGuardOther });
    await owner.reload();
    await owner.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const changedOwner = await owner.evaluate(() => {
      const read = key => JSON.parse(localStorage.getItem(key) || '{}');
      return {
        namespaced: read('opencode.global.dat:settings.v3'),
        bare: read('settings.v3'),
        rune: read('opencode.global.dat:rune.settings'),
        owner: JSON.parse(localStorage.getItem('opencode-intellij-permission-owner') || '{}'),
      };
    });
    assert(changedOwner.namespaced.permissions === undefined && changedOwner.bare.permissions === undefined &&
      changedOwner.rune.permissions === undefined &&
      changedOwner.namespaced.general?.locale === 'en' && changedOwner.owner.backend === 'native:other-contract',
      `Rune owner change retained permissions or lost unrelated settings: ${JSON.stringify(changedOwner)}`);
    await ownerContext.close();
    step = 'path-hover';
    const hoverContext = await openContext();
    const hover = await hoverContext.newPage();
    await hover.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    const hoverTab = hover.getByRole('tab').filter({ hasText: 'Rune diff contract' }).first();
    await hoverTab.waitFor({ timeout: 30000 });
    await hover.evaluate(() => {
      window.__pathRequests = [];
      const previous = window.fetch;
      window.__previousPathFetch = previous;
      window.fetch = (...args) => {
        window.__pathRequests.push(String(args[0]));
        return previous.apply(window, args);
      };
    });
    const hoverPoint = await hoverTab.evaluate(element => {
      const rect = element.getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + rect.height / 2];
    });
    await hover.mouse.move(...hoverPoint);
    await hover.waitForTimeout(1000);
    assert(await hover.locator('[data-opencode-intellij-path-preview]').count() === 0,
      'Rune installed the disabled duplicate path-preview adapter');
    const pathRequests = await hover.evaluate(() => window.__pathRequests);
    assert(!pathRequests.some(url => url.includes('/api/session?') || url.includes('/api/project')),
      'Disabled Rune path preview fetched session or project metadata');
    await hover.evaluate(() => { window.fetch = window.__previousPathFetch; });
    await hover.mouse.move(5, 500);
    await hoverContext.close();
    step = 'review';
    const reviewContext = await openContext({ locale: 'de-DE' });
    const review = await reviewContext.newPage();
    await review.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await review.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await review.evaluate(() => { window.__diffCalls = []; });
    await review.evaluate(snippets.runeDiffs);
    await review.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
    await openReviewPanel(review);
    const reviewRow = review.locator('#review-tree-rows button[role="treeitem"]').filter({ hasText: 'README.md' }).first();
    await reviewRow.waitFor({ timeout: 15000 });
    await reviewRow.click({ force: true });
    await review.waitForFunction(() => window.__diffCalls.length > 0, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review tree target mismatch: ${JSON.stringify(call)}`);
    const clickReviewHeader = async label => {
      try {
        const header = await review.waitForFunction(() => {
          const buttons = [...document.querySelectorAll('#side-panel button[aria-expanded]')]
            .filter(button => button._a11yPath?.endsWith('/inner/file-header'));
          return buttons.length === 1 && buttons[0];
        }, null, { timeout: 5000 });
        const before = await header.evaluate(button => button.getAttribute('aria-expanded'));
        await header.asElement().click({ force: true });
        await review.waitForTimeout(150);
        assert(await header.evaluate(button => button.getAttribute('aria-expanded')) === before,
          `${label}: plain click toggled the native Review header`);
      } catch (error) {
        throw new Error(`${label}: ${error.message}; page=${(await review.locator('body').innerText()).slice(-3000)}`);
      }
    };
    await clickReviewHeader('review working header');
    await review.waitForFunction(() => window.__diffCalls.length > 1, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review header target mismatch: ${JSON.stringify(call)}`);
    let scopeButton = await reviewScopeButton(review);
    assert(scopeButton.asElement(), 'Rune Review scope button was not found structurally');
    const scopeItems = review.locator('#popup-menu [role="menuitem"]');
    const waitForScopeMenu = async index => {
      try {
        await scopeItems.nth(index).waitFor({ timeout: 5000 });
      } catch (error) {
        const button = await scopeButton.evaluate(element => ({
          path: element._a11yPath || '', text: element.textContent,
          html: element.outerHTML.slice(0, 1200),
        }));
        const diagnostic = await review.evaluate(() => ({
          text: document.body.innerText.slice(-3000),
          menus: [...document.querySelectorAll('#popup-menu, [role="menu"]')].map(menu => ({
            id: menu.id, html: menu.outerHTML.slice(0, 2500),
          })),
          buttons: [...document.querySelectorAll('#side-panel button')].map(button => ({
            text: button.textContent, path: button._a11yPath || '',
            rect: button.getBoundingClientRect().toJSON(),
          })),
        }));
        throw new Error(`Rune Review scope menu item ${index} was not visible: ${error.message}; ` +
          JSON.stringify({ button, diagnostic }), { cause: error });
      }
    };
    const chooseScope = async mode => {
      await scopeButton.click({ force: true });
      await waitForScopeMenu(0);
      const item = await review.waitForFunction(mode =>
        [...document.querySelectorAll('#popup-menu [role="menuitem"]')]
          .find(button => button._a11yPath?.endsWith('/popup-item-' + mode)), mode, { timeout: 5000 });
      const point = await item.evaluate(element => {
        const rect = element.getBoundingClientRect();
        return [rect.left + rect.width / 2, rect.top + rect.height / 2];
      });
      await review.mouse.click(...point);
      await review.waitForTimeout(300);
    };
    await scopeButton.click({ force: true });
    await waitForScopeMenu(0);
    const scopeCount = await scopeItems.count();
    assert(scopeCount === 2 || scopeCount === 3,
      `Rune Review exposed an unknown scope menu shape: ${scopeCount}`);
    await review.keyboard.press('Escape');
    if (scopeCount === 3) {
      await chooseScope('branch');
      await clickReviewHeader('review branch header');
      await review.waitForFunction(() => window.__diffCalls.length > 2, null, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.messageID === '' && call?.filePath === 'README.md' && call?.partID === '' &&
        call?.vcsMode === 'branch' && call?.frontend === 'rune-review',
        `Rune branch target mismatch: ${JSON.stringify(call)}`);
      await review.waitForFunction(() => {
        const query = new URLSearchParams(location.search);
        const bytes = new TextEncoder().encode(query.get('directory'));
        const directory = btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
        const key = 'plugin.review:session@local\0' + directory + '/' + query.get('session');
        return JSON.parse(localStorage.getItem(key))?.mode === 'branch';
      }, null, { timeout: 12000 });
      const nativeBranch = review.waitForRequest(request =>
        request.url().split('?')[0] === origin + '/api/vcs/diff' &&
          /[?&]mode=branch(?:&|$)/.test(request.url()), { timeout: 30000 });
      await review.reload();
      await review.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
      await review.evaluate(() => { window.__diffCalls = []; });
      await review.evaluate(snippets.runeDiffs);
      if (!await reviewTreeVisible(review) && !await review.locator('#side-panel').count()) {
        await openReviewPanel(review);
      }
      await nativeBranch;
      await reviewRow.click({ force: true });
      await review.waitForFunction(() => window.__diffCalls.length === 1, null, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.vcsMode === 'branch' && call?.filePath === 'README.md',
        `Rune branch scope lost on reload: ${JSON.stringify(call)}`);
      scopeButton = await reviewScopeButton(review);
    }
    await chooseScope('turn');
    await review.waitForTimeout(500);
    const nativeLastTurnHeader = await review.evaluate(() => {
      const pane = document.querySelector('#side-panel');
      const button = [...(pane?.querySelectorAll('button[aria-expanded]') || [])]
        .find(button => button._a11yPath?.endsWith('/inner/file-header'));
      const heading = pane?.querySelector('h2');
      const rect = button?.getBoundingClientRect();
      return !!button && !!rect?.width && !!rect?.height &&
        (heading?.getAttribute('aria-label') ?? heading?.textContent)?.includes('README.md');
    });
    const lastTurnPath = nativeLastTurnHeader ? 'README.md' : 'README, 2026 final.md';
    const installHeader = async (headingText, structuralPath = null) => {
      await review.evaluate(({ headingText, structuralPath }) => {
        window.__syntheticReviewNodes?.forEach(node => node.remove());
        window.__syntheticReviewNodes = [];
        for (const button of document.querySelectorAll('#side-panel button[aria-expanded]')) {
          if (button._a11yPath?.endsWith('/inner/file-header')) button.remove();
        }
        let pane = document.querySelector('#side-panel');
        if (!pane) {
          pane = document.createElement('section');
          pane.id = 'side-panel';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(pane);
        }
        if (structuralPath) {
          const tree = document.createElement('div');
          tree.id = 'review-tree-rows';
          const selected = document.createElement('button');
          selected.setAttribute('role', 'treeitem');
          selected.setAttribute('aria-level', '1');
          selected.setAttribute('aria-selected', 'true');
          selected.setAttribute('aria-posinset', '1');
          selected.setAttribute('aria-setsize', '1');
          selected.textContent = structuralPath;
          tree.appendChild(selected);
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(tree);
          window.__syntheticReviewNodes.push(tree);
        }
        const heading = document.createElement('h2');
        heading._a11yPath = '/side-panel/review-diff-' +
          new URLSearchParams(location.search).get('session') + '/scroll/rows/df2';
        heading.textContent = headingText;
        heading.style.cssText = 'position:fixed;left:32px;top:200px;width:320px;height:32px;';
        const button = document.createElement('button');
        button.setAttribute('aria-expanded', 'true');
        button._a11yPath = heading._a11yPath + '/inner/file-header';
        button.textContent = 'Collapse file';
        button.style.cssText = 'position:fixed;left:32px;top:240px;width:320px;height:32px;';
        pane.prepend(heading, button);
        window.__syntheticReviewNodes.push(heading, button);
      }, { headingText, structuralPath });
    };
    const assertHeader = async (label, expectedPath) => {
      const before = await review.evaluate(() => window.__diffCalls.length);
      await clickReviewHeader(label);
      await review.waitForFunction(count => window.__diffCalls.length > count, before, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.messageID === '' && call?.filePath === expectedPath && call?.partID === '' &&
        call?.vcsMode === '' && call?.frontend === 'rune-review',
        `${label}: ${JSON.stringify(call)}`);
    };
    if (!nativeLastTurnHeader) {
      // This import has no snapshot tree IDs, so native last-turn Review is empty. Remove the
      // native tree and supply explicit structural or numeric fallback fixtures below.
      await review.evaluate(() => {
        window.__nativeReviewTree = document.querySelector('#review-tree-rows');
        window.__nativeReviewTree?.remove();
      });
      await installHeader(lastTurnPath + ', 1 hinzugefügt, 1 entfernt', lastTurnPath);
    }
    await assertHeader('review last-turn header', lastTurnPath);
    await review.evaluate(() => {
      window.__nativeReviewTree = document.querySelector('#review-tree-rows');
      window.__nativeReviewTree?.remove();
    });
    await installHeader('reports, 2026 final.kt, 1 added', 'reports, 2026 final.kt');
    await assertHeader('review comma filename header', 'reports, 2026 final.kt');
    for (const heading of ['reports, 2026 final, 1 added', 'reports, 2026 final, 1 added, 1 removed']) {
      await installHeader(heading, 'reports, 2026 final');
      await assertHeader('review extensionless comma filename', 'reports, 2026 final');
    }
    await installHeader('README.md, 1');
    const numericHeadingBefore = await review.evaluate(() => window.__diffCalls.length);
    await clickReviewHeader('review numeric heading without structural evidence');
    await review.waitForTimeout(300);
    assert(await review.evaluate(() => window.__diffCalls.length) === numericHeadingBefore,
      'Numeric heading text opened a guessed Review target');
    await installHeader('README.md, 1, 2', 'README.md');
    await assertHeader('review structural numeric heading', 'README.md');
    await installHeader('M README.md +5 -1', 'README.md');
    await review.evaluate(() =>
      window.__syntheticReviewNodes.find(node => node.tagName === 'H2').setAttribute('aria-label', 'README.md, 5 added, 1 removed'));
    await assertHeader('review accessible name with status and counts', 'README.md');
    await installHeader('README.md', 'README.md');
    await review.evaluate(() =>
      window.__syntheticReviewNodes.find(node => node.tagName === 'H2').setAttribute('aria-label', 'nested/README.md, 1 added'));
    const conflictingBefore = await review.evaluate(() => window.__diffCalls.length);
    await clickReviewHeader('review stale accessible name');
    assert(await review.evaluate(() => window.__diffCalls.length) === conflictingBefore,
      'A stale accessible name fell back to the rendered text');
    await installHeader('nested/README.md, 1 added', 'README.md');
    const staleHeaderBefore = await review.evaluate(() => window.__diffCalls.length);
    await clickReviewHeader('review stale selection');
    assert(await review.evaluate(() => window.__diffCalls.length) === staleHeaderBefore,
      'A stale Review header opened a different selected file');
    for (const heading of ['README.md, 1, 2', 'reports, 2026, 1']) {
      await installHeader(heading);
      const before = await review.evaluate(() => window.__diffCalls.length);
      await clickReviewHeader('review ambiguous numeric heading');
      await review.waitForTimeout(300);
      assert(await review.evaluate(() => window.__diffCalls.length) === before,
        `Ambiguous heading ${heading} opened a guessed target`);
    }
    await review.evaluate(() => window.__syntheticReviewNodes?.forEach(node => node.remove()));
    await reviewContext.close();
    const geometryContext = await wideContext();
    const geometry = await geometryContext.newPage();
    try {
      await geometry.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await geometry.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await geometry.evaluate(() => { window.__diffCalls = []; });
      await geometry.evaluate(snippets.runeDiffs);
      await geometry.evaluate(snippets.runeCommands.ToggleReviewPanel);
      await geometry.waitForTimeout(400);
      const installTree = async rows => {
        await geometry.evaluate(rows => {
          document.querySelector('#__contract_review_tree')?.remove();
          const tree = document.createElement('div');
          tree.id = '__contract_review_tree';
          tree.setAttribute('role', 'tree');
          tree.style.cssText = 'position:fixed;left:1200px;top:500px;width:280px;height:180px;';
          for (const row of rows) {
            const button = document.createElement('button');
            button.setAttribute('role', 'treeitem');
            button.setAttribute('aria-level', String(row.level));
            button.setAttribute('aria-posinset', String(row.position));
            button.setAttribute('aria-setsize', String(row.size));
            if (row.expanded) button.setAttribute('aria-expanded', 'true');
            button.textContent = row.text;
            button.style.cssText = `position:absolute;left:${row.left || 0}px;top:${row.top || 0}px;` +
              `width:${row.width || 280}px;height:28px;margin:0;padding:0;pointer-events:none;`;
            if (row.clip) {
              const clip = document.createElement('div');
              clip.style.cssText = 'position:absolute;left:0;top:0;width:40px;height:28px;overflow:hidden;';
              clip.appendChild(button);
              tree.appendChild(clip);
            } else {
              tree.appendChild(button);
            }
          }
          // Use the production tree id while keeping the fixture outside native Review geometry.
          document.querySelector('#review-tree-rows')?.remove();
          tree.id = 'review-tree-rows';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(tree);
          window.__diffCalls = [];
        }, rows);
      };
      const clickTree = async (x, y) => {
        await geometry.mouse.click(x, y);
        await geometry.waitForTimeout(180);
        return geometry.evaluate(() => window.__diffCalls.slice());
      };
      await installTree([
        { text: 'folder.kt', level: 1, position: 1, size: 2, expanded: true, top: 0 },
        { text: 'Makefile', level: 2, position: 2, size: 2, top: 30 },
      ]);
      let calls = await clickTree(1340, 514);
      assert(calls.length === 0, `Dotted directory opened a diff: ${JSON.stringify(calls)}`);
      calls = await clickTree(1340, 544);
      assert(calls.length === 1 && calls[0].filePath === 'folder.kt/Makefile',
        `Extensionless file lost its structural path: ${JSON.stringify(calls)}`);
      await geometry.evaluate(() => {
        let pane = document.querySelector('#side-panel');
        if (!pane) {
          pane = document.createElement('section');
          pane.id = 'side-panel';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(pane);
        }
        pane.setAttribute('data-contract-review-pane', '');
        const heading = document.createElement('h2');
        heading._a11yPath = '/side-panel/review-diff-' +
          new URLSearchParams(location.search).get('session') + '/scroll/rows/df2';
        heading.textContent = 'dir/Main.kt, 1 added';
        const button = document.createElement('button');
        button.setAttribute('aria-expanded', 'true');
        button._a11yPath = heading._a11yPath + '/inner/file-header';
        pane.append(heading, button);
        button.textContent = 'Collapse file';
        button.style.cssText = 'position:fixed;left:1200px;top:700px;width:280px;height:28px;pointer-events:none;';
      });
      await installTree([
        { text: 'dir', level: 1, position: 1, size: 2, expanded: true, top: 0 },
        { text: 'Main.kt', level: 2, position: 2, size: 2, top: 30 },
      ]);
      calls = await clickTree(1340, 714);
      assert(calls.length === 1 && calls[0].filePath === 'dir/Main.kt',
        `Valid flattened Review rows were rejected: ${JSON.stringify(calls)}`);
      await installTree([{ text: 'Main.kt', level: 2, position: 2, size: 2, top: 0 }]);
      calls = await clickTree(1340, 514);
      assert(calls.length === 0, `Virtualized leaf guessed missing ancestors: ${JSON.stringify(calls)}`);
      await installTree([{ text: 'Clipped.kt', level: 1, position: 1, size: 1, left: 30, width: 200, clip: true }]);
      calls = await clickTree(1300, 514);
      assert(calls.length === 0, `Clipped-out row opened a diff: ${JSON.stringify(calls)}`);
      calls = await clickTree(1235, 514);
      assert(calls.length === 1 && calls[0].filePath === 'Clipped.kt',
        `Visible clipped row was not targetable: ${JSON.stringify(calls)}`);
    } finally {
      await geometryContext.close();
    }
    step = 'boot-recovery';
    const runBootRecoverySuite = async () => {
      for (const asset of ['boot.js', 'app.js', 'app_bg.wasm', ...(splitBoot ? ['chunk-loader.js'] : [])]) {
        const bootContext = await openContext();
        const boot = await bootContext.newPage();
        try {
          await bootContext.addInitScript(() => { window.__chunkCalls = []; });
          await bootContext.addInitScript({ content: snippets.runeChunks });
          const assetPattern = url => url.pathname.endsWith('/' + asset);
          let aborted = 0;
          await boot.route(assetPattern, route => { aborted++; return route.abort('failed'); });
          await boot.goto(origin).catch(() => {});
          // OpenCode 2.6.7 loads the split loader lazily and retries it, so the app still boots.
          const survives = asset === 'chunk-loader.js';
          await boot.waitForFunction(survives => window.__chunkCalls.length > 0 ||
              (survives && !!document.querySelector('canvas[data-rune-canvas]')), survives, { timeout: 15000 })
            .catch(async () => {
              throw new Error(`Rune ${asset} boot failure was not reported: ` + JSON.stringify({
                aborted, calls: await boot.evaluate(() => window.__chunkCalls),
                text: await boot.locator('body').innerText().catch(() => ''),
              }));
            });
          const booted = survives && await boot.locator('canvas[data-rune-canvas]').count() > 0;
          if (booted) await boot.waitForTimeout(2000);
          assert(aborted > 0 && await boot.evaluate(count => window.__chunkCalls.length === count, booted ? 0 : 1),
            `Unexpected recovery signals for the failed Rune ${asset} request`);
        } finally {
          await bootContext.close();
        }
      }
      const negativeContext = await openContext();
      const negative = await negativeContext.newPage();
      try {
        await negativeContext.addInitScript(() => { window.__chunkCalls = []; });
        await negativeContext.addInitScript({ content: snippets.runeChunks });
        await negative.goto(origin);
        await negative.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await negative.evaluate(() => {
          for (const reason of [new Error('Failed to fetch'), new Error('WebAssembly.compile()')]) {
            const event = new Event('unhandledrejection');
            Object.defineProperty(event, 'reason', { value: reason });
            window.dispatchEvent(event);
          }
          window.dispatchEvent(new ErrorEvent('error', { message: 'Failed to fetch' }));
          const details = document.createElement('textarea');
          details.readOnly = true;
          details.value = 'Failed to fetch dynamically imported module: /assets/example.js';
          document.body.append(details);
          const status = document.createElement('div');
          status.id = 'status';
          status.dataset.kind = 'error';
          status.textContent = 'Failed to fetch /app.js';
          document.body.append(status);
        });
        await negative.waitForTimeout(400);
        assert(await negative.evaluate(() => window.__chunkCalls.length) === 0,
          'A healthy Rune page reported application text or an unrelated fetch as a failed asset');
      } finally {
        await negativeContext.close();
      }
    };
    await runBootRecoverySuite();
    step = 'auto-accept';
    const autoContext = await openContext();
    try {
      const auto = await autoContext.newPage();
      const projectKey = `local\0${session.projectID}`;
      await auto.addInitScript(key => {
        // The entire V3 project map supersedes the older map, including a removed override.
        localStorage.setItem('opencode.global.dat:rune.settings', JSON.stringify({
          permissions: { autoApprove: false, projects: { [key]: true } },
        }));
        localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
          permissions: { autoApprove: false, autoApproveProjects: {} },
        }));
        window.__states = [];
      }, projectKey);
      await auto.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await auto.locator(`[id="scroll-${id}"]`).waitFor({ timeout: 30000 });
      await auto.evaluate(snippets.runeAutoAcceptState.replaceAll('FIXTURE_PROJECT_ID', session.projectID));
      assert(await auto.evaluate(() => window.__states.at(-1)) === '0',
        'Rune Auto-Accept restored an obsolete project override');
      for (const enabled of [true, false]) {
        await auto.evaluate(snippets.runeCommands.ToggleAutoAcceptPermissions);
        await auto.waitForFunction(({ key, enabled }) => {
          const permissions = JSON.parse(localStorage.getItem('opencode.global.dat:settings.v3'))?.permissions;
          return !!permissions?.autoApproveProjects?.[key] === enabled && !permissions?.autoApprove &&
            window.__states.at(-1) === (enabled ? '1' : '0');
        }, { key: projectKey, enabled }, { timeout: 8000 })
          .catch(() => { throw new Error(`Rune Auto-Accept did not toggle to ${enabled}`); });
      }
    } finally {
      await autoContext.close();
    }
    step = 'file-browser';
    const fileContext = await openContext({ viewport: { width: 1500, height: 1200 } });
    const files = await fileContext.newPage();
    let fileAction = 'setup';
    let fileSequence = 0;
    try {
      assert(fileWorkspace, 'Rune file-browser workspace was not provisioned');
      const created = await fileContext.request.post(`${origin}/api/session`, {
        data: { title: 'Rune file browser', location: { directory: fileWorkspace } },
      });
      assert(created.ok(), `Rune file-browser session creation failed: ${created.status()}`);
      const fileSession = (await created.json()).data;
      await files.goto(`${origin}/?session=${encodeURIComponent(fileSession.id)}&directory=${encodeURIComponent(fileWorkspace)}`);
      await files.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await files.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
      const primaryModifier = await files.evaluate(() =>
        /Mac|iPhone|iPod|iPad/.test(navigator.platform) ? 'Meta' : 'Control');
      // OpenCode 2.6.7 appends a status letter and trims the visible name of changed files;
      // their label keeps the exact name. Rows without a label still show it as plain text.
      const row = text => {
        const escaped = text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
        const label = `${text}, Added`.replace(/["\\]/g, '\\$&').replace(/\n/g, '\\a ');
        const rows = '#files-tree-rows button[role="treeitem"]';
        return files.locator(`${rows}[aria-label="${label}"]`).or(
          files.locator(`${rows}:not([aria-label])`).filter({ hasText: new RegExp(`^${escaped}$`) }));
      };
      const clickPath = async (suffix, modifiers = []) => {
        const handle = await files.evaluateHandle(path =>
          [...document.querySelectorAll('[data-rune-a11y] button')]
            .find(element => element._a11yPath?.endsWith(path)) || null, suffix);
        const element = handle.asElement();
        if (!element) {
          await handle.dispose();
          throw new Error(`Rune structural control was missing: ${suffix}`);
        }
        await element.click({ modifiers, force: true });
        await handle.dispose();
        await files.waitForTimeout(120);
      };
      const clickRow = async (text, modifiers = []) => {
        fileAction = `#${++fileSequence} click ${text} ${modifiers.join('+')}`;
        const target = row(text);
        assert(await target.count() === 1, `Rune file row was missing or ambiguous: ${text}`);
        await target.click({ modifiers, force: true });
        await files.waitForTimeout(120);
      };
      const assertCalls = async expected => {
        fileAction = `calls ${expected.join(',')}`;
        const calls = await files.evaluate(() => window.__fileCalls.map(call => ({
          href: call.href, directory: call.directory, partID: call.partID, literal: call.literal,
        })));
        assert(JSON.stringify(calls.map(call => call.href)) === JSON.stringify(expected) &&
          calls.every(call => call.directory === fileWorkspace && call.partID === '' && call.literal === true) &&
          await files.evaluate(() => window.__diffCalls.length) === 0,
        `Rune file-browser callbacks were wrong: ${JSON.stringify({ calls, expected })}`);
      };
      const assertExpanded = async (text, expected) => {
        fileAction = `expanded ${text} ${expected}`;
        await files.waitForFunction(({ text, expected }) => {
          const row = [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')]
            .find(element => (element.firstElementChild || element).textContent === text);
          return row?.getAttribute('aria-expanded') === String(expected);
        }, { text, expected }, { timeout: 5000 });
      };

      const openBrowser = async () => {
        fileAction = 'open browser';
        await files.evaluate(() => { window.__fileCalls = []; window.__diffCalls = []; });
        await files.evaluate(snippets.runeDiffs);
        await files.evaluate(snippets.runeFiles);
        await files.evaluate(snippets.runeExternal);
        await files.evaluate(snippets.runeCode);
        // Rune 2.7 keeps the tree open beside a preview. Dispatching OpenFile again
        // would put the switcher over the rows and consume the next native click.
        if (!await files.locator('#files-tree-rows').isVisible()) {
          await files.evaluate(snippets.runeCommands.OpenFile);
        }
        await files.waitForFunction(() =>
          !!document.querySelector('#files-tree-rows, #switcher[role="dialog"]'),
        null, { timeout: 5000 });
        if (!(await files.locator('#files-tree-rows').count())) {
          await files.keyboard.type('open file');
          const browse = await files.waitForFunction(() =>
            [...document.querySelectorAll('[data-rune-a11y] button')]
              .find(element => /\/(?:sw|palette-row)-command:file\.browse$/.test(element._a11yPath))?._a11yPath,
          null, { timeout: 5000 });
          await files.waitForTimeout(250);
          await clickPath(await browse.jsonValue());
        }
        await files.locator('#files-tree-rows').waitFor({ timeout: 15000 });
        fileAction = 'initial rows';
        // 2.6.7 trims ' notes.md ' even before git status labels it, so wait until the two differ.
        await files.waitForFunction(() => [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')]
          .filter(row => !row.ariaLabel && row.textContent === 'notes.md').length <= 1, null, { timeout: 15000 });
        await row('notes.md').waitFor({ state: 'attached', timeout: 15000 });
        await row('toolkit').waitFor({ state: 'attached', timeout: 15000 });
        await files.waitForTimeout(500);
      };
      await openBrowser();
      await row('notes.md').evaluate(element => {
        const duplicate = element.cloneNode(true);
        element.parentElement.appendChild(duplicate);
      });
      assert(await row('notes.md').count() === 2, 'Duplicate-label fixture was not detected');
      await row('notes.md').evaluateAll(elements => elements.slice(1).forEach(element => element.remove()));
      assert(await row('notes.md').count() === 1, 'Duplicate-label cleanup failed');

      // Modified directory clicks keep OpenCode's native expansion and send no IDE callback.
      await clickRow('toolkit', ['Alt']);
      await assertExpanded('toolkit', true);
      await assertCalls([]);
      await row('toolkit.sh').waitFor({ timeout: 5000 });

      // A plain file click opens the exact IDE editor without a native Rune tab.
      await clickRow('toolkit.sh');
      await files.waitForFunction(() => window.__fileCalls.length === 1, null, { timeout: 5000 });
      await assertCalls(['toolkit/toolkit.sh']);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^toolkit.sh$/ }).count() === 0,
      'Plain nested Rune file row also opened a native file tab');

      await clickRow('toolkit', ['Alt']);
      await assertExpanded('toolkit', false);
      await assertCalls(['toolkit/toolkit.sh']);

      // A plain directory click reveals Project View and suppresses native expansion.
      await clickRow('toolkit');
      await files.waitForFunction(() => window.__fileCalls.length === 2, null, { timeout: 5000 });
      await assertExpanded('toolkit', false);
      await assertCalls(['toolkit/toolkit.sh', 'toolkit/']);

      // Modified directory clicks expand natively without another IDE callback.
      await clickRow('toolkit', ['Alt']);
      await assertExpanded('toolkit', true);
      await assertCalls(['toolkit/toolkit.sh', 'toolkit/']);

      const expectedCalls = ['toolkit/toolkit.sh', 'toolkit/'];
      for (const name of fileSpecialNames) {
        expectedCalls.push(name);
        await clickRow(name);
        await files.waitForFunction(count => window.__fileCalls.length === count,
          expectedCalls.length, { timeout: 5000 });
      }
      if (fileNestedSpecialName) {
        expectedCalls.push(fileNestedSpecialName);
        await clickRow(fileNestedSpecialName.split('/').pop());
        await files.waitForFunction(count => window.__fileCalls.length === count,
          expectedCalls.length, { timeout: 5000 });
      }
      await assertCalls(expectedCalls);

      expectedCalls.push('notes.md');
      await clickRow('notes.md');
      await files.waitForFunction(count => window.__fileCalls.length === count,
        expectedCalls.length, { timeout: 5000 });
      await assertCalls(expectedCalls);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^notes.md( [AMD])?$/ }).count() === 0,
      'Plain Rune file row also opened a native file tab');

      // Intermediate pointer motion is not stale when a plain click ends on the same row.
      const moveRow = row('notes.md');
      await moveRow.scrollIntoViewIfNeeded();
      const moveBox = await moveRow.boundingBox();
      assert(moveBox, 'Rune pointer-motion row has no click geometry');
      const moveX = moveBox.x + moveBox.width / 2;
      const moveY = moveBox.y + moveBox.height / 2;
      expectedCalls.push('notes.md');
      await files.mouse.move(moveX, moveY);
      await files.mouse.down();
      // Reproduce a canvas drag that lost native capture while the button was held.
      // Rune used to apply the delayed file activation to the next directory click.
      await files.evaluate(() => {
        const canvas = document.querySelector('canvas[data-rune-canvas]');
        if (canvas.hasPointerCapture(1)) canvas.releasePointerCapture(1);
      });
      await files.mouse.move(moveX + 20, moveY, { steps: 4 });
      await files.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      await files.mouse.move(moveX, moveY, { steps: 4 });
      await files.mouse.up();
      await files.waitForFunction(count => window.__fileCalls.length === count,
        expectedCalls.length, { timeout: 5000 });
      await clickRow('toolkit');
      expectedCalls.push('toolkit/');
      await files.waitForTimeout(500);
      await assertCalls(expectedCalls);
      await assertExpanded('toolkit', true);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^notes.md( [AMD])?$/ }).count() === 0,
      'Plain pointer motion opened a duplicate native Rune tab');

      // Releasing a modifier between pointer-down and click preserves native OpenCode behavior.
      const releaseRow = row('notes.md');
      await releaseRow.scrollIntoViewIfNeeded();
      const releaseBox = await releaseRow.boundingBox();
      assert(releaseBox, 'Rune modifier-release row has no click geometry');
      await files.keyboard.down(primaryModifier);
      await files.mouse.move(releaseBox.x + releaseBox.width / 2, releaseBox.y + releaseBox.height / 2);
      await files.mouse.down();
      await files.keyboard.up(primaryModifier);
      await files.mouse.up();
      await files.waitForFunction(() =>
        [...document.querySelectorAll('[data-rune-a11y] button[role="tab"]')]
          .some(element => (element.firstElementChild || element).textContent === 'notes.md'),
      null, { timeout: 5000 });
      await files.waitForTimeout(500);
      await assertCalls(expectedCalls);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^notes.md( [AMD])?$/ }).count() === 1,
      'Modified release did not preserve native Rune behavior');

      await openBrowser();

      if (await row('toolkit').getAttribute('aria-expanded') === 'true') {
        await clickRow('toolkit', [primaryModifier]);
        await assertExpanded('toolkit', false);
        await assertCalls([]);
      }
      fileAction = 'keyboard directory';
      const keyboardDirectoryBefore = await files.evaluate(() => {
        const row = [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')]
          .find(element => (element.firstElementChild || element).textContent === 'toolkit');
        const canvas = document.querySelector('canvas[data-rune-canvas]');
        if (!row || !canvas) return -1;
        const rect = row.getBoundingClientRect();
        const proxy = document.createElement('div');
        proxy.id = '__contract_directory_proxy';
        proxy.setAttribute('role', 'treeitem');
        proxy.setAttribute('aria-label', row.getAttribute('aria-label') || row.textContent);
        proxy.textContent = row.textContent;
        proxy.style.cssText = `position:fixed;pointer-events:none;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
        document.body.append(proxy);
        canvas.focus();
        canvas.setAttribute('aria-activedescendant', proxy.id);
        return window.__fileCalls.length;
      });
      assert(keyboardDirectoryBefore >= 0, 'Rune directory keyboard fixture is missing');
      await files.waitForTimeout(50);
      assert(await row('toolkit').getAttribute('aria-expanded') === 'false',
        'Rune directory keyboard fixture did not start collapsed');
      await files.keyboard.press('Enter');
      await files.waitForFunction(count => window.__fileCalls.length === count,
        keyboardDirectoryBefore + 1, { timeout: 5000 });
      await files.waitForTimeout(100);
      assert(await files.evaluate(() => window.__fileCalls.length) === keyboardDirectoryBefore + 1 &&
        await files.evaluate(() => window.__fileCalls.at(-1)?.href) === 'toolkit/' &&
        await files.evaluate(() => window.__diffCalls.length) === 0,
        'Rune canvas-proxy Enter on a directory did not deliver exactly one Project View request');
      await assertExpanded('toolkit', false);
      await files.evaluate(() => {
        document.getElementById('__contract_directory_proxy')?.remove();
        document.querySelector('canvas[data-rune-canvas]')?.removeAttribute('aria-activedescendant');
        window.__fileCalls = []; window.__diffCalls = [];
      });

      const heldDirectory = await row('toolkit').evaluate(element => {
        element.focus();
        const before = window.__fileCalls.length;
        const keydown = (repeat, altKey = false) => new KeyboardEvent('keydown', {
          key: 'Enter', repeat, altKey, bubbles: true, cancelable: true, composed: true,
        });
        const keyup = (altKey = false) => new KeyboardEvent('keyup', {
          key: 'Enter', altKey, bubbles: true, cancelable: true, composed: true,
        });
        element.dispatchEvent(keydown(false));
        element.dispatchEvent(new MouseEvent('click', {
          bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
        }));
        const afterClick = window.__fileCalls.length;
        element.dispatchEvent(keydown(true));
        const afterRepeat = window.__fileCalls.length;
        element.dispatchEvent(keyup());
        const first = window.__fileCalls.length;
        element.dispatchEvent(keydown(false));
        const afterSecondPress = window.__fileCalls.length;
        const expandedAfterHeld = element.getAttribute('aria-expanded');
        const literalPaths = window.__fileCalls.every(call => call.href === 'toolkit/' && call.literal);
        let nativeModified = 0;
        const nativeListener = event => {
          if (event.type === 'keydown' || event.type === 'click') nativeModified++;
        };
        element.addEventListener('keydown', nativeListener);
        element.addEventListener('click', nativeListener);
        element.dispatchEvent(keydown(true, true));
        element.dispatchEvent(new MouseEvent('click', {
          bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
        }));
        const expandedAfterModified = element.getAttribute('aria-expanded');
        element.dispatchEvent(keydown(true));
        element.dispatchEvent(new MouseEvent('click', {
          bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
        }));
        element.dispatchEvent(keyup());
        element.removeEventListener('keydown', nativeListener);
        element.removeEventListener('click', nativeListener);
        element.dispatchEvent(keydown(false));
        element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Alt', altKey: true, bubbles: true }));
        element.dispatchEvent(new KeyboardEvent('keyup', { key: 'Alt', bubbles: true }));
        element.dispatchEvent(keyup());
        return {
          before, first, afterClick, afterRepeat, afterSecondPress, expandedAfterHeld,
          expandedAfterModified, literalPaths, nativeModified,
          modifiedDelta: window.__fileCalls.length - afterSecondPress,
        };
      });
      assert(heldDirectory.first === heldDirectory.before + 1 &&
        heldDirectory.afterClick === heldDirectory.before &&
        heldDirectory.afterRepeat === heldDirectory.before &&
        heldDirectory.afterSecondPress === heldDirectory.first &&
        heldDirectory.expandedAfterHeld === 'false' && heldDirectory.expandedAfterModified === 'true' &&
        heldDirectory.literalPaths && heldDirectory.nativeModified >= 4 &&
        heldDirectory.modifiedDelta === 0,
        `Rune held directory Enter repeat lifecycle was wrong: ${JSON.stringify(heldDirectory)}`);
      const physicalHeldClick = await row('toolkit').evaluate(element => {
        element.focus();
        const before = window.__fileCalls.length;
        let native = 0;
        const listener = () => { native++; };
        element.addEventListener('click', listener);
        const gesture = altKey => {
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
            pointerType: 'mouse', altKey,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
        };
        gesture(false);
        const afterPlain = window.__fileCalls.length;
        gesture(true);
        element.removeEventListener('click', listener);
        return { before, afterPlain, afterModified: window.__fileCalls.length, native };
      });
      assert(physicalHeldClick.afterPlain === physicalHeldClick.before &&
        physicalHeldClick.afterModified === physicalHeldClick.before && physicalHeldClick.native >= 2,
        `Rune physical click did not cancel held file gesture cleanly: ${JSON.stringify(physicalHeldClick)}`);
      await files.evaluate(() => { window.__fileCalls = []; window.__diffCalls = []; });

      // Both modifier transition directions keep directory delivery and native expansion on the
      // same side of the ownership decision.
      const transitionDirectory = row('toolkit');
      await transitionDirectory.scrollIntoViewIfNeeded();
      if (await transitionDirectory.getAttribute('aria-expanded') === 'true') {
        await clickRow('toolkit', [primaryModifier]);
        await assertExpanded('toolkit', false);
      }
      const directoryCallsBefore = await files.evaluate(() => window.__fileCalls.length);
      const directoryBox = await transitionDirectory.boundingBox();
      assert(directoryBox, 'Rune directory-transition row has no click geometry');
      await files.mouse.move(directoryBox.x + directoryBox.width / 2,
        directoryBox.y + directoryBox.height / 2);
      await files.mouse.down();
      await files.keyboard.down(primaryModifier);
      await files.mouse.up();
      await files.keyboard.up(primaryModifier);
      await assertExpanded('toolkit', true);
      assert(await files.evaluate(() => window.__fileCalls.length) === directoryCallsBefore,
        'Plain-to-modified directory click also revealed Project View');

      await files.keyboard.down(primaryModifier);
      await files.mouse.down();
      await files.keyboard.up(primaryModifier);
      await files.mouse.up();
      await assertExpanded('toolkit', false);
      assert(await files.evaluate(() => window.__fileCalls.length) === directoryCallsBefore,
        'Modified-to-plain directory click also revealed Project View');
      for (const expanded of [true, false]) {
        await files.mouse.down();
        await files.keyboard.press(primaryModifier);
        await files.mouse.up();
        await assertExpanded('toolkit', expanded);
        assert(await files.evaluate(() => window.__fileCalls.length) === directoryCallsBefore,
          'A modifier released during a directory press also revealed Project View');
      }

      const pointForRow = (text = 'toolkit') => row(text).evaluate(element => {
        const rect = element.getBoundingClientRect();
        return {
          clientX: rect.left + rect.width / 2,
          clientY: rect.top + rect.height / 2,
          top: element.style.top,
        };
      });
      const dispatch = async (type, point) => {
        await files.evaluate(({ type, point }) => {
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: point.clientX, clientY: point.clientY, altKey: false,
          };
          const event = type === 'click'
            ? new MouseEvent(type, { ...init, detail: 1, button: 0, buttons: 0 })
            : new PointerEvent(type, {
              ...init, pointerId: 91, pointerType: 'mouse', isPrimary: true,
              button: 0, buttons: type === 'pointerdown' ? 1 : 0,
            });
          document.querySelector('canvas[data-rune-canvas]').dispatchEvent(event);
        }, { type, point });
        await files.waitForTimeout(80);
      };

      let point = await pointForRow();
      await dispatch('pointerdown', point);
      await row('toolkit').evaluate(element => {
        element.style.top = `${element.getBoundingClientRect().top + 140}px`;
      });
      await dispatch('pointerup', point);
      await dispatch('click', point);
      await assertCalls([]);
      await row('toolkit').evaluate((element, top) => { element.style.top = top; }, point.top);

      point = await pointForRow();
      await dispatch('pointerdown', point);
      await dispatch('pointercancel', point);
      await dispatch('click', point);
      await assertCalls([]);

      const downPoint = await pointForRow('toolkit');
      const otherPoint = await pointForRow('notes.md');
      await dispatch('pointerdown', downPoint);
      await dispatch('pointermove', otherPoint);
      await dispatch('pointerup', otherPoint);
      await dispatch('click', otherPoint);
      await assertCalls([]);

      await files.evaluate(() => {
        const tree = document.querySelector('#files-tree-rows');
        for (const existing of tree.querySelectorAll('button[role="treeitem"]')) {
          existing.style.display = 'none';
        }
        const row = document.createElement('button');
        row.setAttribute('role', 'treeitem');
        row.setAttribute('aria-expanded', 'false');
        row.textContent = 'unknown';
        row._a11yPath = '/unknown';
        row.style.cssText = 'position:absolute;left:625px;top:209px;width:217px;height:28px;';
        tree.appendChild(row);
        window.__unknownRow = row;
      });
      point = await pointForRow('unknown');
      const unknownHits = await files.evaluate(({ x, y }) =>
        [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')].filter(row => {
          const style = getComputedStyle(row);
          if (style.display === 'none' || style.visibility === 'hidden') return false;
          const rect = row.getBoundingClientRect();
          return rect.width > 0 && rect.height > 0 && x >= rect.left && x <= rect.right &&
            y >= rect.top && y <= rect.bottom;
        }).length, { x: point.clientX, y: point.clientY });
      assert(unknownHits === 1, `Unknown-path fixture had ${unknownHits} geometric hits`);
      await dispatch('pointerdown', point);
      await dispatch('pointerup', point);
      await dispatch('click', point);
      await assertCalls([]);
      await files.evaluate(() => window.__unknownRow.remove());
      console.log('PASS Rune file-browser plain IDE navigation and modified native behavior');
    } catch (error) {
      const diagnostic = await files.evaluate(() => ({
        calls: window.__fileCalls,
        text: document.body.innerText.slice(-1500),
        rows: [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')].map(element => ({
          text: element.textContent, expanded: element.getAttribute('aria-expanded'),
        })),
      }));
      throw new Error(`${fileAction}: ${error.message}; ${JSON.stringify(diagnostic)}`);
    } finally {
      await fileContext.close();
    }
    assert(errors.length === 0, `Rune page errors: ${errors.join('; ')}`);
    console.log('PASS Rune routes, diffs, links, input, commands, keybinds, and Auto-Accept');
  } catch (error) {
    throw new Error(`${step}: ${error.message}`);
  } finally {
    await context.close();
  }
}
