// Compact Changes uses a native accordion on both Solid generations. The source action
// lives inside the trigger on 1.x and alongside the expanded summary on CLI 2.x.
async (first, { origin, workspace, authorization, serverKey, snippets, version, classicSessionID }) => {
  const classic = version[0] === 1;
  const context = await first.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, serviceWorkers: 'block',
    locale: 'de-DE', viewport: { width: 540, height: 920 },
  });
  const page = await context.newPage();
  page.setDefaultTimeout(20000);
  const assert = (ok, text) => { if (!ok) throw new Error(text); };
  let step = 'create session';
  try {
    let id = classicSessionID;
    if (!classic) {
      const response = await page.request.post(origin + '/api/session', {
        data: { title: 'Compact Changes', location: { directory: workspace } },
      });
      assert(response.ok(), `Session creation failed: ${response.status()}`);
      id = (await response.json()).data.id;
    }
    assert(id, 'Missing session');
    const route = `${origin}/server/${serverKey}/session/${id}`;
    const changes = page.locator('[role="tab"]:visible:is([data-key="changes"],[data-key="review:main"])');
    const mode = page.locator('[data-slot="session-review-title"]:visible :is([data-slot="select-select-trigger"],[data-component="select-v2"])');
    const item = page.locator('[data-slot="accordion-item"][data-file="README.md"]:visible');
    const trigger = item.locator('[data-slot="accordion-trigger"]');
    const name = trigger.locator('[data-slot="session-review-filename"]');
    const source = item.locator('[data-slot="session-review-view-button"], [data-slot="session-review-summary-open-file"]');
    const inject = async () => {
      await page.evaluate(() => { window.__diffCalls = []; window.__fileCalls = []; window.__codeCalls = []; });
      await page.evaluate(snippets.diffs);
      await page.evaluate(snippets.files);
      await page.evaluate(snippets.code);
    };
    const open = async () => {
      await changes.waitFor();
      await inject();
      if (await changes.getAttribute('aria-selected') !== 'true') await changes.click();
      await mode.waitFor();
      await name.waitFor();
    };
    const choose = async key => {
      await mode.click();
      await page.locator(`[role="listbox"]:visible [role="option"][data-key="${key}"]`).click();
      await page.waitForFunction(key => document.querySelector(
        `[data-slot="session-review-title"] [data-opencode-intellij-review-mode="${key}"]`), key);
    };
    const counts = () => page.evaluate(() => [window.__diffCalls.length, window.__fileCalls.length]);
    const expectDiff = async (target, key, path = 'README.md', message = '') => {
      const [diffs, files] = await counts();
      await target.click();
      await page.waitForFunction(n => window.__diffCalls.length > n, diffs, { timeout: 8000 });
      const call = await page.evaluate(() => window.__diffCalls.at(-1));
      assert(JSON.stringify(await counts()) === JSON.stringify([diffs + 1, files]) &&
        call.frontend === 'solid-review' && call.vcsMode === key && call.filePath === path &&
        call.messageID === message && !call.partID && call.reviewLocation?.sessionID === id &&
        call.reviewLocation.directory === workspace, `Wrong ${key} diff: ${JSON.stringify(call)}`);
    };
    const expanded = async value => {
      await page.waitForFunction(value => document.querySelector(
        '[data-file="README.md"] [data-slot="accordion-trigger"]')?.getAttribute('aria-expanded') === String(value), value);
    };
    step = 'open compact Changes';
    await page.goto(route);
    if (classic) {
      step = '1.x transcript links and per-turn diffs';
      const markdown = page.locator('[data-message-id="msg_review_2_user"] [data-component="markdown"]');
      await markdown.locator('code').waitFor();
      await inject();
      await markdown.locator('code').click();
      await markdown.locator('a[href="README.md"]').click();
      for (const turn of [2, 1]) {
        const owner = `msg_review_${turn}_user`;
        const [before] = await counts();
        await page.locator(`[data-message-id="${owner}"] [data-slot="session-turn-diff-filename"]`).click();
        await page.waitForFunction(n => window.__diffCalls.length > n, before, { timeout: 8000 });
        const call = await page.evaluate(() => window.__diffCalls.at(-1));
        assert(call?.messageID === owner && call.filePath === 'src/Main.kt' && !call.partID &&
          call.frontend === 'solid-turn' && !call.messageByPart,
          `Wrong turn snapshot: ${JSON.stringify(call)}`);
      }
      assert(await page.evaluate(() => window.__codeCalls.join() === 'src/Main.kt:L1' &&
        window.__fileCalls.length === 1 && window.__fileCalls[0].href === 'README.md' &&
        window.__fileCalls[0].markdown && window.__diffCalls.length === 2),
      '1.x transcript lost a code locator or delivered the wrong link');
      step = '1.x edit, write and patch paths';
      for (const [i, path] of ['src/Main.kt', 'README.md', 'x\u202especial.md'].entries()) {
        const part = `prt_tool_${i}`;
        const row = page.locator(`[data-timeline-part-id="${part}"] [data-slot="collapsible-trigger"]`).first();
        const icon = row.locator('[data-slot="opencode-intellij-open-file"]');
        const [diffs, files] = await counts();
        await row.locator('[data-slot="message-part-title-filename"]').click();
        await page.waitForFunction(n => window.__diffCalls.length > n, diffs, { timeout: 8000 });
        await icon.click();
        await page.waitForFunction(n => window.__fileCalls.length > n, files, { timeout: 8000 });
        const [diff, file] = await page.evaluate(() => [window.__diffCalls.at(-1), window.__fileCalls.at(-1)]);
        assert(diff.messageID === 'msg_review_1_user' && diff.filePath === path && file.href === path && file.literal &&
          [diff, file].every(c => c.partID === part && c.messageByPart?.[part] === 'msg_review_1_reply') &&
          await row.getAttribute('aria-expanded') === 'false' && String(await counts()) === `${diffs + 1},${files + 1}`,
        `1.x tool ownership changed: ${JSON.stringify({ diff, file })}`);
      }
      step = 'open 1.x compact Changes';
    }
    await open();
    step = 'plain and modified accordion clicks';
    await expanded(false);
    await expectDiff(name, 'working');
    assert(await trigger.getAttribute('aria-expanded') === 'false', 'IDE diff also expanded the panel');
    await name.click({ modifiers: ['Alt'] });
    await expanded(true);
    const content = item.locator('[data-slot="accordion-content"]');
    await content.waitFor();
    // The expanded diff and controls such as Add comment must keep native delivery.
    const native = await content.evaluate(content => {
      const button = document.createElement('button');
      content.append(button);
      let native = 0;
      for (const node of [content, button]) {
        node.addEventListener('click', event => { native++; event.stopPropagation(); }, { once: true });
        node.click();
      }
      button.remove();
      return native;
    });
    assert(native === 2, 'An expanded diff or comment control was claimed');
    step = 'nested source button';
    await name.hover();
    await source.click();
    const file = await page.evaluate(() => window.__fileCalls.at(-1));
    assert(file?.href === 'README.md' && file.literal && (await counts()).join() === '1,1',
      `Source button must open only the IDE editor: ${JSON.stringify(file)}`);
    await expanded(true);
    await name.click({ modifiers: ['Alt'] });
    await expanded(false);
    await name.hover();
    await page.mouse.down();
    await page.keyboard.press('Alt');
    await page.mouse.up();
    await expanded(true);
    assert((await counts()).join() === '1,1', 'A modifier released before pointerup also opened an IDE diff');
    await name.click({ modifiers: ['Alt'] });
    await expanded(false);
    step = 'ambiguous row';
    const ignored = await trigger.evaluate(button => {
      const key = button.getAttribute('data-key');
      button.setAttribute('data-key', 'nested/README.md');
      let native = false;
      button.addEventListener('click', event => {
        native = true; event.preventDefault(); event.stopImmediatePropagation();
      }, { capture: true, once: true });
      button.click();
      button.setAttribute('data-key', key);
      return native;
    });
    assert(ignored && (await counts()).join() === '1,1', 'Conflicting row key opened an IDE destination');
    if (classic) {
      step = '1.x Last turn';
      await choose('turn');
      const turn = page.locator('[data-file="src/Main.kt"] [data-slot="session-review-filename"]:visible');
      await expectDiff(turn, '', 'src/Main.kt', 'msg_review_2_user');
      const session = origin + '/session/' + id;
      const query = 'directory=' + encodeURIComponent(workspace);
      const diffs = await page.request.get(`${session}/diff?${query}&messageID=msg_review_2_user`);
      assert(diffs.ok() && (await diffs.json()).some(diff =>
        diff.file === 'src/Main.kt' && diff.patch.includes('+turn 2')), '1.x user snapshot lost its patch');
      // Reverting the second user hides its reply and its summary, even for the same path.
      const info = await (await page.request.get(`${session}?${query}`)).json();
      await page.route(session, route => route.fulfill({ json: { ...info, revert: { messageID: 'msg_review_2_user' } } }));
      await expectDiff(turn, '', 'src/Main.kt', 'msg_review_1_user');
      await page.unroute(session);
    }
    step = 'compact Branch';
    await choose('branch');
    await name.waitFor();
    await expectDiff(name, 'branch');
    if (!classic) return;

    step = '1.x restored Branch in the wide sidebar';
    await page.waitForFunction(id => Object.entries(JSON.parse(localStorage['opencode.global.dat:layout']).sessionView)
      .some(([name, view]) => name.endsWith('/' + id) && view.reviewMode === 'branch'), id);
    await page.setViewportSize({ width: 1600, height: 940 });
    const sidebar = page.locator('[data-slot="session-review-v2-sidebar"]:visible');
    const wide = async () => {
      await page.locator('main [contenteditable=true]').first().waitFor();
      await inject();
      if (!await sidebar.count()) await page.locator('button[aria-controls="review-panel"]:visible').first().click();
      await sidebar.waitFor();
    };
    await Promise.all([
      page.waitForRequest(req => req.url().split('?')[0] === origin + '/vcs/diff' &&
        req.url().split('?')[1]?.split('&').includes('mode=branch')),
      page.reload().then(wide),
    ]);
    const row = sidebar.locator('[data-slot="file-tree-v2-row"][data-path="README.md"]');
    await expectDiff(row, 'branch');
    const header = page.locator('[data-slot="session-review-v2-file-name"]:visible').first();
    await expectDiff(header, 'branch', await header.textContent());
    step = '1.x Files';
    await page.locator('button:visible:has(use[href="#opencode-icon-plus-small"])').first().click();
    const folder = sidebar.locator('[data-slot="file-tree-v2-row"][data-path="src"]');
    await folder.click();
    assert(await folder.getAttribute('aria-expanded') === 'false' &&
      await page.evaluate(() => window.__fileCalls.length === 1 && window.__fileCalls[0].literal &&
        window.__fileCalls[0].href === 'src/'), '1.x directory did not reveal Project View exclusively');
    await folder.click({ modifiers: ['Alt'] });
    const child = sidebar.locator('[data-slot="file-tree-v2-row"][data-path="src/Main.kt"]');
    await child.waitFor();
    assert(await folder.getAttribute('aria-expanded') === 'true' && (await counts()).join() === '2,1',
      '1.x modified directory did not expand natively');
    await child.click();
    assert((await counts()).join() === '2,2' && await page.evaluate(() =>
      window.__fileCalls.at(-1)?.href === 'src/Main.kt' && window.__fileCalls.at(-1).literal),
    '1.x nested file did not open only in the IDE');
    step = '1.x New Session shortcut';
    // 1.18.0 and .1 only bind mod+t. Later versions handle mod+n immediately.
    await page.evaluate(snippets.commands.NewSession);
    await page.waitForURL(url => url.pathname === '/new-session');
  } catch (error) {
    throw new Error(`${step}: ${error.message}`, { cause: error });
  } finally { await context.close(); }
}
