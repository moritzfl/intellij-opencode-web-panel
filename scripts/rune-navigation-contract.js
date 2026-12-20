async (page, { origin, workspace, authorization, snippets }) => {
  const context = await page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    viewport: { width: 590, height: 1100 },
  });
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
    const endpoint = `/api/session/${id}/message/${message}`;
    tab.on('request', request => {
      const [path, query] = request.url().split('?');
      if (path.startsWith(origin + '/api/fs/read/')) reads.push(path.slice(origin.length));
      if (path === origin + endpoint) lookups.push(query || '');
    });
    const install = async (code, files = true) => {
      await tab.goto(url);
      await tab.locator('[data-rune-a11y] p').filter({ hasText: 'Retry this step.' }).first().waitFor();
      await tab.evaluate(() => {
        window.__fileCalls = []; window.__codeCalls = []; window.__diffCalls = []; window.__externalCalls = [];
      });
      for (const script of [snippets.runeDiffs, files && snippets.runeFiles, snippets.runeExternal, code && snippets.runeCode]) {
        if (script) await tab.evaluate(script);
      }
      await tab.evaluate(() => document.fonts.ready);
      reads.length = lookups.length = 0;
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
    const expected = { files: [], code: [] };
    const verify = async label => {
      const actual = await snapshot();
      assert(JSON.stringify(actual.code) === JSON.stringify(expected.code) &&
        JSON.stringify(actual.files.map(call => call.href)) === JSON.stringify(expected.files) &&
        actual.files.every(call => call.markdown && call.directory === workspace && call.partID === '') &&
        !actual.diffs.length && !actual.external.length && !reads.length &&
        !actual.tabs.some(text => /^(?:README\.md|CHANGELOG\.md|Main\.kt|Makefile)$/.test(text)),
      `${label}: ${JSON.stringify({ expected, actual, reads })}`);
    };
    const click = async (position, channel, value) => {
      expected[channel].push(value);
      await tab.mouse.click(...position);
      await tab.waitForFunction(count => window.__fileCalls.length + window.__codeCalls.length >= count,
        expected.files.length + expected.code.length, { timeout: 8000 }).catch(() => verify(value));
      await verify(value);
    };
    const change = await point('Open this example', 'CHANGELOG.md');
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
    await click(await point('instructions', 'instructions'), 'files', './README.md:2');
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
    await pointer(await point('Open this example', 'CHANGELOG.md'));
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
    const inline = await point('The first', 'README.md');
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
  } finally { await context.close(); }
}
