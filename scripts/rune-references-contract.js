// Real prompt, reply, shell command and output paragraphs look alike in Rune's mirror.
// Import a completed turn and expand its disclosures through the canvas.
async (page, { origin, workspace, authorization, snippets, paintedLinks, buttonPoint }) => {
  const context = await page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    viewport: { width: 1300, height: 1400 },
  });
  const tab = await context.newPage();
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const post = async (path, data) => {
    const response = await context.request.post(origin + path, { data });
    assert(response.ok(), `${path}: ${response.status()}`);
    return (await response.json()).data;
  };
  const errors = [], reads = [];
  tab.on('pageerror', error => errors.push(error.message));
  tab.on('request', request => {
    const path = request.url().split('?')[0];
    if (path.startsWith(origin + '/api/fs/read/')) reads.push(path.slice(origin.length));
  });
  let step = 'import';
  try {
    const location = { directory: workspace };
    const session = await post('/api/session', { title: 'Source references', location });
    const id = session.id + 'references';
    const now = Date.now();
    const time = { created: now + 1, completed: now + 2 };
    const prompt = 'Open `README.md` and `Makefile` and [OpenUser](./src/Main.kt) and src/Main.kt:6';
    const prose = 'and/or 24/7 README.md src/Makefile Step:2 and/or:2 File "src/Main.kt", line 3';
    const output = [
      'src/Main.kt:3:7', 'File "src/other.txt", line 3', 'README.md', 'src/Main.kt', 'src/Main.kt:L1',
      '`src/Makefile`', 'foo.Bar.test()', 'File "README.md", line 4', 'See https://example.com/',
    ].join('\n');
    await post('/api/experimental/session/import', {
      location, info: { ...session, id }, messages: [
        { id: 'msg_ref_user', type: 'user', text: prompt, time: { created: now } },
        { id: 'msg_ref_reply', type: 'assistant', agent: 'build', model: { providerID: 'test', id: 'test' },
          finish: 'stop', time, content: [
            { type: 'text', text: ['Inspect `README.md` and src/other.txt:42.', prose,
              '```\nsrc/Main.kt:35\n```', '    src/other.txt:12'].join('\n\n') },
            { type: 'tool', id: 'call_console', name: 'shell', time, state: {
              status: 'completed', input: { command: 'echo src/Main.kt:31', description: 'Command' },
              content: [{ type: 'text', text: output }], metadata: {},
            } },
            { type: 'text', text: 'Complete: src/other.txt:8 and `notes.md`.' },
          ] },
        { id: 'msg_ref_idle', type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
      ],
    });
    await tab.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    const root = '[id^="scroll-ses_"]';
    await tab.locator(root + ' p').filter({ hasText: 'Complete:' }).first().waitFor();
    await tab.evaluate(() => {
      window.__codeCalls = []; window.__fileCalls = []; window.__externalCalls = []; window.__diffCalls = [];
    });
    for (const script of [snippets.runeDiffs, snippets.runeFiles, snippets.runeExternal, snippets.runeCode]) {
      await tab.evaluate(script);
    }
    await tab.evaluate(() => document.fonts.ready);
    for (const suffix of ['/timeline/c-call_console/#0/trigger', '/line/tool-call_console']) {
      step = 'expand ' + suffix;
      const { x, y, expanded } = await buttonPoint(tab, suffix);
      if (expanded === 'false') await tab.mouse.click(x, y);
      await tab.waitForFunction(suffix =>
        [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded=true]')]
          .some(button => button._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith(suffix)), suffix, { timeout: 10000 });
    }
    // Let the console finish displacing the transcript before measuring the prompt.
    await buttonPoint(tab, '/line/tool-call_console');
    const result = '/console/scroll/bash-body/result/text/#0';
    const bubble = '/bubble/text-msg_ref_user';
    const reply = 't-msg_ref_reply-0-markdown/';
    const point = async (path, needle, occurrence = 0) => {
      step = path + ' ' + needle;
      const pos = await tab.evaluate(({ root, path, needle, occurrence }) => {
        for (const paragraph of document.querySelectorAll(root + ' p')) {
          if (!paragraph._a11yPath?.includes(path)) continue;
          const walker = document.createTreeWalker(paragraph, NodeFilter.SHOW_TEXT);
          while (walker.nextNode()) {
            const node = walker.currentNode;
            let start = -1;
            while ((start = node.data.indexOf(needle, start + 1)) >= 0) {
              if (occurrence-- > 0) continue;
              const range = document.createRange();
              range.setStart(node, start); range.setEnd(node, start + needle.length);
              const rect = range.getBoundingClientRect();
              return [rect.left + rect.width / 2, rect.top + rect.height / 2];
            }
          }
        }
      }, { root, path, needle, occurrence });
      assert(pos, 'Missing text');
      return pos;
    };
    const expected = { code: [], files: [] };
    const check = async () => {
      const actual = await tab.evaluate(() => ({
        code: window.__codeCalls, files: window.__fileCalls.map(call => call.href),
        other: [...window.__diffCalls, ...window.__externalCalls],
      }));
      assert(!actual.other.length && !errors.length && !reads.length &&
        JSON.stringify(actual.code) === JSON.stringify(expected.code) &&
        JSON.stringify(actual.files) === JSON.stringify(expected.files),
      JSON.stringify({ expected, actual, errors, reads }));
    };
    const click = async (pos, ref, channel = 'code') => {
      step = ref;
      expected[channel].push(ref);
      await tab.mouse.click(...pos);
      await tab.waitForFunction(n => window.__codeCalls.length + window.__fileCalls.length >= n,
        expected.code.length + expected.files.length, { timeout: 8000 }).catch(() => check());
      await check();
    };
    const links = await paintedLinks(tab, 'OpenUser', 3);
    await click(links[0], 'README.md');
    await click(links[1], 'Makefile');
    const promptUrl = origin + `/api/session/${id}/message/msg_ref_user`;
    for (const [reason, json] of [
      ['wrong prompt owner', { data: { id: 'msg_ref_user', type: 'assistant', text: prompt } }],
      ['malformed prompt envelope', { data: null, id: 'msg_ref_user', type: 'user', text: prompt }],
    ]) {
      step = reason;
      await tab.route(promptUrl, route => route.fulfill({ json }), { times: 1 });
      const invalid = tab.waitForResponse(promptUrl, { timeout: 8000 });
      await tab.mouse.click(...links[0]);
      await (await invalid).finished();
      await tab.evaluate(() => new Promise(resolve => requestAnimationFrame(() => resolve())));
      await check();
    }
    await click(links[2], './src/Main.kt', 'files');
    await click(await point(bubble, 'src/Main.kt:6'), 'src/Main.kt:6');
    await click(await point(reply, 'README.md'), 'README.md');
    await click(await point(reply, 'src/other.txt:42'), 'src/other.txt:42');
    await click(await point('t-msg_ref_reply-1-markdown/', 'src/other.txt:8'), 'src/other.txt:8');
    await click(await point('t-msg_ref_reply-1-markdown/', 'notes.md'), 'notes.md');
    await click(await point(result, 'src/Main.kt:3:7'), 'src/Main.kt:3:7');
    await click(await point(result, 'src/other.txt'), 'src/other.txt:3');
    const located = await point(result, 'src/Main.kt:L1');
    await click(located, 'src/Main.kt:L1');
    for (const [path, word, occurrence] of [
      [reply + 'b2/card/', 'src/Main.kt:35'], [reply + 'b3/card/', 'src/other.txt:12'],
      ['/bash-body/command/', 'src/Main.kt:31'], [result, 'README.md'], [result, 'README.md', 1],
      [result, 'src/Main.kt', 1], [result, 'src/Makefile'], [result, 'foo.Bar.test()'],
      ...['and/or', '24/7', 'README.md', 'src/Makefile', 'Step:2', 'and/or:2', 'src/Main.kt']
        .map(word => [reply + 'b1', word]),
    ]) {
      const pos = await point(path, word, occurrence);
      const response = path === reply + 'b1' &&
        tab.waitForResponse(origin + `/api/session/${id}/message/msg_ref_reply`, { timeout: 8000 });
      await tab.mouse.click(...pos);
      if (response) {
        await (await response).finished();
        await tab.evaluate(() => new Promise(resolve => requestAnimationFrame(() => resolve())));
      }
      await check();
    }
    // 2.6.4 duplicates the raw prompt in a one-pixel heading. Its unclipped text
    // range extends into otherwise empty space above the user's message.
    if (await tab.evaluate(() => [...document.querySelectorAll('p')].some(p =>
      p._a11yPath?.endsWith('/turn-heading/#0')))) {
      await tab.mouse.click(...await point('/turn-heading/#0', 'src/Main.kt:6'));
      await check();
    }
    step = 'modified and stale output';
    await tab.mouse.move(...located);
    await tab.keyboard.down('Alt');
    await tab.mouse.down();
    await tab.keyboard.up('Alt');
    await tab.mouse.up();
    await tab.mouse.down();
    await tab.keyboard.down('Control');
    await tab.mouse.up();
    await tab.keyboard.up('Control');
    await check();
    await tab.mouse.down();
    await tab.keyboard.press('Escape');
    await tab.mouse.up();
    await check();
    // A real control can appear over a click-through output paragraph mid-gesture.
    await tab.mouse.down();
    await tab.evaluate(([x, y]) => {
      const cover = document.createElement('button');
      cover.id = '__contract_cover';
      cover.style.cssText = `position:fixed;left:${x - 10}px;top:${y - 10}px;width:20px;height:20px;pointer-events:none;`;
      document.querySelector('[data-rune-a11y]').append(cover);
    }, located);
    await tab.mouse.up();
    await tab.evaluate(() => document.getElementById('__contract_cover').remove());
    await check();
    await click(located, 'src/Main.kt:L1');
    step = 'stale result';
    await tab.mouse.down();
    await tab.evaluate(result => {
      const p = [...document.querySelectorAll('p')].find(p => p._a11yPath?.endsWith(result));
      p.firstChild.data = p.firstChild.data.replace('src/Main.kt:L1', 'src/Main.kt:L2');
    }, result);
    await tab.mouse.up();
    await check();
    step = 'native prompt';
    const nativeLinks = await paintedLinks(tab, 'OpenUser', 3);
    const read = tab.waitForRequest(req => req.url().split('?')[0] === origin + '/api/fs/read/Makefile',
      { timeout: 10000 });
    await tab.keyboard.down('Alt');
    await tab.mouse.click(...nativeLinks[1]);
    await tab.keyboard.up('Alt');
    await read;
    await tab.waitForTimeout(150);
    assert(reads.length === 1 && reads.shift() === '/api/fs/read/Makefile', 'Unexpected native reads');
    await check();
  } catch (error) {
    const state = await tab.evaluate(() => {
      const last = window.__opencodeIntellijRuneActivationState?.gesture;
      return {
        rows: [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded]')]
          .map(row => [row._a11yPath?.split('/timeline/').at(-1), row.getAttribute('aria-expanded')]),
        selected: !window.getSelection().isCollapsed, block: last?.markdown?.path,
        pointer: last?.markdown?.pointer, outcomes: last?.outcomes, cancelled: last?.cancelled,
        position: [last?.x, last?.y], calls: [window.__codeCalls, window.__fileCalls],
      };
    });
    throw new Error(`Rune references, ${step}: ${error.message}; ${JSON.stringify({ state, errors, reads })}`, { cause: error });
  } finally { await context.close(); }
}
