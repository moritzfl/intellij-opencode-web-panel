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
    const duplicateID = session.id + 'duplicate' + suffix;
    const duplicateImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: duplicateID, title: 'Rune duplicate response' }, messages: [
        { id: `msg_duplicate_user_${suffix}`, type: 'user', text: 'Duplicate fixture', time: { created: now + 10 } },
        { id: `msg_duplicate_assistant_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 11, completed: now + 12 },
          content: [{ type: 'text', text: 'Plain response.' }] },
        { id: `msg_duplicate_assistant_b_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 13, completed: now + 14 },
          content: [{ type: 'text', text: 'Plain response.' }] },
      ] },
    });
    assert(duplicateImported.ok(), `Rune duplicate transcript import failed: ${await duplicateImported.text()}`);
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
    const secondID = session.id + 'second' + suffix;
    const secondImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: secondID, title: 'Rune second session' }, messages: [
        { id: `msg_second_user_${suffix}`, type: 'user', text: 'Second session fixture', time: { created: now + 30 } },
        { id: `msg_second_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 31, completed: now + 32 },
          content: [{ type: 'text', text: 'Second session response.' }] },
      ] },
    });
    assert(secondImported.ok(), `Rune second transcript import failed: ${await secondImported.text()}`);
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
    await rune.locator('textarea[aria-label="Prompt"], textarea[aria-label="Text input"]').first().focus();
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
    const busyContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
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
      await busyPage.locator('section[id^="scroll-ses_"]').waitFor({ timeout: 15000 });
      await busyPage.getByText(/Busy fixture/).first().waitFor({ state: 'attached', timeout: 15000 });
      await busyPage.locator('#composer').waitFor({ timeout: 15000 });
      const busyComposerPoint = await busyPage.evaluate(() => {
        const rect = document.querySelector('#composer').getBoundingClientRect();
        return [rect.left + rect.width / 2, rect.top + 20];
      });
      await busyPage.mouse.click(...busyComposerPoint);
      await busyPage.locator('textarea[aria-label="Prompt"], textarea[aria-label="Text input"]').first().focus();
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
      for (const field of ['key', 'code', 'location', 'ctrlKey', 'metaKey', 'altKey', 'shiftKey']) {
        assert(actual[field] === expected[field],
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
    step = 'early-overlays';
    const earlyContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1000 },
    });
    await earlyContext.addInitScript({
      content: snippets.runePathHover + '\n' + snippets.runeResponseModel,
    });
    const early = await earlyContext.newPage();
    await early.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await early.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await early.getByText('Plain response.', { exact: true }).waitFor({ timeout: 30000 });
    const earlyTab = early.getByRole('tab').filter({ hasText: 'Rune diff contract' }).first();
    await earlyTab.waitFor({ timeout: 30000 });
    const earlyPoint = await earlyTab.evaluate(element => {
      const rect = element.getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + rect.height / 2];
    });
    await early.mouse.move(...earlyPoint);
    await early.locator('[data-opencode-intellij-path-preview]').waitFor({ state: 'visible', timeout: 10000 });
    await early.setViewportSize({ width: 650, height: 900 });
    const earlyLabel = early.locator('[data-opencode-intellij-response-model]');
    await earlyLabel.waitFor({ timeout: 15000 });
    assert(await earlyLabel.count() === 1, 'Rune early response overlay duplicated or missed its label');
    await earlyContext.close();
    step = 'duplicate-response';
    const duplicateContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const duplicate = await duplicateContext.newPage();
    await duplicate.goto(`${origin}/?session=${encodeURIComponent(duplicateID)}&directory=${encodeURIComponent(workspace)}`);
    await duplicate.getByText('Plain response.', { exact: true }).first().waitFor({ timeout: 30000 });
    await duplicate.evaluate(snippets.runeResponseModel);
    await duplicate.waitForTimeout(1200);
    assert(await duplicate.locator('[data-opencode-intellij-response-model]').count() === 0,
      'Rune ambiguous duplicate responses received an arbitrary model label');
    await duplicateContext.close();
    step = 'path-hover';
    const hoverContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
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
    const pathRequests = await hover.evaluate(() => window.__pathRequests);
    assert(pathRequests.some(url => url.includes('/api/session?')) &&
      pathRequests.some(url => url.includes('/api/project')),
      'Rune path preview did not read session and project metadata');
    assert(!pathRequests.some(url => url.includes('/api/session?') && url.includes('cursor=')),
      'Rune path preview fetched an unnecessary empty cursor page');
    await hover.evaluate(() => { window.fetch = window.__previousPathFetch; });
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
    assert(await responseLabel.count() === 1,
      'Rune response overlay labeled Markdown-rich or duplicate text');
    assert((await responseLabel.textContent()).includes('Build') &&
      (await responseLabel.textContent()).includes('test'),
      'Rune response model label is missing agent or model');
    let augmentedBody = null;
    let messageRequests = 0;
    await response.route(`**/api/session/${id}/message*`, async route => {
      if (route.request().url().includes('cursor=')) {
        await route.continue();
        return;
      }
      messageRequests++;
      if (augmentedBody) {
        await route.fulfill({ contentType: 'application/json', body: augmentedBody });
        return;
      }
      const apiResponse = await route.fetch();
      const json = await apiResponse.json();
      const entries = json.data || json;
      if (Array.isArray(entries)) entries.push({
        id: `msg_rune_second_${suffix}`, type: 'assistant', agent: 'build',
        model: { providerID: 'test', id: 'test' }, time: { created: now + 40, completed: now + 41 },
        content: [{ type: 'text', text: 'Second plain response.' }],
      });
      augmentedBody = JSON.stringify(json);
      await route.fulfill({ contentType: 'application/json', body: augmentedBody });
    });
    await response.evaluate(() => {
      const part = document.createElement('p');
      part.textContent = 'Second plain response.';
      part.style.cssText = 'position:absolute;left:20px;top:600px;width:300px;height:24px;';
      document.querySelector('[data-rune-a11y]').appendChild(part);
      window.__secondPlainPart = part;
    });
    await response.locator(`[data-opencode-intellij-response-model="msg_rune_second_${suffix}"]`)
      .waitFor({ timeout: 15000 })
      .catch(async () => {
        throw new Error('Rune new-turn response label was not refreshed: ' + JSON.stringify({
          messageRequests,
          labels: await response.locator('[data-opencode-intellij-response-model]').allTextContents(),
          part: await response.evaluate(() => ({
            connected: window.__secondPlainPart?.isConnected,
            text: window.__secondPlainPart?.textContent,
            rect: window.__secondPlainPart?.getBoundingClientRect().toJSON(),
          })),
          text: (await response.locator('body').innerText()).slice(-2000),
        }));
      });
    const beforePositionEvents = messageRequests;
    await response.evaluate(() => {
      document.dispatchEvent(new Event('scroll'));
      window.dispatchEvent(new Event('resize'));
    });
    await response.waitForTimeout(700);
    assert(messageRequests === beforePositionEvents,
      'Rune scroll or same-mode resize triggered a message refresh');
    const beforeMutationBurst = messageRequests;
    let afterFirstMutation = beforeMutationBurst;
    for (let index = 0; index < 10; index++) {
      await response.evaluate(index => {
        const part = document.createElement('span');
        part.textContent = `mutation-${index}`;
        document.querySelector('[data-rune-a11y]').appendChild(part);
      }, index);
      await response.waitForTimeout(index === 0 ? 150 : 20);
      if (index === 0) afterFirstMutation = messageRequests;
    }
    assert(messageRequests === afterFirstMutation,
      `Rune mutation burst caused back-to-back reads: ${beforeMutationBurst} -> ${afterFirstMutation} -> ${messageRequests}`);
    await response.waitForTimeout(500);
    assert(messageRequests === afterFirstMutation + 1,
      `Rune mutation burst did not coalesce into one trailing read: ${afterFirstMutation} -> ${messageRequests}`);
    await response.evaluate(({ secondID, workspace }) => {
      // Query-route fixture: Rune's own popstate handler requires app-owned numeric history
      // entries. Change the route and supply the corresponding accessibility text directly;
      // the overlay must still invalidate the old session and read the new one.
      const part = document.createElement('p');
      part.textContent = 'Second session response.';
      part.style.cssText = 'position:absolute;left:20px;top:650px;width:300px;height:24px;';
      document.querySelector('[data-rune-a11y]').appendChild(part);
      history.replaceState(history.state, '', `/?session=${encodeURIComponent(secondID)}&directory=${encodeURIComponent(workspace)}`);
      window.dispatchEvent(new PopStateEvent('popstate', { state: history.state }));
    }, { secondID, workspace });
    await response.getByText('Second session response.', { exact: true }).waitFor({ state: 'attached', timeout: 15000 });
    await response.locator(`[data-opencode-intellij-response-model="msg_second_assistant_${suffix}"]`)
      .waitFor({ timeout: 15000 });
    assert(await response.locator(`[data-opencode-intellij-response-model="msg_rune_assistant_${suffix}"]`).count() === 0,
      'Rune response overlay kept the previous session label after navigation');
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
    const clickReviewHeader = async label => {
      try {
        await reviewHeader.click({ modifiers: ['Alt'], force: true });
      } catch (error) {
        throw new Error(`${label}: ${error.message}; page=${(await review.locator('body').innerText()).slice(-3000)}`);
      }
    };
    await clickReviewHeader('review working header');
    await review.waitForFunction(() => window.__diffCalls.length > 1, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review header target mismatch: ${JSON.stringify(call)}`);
    const scopeButton = review.getByRole('button', { name: 'Change review scope' }).first();
    const scopeItems = review.locator('#popup-menu [role="menuitem"]');
    const chooseScope = async index => {
      await scopeButton.click({ force: true });
      const item = scopeItems.nth(index);
      await item.waitFor({ timeout: 5000 });
      const point = await item.evaluate(element => {
        const rect = element.getBoundingClientRect();
        return [rect.left + rect.width / 2, rect.top + rect.height / 2];
      });
      await review.mouse.click(...point);
      await review.waitForTimeout(300);
    };
    await scopeButton.click({ force: true });
    await scopeItems.first().waitFor({ timeout: 5000 });
    const scopeCount = await scopeItems.count();
    assert(scopeCount === 2 || scopeCount === 3,
      `Rune Review exposed an unknown scope menu shape: ${scopeCount}`);
    await review.keyboard.press('Escape');
    if (scopeCount === 3) {
      await chooseScope(1);
      await clickReviewHeader('review branch header');
      await review.waitForFunction(() => window.__diffCalls.length > 2, null, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.messageID === '' && call?.filePath === 'README.md' && call?.partID === '' &&
        call?.vcsMode === 'branch' && call?.frontend === 'rune-review',
        `Rune branch target mismatch: ${JSON.stringify(call)}`);
    }
    await chooseScope(scopeCount - 1);
    await review.waitForTimeout(500);
    const nativeLastTurnHeader = await review.evaluate(() => {
      const pane = document.querySelector('section[aria-label="Review"]');
      const button = pane?.querySelector('button[aria-expanded]');
      const heading = pane?.querySelector('h2');
      const rect = button?.getBoundingClientRect();
      return !!button && !!rect?.width && !!rect?.height && heading?.textContent.includes('README.md');
    });
    const lastTurnPath = nativeLastTurnHeader ? 'README.md' : 'README, 2026 final.md';
    const installHeader = async (headingText, structuralPath = null) => {
      await review.evaluate(({ headingText, structuralPath }) => {
        window.__syntheticReviewNodes?.forEach(node => node.remove());
        window.__syntheticReviewNodes = [];
        let pane = document.querySelector('section[aria-label="Review"]');
        if (!pane) {
          pane = document.createElement('section');
          pane.setAttribute('aria-label', 'Review');
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(pane);
        }
        if (structuralPath) {
          const tree = document.createElement('div');
          tree.id = 'review-tree-rows';
          const selected = document.createElement('button');
          selected.setAttribute('role', 'treeitem');
          selected.setAttribute('aria-level', '1');
          selected.setAttribute('aria-selected', 'true');
          selected.textContent = structuralPath;
          tree.appendChild(selected);
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(tree);
          window.__syntheticReviewNodes.push(tree);
        }
        const heading = document.createElement('h2');
        heading.textContent = headingText;
        heading.style.cssText = 'position:fixed;left:32px;top:200px;width:320px;height:32px;';
        const button = document.createElement('button');
        button.setAttribute('aria-expanded', 'true');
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
      assert(call?.messageID === userID && call?.filePath === expectedPath && call?.partID === '' &&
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
    await assertHeader('review unambiguous single-stat heading', 'README.md');
    await installHeader('README.md, 1, 2', 'README.md');
    await assertHeader('review structural numeric heading', 'README.md');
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
