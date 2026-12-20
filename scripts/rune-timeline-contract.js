// Real Rune projection and canvas input. Only the snapshot response is simulated: an imported
// transcript carries the files a turn changed but has no Git snapshot objects on the test server.
async (page, { origin, workspace, authorization, snippets }) => {
  const context = await page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    viewport: { width: 1450, height: 1280 },
  });
  const tab = await context.newPage();
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const location = { directory: workspace };
  const post = async (path, data) => {
    const response = await context.request.post(origin + path, { data });
    assert(response.ok(), `${path}: ${response.status()}`);
    return (await response.json()).data;
  };
  let step = 'import';
  const errors = [];
  tab.on('pageerror', error => errors.push(error.message));
  try {
    const session = await post('/api/session', { title: 'Timeline test', location });
    const now = Date.now();
    const time = i => ({ created: now + i, completed: now + i + 1 });
    const user = (id, i) => ({ type: 'user', id: 'msg_' + id, text: id, time: { created: now + i } });
    const idle = i => ({ type: 'idle', id: 'msg_idle' + i, outcome: 'succeeded', time: { created: now + i } });
    const change = (file, status = 'modified') => ({
      file, additions: 1, deletions: 1, status,
      patch: `--- a/${file}\n+++ b/${file}\n@@ -1 +1 @@\n-old\n+new\n`,
    });
    const tool = (id, name, path, extra = []) => ({
      type: 'tool', id, name, time: time(1), state: {
        status: 'completed', input: { path }, content: [{ type: 'text', text: 'Complete.' }],
        metadata: name === 'read' ? {} : { files: [change(path), ...extra] },
      },
    });
    const reply = (i, ...parts) => ({
      id: 'msg_assistant' + i, type: 'assistant', agent: 'build', model: { providerID: 'test', id: 'test' },
      time: time(i), finish: 'stop', content: [...parts, { type: 'text', text: 'Complete.' }],
    });
    const main = 'src/Main.kt';
    const literal = 'src/nested/100%20 #?:.md';
    const failed = {
      ...tool('call_failed', 'edit', 'README.md'),
      state: { status: 'error', input: { path: 'README.md' }, error: { type: 'test', message: 'No change' } },
    };
    const mixed = [
      user('explore', 0), reply(1, tool('call_explore', 'read', main)), idle(3),
      user('failure', 4), reply(5, failed), idle(7),
      user('start', 8), reply(9, tool('call_read', 'read', main), tool('call_old', 'edit', main),
        tool('call_split', 'read', main), tool('call_new', 'edit', main)),
      user('steer', 12), reply(13, { type: 'reasoning', text: 'Inspect changes.' },
        tool('call_write', 'write', 'src/Makefile'),
        tool('call_patch', 'patch', 'src/Hello World.md', [
          { ...change('unchanged.md'), additions: 0, deletions: 0 },
          change(literal), change('README.md', 'deleted'),
        ])),
      idle(15),
    ];
    const load = async (suffix, messages, settings = {}, diffs = true) => {
      step = 'load ' + suffix;
      const id = session.id + suffix;
      for (const msg of messages) msg.id += '_' + suffix;
      await post('/api/experimental/session/import', { location, info: { ...session, id }, messages });
      await tab.addInitScript(({ settings, id }) => {
        if (new URLSearchParams(location.search).get('session') !== id) return;
        localStorage.setItem('opencode.global.dat:rune.settings', JSON.stringify({ showAgentPicker: true, ...settings }));
        localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({ general: settings }));
      }, { settings, id });
      await tab.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await tab.locator('section[id^="scroll-ses_"] button[aria-expanded]').first().waitFor({ timeout: 15000 });
      await tab.evaluate(() => {
        window.__fileCalls = []; window.__codeCalls = []; window.__externalCalls = []; window.__diffCalls = [];
      });
      for (const script of [diffs && snippets.runeDiffs, snippets.runeFiles, snippets.runeExternal, snippets.runeCode]) {
        if (script) await tab.evaluate(script);
      }
      current = suffix;
      return id;
    };
    const point = async key => {
      const handle = await tab.waitForFunction(key => {
        const nodes = [...document.querySelectorAll('section[id^="scroll-ses_"] button')]
          .filter(b => b._a11yPath?.endsWith(key));
        if (nodes.length !== 1) return false;
        const row = nodes[0], r = row.getBoundingClientRect();
        const x = r.left + r.width / 2, y = r.top + r.height / 2;
        if (!r.width || !r.height || !document.elementFromPoint(x, y)?.matches('canvas[data-rune-canvas]')) return false;
        const current = [key, x, y].join('|');
        if (window.__timelinePoint !== current) { window.__timelinePoint = current; return false; }
        return { x, y, expanded: row.getAttribute('aria-expanded') };
      }, key, { timeout: 6000 });
      const result = await handle.jsonValue();
      await handle.dispose();
      return result;
    };
    const click = async (key, modifier = '') => {
      step = (modifier || 'plain') + ' ' + key;
      const { x, y, expanded } = await point(key);
      if (modifier) await tab.keyboard.down(modifier);
      try { await tab.mouse.click(x, y); }
      finally { if (modifier) await tab.keyboard.up(modifier); }
      return expanded;
    };
    const group = id => `/timeline/c-${id}/#0/trigger`;
    const row = id => `/head/tool-${id}`;
    const calls = async () => tab.evaluate(() => ({
      diffs: window.__diffCalls.map(c => [c.messageID, c.filePath, c.partID, c.frontend, c.vcsMode]),
      other: [...window.__fileCalls, ...window.__codeCalls, ...window.__externalCalls],
    }));
    let expected = [], current;
    const check = async () => {
      const actual = await calls();
      assert(!actual.other.length && JSON.stringify(actual.diffs) === JSON.stringify(expected),
        `Unexpected callbacks: ${JSON.stringify(actual)}; wanted ${JSON.stringify(expected)}`);
      assert(!errors.length, `Page errors: ${errors.join('; ')}`);
    };
    const diff = async (key, user, path, part) => {
      const expanded = await click(key);
      expected.push([`msg_${user}_${current}`, path, part, !path ? 'rune-summary' : part ? 'rune' : 'rune-turn', '']);
      await tab.waitForFunction(n => window.__diffCalls.length >= n, expected.length, { timeout: 8000 });
      assert((await point(key)).expanded === expanded, 'IDE navigation also toggled the disclosure');
      await check();
    };
    const toggle = async (key, modifier = 'Alt') => {
      const before = await click(key, modifier);
      await tab.waitForFunction(({ key, before }) => [...document.querySelectorAll('button[aria-expanded]')]
        .some(b => b._a11yPath?.endsWith(key) && b.getAttribute('aria-expanded') !== before),
      { key, before }, { timeout: 6000 });
      await check();
    };
    const id = await load('mixed', mixed);
    await toggle(group('call_explore'), '');
    await toggle(group('call_failed'), '');
    await diff(group('call_read'), 'start', '', 'call_old,call_new');
    await toggle(group('call_read'));
    await diff(row('call_old'), 'start', main, 'call_old');
    await diff(row('call_new'), 'start', main, 'call_new');
    await diff(group('msg_assistant13_mixed-0'), 'start', '', 'call_write,call_patch');
    await toggle(group('msg_assistant13_mixed-0'));
    await diff(row('call_write'), 'start', 'src/Makefile', 'call_write');
    await diff(row('call_patch'), 'start', 'src/Hello World.md', 'call_patch');
    await diff('/head/file-call_write-2', 'start', literal, 'call_patch');
    await diff('/head/file-call_write-3', 'start', 'README.md', 'call_patch');

    // Hold a real history response until another navigation intent has already won.
    const messages = `**/api/session/${id}/message?limit=50*`;
    let delayed;
    await tab.route(messages, route => { delayed = route; }, { times: 1 });
    await Promise.all([tab.waitForRequest(messages, { timeout: 8000 }), click(group('call_read'))]);
    try { await diff(row('call_patch'), 'start', 'src/Hello World.md', 'call_patch'); }
    finally { await delayed.continue(); }
    await tab.waitForTimeout(300);
    await check();

    // The ordinal is part of the destination. A plausible filename from the wrong row does
    // not authorize a different change, even if it is in the very same patch.
    step = 'incorrect multi-file ordinal';
    const stale = await tab.evaluate(() => {
      const row = [...document.querySelectorAll('button[aria-expanded]')]
        .find(b => b._a11yPath?.endsWith('/head/file-call_write-2'));
      const key = row._a11yPath;
      row._a11yPath = key.replace(/-2$/, '-3');
      row.click();
      return key;
    });
    await tab.waitForTimeout(300);
    await tab.evaluate(key => {
      const node = [...document.querySelectorAll('button[aria-expanded]')]
        .find(b => b._a11yPath === key.replace(/-2$/, '-3'));
      if (node) node._a11yPath = key;
    }, stale);
    await check();

    // Without idle markers each prompt starts a new turn. File cards live outside a group
    // under the separate Edits preference.
    expected = [];
    await load('separate', [
      user('before', 0), reply(1, tool('call_before', 'edit', main)),
      user('after', 3), reply(4, tool('call_after', 'edit', main)),
    ], { timelineDetail: { edit: { placement: 'separate' } } });
    await diff(row('call_before'), 'before', main, 'call_before');
    await diff(row('call_after'), 'after', main, 'call_after');

    expected = [];
    const changed = ['src/Makefile', main, 'README.md', 'from-turn.md', 'five.md', literal];
    await tab.route('**/api/session/*/diff*', route => route.fulfill({ json: { data: changed.map(f => change(f)) } }));
    const snapshot = { files: changed };
    await load('changed', [user('first', 0), { ...reply(1, tool('call_one', 'edit', main)), snapshot },
      user('steering', 3), { ...reply(4, tool('call_two', 'edit', literal)), snapshot }, idle(6)],
    { showTurnDiffs: true });
    await diff(row('turn-diff-msg_idle6_changed'), 'first', 'src/Makefile', '');
    await click('/turn-diff-all');
    await diff('/head/file-turn-diff-msg_idle6_changed-5', 'first', literal, '');

    expected = [];
    await load('native', [user('native', 0), reply(1, tool('call_native', 'edit', main)), idle(3)], {}, false);
    await toggle(group('call_native'), '');
    await toggle(row('call_native'), '');
  } catch (error) {
    const state = await tab.evaluate(() => ({
      diffs: window.__diffCalls,
      rows: [...document.querySelectorAll('section[id^="scroll-ses_"] button[aria-expanded]')]
        .map(row => [row._a11yPath?.split('/timeline/').at(-1), row.getAttribute('aria-expanded')]),
    }));
    throw new Error(`Rune timeline ${step}: ${error.message}; ${JSON.stringify({ state, errors })}`, { cause: error });
  } finally { await context.close(); }
}
