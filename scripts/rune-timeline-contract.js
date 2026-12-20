// Real Rune projection and canvas input. Supply missing Git snapshots for imported turns and
// exercise both values of the Location's Code Mode flag without changing server configuration.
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
    const sources = new Map();
    const recorded = new Map();
    let full = true;
    const load = async (suffix, messages, settings = {}, diffs = true, general = settings) => {
      step = 'load ' + suffix;
      const id = session.id + suffix;
      sources.clear();
      recorded.clear();
      for (const msg of messages) {
        msg.id += '_' + suffix;
        for (const part of msg.content || []) {
          if (part.type !== 'tool') continue;
          sources.set(part.id, msg.id);
          if (part.name === 'execute') recorded.set(part.id, part.state.metadata.files.map(f => f.file));
        }
      }
      await post('/api/experimental/session/import', { location, info: { ...session, id }, messages });
      await tab.addInitScript(({ settings, general, id }) => {
        if (new URLSearchParams(location.search).get('session') !== id) return;
        localStorage.setItem('opencode.global.dat:rune.settings', JSON.stringify(settings));
        localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({ general }));
      }, { settings, general, id });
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
        // The mirror exposes aria-expanded before the following rows finish sliding. Require
        // a fresh stable position for each press, even when clicking a disclosure twice.
        const current = [key, x, y, r.width, r.height, row.getAttribute('aria-expanded')].join('|');
        const previous = window.__timelinePoint;
        if (previous?.key !== current || previous.node !== row) {
          window.__timelinePoint = { key: current, node: row, time: performance.now(), frames: 1 };
          return false;
        }
        if (++previous.frames < 4 || performance.now() - previous.time < 80) return false;
        delete window.__timelinePoint;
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
      diffs: window.__diffCalls.map(c => [c.messageID, c.filePath, c.partID, c.frontend, c.vcsMode, c.messageByPart, c.scriptFiles]),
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
      const byPart = part ? Object.fromEntries(part.split(',').map(p => [p, sources.get(p)])) : undefined;
      const scripts = part.split(',').filter(id => recorded.has(id));
      const files = scripts.length ? Object.fromEntries(scripts.map(id => [id, recorded.get(id)])) : undefined;
      expected.push([`msg_${user}_${current}`, path, part, !path ? 'rune-summary' : part ? 'rune' : 'rune-turn', '', byPart, files]);
      await tab.waitForFunction(n => window.__diffCalls.length >= n, expected.length, { timeout: 8000 });
      assert((await point(key)).expanded === expanded, 'IDE navigation also toggled the disclosure');
      await check();
    };
    const toggle = async (key, modifier = 'Alt', following = '') => {
      // When the next click is below this group, wait for the fold to move its neighbour.
      // aria-expanded can change several frames before Rune commits the new row positions.
      if (following) await tab.waitForFunction(({ key, following }) => {
        const rows = [...document.querySelectorAll('section[id^="scroll-ses_"] button[aria-expanded]')];
        const top = suffix => rows.find(b => b._a11yPath?.endsWith(suffix))?.getBoundingClientRect().top;
        const gap = top(following) - top(key);
        if (!(gap > 0)) return false;
        window.__timelineFold = { gap };
        return true;
      }, { key, following }, { timeout: 6000 });
      const before = await click(key, modifier);
      await tab.waitForFunction(({ key, before, following }) => {
        const rows = [...document.querySelectorAll('section[id^="scroll-ses_"] button[aria-expanded]')];
        const trigger = rows.find(b => b._a11yPath?.endsWith(key));
        if (!trigger || trigger.getAttribute('aria-expanded') === before) return false;
        if (!following) return true;
        const next = rows.find(b => b._a11yPath?.endsWith(following));
        const fold = window.__timelineFold;
        const gap = next?.getBoundingClientRect().top - trigger.getBoundingClientRect().top;
        if (!(gap > fold.gap)) return false;
        if (gap !== fold.current) {
          fold.current = gap;
          fold.changed = performance.now();
          return false;
        }
        // 2.6.0 exposes intermediate positions even while drawing a single new row.
        if (performance.now() - fold.changed < 250) return false;
        delete window.__timelineFold;
        return true;
      }, { key, before, following }, { timeout: 6000 });
      await check();
    };
    const id = await load('mixed', mixed);
    await toggle(group('call_explore'), '', group('call_failed'));
    await toggle(group('call_failed'), '', group('call_read'));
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
    const padding = Array.from({ length: 206 }, (_, i) => ({ ...reply(i + 1), content: [] }));
    const paged = await load('paged', [user('original', 0), ...padding, user('later', 208),
      reply(209, tool('call_paged', 'edit', main)), idle(211)]);
    await diff(group('call_paged'), 'original', '', 'call_paged');
    // The latest page contains the steering prompt but no evidence of where its turn
    // began. Malformed pagination and overlapping pages must not turn it into the owner.
    const historyUrl = `${origin}/api/session/${paged}/message?limit=50`;
    const newest = await (await context.request.get(historyUrl)).json();
    assert(newest.cursor.next && newest.data.some(m => m.id === 'msg_later_paged'), 'Expected a partial turn');
    for (const cursor of [undefined, { next: null }, { next: 'again' }]) {
      const route = historyUrl + '*';
      const last = cursor?.next ? historyUrl + '&cursor=again' : historyUrl;
      await tab.route(route, request => request.fulfill({ json: { data: newest.data, cursor } }));
      try {
        const [response, expanded] = await Promise.all([tab.waitForResponse(last, { timeout: 5000 }),
          click(group('call_paged'))]);
        await response.finished();
        assert((await point(group('call_paged'))).expanded === expanded, 'Incomplete history toggled a disclosure');
        await check();
      } finally { await tab.unroute(route); }
    }

    expected = [];
    const placement = { timelineDetail: { tools: { placement: 'hidden' }, commentary: { placement: 'grouped' } } };
    const last = reply(5, { type: 'text', text: 'Final answer.' }, tool('call_last', 'edit', main));
    last.content.pop();
    await load('placement', [
      user('notes', 0), reply(1, tool('call_hidden', 'read', main), { type: 'text', text: 'Notes.' },
        tool('call_notes', 'edit', main), { type: 'text', text: 'Additional work.' },
        tool('call_more', 'edit', 'README.md')), idle(3),
      user('final', 4), last, idle(7),
    ], { showAgentPicker: true, ...placement }, true, { timelineDetail: {} });
    await diff(group('msg_assistant1_placement-t0'), 'notes', '', 'call_notes,call_more');
    await diff(group('call_last'), 'final', '', 'call_last');
    expected = [];
    const before = reply(1, tool('call_one', 'edit', main));
    before.content.pop();
    await load('adjacent', [user('adjacent', 0), before,
      reply(3, tool('call_two', 'edit', 'README.md')), idle(5)]);
    await diff(group('call_one'), 'adjacent', '', 'call_one,call_two');
    await toggle(group('call_one'));
    await diff(row('call_two'), 'adjacent', 'README.md', 'call_two');

    // Job bookkeeping occupies no row. A claimed result separates adjacent file runs.
    const wait = (id, text) => ({
      type: 'tool', id, name: 'wait', time: time(1),
      state: { status: 'completed', input: {}, content: [{ type: 'text', text }], metadata: {} },
    });
    expected = [];
    await load('waiting', [
      user('jobs', 0), reply(1,
        tool('call_a', 'edit', main),
        wait('wait_none', 'No background jobs are currently running.'),
        tool('call_b', 'edit', 'README.md'),
        wait('wait_more', 'Wait timed out after 2 seconds with no jobs finished.\n\nStill running:\n- sh_1'),
        tool('call_c', 'edit', 'Makefile'),
        wait('wait_result', 'Job sh_1 (completed):\nCompleted.'),
        tool('call_d', 'edit', 'other.md')), idle(3),
    ]);
    await diff(group('call_a'), 'jobs', '', 'call_a,call_b,call_c');
    await diff(group('call_d'), 'jobs', '', 'call_d');
    await toggle(group('call_a'));
    await diff(row('call_c'), 'jobs', 'Makefile', 'call_c');

    const notice = (i, type) => ({
      type, id: 'msg_notice' + i, text: 'Information', description: 'Information', time: { created: now + i },
    });
    const noticeRun = () => {
      const start = reply(9, tool('call_a', 'edit', main));
      start.content.pop();
      return [user('info', 8), start, notice(11, 'synthetic'), reply(12, tool('call_b', 'edit', 'README.md')), idle(14)];
    };
    expected = [];
    await load('notes', [
      user('init', 0), notice(1, 'system'), reply(3, tool('call_init', 'edit', main)), idle(5),
      ...noticeRun(),
    ]);
    await diff(group('msg_notice1_notes'), 'init', '', 'call_init');
    await diff(group('call_a'), 'info', '', 'call_a,call_b');
    await toggle(group('call_a'));
    await diff(row('call_b'), 'info', 'README.md', 'call_b');
    expected = [];
    await load('hidden', noticeRun(), { timelineDetail: { notices: { placement: 'hidden' } } });
    await diff(group('call_a'), 'info', '', 'call_a,call_b');
    await toggle(group('call_a'));
    await diff(row('call_b'), 'info', 'README.md', 'call_b');

    // Only the report of a shell launched in this group folds back into the group.
    const shell = (id, exit) => ({
      ...tool(id, 'shell', ''), state: {
        status: 'completed', input: { command: 'true', background: true },
        content: [{ type: 'text', text: 'Started.' }], metadata: { shellID: 'sh_' + id, exit },
      },
    });
    const report = (i, id) => ({
      ...notice(i, 'synthetic'), metadata: { source: 'shell', shellID: 'sh_' + id, state: 'completed' },
    });
    const working = reply(1, shell('launch'), tool('call_a', 'edit', main));
    const followup = reply(5, tool('call_b', 'edit', 'README.md'));
    working.content.pop();
    followup.content.pop();
    expected = [];
    await load('shells', [
      user('background', 0), working, report(3, 'launch'), followup, report(7, 'other'),
      reply(9, tool('call_c', 'edit', 'Makefile'), shell('failed', 1), tool('call_d', 'edit', 'other.md')), idle(11),
    ]);
    await diff(group('launch'), 'background', '', 'call_a,call_b');
    await diff(group('call_c'), 'background', '', 'call_c');
    await diff(group('call_d'), 'background', '', 'call_d');

    const flags = '**/api/experimental/flag*';
    await tab.route(flags, async route => {
      const response = await route.fetch();
      const json = await response.json();
      json.data.full_codemode = full;
      await route.fulfill({ response, json });
    });
    const execute = (tools = []) => {
      const call = tool('call_script', 'execute', main, [change(literal)]);
      call.state.input = { code: '/* fixture */' };
      call.state.metadata.toolCalls = tools.map(name => ({
        tool: name, status: 'completed', input: { path: main },
        ...(name === 'edit' && { metadata: { files: [change(main)] } }),
      }));
      return call;
    };
    const scripts = tools => [
      user('script', 0), reply(1, execute(tools), tool('call_direct', 'edit', 'CHANGELOG.md')), idle(3),
    ];
    expected = [];
    await load('scripts', scripts([]));
    // The feature flag arrives after the transcript. Mounting the second script file proves
    // the UI has applied it before we exercise the shared stack.
    await toggle(group('call_script'));
    await diff(row('msg_assistant1_scripts-call_script-file-1'), 'script', literal, 'call_script');
    await diff(row('call_direct'), 'script', 'CHANGELOG.md', 'call_direct');
    await diff(group('call_script'), 'script', '', 'call_script,call_direct');
    expected = [];
    await load('inner', scripts(['edit']));
    const projected = group('msg_assistant1_inner-call_script-f0');
    await diff(projected, 'script', '', 'call_script,call_direct');
    await toggle(projected);
    await diff(row('msg_assistant1_inner-call_script-file-0'), 'script', main, 'call_script');
    await diff(row('call_direct'), 'script', 'CHANGELOG.md', 'call_direct');
    expected = [];
    await load('unflattened', scripts(['read', 'edit']), { newCodeModeTimeline: false }, true,
      { newCodeModeTimeline: true });
    await toggle(group('call_script'));
    await diff(row('msg_assistant1_unflattened-call_script-file-1'), 'script', literal, 'call_script');
    await diff(group('call_script'), 'script', '', 'call_script,call_direct');
    expected = [];
    await load('cards', scripts(['read', 'edit']), { timelineDetail: { edit: { placement: 'separate' } } });
    await diff(row('msg_assistant1_cards-call_script-file-1'), 'script', literal, 'call_script');
    await diff(row('call_direct'), 'script', 'CHANGELOG.md', 'call_direct');
    await toggle(group('call_script:call:0'), '');

    // A real change survives a failed or stopped parent script. Synthetic report and
    // inner call IDs are display keys only. Patchless files still belong to this turn.
    const retained = (id, status, tools, message) => {
      const call = execute(tools);
      call.id = id;
      call.state.status = status;
      if (message) call.state.error = { type: 'test', message };
      if (status !== 'completed') delete call.state.content;
      call.state.metadata.files = [{ file: main, status: 'modified' }, change(literal)];
      return call;
    };
    expected = [];
    await load('retained', [
      user('failed', 0), reply(1, retained('fail', 'error', ['edit'], 'Example failure')), idle(3),
      user('cancel', 4), reply(5, retained('stop', 'error', ['edit'], 'Command cancelled')), idle(7),
      user('live', 8), reply(9, retained('run', 'running', ['read', 'edit'])), idle(11),
    ]);
    await diff(group('fail:error'), 'failed', '', 'fail');
    await toggle(group('fail:error'));
    await diff(row('msg_assistant1_retained-fail-file-0'), 'failed', main, 'fail');
    await diff(row('msg_assistant1_retained-fail-file-1'), 'failed', literal, 'fail');
    await diff(group('msg_assistant5_retained-stop-f0'), 'cancel', '', 'stop');
    await toggle(group('msg_assistant5_retained-stop-f0'));
    await diff(row('msg_assistant5_retained-stop-file-1'), 'cancel', literal, 'stop');
    await diff(group('run:call:0'), 'live', '', 'run');
    await toggle(group('run:call:0'));
    await diff(row('msg_assistant9_retained-run-file-1'), 'live', literal, 'run');

    const repeatedScripts = () => {
      const a = execute(['edit']), b = execute(['edit']);
      a.id = 'first';
      b.id = 'second';
      a.state.metadata.files = [{ file: 'gone.md', status: 'deleted' }, change(main)];
      return [user('scripts', 0), reply(1, a, b), idle(3)];
    };
    expected = [];
    await load('merged', repeatedScripts());
    await toggle(group('msg_assistant1_merged-first-f0'));
    await diff(row('msg_assistant1_merged-first-file-1'), 'scripts', main, 'first,second');
    await diff(row('msg_assistant1_merged-second-file-1'), 'scripts', literal, 'second');
    expected = [];
    await load('output', repeatedScripts(), { newCodeModeTimeline: false });
    await toggle(group('first'));
    await diff(row('msg_assistant1_output-first-file-1'), 'scripts', main, 'first');
    await diff(row('msg_assistant1_output-second-file-0'), 'scripts', main, 'second');

    // A background placeholder can display inner activity before a result is available.
    // Neither the launch nor a malformed parent change list authorizes a turn snapshot.
    const placeholder = (id, metadata) => {
      const call = execute(['edit']);
      call.id = id;
      Object.assign(call.state.metadata, metadata);
      return call;
    };
    expected = [];
    await load('placeholders', [
      user('job', 0), reply(1, placeholder('job', { jobID: null })), idle(3),
      user('launch', 4), reply(5, placeholder('launch', { background: true })), idle(7),
      user('invalid', 8), reply(9, placeholder('invalid', {
        files: [change(main), { file: 'bad.md', status: 'invalid' }],
      })), idle(11),
    ]);
    await toggle(group('job:call:0'), '', group('launch:call:0'));
    await toggle(group('launch:call:0'), '', group('msg_assistant9_placeholders-invalid-f0'));
    await toggle(group('msg_assistant9_placeholders-invalid-f0'), '');

    full = false;
    expected = [];
    await load('flattened', scripts(['read', 'read', 'edit']));
    await diff(group('call_script:call:0'), 'script', '', 'call_script,call_direct');
    await toggle(group('call_script:call:0'));
    await diff(row('call_script:call:1'), 'script', main, 'call_script');
    await diff(row('call_direct'), 'script', 'CHANGELOG.md', 'call_direct');
    await tab.unroute(flags);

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
