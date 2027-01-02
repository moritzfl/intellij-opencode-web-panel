async (openContext, { origin, workspace, snippets, paintedLinks }) => {
  const context = await openContext({ viewport: { width: 590, height: 1800 } });
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const post = async (path, data) => {
    const response = await context.request.post(origin + path, { data });
    assert(response.ok(), `${path}: ${response.status()}`);
    return (await response.json()).data;
  };
  try {
    const location = { directory: workspace };
    const session = await post('/api/session', { title: 'Rune navigation', location });
    const id = session.id + 'links';
    const url = `${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`;
    const now = Date.now();
    const source = [
      'Open **this** *example*: `CHANGELOG.md` here.',
      // Kept first: path verification grows paragraphs, which must not move these under a held press.
      'To update `src/nested/CHANGELOG.md` and `Makefile` see the [detailed readme](./README.md) and [the changelog](./CHANGELOG.md).',
      'To update `src/nested/CHANGELOG.md` and `Makefile` see the [detailed readme](https://example.com/readme) and [the changelog](./CHANGELOG.md).',
      'See [Makefile](Makefile).',
      'Read `src/Main.kt`:3:7 in the editor.',
      'Open [source](src/Main.kt:3:7), then [source](src/Main.kt:4:2).',
      '[same](README.md)',
      '[same](CHANGELOG.md)',
      '[percent](src/100%2520%20%23%3F.md) [colon](line.md%3A42) [spaces](%20note.md%20)',
      '[explicit](src/) [implicit](src) [root](/src/Makefile)',
      'The first `README.md` and the other `CHANGELOG.md` are both here.',
      'Use [the docs](README.md) with `src/Main.kt` and `Makefile`.',
      '- File: `src/nested/100%20 #?:.md`\n- Folder: `src/`',
      'Format **`CHANGELOG.md`** and _`README.md`_.',
      '- [x] Test `CHANGELOG.md`\n- [ ] Read [instructions](./README.md):2',
      'Plain README.md is prose. Retry this step.',
      '[invalid](opencode-code-path:CHANGELOG.md) and [session](opencode://session/ses_other).',
      'I checked the new **code formatting settings** and fixed an issue in the `README.md` example before revising `src/Main.kt` and `CHANGELOG.md`.',
      // 2.7 links bare names only for known extensions. Keep the 17-character wrap boundary.
      'The files: `README.md`, `src/Main.kt`, `src/Makefile`, `notes.md`, `src/nested/CHANGELOG.md`, `toolsettings.json`, `CHANGELOG.md`.',
      '- Please read **`CHANGELOG.md`** carefully, then check `Makefile` and `src/Main.kt` for tests in [the instructions](README.md).',
      '- Read **`CHANGELOG.md`**, `Makefile` and `README.md` in `src/nested/` and `src/Main.kt` at the bottom.',
      'Check `Makefile`, `src/Main.kt`, [file](./README.md) and `toolsettings.json` here then [other](./CHANGELOG.md).',
    ].join('\n\n');
    const message = 'msg_nav_assistant';
    await post('/api/experimental/session/import', {
      location, info: { ...session, id, title: 'Rune Markdown' }, messages: [
        { id: 'msg_nav_user', type: 'user', text: 'Open project files', time: { created: now } },
        { id: message, type: 'assistant', agent: 'build', model: { providerID: 'test', id: 'test' },
          finish: 'stop', time: { created: now + 1, completed: now + 2 }, content: [{ type: 'text', text: source }] },
        { id: 'msg_nav_idle', type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
      ],
    });
    const tab = await context.newPage();
    const reads = [];
    const lookups = [];
    const webRequests = [];
    await context.route('https://example.com/**', route => {
      webRequests.push(route.request().url());
      // A failed popup can retry in the background during a subsequent local click.
      return route.fulfill({ contentType: 'text/html', body: '<title>Web fixture</title>' });
    });
    const endpoint = `/api/session/${id}/message/${message}`;
    tab.on('request', request => {
      const [path, query] = request.url().split('?');
      if (path.startsWith(origin + '/api/fs/read/')) reads.push(path.slice(origin.length));
      if (path === origin + endpoint) lookups.push(query || '');
    });
    const install = async (code, files = true, externalFirst = false, external = true) => {
      await tab.goto(url);
      await tab.locator('[data-rune-a11y] p').filter({ hasText: 'Retry this step.' }).first().waitFor();
      await tab.evaluate(() => {
        window.__fileCalls = []; window.__codeCalls = []; window.__diffCalls = []; window.__externalCalls = [];
      });
      const links = [files && snippets.runeFiles, external && snippets.runeExternal];
      if (externalFirst) links.reverse();
      for (const script of [snippets.runeDiffs, ...links, code && snippets.runeCode]) {
        if (script) await tab.evaluate(script);
      }
      await tab.evaluate(() => document.fonts.ready);
      // Path verification adds icons and rewraps paragraphs after they first appear.
      await tab.waitForFunction(() => {
        const rows = [...document.querySelectorAll('[data-rune-a11y] p')]
          .map(p => Math.round(p.getBoundingClientRect().top)).join();
        const seen = window.__layout ||= { rows: '', since: 0 };
        if (seen.rows !== rows) Object.assign(seen, { rows, since: performance.now() });
        return performance.now() - seen.since > 750;
      });
      reads.length = lookups.length = webRequests.length = 0;
    };
    await install(true);
    const snapshot = () => tab.evaluate(() => ({
      files: window.__fileCalls, code: window.__codeCalls, diffs: window.__diffCalls,
      external: window.__externalCalls,
      tabs: [...document.querySelectorAll('[data-rune-a11y] button[role=tab]')].map(e => e.textContent),
    }));
    // Click through the real canvas. The proportional mirror text can disagree with the
    // monospace drawing. For linked runs, find the actual cursor on the expected line.
    const point = async (fragment, word, index = 0, occurrence = 0) => {
      const result = await tab.evaluate(({ fragment, word, index, occurrence }) => {
        const paragraph = [...document.querySelectorAll('[data-rune-a11y] p')]
          .filter(p => p._a11yPath?.includes('-markdown/') && p.textContent.includes(fragment))[index];
        if (!paragraph) {
          // 2.6.0 exposes one read-only checkbox for the entire task, with no text
          // geometry. Both fixture links start after a short verb and the checkbox.
          const task = [...document.querySelectorAll('[data-rune-a11y] button[role=checkbox][aria-readonly=true]')]
            .find(item => /\/i\d+$/.test(item._a11yPath) && item.textContent.includes(fragment));
          if (!task) return null;
          const rect = task.getBoundingClientRect();
          return [rect.left + 100, rect.top + rect.height / 2];
        }
        const walker = document.createTreeWalker(paragraph, NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) {
          const node = walker.currentNode;
          let start = -1;
          while ((start = node.data.indexOf(word, start + 1)) >= 0) {
            if (occurrence-- > 0) continue;
            const range = document.createRange();
            range.setStart(node, start);
            range.setEnd(node, start + word.length);
            const rect = range.getClientRects()[0];
            return [rect.left + rect.width / 2, rect.top + rect.height / 2];
          }
        }
        return null;
      }, { fragment, word, index, occurrence });
      assert(result, `Missing Markdown word ${word} in ${fragment}`);
      return result;
    };
    const pointer = async position => {
      await tab.mouse.move(...position);
      await tab.waitForFunction(() => document.querySelector('canvas[data-rune-canvas]').style.cursor === 'pointer',
        null, { timeout: 8000 });
    };
    const expected = { files: [], code: [], external: [] };
    const verify = async label => {
      const actual = await snapshot();
      assert(JSON.stringify(actual.code) === JSON.stringify(expected.code) &&
        JSON.stringify(actual.files.map(call => call.href)) === JSON.stringify(expected.files) &&
        actual.files.every(call => call.markdown && call.directory === workspace && call.partID === '') &&
        JSON.stringify(actual.external) === JSON.stringify(expected.external) &&
        !actual.diffs.length && !reads.length && !webRequests.length &&
        !actual.tabs.some(text => /^(?:README\.md|CHANGELOG\.md|Main\.kt|Makefile)$/.test(text)),
      `${label}: ${JSON.stringify({ expected, actual, reads, webRequests })}`);
    };
    const click = async (position, channel, value) => {
      expected[channel].push(value);
      await tab.mouse.click(...position);
      await tab.waitForFunction(count =>
        window.__fileCalls.length + window.__codeCalls.length + window.__externalCalls.length >= count,
        expected.files.length + expected.code.length + expected.external.length, { timeout: 8000 }).catch(() => verify(value));
      await verify(value);
    };
    // The first file check can finish after the paragraph appears. Rune updates
    // the cursor on pointer movement, so wait for the painted link before hovering.
    const changePoint = async () => (await paintedLinks(tab, 'Open this example', 1))[0];
    const change = await changePoint();
    await pointer(change);
    await click(change, 'code', 'CHANGELOG.md');
    await click(change, 'code', 'CHANGELOG.md');
    await click(await point('See Makefile', 'Makefile'), 'files', 'Makefile');
    await click(await point('in the editor', 'Main.kt'), 'code', 'src/Main.kt:3:7');
    await click(await point('Open source', 'source'), 'files', 'src/Main.kt:3:7');
    await click(await point('Open source', 'source', 0, 1), 'files', 'src/Main.kt:4:2');
    await click(await point('same', 'same', 0), 'files', 'README.md');
    await click(await point('same', 'same', 1), 'files', 'CHANGELOG.md');
    for (const [label, href] of [
      ['percent', 'src/100%2520%20%23%3F.md'], ['colon', 'line.md%3A42'], ['spaces', '%20note.md%20'],
      ['explicit', 'src/'], ['implicit', 'src'], ['root', '/src/Makefile'],
    ]) await click(await point(label, label), 'files', href);
    await click(await point('The first', 'CHANGELOG.md'), 'code', 'CHANGELOG.md');
    await click(await point('Use the docs', 'the docs'), 'files', 'README.md');
    await click(await point('Use the docs', 'Main.kt'), 'code', 'src/Main.kt');
    await click(await point('File:', '100%20'), 'code', 'src/nested/100%20 #?:.md');
    await click(await point('Folder:', 'src/'), 'files', 'src/');
    await click(await point('Format', 'CHANGELOG.md'), 'code', 'CHANGELOG.md');
    await click(await point('Test CHANGELOG.md', 'CHANGELOG.md'), 'code', 'CHANGELOG.md');
    await click(await point('Read instructions', 'instructions'), 'files', './README.md:2');
    assert(lookups.length > 0 && lookups.every(query => !query), `Unexpected message query: ${lookups}`);
    for (const label of ['Plain README.md', 'invalid', 'session.']) {
      await tab.mouse.click(...await point(label, label.split(' ').at(-1).replace(/\.$/, '')));
      await tab.waitForTimeout(120);
      await verify(label);
    }
    // Delay the first lookup until a second target has already opened.
    let release;
    const hold = new Promise(resolve => { release = resolve; });
    const delayed = tab.waitForRequest(origin + endpoint);
    await tab.route(origin + endpoint, async route => { await hold; await route.continue(); }, { times: 1 });
    await tab.mouse.click(...change);
    const request = await delayed;
    try {
      await click(await point('same', 'same', 0), 'files', 'README.md');
    } finally { release(); }
    await (await request.response()).finished();
    await tab.waitForTimeout(200);
    await verify('stale message');
    // A detail-zero PointerEvent from Chromium can follow a plain Enter. Suppress the
    // duplicate without invalidating the in-flight lookup for the original destination.
    const make = tab.locator('[data-rune-a11y] a').filter({ hasText: /^Makefile$/ }).first();
    const keyboard = async (target, events) => target.evaluate((node, events) => {
      node.focus();
      const init = { bubbles: true, cancelable: true, composed: true, key: 'Enter' };
      for (const type of events) {
        if (type === 'click') node.dispatchEvent(new PointerEvent(type, { ...init, detail: 0, pointerId: -1 }));
        else node.dispatchEvent(new KeyboardEvent(type, init));
      }
    }, events);
    await keyboard(make, ['keydown', 'click', 'keyup', 'click']);
    expected.files.push('Makefile');
    await tab.waitForFunction(count => window.__fileCalls.length >= count, expected.files.length, { timeout: 8000 });
    await tab.waitForTimeout(120);
    await verify('keyboard duplicate');
    await keyboard(make, ['click']);
    expected.files.push('Makefile');
    await tab.waitForFunction(count => window.__fileCalls.length >= count, expected.files.length, { timeout: 8000 });
    await verify('independent keyboard activation');
    await tab.mouse.move(...change);
    await tab.mouse.down();
    await tab.keyboard.press('Escape');
    await tab.mouse.up();
    await tab.waitForTimeout(200);
    await verify('cancelled press');
    for (const interrupt of ['move', 'round trip']) {
      await tab.mouse.move(...change);
      await tab.mouse.down();
      if (interrupt === 'move') await tab.evaluate(snippets.invalidateNavigation);
      else await tab.evaluate(() => {
        const current = location.href;
        history.replaceState(history.state, '', '?session=ses_other');
        history.replaceState(history.state, '', current);
      });
      await tab.mouse.up();
      await tab.waitForTimeout(250);
      await verify(`${interrupt} during inline press`);
    }
    await tab.mouse.move(...change);
    await tab.mouse.down();
    await tab.mouse.move(change[0] + 30, change[1], { steps: 4 });
    await tab.mouse.up();
    await tab.waitForTimeout(250);
    await verify('selection drag');
    // Rune's canvas selection survives removeAllRanges() and absorbs the next native
    // click. Start clean so the modifier case tests file activation independently.
    await install(true);
    // Releasing Alt before pointerup still belongs to Rune.
    const readFile = name => tab.waitForRequest(request =>
      request.url().split('?')[0] === origin + '/api/fs/read/' + name, { timeout: 10000 });
    const nativeRead = readFile('CHANGELOG.md');
    await pointer(await changePoint());
    await tab.keyboard.down('Alt');
    await tab.mouse.down();
    await tab.keyboard.up('Alt');
    await tab.mouse.up();
    await nativeRead;
    const native = await snapshot();
    assert(!native.files.length && !native.code.length,
      `Modified gesture also reached IDE: ${JSON.stringify(native)}`);
    // File and code navigation are separate safeguards. Disabling code leaves Markdown
    // anchors working. With both off there must be no source lookup or IDE callback.
    await install(false);
    await tab.mouse.click(...await point('See Makefile', 'Makefile'));
    await tab.waitForFunction(() => window.__fileCalls.length === 1);
    assert((await snapshot()).files[0].href === 'Makefile', 'File link required code navigation');
    const before = lookups.length;
    const [inline] = await paintedLinks(tab, 'The first', 2);
    await pointer(inline);
    const readme = readFile('README.md');
    await tab.mouse.click(...inline);
    await readme;
    const disabledCode = await snapshot();
    assert(!disabledCode.code.length && disabledCode.files.length === 1 && lookups.length === before,
      `Disabled code navigation claimed inline text: ${JSON.stringify(disabledCode)}`);
    await install(false, false);
    const makefile = readFile('Makefile');
    await tab.mouse.click(...await point('See Makefile', 'Makefile'));
    await makefile;
    const disabled = await snapshot();
    assert(!disabled.files.length && !disabled.code.length && !disabled.external.length && !lookups.length,
      `Disabled file navigation claimed a native link: ${JSON.stringify(disabled)}`);

    // Exercise wrap boundaries where an invisible link covers a different painted file.
    // Locate actual cursor regions with hover probes. Drive delivery with trusted mouse clicks.
    const resize = async width => {
      await tab.setViewportSize({ width, height: 1800 });
      await tab.waitForFunction(width => {
        const paragraph = [...document.querySelectorAll('[data-rune-a11y] p')]
          .find(p => p._a11yPath?.includes('-markdown/') && p.textContent.startsWith('The files:'));
        return paragraph?.getBoundingClientRect().width === width - 36;
      }, width);
    };
    const fresh = async (externalFirst, code = true, files = true, external = true) => {
      await install(code, files, externalFirst, external);
      for (const calls of Object.values(expected)) calls.length = 0;
    };
    await fresh(false);
    await resize(415);
    const local = await paintedLinks(tab, 'To update', 4);
    const mixed = await paintedLinks(tab, 'To update', 5, 1);
    await click(local[1], 'code', 'Makefile');
    await click(local[2], 'files', './README.md');
    await click(mixed[1], 'code', 'Makefile');
    await click(mixed[2], 'external', 'https://example.com/readme');
    await click(mixed[3], 'files', './CHANGELOG.md');
    await click(mixed[4], 'files', './CHANGELOG.md');
    await resize(451);
    const strong = await paintedLinks(tab, 'I checked', 3);
    for (const dy of [-9, 9]) await click([strong[1][0], strong[1][1] + dy], 'code', 'src/Main.kt');
    await click(strong[2], 'code', 'CHANGELOG.md');
    await resize(480);
    const list = await paintedLinks(tab, 'Please read', 4);
    await click(list[1], 'code', 'Makefile');
    await click(list[2], 'code', 'src/Main.kt');
    await resize(483);
    const files = await paintedLinks(tab, 'The files:', 7);
    await click(files[5], 'code', 'toolsettings.json');
    await click(files[6], 'code', 'CHANGELOG.md');
    await resize(762);
    const last = await paintedLinks(tab, 'at the bottom.', 5);
    await click(last[3], 'files', 'src/nested/');
    await click(last[4], 'code', 'src/Main.kt');
    await tab.waitForTimeout(150);
    await verify('wrap and trailing prose');

    // At 415px the web anchor covers the painted Makefile and the file anchor covers
    // the painted web link. Early release must preserve local intent and use the actual
    // web destination at activation. A held or late modifier keeps both paths native.
    const web = 'https://example.com/readme';
    const startMixed = async (...options) => {
      await fresh(...options);
      await resize(415);
      return paintedLinks(tab, 'To update', 5, 1);
    };
    const activate = async (xy, phase) => {
      await tab.mouse.move(...xy);
      if (phase === 'held' || phase === 'early') await tab.keyboard.down('Alt');
      await tab.mouse.down();
      if (phase === 'early') await tab.keyboard.up('Alt');
      if (phase === 'between') await tab.keyboard.press('Alt');
      if (phase === 'late') await tab.keyboard.down('Alt');
      await tab.mouse.up();
      if (phase === 'held' || phase === 'late') await tab.keyboard.up('Alt');
    };
    const nativeWeb = async action => {
      const [popup] = await Promise.all([context.waitForEvent('page', { timeout: 8000 }), action()]);
      await popup.waitForURL(web, { timeout: 8000 });
      await popup.close();
    };
    for (const phase of ['early', 'between', 'held', 'late']) {
      const positions = await startMixed(phase === 'late');
      const released = phase === 'early' || phase === 'between';
      if (released) {
        await activate(positions[2], phase);
        await tab.waitForFunction(() => window.__externalCalls.length, null, { timeout: 8000 });
      } else await nativeWeb(() => activate(positions[2], phase));
      const actual = await snapshot();
      const routed = released ? actual.external : webRequests;
      assert(!actual.files.length && !actual.code.length && !reads.length &&
        JSON.stringify(routed) === JSON.stringify([web]) &&
        (released ? !webRequests.length : !actual.external.length),
      `Mixed web ${phase}: ${JSON.stringify({ actual, reads, webRequests })}`);
    }
    for (const [label, phase, settings] of [
      ['early release', 'early', [false]], ['late modifier', 'late', [true]],
      ['modifier during press', 'between', [true]],
      ['code disabled', '', [false, false]], ['external only', '', [false, false, false]],
    ]) {
      const positions = await startMixed(...settings);
      const read = readFile('Makefile');
      await activate(positions[1], phase);
      await read;
      await tab.waitForTimeout(150);
      const actual = await snapshot();
      assert(!actual.files.length && !actual.code.length && !actual.external.length &&
        !webRequests.length && JSON.stringify(reads) === JSON.stringify(['/api/fs/read/Makefile']) &&
        (label !== 'external only' || !lookups.length),
      `Mixed local ${label}: ${JSON.stringify({ actual, reads, webRequests, lookups })}`);
    }
    const noCode = await startMixed(false, false);
    await click(noCode[2], 'external', web);
    await click(noCode[4], 'files', './CHANGELOG.md');
    // Hold Rune's own file check until the press. The result changes the link ordinals
    // and replaces the armed HTML anchors. Chromium may now omit click altogether.
    // 2.7 checks exact directory entries before falling back to fuzzy search.
    const pathCheck = url => url.pathname === '/api/fs/list' || url.pathname === '/api/fs/find';
    const paragraph = tab.locator('[data-rune-a11y] p').filter({ hasText: 'To update' }).nth(1);
    const bounds = await paragraph.boundingBox();
    for (const [mode, index] of [['local', 1], ['web', 2], ['changed', 1], ['cancel', 2], ['drag', 1]]) {
      let resume;
      const paused = new Promise(resolve => { resume = resolve; });
      await tab.route(pathCheck, async route => { await paused; await route.continue(); });
      try {
        await fresh(mode === 'web');
        const [left, top] = noCode[index];
        const box = await paragraph.boundingBox();
        const x = left - bounds.x + box.x, y = top - bounds.y + box.y;
        await tab.mouse.move(x, y);
        const armed = await paragraph.evaluateHandle(node => node.querySelector('a'));
        await tab.mouse.down();
        resume();
        await tab.waitForFunction(anchor => !anchor.isConnected, armed, { timeout: 8000 });
        await armed.dispose();
        if (mode === 'changed') await paragraph.evaluate(node =>
          node.querySelector('a').setAttribute('href', 'https://example.com/changed'));
        if (mode === 'cancel') await tab.keyboard.press('Escape');
        if (mode === 'drag') await tab.mouse.move(x + 24, y, { steps: 4 });
        await tab.mouse.up();
        if (mode === 'web' || mode === 'local') {
          expected[mode === 'web' ? 'external' : 'code'].push(mode === 'web' ? web : 'Makefile');
          await tab.waitForFunction(() => window.__externalCalls.length + window.__codeCalls.length,
            null, { timeout: 8000 });
        }
        await tab.waitForTimeout(200);
        await verify(`reindexed ${mode}`);
      } finally {
        resume();
        await tab.unroute(pathCheck);
      }
    }

    const noExternal = await startMixed(false, true, true, false);
    await click(noExternal[1], 'code', 'Makefile');
    await nativeWeb(() => tab.mouse.click(...noExternal[2]));
    assert(!reads.length && !(await snapshot()).external.length &&
      JSON.stringify(webRequests) === JSON.stringify([web]),
    `Disabled web navigation: ${JSON.stringify({ reads, webRequests })}`);

    // Enabling file navigation later reverses listener order. Readability changes
    // tracking, emphasis, code metrics and line height.
    await tab.evaluate(() => localStorage.setItem('opencode.global.dat:rune.settings',
      JSON.stringify({ readability: true })));
    await fresh(true);
    await resize(415);
    const readable = await paintedLinks(tab, 'To update', 4, 1);
    await click(readable[1], 'code', 'Makefile');
    await click(readable[2], 'external', 'https://example.com/readme');
    await click(readable[3], 'files', './CHANGELOG.md');
    await resize(482);
    const wrapped = await paintedLinks(tab, 'Please read', 4);
    await click(wrapped[1], 'code', 'Makefile');
    await click(wrapped[2], 'code', 'src/Main.kt');
    await resize(582);
    const end = await paintedLinks(tab, 'here then other', 5);
    await click(end[4], 'files', './CHANGELOG.md');
    await tab.waitForTimeout(150);
    await verify('readable Markdown');
  } finally { await context.close(); }
}
