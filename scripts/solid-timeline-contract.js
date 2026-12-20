// Native Solid transcripts. Only the imported turn's Git snapshot and the optional
// Code Mode flag are supplied separately. No provider or tool execution required.
async (first, { origin, workspace, authorization, serverKey, snippets, version }) => {
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const location = { directory: workspace };
  const headers = { Authorization: authorization };
  const api = async (path, data) => {
    const response = await first.request.post(origin + path, { headers, data });
    assert(response.ok(), `${path}: ${response.status()}`);
    return (await response.json()).data;
  };
  const modern = version[1] > 3 || (version[1] === 3 && version[2] >= 1);
  const scripts = version[1] > 4 || (version[1] === 4 && version[2] >= 4);
  const info = await api('/api/session', { location, title: 'Timeline contract' });
  const id = info.id + 'timeline';
  const main = 'src/Main.kt', literal = 'src/100%, #?\u202efile.md';
  const change = file => ({ file, status: 'modified', additions: 1, deletions: 1,
    patch: `--- a/${file}\n+++ b/${file}\n@@ -1 +1 @@\n-old\n+new\n` });
  let time = Date.now() - 30000;
  const stamp = () => ({ created: time += 10, completed: time + 2 });
  const user = key => ({ id: 'msg_user_' + key, type: 'user', text: key, time: { created: time += 10 } });
  const idle = key => ({ id: 'msg_idle_' + key, type: 'idle', outcome: 'succeeded', time: { created: time += 10 } });
  const tool = (id, name, path = main, failed = false) => ({
    id, type: 'tool', name, time: stamp(), state: failed
      ? { status: 'error', input: { path }, error: { type: 'test', message: 'No change' } }
      : { status: 'completed', input: { path }, content: [{ type: 'text', text: 'Done' }],
        metadata: ['edit', 'write', 'patch'].includes(name) ? { files: [change(path)] } : {} },
  });
  const reply = (key, ...parts) => ({
    id: 'msg_reply_' + key, type: 'assistant', agent: 'build', finish: 'stop', time: stamp(),
    model: { providerID: 'fixture', id: 'test' }, content: [...parts, { type: 'text', text: 'Complete.' }],
  });
  const messages = [
    user('read'), reply('read', tool('read_a', 'read'), tool('read_b', 'grep')), idle('read'),
    user('failed'), reply('failed', tool('failed_a', 'edit', main, true),
      tool('failed_b', 'write', main, true)), idle('failed'),
    user('mixed'), reply('mixed', tool('first', 'read'), tool('edit_a', 'edit', literal),
      tool('write_a', 'write'), tool('last', 'read')), idle('mixed'),
    user('opener'), reply('opener', tool('reused', 'edit')), user('steer'),
    { ...reply('steer', tool('bad', 'edit', main, true), tool('saved', 'write')),
      snapshot: { files: [main, 'README.md'] } }, idle('steer'),
    user('later'), reply('later', tool('reused', 'edit', 'README.md')), idle('later'),
  ];
  if (scripts) {
    const execute = (id, error) => {
      const part = tool(id, 'execute', main, error);
      part.state.input = { code: '/* fixture */' };
      part.state.metadata = {
        files: [change(main), change(literal)],
        toolCalls: [
          { tool: 'read', input: { path: main, limit: 1 }, status: 'completed' },
          { tool: 'read', input: { limit: 1, path: main }, status: 'completed' },
          { tool: 'edit', input: { path: main }, status: 'completed', metadata: { files: [change(main)] } },
        ],
      };
      return part;
    };
    messages.push(user('script'), reply('script', execute('execute_a', false)), idle('script'),
      user('stopped'), reply('stopped', execute('execute_b', true)), idle('stopped'));
  }
  const endpoint = version[1] === 0 && version[2] < 4 ? '/api/session/import' : '/api/experimental/session/import';
  await api(endpoint, { location, info: { ...info, id }, messages });
  const variants = modern ? [[false, true], [true, true]] : [[false, false]];
  if (scripts) variants.push([true, false]);
  for (const [next, full] of variants) {
    const context = await first.context().browser().newContext({
      extraHTTPHeaders: headers, serviceWorkers: 'block', viewport: { width: 1440, height: 3600 },
    });
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    let step = 'load transcript';
    try {
      await page.addInitScript(next => localStorage.setItem('settings.v3', JSON.stringify({
        general: { newTimeline: next, newCodeModeTimeline: true, showTurnDiffs: true },
      })), next);
      if (scripts) await page.route('**/api/experimental/flag*', async route => {
        const response = await route.fetch();
        const json = await response.json();
        json.data.full_codemode = full;
        await route.fulfill({ response, json });
      });
      await page.route('**/api/session/*/diff*', route => route.fulfill({ json: { data: [change(main), change('README.md')] } }));
      await page.goto(`${origin}/server/${serverKey}/session/${id}`);
      const group = key => page.locator(`[data-message-id="msg_user_${key}"] [data-component="collapsed-tool-group"]`);
      const trigger = key => group(key).locator(':scope > [data-component="collapsible"] > [data-slot="collapsible-trigger"]');
      const patch = key => group(key).locator('[data-slot="apply-patch-trigger-content"]');
      const icon = target => target.locator('[data-slot="opencode-intellij-open-file"]');
      await trigger('read').waitFor();
      await trigger('later').waitFor();
      await page.evaluate(() => {
        window.__fileCalls = []; window.__diffCalls = []; window.__reads = 0;
        const fetch = window.fetch;
        window.fetch = function(url, init) {
          if (init?.redirect === 'error' && String(url).includes('/message?')) window.__reads++;
          return fetch.apply(this, arguments);
        };
      });
      for (const script of [snippets.files, snippets.diffs]) await page.evaluate(script);
      const counts = () => page.evaluate(() => [window.__diffCalls.length, window.__fileCalls.length, window.__reads]);
      const expect = async (target, user, path, ids, assistant = user, source = false, key = '') => {
        step = `${source ? 'editor' : 'diff'} ${user} ${path} ${ids} ${key}`;
        const before = await counts();
        const expanded = () => target.evaluate(node => node.closest('button')?.getAttribute('aria-expanded'));
        const previous = await expanded();
        if (key) await target.press(key);
        else await target.click();
        await page.waitForFunction(([diffs, files]) => window.__diffCalls.length > diffs ||
          window.__fileCalls.length > files, before, { timeout: 8000 });
        const actual = await page.evaluate(source => (source ? window.__fileCalls : window.__diffCalls).at(-1), source);
        const after = await counts();
        const script = ids.startsWith('execute_');
        const expectedFiles = script ? { [ids]: [main, literal] } : undefined;
        const expectedOwners = ids ? Object.fromEntries(ids.split(',').map(p => [p, 'msg_reply_' + assistant])) : undefined;
        assert(after[0] === before[0] + Number(!source) && after[1] === before[1] + Number(source) &&
          await expanded() === previous && actual?.partID === ids &&
          JSON.stringify(actual.messageByPart) === JSON.stringify(expectedOwners) &&
          JSON.stringify(actual.scriptFiles) === JSON.stringify(expectedFiles) &&
          (source ? actual.href === path && actual.literal : actual.messageID === 'msg_user_' + user &&
            actual.filePath === path && actual.frontend === (!ids ? 'solid-turn' : path ? 'solid' : 'solid-summary')),
        `Unexpected activation: ${JSON.stringify({ actual, before, after })}`);
      };
      const expand = async (key, modified) => {
        step = `expand ${key}`;
        const header = trigger(key);
        const before = await counts();
        await header.click({ modifiers: modified ? ['Alt'] : [] });
        await group(key).locator(':scope > [data-component="collapsible"] > [aria-expanded="true"]').waitFor();
        const after = await counts();
        assert(after[0] === before[0] && after[1] === before[1] && (!modified || before[2] === after[2]),
          `Native disclosure navigated: ${key}`);
      };
      if (!scripts || full) {
        await expand('read', false);
        await expand('failed', false);
        await expect(trigger('mixed'), 'mixed', '', 'edit_a,write_a');
        await expand('mixed', true);
        const first = patch('mixed').filter({ hasText: 'file.md' });
        // 2.0.4 combined consecutive edits into one patch wrapper before the
        // optional new timeline was introduced. The outer group still includes reads.
        const ids = version[1] === 0 && version[2] < 4 ? 'edit_a' : 'edit_a,write_a';
        await expect(first, 'mixed', literal, ids);
        await expect(icon(first), 'mixed', literal, ids, 'mixed', true);
        const source = first.getByRole('button', { name: `Jump to Source: ${literal}`, exact: true });
        for (const key of ['Enter', 'Space']) await expect(source, 'mixed', literal, ids, 'mixed', true, key);
        await first.click({ modifiers: ['Alt'] });
        const content = group('mixed').locator('[data-slot="accordion-content"]:visible').first();
        await content.waitFor();
        const before = await counts();
        for (const node of [content, group('mixed'), group('mixed').locator('[data-component="context-tool-group-list"]').first()]) {
          await node.evaluate(el => el.click());
        }
        assert(String(await counts()) === String(before), 'Expanded group content claimed a diff');
        await expect(trigger('opener'), 'opener', '', 'reused');
        await expect(trigger('steer'), 'opener', '', 'saved', 'steer');
        await expect(trigger('later'), 'later', '', 'reused');
        if (modern) {
          const turn = page.locator('[data-timeline-row="TurnDiff"][data-message-id="msg_user_steer"] ' +
            '[data-slot="apply-patch-trigger-content"]').filter({ hasText: 'Main.kt' });
          await expect(turn, 'opener', main, '');
        }

        const url = `${origin}/api/session/${id}/message?limit=50`;
        const history = await (await page.request.get(url)).json();
        step = 'page across a steering prompt and the previous idle';
        const split = history.data.findIndex(m => m.id === 'msg_user_steer') + 1;
        const cursor = 'next +&/=?';
        assert(split > 0 && split < history.data.length, 'Missing steering boundary');
        await page.route(url, route => route.fulfill({ json: {
          ...history, data: history.data.slice(0, split), cursor: { next: cursor },
        } }), { times: 1 });
        await page.route(url + '&cursor=next+%2B%26%2F%3D%3F', route => route.fulfill({ json: {
          ...history, data: history.data.slice(split), cursor: { next: 'older' },
        } }), { times: 1 });
        const reads = (await counts())[2];
        await expect(trigger('steer'), 'opener', '', 'saved', 'steer');
        assert((await counts())[2] === reads + 2, 'Lookup stopped at a steering prompt or read beyond idle');
        step = 'reject conflicting or incomplete history';
        const stale = JSON.parse(JSON.stringify(history));
        stale.data.find(m => m.id === 'msg_reply_mixed').content[1].messageID = 'msg_reply_later';
        const duplicate = JSON.parse(JSON.stringify(history));
        const mixed = duplicate.data.find(m => m.id === 'msg_reply_mixed');
        mixed.content.push(mixed.content[1]);
        const reversed = JSON.parse(JSON.stringify(history));
        reversed.data.find(m => m.id === 'msg_reply_mixed').content.reverse();
        for (const json of [stale, duplicate, reversed, { ...history, cursor: {} },
          { ...history, data: [...history.data, history.data[0]] }]) {
          await page.route(url, route => route.fulfill({ json }), { times: 1 });
          const start = await counts();
          const [response] = await Promise.all([page.waitForResponse(url), trigger('mixed').click()]);
          await response.finished();
          await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
          const after = await counts();
          assert(after[0] === start[0] && after[1] === start[1] && after[2] === start[2] + 1 &&
            await trigger('mixed').getAttribute('aria-expanded') === 'true', 'Invalid history delivered a click');
        }
        step = 'invalidate a pending tool lookup';
        let held;
        await page.route(url, route => { held = route; }, { times: 1 });
        await Promise.all([page.waitForRequest(url), trigger('mixed').click()]);
        const start = await counts();
        await page.evaluate(snippets.invalidateNavigation);
        const [response] = await Promise.all([page.waitForResponse(url), held.continue()]);
        await response.finished();
        await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
        assert(String(await counts()) === String(start), 'Pending tool lookup survived a session move');
      }
      if (scripts) {
        for (const [key, owner] of [['script', 'execute_a'], ['stopped', 'execute_b']]) {
          step = `mount ${key}`;
          const part = full ? `${owner}:file:1:${literal}` : `${owner}:call:1`;
          await page.waitForFunction(part => [...document.querySelectorAll('[data-component="collapsed-tool-group"]')]
            .some(row => row.getAttribute('data-timeline-part-ids')?.includes(part)), part);
          await expect(trigger(key), key, '', owner);
          await expand(key, true);
          if (!full && version[1] === 4) {
            // 2.4.4 flattens the call but renders only a locked title, with no file row.
            const title = group(key).locator('[data-component="apply-patch-tool"] [data-slot="collapsible-trigger"][data-locked]');
            await title.waitFor();
            const before = await counts();
            await title.click();
            assert(!await patch(key).count() && String(before) === String(await counts()),
              'A locked Code Mode title claimed a file target');
            continue;
          }
          const row = patch(key).filter({ hasText: full ? 'file.md' : 'Main.kt' });
          await expect(row, key, full ? literal : main, owner);
          await expect(icon(row), key, full ? literal : main, owner, key, true);
        }
      }
    } catch (error) {
      throw new Error(`Solid timeline (next=${next}, full=${full}) ${step}: ${error.message}`, { cause: error });
    } finally { await context.close(); }
  }
}
