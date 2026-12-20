// Real Rune controls for duplicate basenames, filtered rows, and narrow Changes.
async (page, { origin, workspace, authorization, snippets, fileNestedSpecialName = true }) => {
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
    const url = `${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`;
    const load = async (width, diffs = true) => {
      await tab.setViewportSize({ width, height: 980 });
      await tab.goto(url);
      await tab.locator('section[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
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
          .filter(row => suffixes.some(suffix => row._a11yPath?.endsWith(suffix)) &&
            (!selected || row.getAttribute('aria-selected') === 'true'));
        return matches.length === 1 && matches[0];
      }, { suffixes: [suffix].flat(), selected }, { timeout: 12000 });
      return handle.asElement();
    };
    const click = async (suffix, modifiers = []) =>
      (await button(suffix)).click({ force: true, modifiers });
    const check = async (files, diffs = []) => {
      await tab.waitForTimeout(200);
      const actual = await tab.evaluate(() => ({
        files: window.__fileCalls, diffs: window.__diffCalls,
        other: [...window.__codeCalls, ...window.__externalCalls],
      }));
      assert(!reads.length && !actual.other.length &&
        JSON.stringify(actual.files.map(f => f.href)) === JSON.stringify(files) &&
        actual.files.every(f => f.directory === workspace && f.literal && !f.markdown && !f.partID) &&
        JSON.stringify(actual.diffs.map(d => [d.filePath, d.vcsMode])) === JSON.stringify(diffs) &&
        actual.diffs.every(d => d.frontend === 'rune-review' && !d.messageID && !d.partID),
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
    await click(switcherRow);
    await check([nested]);
    await load(1400);
    await openSwitcher(nested);
    await button(switcherRow, true);
    await tab.keyboard.press('Enter');
    await check([nested]);
    await load(1400);
    await openSwitcher('open file');
    await click(['/sw-command:file.browse', '/palette-row-command:file.browse']);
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

    const changes = async diffs => {
      await load(530, diffs);
      await tab.evaluate(snippets.runeCommands.ToggleReviewPanel);
      const changes = await button('/narrow-view-review:changes');
      if (await changes.getAttribute('aria-selected') !== 'true') await changes.click({ force: true });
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
    await click('/narrow-review-scope');
    await click('/popup-item-git');
    await click('/nr:h:src~1Main.kt:m');
    await check([file], [...expected, [turn, ''], ['src/Main.kt', 'working']]);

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
        .find(node => node._a11yPath?.endsWith(key));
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
