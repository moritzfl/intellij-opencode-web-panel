// Real Rune controls for duplicate basenames, filtered rows, and narrow Changes.
async (page, { origin, workspace, authorization, snippets, buttonPoint, fileNestedSpecialName = true }) => {
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const createContext = () => page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, serviceWorkers: 'block', locale: 'en-US',
    viewport: { width: 1400, height: 980 },
  });
  let context = await createContext();
  let tab = await context.newPage();
  const reads = [];
  const recordReads = request => {
    const path = request.url().split('?')[0];
    if (path.startsWith(origin + '/api/fs/read/')) reads.push(path);
  };
  tab.on('request', recordReads);
  let step = 'create session';
  try {
    const response = await context.request.post(origin + '/api/session', {
      data: { title: 'Row navigation', location: { directory: workspace } },
    });
    assert(response.ok(), `Session fixture: ${response.status()}`);
    const { id } = (await response.json()).data;
    const sessionUrl = `${origin}/?session=${encodeURIComponent(id)}`;
    const url = `${sessionUrl}&directory=${encodeURIComponent(workspace)}`;
    const load = async (width, diffs = true, route = url) => {
      await tab.setViewportSize({ width, height: 980 });
      await tab.goto(route);
      await tab.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
      await tab.evaluate(async () => {
        await document.fonts.ready;
        window.__fileCalls = []; window.__codeCalls = []; window.__diffCalls = []; window.__externalCalls = [];
      });
      for (const script of [diffs && snippets.runeDiffs, snippets.runeFiles, snippets.runeExternal, snippets.runeCode]) {
        if (script) await tab.evaluate(script);
      }
      reads.length = 0;
    };
    const button = async (suffix, selected = false) => {
      step = String(suffix);
      const handle = await tab.waitForFunction(({ suffixes, selected }) => {
        const matches = [...document.querySelectorAll('[data-rune-a11y] button, #popup-menu [role="menuitem"]')]
          .filter(row => suffixes.some(suffix => row._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith(suffix)) &&
            (!selected || row.getAttribute('aria-selected') === 'true'));
        return matches.length === 1 && matches[0];
      }, { suffixes: [suffix].flat(), selected }, { timeout: 12000 });
      return handle.asElement();
    };
    const click = async (suffix, modifiers = []) =>
      (await button(suffix)).click({ force: true, modifiers });
    const check = async (files, diffs = []) => {
      if (diffs.length) {
        await tab.waitForFunction(count => window.__diffCalls.length >= count, diffs.length, { timeout: 6000 });
      }
      await tab.waitForTimeout(200);
      const actual = await tab.evaluate(() => ({
        files: window.__fileCalls, diffs: window.__diffCalls,
        other: [...window.__codeCalls, ...window.__externalCalls],
      }));
      assert(!reads.length && !actual.other.length &&
        JSON.stringify(actual.files.map(f => f.href)) === JSON.stringify(files) &&
        actual.files.every(f => f.directory === workspace && f.literal && !f.markdown && !f.partID) &&
        JSON.stringify(actual.diffs.map(d => [d.filePath, d.vcsMode])) === JSON.stringify(diffs) &&
        actual.diffs.every(d => d.frontend === 'rune-review' && !d.messageID && !d.partID &&
          d.reviewLocation?.sessionID === id && d.reviewLocation?.directory === workspace),
      `Unexpected delivery: ${JSON.stringify({ actual, reads, files, diffs })}`);
    };
    const nested = 'src/nested/CHANGELOG.md';
    const switcherRow = ['/#!sw-file:src%2Fnested%2FCHANGELOG.md', '/#!palette-row-file:src%2Fnested%2FCHANGELOG.md'];
    const openSwitcher = async text => {
      await tab.evaluate(snippets.runeCommands.OpenFile);
      await tab.locator('#switcher').waitFor();
      await tab.keyboard.type(text);
    };
    await load(1400);
    await openSwitcher('CHANGELOG.md');
    // Both files match an intermediate query too. Wait until ranking drops the earlier
    // Settings hit; its row moves the nested file below the final dialog bounds.
    await button(['/sw-file:CHANGELOG.md', '/palette-row-file:CHANGELOG.md'], true);
    const result = await button(switcherRow);
    const filePoint = await buttonPoint(tab, await result.evaluate(row => row._a11yPath));
    await tab.mouse.click(filePoint.x, filePoint.y);
    await check([nested]);
    // A move may invalidate a gesture even when the file row survives unchanged.
    const pendingFile = await button(switcherRow);
    const box = await pendingFile.boundingBox();
    await tab.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await tab.mouse.down();
    await tab.evaluate(snippets.invalidateNavigation);
    await tab.mouse.up();
    await check([nested]);
    await load(1400);
    await openSwitcher(nested);
    await button(switcherRow, true);
    await tab.keyboard.press('Enter');
    await check([nested]);
    await load(1400);
    await openSwitcher('open file');
    // Filtering the switcher moves this result while the canvas is still animating.
    await button(['/sw-command:file.open', '/palette-row-command:file.open'], true);
    const browse = await button(['/sw-command:file.browse', '/palette-row-command:file.browse']);
    const point = await buttonPoint(tab, await browse.evaluate(row => row._a11yPath));
    await tab.mouse.click(point.x, point.y);
    await tab.locator('#files-tree-rows').waitFor();
    await tab.keyboard.type('CHANGELOG');
    await click('/#!ff:src%2Fnested%2FCHANGELOG.md');
    await check([nested]);

    // Files persists its own side tab across reloads. Start with a fresh layout for Review.
    await context.close();
    context = await createContext();
    tab = await context.newPage();
    tab.on('request', recordReads);
    await load(1400);
    if (!await tab.locator('#side-panel').count()) await click('/side-toggle');
    const launcher = await tab.waitForFunction(() => document.getElementById('review-tree-rows') ||
      [...document.querySelectorAll('[data-rune-a11y] button')].find(b =>
        /\/side-(launch-review-open|tab-review-changes)$/.test(b._a11yPath)), null, { timeout: 12000 });
    if (await launcher.evaluate(node => node.tagName === 'BUTTON')) await launcher.asElement().click({ force: true });
    const src = await button('/rt:src');
    const expanded = await src.getAttribute('aria-expanded');
    await src.click({ force: true });
    await check(['src/']);
    assert(await src.getAttribute('aria-expanded') === expanded, 'Plain Review directory changed expansion');
    if (expanded !== 'true') await click('/rt:src', ['Alt']);
    await click('/#!rt:src%2Fnested%2FCHANGELOG.md', ['Alt']);
    await tab.waitForFunction(nested => [...document.querySelectorAll('#side-panel h2')]
      .some(h => h.textContent.startsWith(nested + ', ')), nested);
    await click('/inner/file-header');
    await check(['src/'], [[nested, 'working']]);
    const filter = await tab.waitForFunction(() => [...document.querySelectorAll('#side-panel *')]
      .find(node => node._a11yPath?.endsWith('/review-filter')));
    await filter.asElement().click({ force: true });
    await tab.keyboard.type('changelog');
    await click('/#!rf:src%2Fnested%2FCHANGELOG.md');
    await check(['src/'], [[nested, 'working'], [nested, 'working']]);

    const changes = async (diffs, route) => {
      await load(530, diffs, route);
      await button('/narrow-view-review:changes');
      await button('/narrow-view-session', true);
      await tab.evaluate(snippets.runeCommands.ToggleReviewPanel);
      await button('/narrow-view-review:changes', true);
    };
    await changes(true);
    const expected = [];
    for (const [file, key] of [
      ['src/Main.kt', 'src~1Main.kt'],
      ['src/a~b~1.md', 'src~1a~0b~01.md'],
      ...(fileNestedSpecialName ? [['src/nested/100%20 #?:.md', 'src~1nested~1100%20 #?~2.md']] : []),
    ]) {
      const header = await button(`/nr:h:${key}:m`);
      const initial = await header.getAttribute('aria-expanded');
      await header.click({ force: true });
      expected.push([file, 'working']);
      await check([], expected);
      assert(await header.getAttribute('aria-expanded') === initial, `Plain click toggled ${file}`);
    }
    const openKey = fileNestedSpecialName ? 'src~1nested~1100%20 #?~2.md' : 'src~1a~0b~01.md';
    await click(`/nr:h:${openKey}:m`, ['Alt']);
    await click(`/nr:s:${openKey}:m/open-file`);
    const file = expected.at(-1)[0];
    await check([file], expected);

    // Imported sessions lack snapshot tree IDs. Supply a turn-only response and let the
    // actual native menu, diff renderer and row keys drive the selection.
    const turn = 'turn-only.kt';
    const requests = [];
    await tab.route(`**/api/session/${id}/diff*`, route => {
      requests.push(route.request().url());
      return route.fulfill({ json: { data: [{
        file: turn, additions: 1, deletions: 1, status: 'modified',
        patch: `--- a/${turn}\n+++ b/${turn}\n@@ -1 +1 @@\n-old\n+new\n`,
      }] } });
    });
    await click('/narrow-review-scope');
    await click('/popup-item-turn');
    await click(`/nr:h:${turn}:m`);
    assert(requests.length && requests.every(url => !/[?&]from(?:=|&|$)/.test(url)), 'Unexpected Last turn request');
    await check([file], [...expected, [turn, '']]);

    // Both session-only URLs and stale draft directories restore Review from the
    // session's actual Location. Use Rune's own write and its real restored Changes row.
    const other = workspace + '/src';
    const [actualKey, otherKey] = await tab.evaluate(({ dirs, id }) => dirs.map(directory => {
      const bytes = new TextEncoder().encode(directory);
      const encoded = btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
      return `plugin.review:session@local\0${encoded}/${id}`;
    }), { dirs: [workspace, other], id });
    await tab.waitForFunction(key => JSON.parse(localStorage.getItem(key))?.mode === 'turn',
      actualKey, { timeout: 12000 });
    await tab.evaluate(key => localStorage.setItem(key, JSON.stringify({ mode: 'git' })), otherKey);
    const turnRow = `/nr:h:${turn}:m`;
    for (const route of [sessionUrl, `${sessionUrl}&directory=${encodeURIComponent(other)}`]) {
      await changes(true, route);
      const row = await button(turnRow);
      const initial = await row.getAttribute('aria-expanded');
      await row.click({ force: true });
      await check([], [[turn, '']]);
      assert(await row.getAttribute('aria-expanded') === initial, 'Restored Review toggled natively');
    }

    // The JVM invalidates cached Location evidence on moves and event-stream reconnects.
    // A reply arriving after invalidation, Escape or an address change must not deliver.
    const lookup = `${origin}/api/session/${id}`;
    const restoredUrl = tab.url();
    for (const invalid of [restoredUrl + '&session=' + id, restoredUrl + '&directory=%2Fother',
        restoredUrl + '&location%5Bdirectory%5D=%2Fother', `/new-session?session=${id}`]) {
      const row = await button(turnRow);
      const claimed = await row.evaluate((row, invalid) => {
        const original = location.href;
        try {
          history.replaceState(null, '', invalid);
          const event = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
          // Keep the real row mounted even when the adapter declines the malformed route.
          row.addEventListener('keydown', event => event.stopPropagation(), { once: true });
          return !row.dispatchEvent(event);
        } finally { history.replaceState(null, '', original); }
      }, invalid);
      assert(!claimed, `Ambiguous route claimed Enter: ${invalid}`);
    }
    const restored = [[turn, '']];
    for (const kind of ['pointer', 'Enter']) {
      const row = await button(turnRow);
      const initial = await row.getAttribute('aria-expanded');
      if (kind === 'pointer') {
        const bounds = await row.boundingBox();
        await tab.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
        await tab.mouse.down();
        await tab.evaluate(snippets.invalidateNavigation);
        await tab.mouse.up();
      } else {
        await row.dispatchEvent('keydown', { key: 'Enter' });
        await tab.evaluate(snippets.invalidateNavigation);
        await row.dispatchEvent('keyup', { key: 'Enter' });
      }
      await check([], restored);
      assert(await row.getAttribute('aria-expanded') === initial, `${kind} invalidation toggled Review`);
    }
    for (const change of ['session moved', 'Escape', 'new route', 'round trip', 'wrong session', 'missing Location', 'Enter']) {
      await tab.evaluate(snippets.invalidateNavigation);
      let release;
      const hold = new Promise(resolve => { release = resolve; });
      await tab.route(lookup, async route => {
        await hold;
        if (change === 'wrong session' || change === 'missing Location') {
          const data = change === 'wrong session'
            ? { id: 'ses_other', location: { directory: workspace } }
            : { id, directory: workspace };
          return route.fulfill({ json: { data } });
        }
        await route.continue();
      }, { times: 1 });
      const row = await button(turnRow);
      step = 'Review lookup: ' + change;
      const initial = await row.getAttribute('aria-expanded');
      try {
        await Promise.all([tab.waitForRequest(lookup, { timeout: 5000 }), row.click({ force: true })]);
        if (change === 'session moved') await tab.evaluate(snippets.invalidateNavigation);
        if (change === 'Escape') await tab.keyboard.press('Escape');
        if (change === 'new route') await tab.evaluate(() => history.replaceState(null, '', '?session=ses_other'));
        if (change === 'round trip') await tab.evaluate(() => {
          const current = location.href;
          history.replaceState(history.state, '', '?session=ses_other');
          history.replaceState(history.state, '', current);
        });
        if (change === 'Enter') await row.dispatchEvent('keydown', { key: 'Enter' });
        const response = tab.waitForResponse(lookup, { timeout: 5000 });
        release();
        await (await response).finished();
        await check([], restored);
        if (change === 'Enter') {
          // This press began while the previous lookup was pending. Only the newer
          // activation may deliver, including when the Location arrived before keyup.
          await row.dispatchEvent('keyup', { key: 'Enter' });
          restored.push([turn, '']);
          await check([], restored);
        }
        assert(await row.getAttribute('aria-expanded') === initial, `${change}: native expansion`);
      } finally {
        release();
        if (change === 'new route') await tab.evaluate(url => history.replaceState(null, '', url), restoredUrl);
      }
    }
    // A verified row must handle new gestures immediately, without a duplicate click.
    await click(turnRow);
    restored.push([turn, '']);
    await check([], restored);
    const keyboard = await (await button(turnRow)).evaluate(row => {
      const before = window.__diffCalls.length;
      for (const type of ['keydown', 'keyup']) {
        row.dispatchEvent(new KeyboardEvent(type, { key: 'Enter', bubbles: true, cancelable: true }));
      }
      row.click();
      return window.__diffCalls.length - before;
    });
    assert(keyboard === 1, 'Restored Enter was deferred or duplicated');
    restored.push([turn, '']);
    await click('/narrow-review-scope');
    await click('/popup-item-git');
    await click('/nr:h:src~1Main.kt:m');
    await check([], [...restored, ['src/Main.kt', 'working']]);

    // Drop persisted expansion and scope state. A previous native selection can finish
    // restoring after the mirror first appears, moving the row beneath a forced click.
    await context.close();
    context = await createContext();
    tab = await context.newPage();
    tab.on('request', recordReads);
    await changes(false);
    const nativeKey = '/nr:h:src~1Main.kt:m';
    await button(nativeKey);
    await tab.waitForFunction(key => {
      const row = [...document.querySelectorAll('[data-rune-a11y] button')]
        .find(node => node._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith(key));
      if (!row || row.disabled || row.getAttribute('aria-disabled') === 'true') return false;
      const box = row.getBoundingClientRect();
      const current = [box.x, box.y, box.width, box.height, row.getAttribute('aria-expanded')].join(':');
      if (current !== window.__lastNativeRow) {
        window.__lastNativeRow = current;
        window.__nativeRowSince = performance.now();
      }
      return box.left >= 0 && box.right <= innerWidth && box.height > 0 &&
        performance.now() - window.__nativeRowSince > 350;
    }, nativeKey, { timeout: 8000 });
    assert(!await tab.evaluate(() => window.__opencodeIntellijRuneDiffNavInstalled),
      'Disabled diff navigation installed a handler');
    const native = await button(nativeKey);
    const before = await native.getAttribute('aria-expanded');
    await native.click({ force: true });
    await tab.waitForFunction(before => [...document.querySelectorAll('[data-rune-a11y] button')]
      .some(row => row._a11yPath?.endsWith('/nr:h:src~1Main.kt:m') && row.getAttribute('aria-expanded') !== before),
    before, { timeout: 5000 });
    await check([]);
  } catch (error) {
    const state = await tab.evaluate(() => ({
      text: document.body.innerText.slice(-650),
      native: window.__lastNativeRow,
      gesture: window.__opencodeIntellijRuneActivationState?.gesture?.outcomes,
      diffs: window.__diffCalls,
      buttons: [...document.querySelectorAll('[data-rune-a11y] button')]
        .map(row => row._a11yPath?.split('/').slice(-2).join('/')).slice(-30),
    }));
    throw new Error(`Rune ${step}: ${error.message}; ${JSON.stringify(state)}`, { cause: error });
  } finally { await context.close(); }
}
