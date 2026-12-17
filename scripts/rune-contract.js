async (page, { origin, workspace, authorization, snippets }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  let step = 'setup';
  const context = await page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
  });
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
      data: { info: { ...session, id, title: 'Rune diff contract' }, messages: [
        { id: userID, type: 'user', text: 'Rune fixture', time: { created: now } },
        { id: `msg_rune_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, finish: 'stop',
          time: { created: now + 1, completed: now + 2 }, snapshot: { files: ['src/Main.kt', 'README.md'] },
          content: [tool(editID, 'edit', 'src/Main.kt', 'edit'), tool(writeID, 'write', 'README.md', 'write'),
            tool(patchID, 'patch', 'src/Main.kt', 'patch'), { type: 'text', text: 'Rune complete. [Main.kt](src/Main.kt) [absolute](/src/Main.kt) [external](https://example.com) [lines](src/Main.kt#L2-L3), and src/Main.kt:L1.' },
            { type: 'text', text: 'Plain response.' }] },
        { id: `msg_rune_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
      ] },
    });
    assert(imported.ok(), `Rune transcript import failed: ${await imported.text()}`);
    step = 'boot';
    await rune.goto(origin);
    await rune.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const query = 'session=' + encodeURIComponent(id) + '&directory=' + encodeURIComponent(workspace);
    await rune.goto(`${origin}/?${query}`);
    const summary = rune.locator('[data-rune-a11y] button[aria-expanded]').filter({ hasText: 'Main.kt' })
      .filter({ hasText: 'README.md' }).first();
    await summary.waitFor({ timeout: 30000 });
    step = 'diff';
    await rune.evaluate(() => { window.__diffCalls = []; });
    await rune.evaluate(snippets.runeDiffs);
    assert(await rune.evaluate(() => window.__opencodeIntellijRuneDiffNavInstalled === true),
      'Rune diff adapter did not install');
    await summary.click({ modifiers: ['Alt'], force: true });
    await rune.waitForFunction(() => window.__diffCalls.length === 1, null, { timeout: 15000 });
    let call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === '' && call?.partID === '' &&
      call?.frontend === 'rune-summary', `Rune summary target mismatch: ${JSON.stringify(call)}`);
    assert(await summary.getAttribute('aria-expanded') === 'false', 'Alt+Click toggled the Rune summary');
    await summary.click({ force: true });
    const main = rune.getByRole('button', { name: 'src/Main.kt', exact: true }).first();
    const readme = rune.getByRole('button', { name: 'README.md', exact: true }).first();
    await main.waitFor();
    await main.click({ modifiers: ['Alt'], force: true });
    await rune.waitForFunction(() => window.__diffCalls.length === 2, null, { timeout: 15000 });
    call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'src/Main.kt' && call?.partID === patchID &&
      call?.frontend === 'rune', `Rune repeated-edit target mismatch: ${JSON.stringify(call)}`);
    assert(await main.getAttribute('aria-expanded') === 'false', 'Alt+Click toggled the Rune file row');
    await readme.click({ modifiers: ['Alt'], force: true });
    await rune.waitForFunction(() => window.__diffCalls.length === 3, null, { timeout: 15000 });
    call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'README.md' && call?.partID === writeID &&
      call?.frontend === 'rune', `Rune write target mismatch: ${JSON.stringify(call)}`);
    await main.click({ force: true });
    await rune.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
      .some(button => button.textContent === 'src/Main.kt' && button.getAttribute('aria-expanded') === 'true'),
      null, { timeout: 5000 });
    step = 'links';
    await rune.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
    await rune.evaluate(snippets.runeFiles);
    await rune.evaluate(snippets.runeExternal);
    const fileLink = rune.locator('[data-rune-a11y] a[aria-description="src/Main.kt"]').first();
    await fileLink.waitFor();
    await fileLink.click({ force: true });
    assert(await rune.evaluate(() => window.__fileCalls.at(-1)?.href) === 'src/Main.kt',
      'Rune relative Markdown file link was not forwarded');
    await rune.locator('[data-rune-a11y] a[aria-description="/src/Main.kt"]').first().click({ force: true });
    assert(await rune.evaluate(() => window.__fileCalls.at(-1)?.href) === '/src/Main.kt',
      'Rune absolute Markdown file link was not forwarded');
    await rune.locator('[data-rune-a11y] a[aria-description="src/Main.kt:2-3"]').first().click({ force: true });
    assert(await rune.evaluate(() => window.__fileCalls.at(-1)?.href) === 'src/Main.kt:2-3',
      'Rune line-ranged Markdown link lost its locator');
    const fileCalls = await rune.evaluate(() => window.__fileCalls.length);
    await fileLink.click({ modifiers: ['Alt'], force: true });
    assert(await rune.evaluate(() => window.__fileCalls.length) === fileCalls,
      'Modified Rune file click bypassed the diff gesture reservation');
    await rune.waitForFunction(() => window.__opencodeIntellijRuneLinkHandlers?.external === true,
      null, { timeout: 5000 });
    await rune.locator('[data-rune-a11y] a[href="https://example.com"]').first().click({ force: true });
    await rune.waitForFunction(() => window.__externalCalls.length > 0, null, { timeout: 5000 })
      .catch(async () => { throw new Error('Rune external link was not forwarded: ' +
        JSON.stringify({url:rune.url(), calls:await rune.evaluate(() => window.__externalCalls), flags:await rune.evaluate(() => window.__opencodeIntellijRuneLinkHandlers), errors})); });
    assert(await rune.evaluate(() => window.__externalCalls.at(-1)) === 'https://example.com',
      'Rune external link was not forwarded');
    step = 'code';
    await rune.evaluate(() => { window.__codeCalls = []; });
    await rune.evaluate(snippets.runeCode);
    const codePoint = await rune.evaluate(() => {
      const walker = document.createTreeWalker(document.querySelector('[data-rune-a11y]'), NodeFilter.SHOW_TEXT);
      while (walker.nextNode()) {
        const node = walker.currentNode;
        const at = (node.nodeValue || '').indexOf('src/Main.kt:L1');
        if (at < 0) continue;
        const range = document.createRange();
        range.setStart(node, at); range.setEnd(node, at + 'src/Main.kt:L1'.length);
        const rect = range.getBoundingClientRect();
        return [rect.x + rect.width / 2, rect.y + rect.height / 2];
      }
      throw new Error('inline reference not found');
    });
    await rune.mouse.click(...codePoint);
    await rune.waitForFunction(() => window.__codeCalls.length > 0, null, { timeout: 5000 });
    assert(await rune.evaluate(() => window.__codeCalls.at(-1)) === 'src/Main.kt:L1',
      'Rune inline code reference was not forwarded');
    const codeCalls = await rune.evaluate(() => window.__codeCalls.length);
    const prosePoint = await rune.evaluate(() => {
      const walker = document.createTreeWalker(document.querySelector('[data-rune-a11y]'), NodeFilter.SHOW_TEXT);
      while (walker.nextNode()) {
        const node = walker.currentNode;
        const at = (node.nodeValue || '').indexOf('Rune complete');
        if (at < 0) continue;
        const range = document.createRange();
        range.setStart(node, at); range.setEnd(node, at + 'Rune'.length);
        const rect = range.getBoundingClientRect();
        return [rect.x + rect.width / 2, rect.y + rect.height / 2];
      }
      throw new Error('prose control not found');
    });
    await rune.mouse.click(...prosePoint);
    await rune.waitForTimeout(250);
    assert(await rune.evaluate(() => window.__codeCalls.length) === codeCalls,
      'Rune prose triggered code navigation');
    step = 'input';
    await rune.locator('#composer').waitFor({ timeout: 15000 });
    const composerPoint = await rune.evaluate(() => {
      const rect = document.querySelector('#composer').getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + 20];
    });
    await rune.mouse.click(...composerPoint);
    await rune.locator('textarea[aria-label="Prompt"]').focus();
    await rune.waitForFunction(() => document.activeElement?.matches('textarea[aria-label="Prompt"], textarea[aria-label="Text input"]'),
      null, { timeout: 5000 });
    await rune.evaluate(snippets.capturePaste);
    await rune.evaluate(snippets.paste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'accepted',
      'Rune plain-text paste was not accepted');
    assert(await rune.evaluate(() => document.activeElement?.value.includes('NEW')),
      'Rune plain-text paste did not reach the Prompt proxy');
    await rune.evaluate(() => { window.__dropResult = null; });
    await rune.evaluate(snippets.drop);
    assert(await rune.evaluate(() => window.__dropResult) === true,
      'Rune file/reference drop was not acknowledged');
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
    const setKeybind = async spec => {
      await closeSettings();
      await rune.evaluate(value => {
        const key = 'opencode.global.dat:settings.v3';
        let settings = {};
        try { settings = JSON.parse(localStorage.getItem(key) || '{}'); } catch (_) {}
        settings.keybinds = { ...(settings.keybinds || {}), 'settings.open': value };
        localStorage.setItem(key, JSON.stringify(settings));
      }, spec);
      await rune.reload();
      await rune.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await rune.waitForTimeout(400);
    };
    for (const spec of ['mod+alt+shift+j', 'alt+semicolon', 'mod+alt+j mod+alt+k']) {
      await setKeybind(spec);
      await rune.evaluate(snippets.runeCommands.OpenSettings);
      await rune.waitForFunction(() => location.search.includes('settings'), null, { timeout: 8000 })
        .catch(() => { throw new Error('Rune shortcut did not open Settings for ' + spec); });
    }
    await setKeybind('none');
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    await rune.waitForTimeout(500);
    assert(!rune.url().includes('settings'), 'Unbound Rune command still dispatched');
    await setKeybind('mod+notakey');
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    await rune.waitForFunction(() => location.search.includes('settings'), null, { timeout: 8000 });
    await closeSettings();
    step = 'features';
    await rune.evaluate(() => { window.__cursors = []; window.__heartbeats = []; window.__chunkCalls = []; });
    await rune.evaluate(snippets.cursor);
    await rune.evaluate(snippets.heartbeat);
    await rune.evaluate(snippets.chunks);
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
    await mirror.evaluate(() => {
      localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
        general: { locale: 'en' }, permissions: { autoApprove: true },
      }));
    });
    await mirror.waitForFunction(() => window.__storageReports.length >= 2, null, { timeout: 5000 });
    const mirrored = await mirror.evaluate(() => window.__storageReports.at(-1));
    const mirroredSettings = JSON.parse(mirrored['opencode.global.dat:settings.v3']);
    assert(mirroredSettings.general.locale === 'en' && mirroredSettings.permissions === undefined,
      'Rune settings mirror leaked permissions or lost preferences');
    await mirror.close();
    const promo = await context.newPage();
    await promo.goto(origin);
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const savedTips = await promo.evaluate(() => {
      const key = 'opencode.global.dat:tips.queue';
      const saved = JSON.stringify({ current: 'browse', shownAt: 123, dismissed: ['hex'], dismissedAt: 456, firstSeen: 789 });
      localStorage.setItem(key, saved);
      localStorage.setItem('promo-other', 'kept');
      window.__nativeGet = Storage.prototype.getItem;
      return saved;
    });
    await promo.evaluate(snippets.promotions);
    const promoResult = await promo.evaluate(() => {
      const key = 'opencode.global.dat:tips.queue';
      const view = JSON.parse(localStorage.getItem(key));
      const raw = window.__nativeGet.call(localStorage, key);
      localStorage.setItem(key, '{"current":"hex"}');
      localStorage.removeItem(key);
      return { view, raw, after: window.__nativeGet.call(localStorage, key), other: localStorage.getItem('promo-other') };
    });
    assert(promoResult.view.current === '' && promoResult.view.shownAt === Number.MAX_SAFE_INTEGER,
      'Rune promotional queue was not snoozed');
    assert(promoResult.raw === savedTips && promoResult.after === savedTips && promoResult.other === 'kept',
      'Rune promotional suppression changed saved history or unrelated storage');
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    assert(await promo.evaluate(() => localStorage.getItem('opencode.global.dat:tips.queue')) === savedTips,
      'Rune promotional toggle-off did not restore native storage');
    await promo.close();
    step = 'path-hover';
    const hoverContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    const hover = await hoverContext.newPage();
    await hover.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    const hoverTab = hover.getByRole('tab').filter({ hasText: 'Rune diff contract' }).first();
    await hoverTab.waitFor({ timeout: 30000 });
    await hover.evaluate(snippets.runePathHover);
    const hoverPoint = await hoverTab.evaluate(element => {
      const rect = element.getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + rect.height / 2];
    });
    await hover.mouse.move(...hoverPoint);
    const pathPreview = hover.locator('[data-opencode-intellij-path-preview]');
    await pathPreview.waitFor({ state: 'visible', timeout: 10000 });
    const previewText = await pathPreview.textContent();
    assert(previewText.includes('Rune diff contract') && previewText.includes(workspace),
      'Rune path preview lost the session title or directory');
    await hover.mouse.move(5, 500);
    await pathPreview.waitFor({ state: 'hidden', timeout: 5000 });
    await hoverContext.close();
    step = 'response-model';
    const responseContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const response = await responseContext.newPage();
    await response.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await response.getByText('Plain response.', { exact: true }).waitFor({ timeout: 30000 });
    await response.evaluate(snippets.runeResponseModel);
    const responseLabel = response.locator('[data-opencode-intellij-response-model]');
    await responseLabel.waitFor({ timeout: 15000 });
    assert((await responseLabel.textContent()).includes('Build') &&
      (await responseLabel.textContent()).includes('test'),
      'Rune response model label is missing agent or model');
    await response.setViewportSize({ width: 1500, height: 1000 });
    await response.waitForFunction(() => document.querySelectorAll('[data-opencode-intellij-response-model]').length === 0,
      null, { timeout: 5000 });
    await responseContext.close();
    step = 'review';
    const reviewContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    const review = await reviewContext.newPage();
    await review.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await review.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await review.evaluate(() => { window.__diffCalls = []; });
    await review.evaluate(snippets.runeDiffs);
    await review.locator('section[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
    await review.evaluate(snippets.runeCommands.ToggleReviewPanel);
    await review.waitForTimeout(500);
    if (!await review.locator('#review-tree-rows').count()) {
      const reviewLauncher = review.getByRole('button', { name: 'Review', exact: true }).first();
      if (await reviewLauncher.count()) await reviewLauncher.evaluate(element => element.click());
    }
    const reviewRow = review.locator('#review-tree-rows button[role="treeitem"]').filter({ hasText: 'README.md' }).first();
    await reviewRow.waitFor({ timeout: 15000 });
    await reviewRow.click({ modifiers: ['Alt'], force: true });
    await review.waitForFunction(() => window.__diffCalls.length > 0, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review tree target mismatch: ${JSON.stringify(call)}`);
    const reviewHeader = review.locator('section[aria-label="Review"] button[aria-expanded]').first();
    await reviewHeader.click({ modifiers: ['Alt'], force: true });
    await review.waitForFunction(() => window.__diffCalls.length > 1, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review header target mismatch: ${JSON.stringify(call)}`);
    await review.getByRole('button', { name: 'Change review scope' }).first().click({ force: true });
    const lastTurn = review.locator('#popup-menu [role="menuitem"]').nth(1);
    await lastTurn.waitFor({ timeout: 5000 });
    const lastTurnPoint = await lastTurn.evaluate(element => {
      const rect = element.getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + rect.height / 2];
    });
    await review.mouse.click(...lastTurnPoint);
    await review.waitForTimeout(300);
    await reviewHeader.click({ modifiers: ['Alt'], force: true });
    await review.waitForFunction(() => window.__diffCalls.length > 2, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'README.md' && call?.partID === '' &&
      call?.vcsMode === '' && call?.frontend === 'rune-review',
      `Rune last-turn target mismatch: ${JSON.stringify(call)}`);
    await reviewContext.close();
    step = 'auto-accept';
    const auto = await context.newPage();
    await auto.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await auto.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await auto.evaluate(projectID => {
      const key = 'opencode.global.dat:settings.v3';
      let settings = {};
      try { settings = JSON.parse(localStorage.getItem(key) || '{}'); } catch (_) {}
      settings.permissions = { autoApprove: false, autoApproveProjects: {} };
      localStorage.setItem(key, JSON.stringify(settings));
    }, session.projectID);
    await auto.reload();
    await auto.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await auto.evaluate(() => { window.__states = []; });
    await auto.evaluate(snippets.autoAcceptState.replaceAll('FIXTURE_PROJECT_ID', session.projectID));
    await auto.waitForFunction(() => window.__states.at(-1) === '0', null, { timeout: 5000 });
    await auto.evaluate(snippets.runeCommands.ToggleAutoAcceptPermissions);
    await auto.waitForFunction(() => window.__states.at(-1) === '1', null, { timeout: 8000 })
      .catch(() => { throw new Error('Rune Auto-Accept did not toggle on'); });
    await auto.evaluate(snippets.runeCommands.ToggleAutoAcceptPermissions);
    await auto.waitForFunction(() => window.__states.at(-1) === '0', null, { timeout: 8000 })
      .catch(() => { throw new Error('Rune Auto-Accept did not toggle off'); });
    await auto.close();
    assert(errors.length === 0, `Rune page errors: ${errors.join('; ')}`);
    console.log('PASS Rune routes, diffs, links, input, commands, keybinds, and Auto-Accept');
  } catch (error) {
    throw new Error(`${step}: ${error.message}`);
  } finally {
    await context.close();
  }
}
