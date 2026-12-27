async (page, { origin, serverKey, workspace, authorization, snippets, stallOrigin }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  // Pin the SPA language so the remaining label-based assertions (1.18's "New session") do not
  // depend on the developer's OS locale; the served UI is otherwise localized.
  await page.addInitScript(() => {
    try { localStorage.setItem('opencode.global.dat:language', JSON.stringify({ locale: 'en' })); } catch (_) {}
  });
  await page.setExtraHTTPHeaders({ Authorization: authorization });
  const getJson = async path => {
    const response = await page.request.get(`${origin}${path}`, { headers: { Authorization: authorization } });
    return response.ok() && response.headers()['content-type']?.includes('application/json')
      ? response.json() : null;
  };
  const health = await getJson('/global/health');
  const identity = health?.healthy === true ? null : (await getJson('/api/info')) ??
    (await getJson('/api/status')) ?? (await getJson('/api/health'));
  const v2 = Number.isInteger(identity?.pid) && typeof identity?.version === 'string';
  const version = v2 ? identity.version.match(/(\d+)\.(\d+)\.(\d+)/) : null;
  const usesProjectIds = version && (Number(version[1]) > 2 || Number(version[2]) >= 2);
  const isAtLeast25 = version && (Number(version[1]) > 2 || Number(version[2]) >= 5);
  const usesSidePane = version && (Number(version[2]) > 2 ||
    (Number(version[2]) === 2 && Number(version[3]) >= 5));
  const importPath = version && Number(version[2]) === 0 && Number(version[3]) < 4
    ? '/api/session/import' : '/api/experimental/session/import';
  const legacyMarkdown = version && Number(version[2]) === 0 && Number(version[3]) < 12;
  const seed = usesProjectIds ? snippets.seedProjectIds : snippets.seed;
  const normalizeTempPath = value => value.replace(/^\/private(?=\/var\/)/, '');
  if (version && (Number(version[2]) > 0 || Number(version[3]) >= 17)) {
    const location = await getJson(`/api/location?location%5Bdirectory%5D=${encodeURIComponent(workspace + '/nested')}`);
    const checkDraft = async (context, entry, expected) => {
      const draft = await context.newPage();
      const script = usesProjectIds ? snippets.sharedSeed : snippets.sharedLegacySeed;
      await draft.addInitScript({ content: snippets.solidClipboard.draftActivity });
      await draft.addInitScript({ content: script.replaceAll('contractProjectID', location.project.id) });
      const posts = [];
      // Capture the real composer's choice without creating a session or running a model.
      await draft.route('**/*', route => {
        const request = route.request();
        const url = request.url();
        if (request.method() === 'POST' && url.startsWith(`${origin}/api/`)) posts.push(url.slice(origin.length));
        if (!url.startsWith(`${origin}/`) || (request.method() === 'POST' && url.startsWith(`${origin}/api/session`))) {
          return route.abort();
        }
        return route.continue({ headers: { ...request.headers(), Authorization: authorization } });
      });
      await draft.goto(origin);
      const editor = draft.locator('main [contenteditable=true]').last();
      const ready = async () => {
        await editor.waitFor();
        // Earlier 2.x mounts the editor before the model and checkout have loaded.
        await draft.waitForFunction(() => document.querySelector('[data-action="composer-model"]')?.textContent.trim()
          && document.querySelector('main')?.innerText.includes('fixture-branch'));
      };
      await ready();
      const first = draft.url();
      assert(first.includes('/new-session?draftId='), 'Empty shared panel did not open a project draft');
      if (entry === 'Home') {
        await draft.locator('button:has(use[href="#opencode-v2-icon-sessions-stack"], use[href="#opencode-v2-icon-grid-plus"])').first().click();
        await draft.waitForURL(url => url.pathname === '/');
      }
      if (entry === 'IDE') await draft.evaluate(snippets.commands.NewSession);
      if (entry === 'Home' || entry === 'native')
        await draft.locator('button:has(use[href="#opencode-v2-icon-plus"])').first().click();
      if (entry === 'other') {
        await draft.locator('[data-action="prompt-project"]').last().click();
        await draft.getByText('Other projects', { exact: true }).first().click();
        await draft.getByText('other-checkout', { exact: true }).last().click();
        await draft.waitForFunction(dir => JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))
          .some(t => t.draftID === new URLSearchParams(location.search).get('draftId') && t.directory === dir), expected);
      } else if (entry !== 'initial') {
        await draft.waitForURL(url => url.href !== first && url.pathname === '/new-session');
      }
      await draft.waitForFunction(() => JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))
        .some(t => t.draftID === new URLSearchParams(location.search).get('draftId')));
      if (entry !== 'other') await ready();
      await draft.waitForFunction(() => performance.now() - window.__ocwpDraftActivity.changed >= 350);
      await draft.evaluate(snippets.solidClipboard.draftProject.replaceAll('FIXTURE_URL', draft.url())
        .replaceAll('contractProjectID', location.project.id)
        .replace('const startedAt = 0;', 'const startedAt = Date.now();'));
      const owner = await draft.evaluate(() => window.__draftResult);
      assert(owner === (entry === 'other' ? 'foreign' : 'accepted'), `${entry}: shared draft owner: ${owner}`);
      assert((await editor.innerText()).includes('from IDE') === (entry !== 'other'),
        `${entry}: context reached the wrong project`);
      await editor.pressSequentially('Draft contract');
      const create = draft.waitForRequest(req => req.method() === 'POST' && req.url() === `${origin}/api/session`,
        { timeout: 8000 }).catch(() => null);
      await draft.locator('main [data-action="composer-submit"]').last().click({ timeout: 7000 });
      const request = await create;
      assert(request, `${entry}: no session request (${posts.join(', ')}): ${(await draft.locator('body').innerText()).slice(0, 250)}`);
      const body = request.postDataJSON();
      assert(normalizeTempPath(body.location.directory) === normalizeTempPath(expected),
        `${entry}: shared draft escaped to ${body.location.directory}, expected ${expected}`);
    };
    const entries = ['initial', 'IDE', 'native', 'Home'];
    const other = workspace.replace(/\/workspace$/, '/other-checkout');
    if (isAtLeast25) {
      await getJson(`/api/location?location%5Bdirectory%5D=${encodeURIComponent(other)}`);
      entries.push('other');
    }
    for (const entry of entries) {
      const context = await page.context().browser().newContext({ serviceWorkers: 'block', locale: 'en-US' });
      try {
        await checkDraft(context, entry, entry === 'other' ? other : location.directory);
      } finally { await context.close(); }
    }
  }
  const response = await page.request.post(v2 ? `${origin}/api/session` : `${origin}/session?directory=${encodeURIComponent(workspace)}`, {
    headers: { Authorization: authorization },
    data: v2 ? { title: 'Browser contract', location: { directory: workspace } } : { title: 'Browser contract' },
  });
  assert(response.ok(), `Session creation failed: ${response.status()}`);
  const json = await response.json();
  let session = v2 ? json.data : json;
  if (v2) {
    // Import a projected transcript: real tool DOM, without executing a tool/provider turn.
    const now = Date.now();
    const imported = await page.request.post(origin + importPath, {
      headers: { Authorization: authorization },
      data: {
        location: { directory: workspace },
        info: { ...session, id: session.id + 'fixture', title: 'Browser contract transcript' },
        messages: [
          { id: 'msg_contract_user', type: 'user', text: 'Fixture edit', time: { created: now } },
          {
            id: 'msg_contract_assistant', type: 'assistant', agent: 'build',
            model: { providerID: 'test', id: 'test' }, finish: 'stop', time: { created: now + 1, completed: now + 2 },
            content: [{
              type: 'tool', id: 'call-contract-edit', name: 'edit', time: { created: now + 1, completed: now + 2 },
              state: {
                status: 'completed', input: { path: 'src/Main.kt' }, content: [{ type: 'text', text: 'Updated.' }],
                metadata: { files: [{ file: 'src/Main.kt', additions: 1, deletions: 1, status: 'modified',
                  patch: '--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1 +1 @@\n-fun main() = Unit\n+fun main() = println("fixture")\n' }] },
              },
            }, { type: 'text', text: 'Fixture complete. See `src/Main.kt`:L1, `Dockerfile` and `example/Tool.java`:99–109.' +
              '\n\n[Web reference](https://example.invalid/reference)' +
              (legacyMarkdown ? '\n\n[Relative file](src/Main.kt) and [Absolute file](/src/Main.kt)' : '') }],
          },
          { id: 'msg_contract_idle', type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
        ],
      },
    });
    assert(imported.ok(), `Transcript import failed: ${await imported.text()}`);
    session = (await imported.json()).data;
  }
  await page.addInitScript(seed);
  await page.setViewportSize({ width: 1500, height: 1000 });
  if (isAtLeast25) {
    // Keep this window's navigation history and draft independent of the other scenarios.
    const context = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    try {
      const tab = await context.newPage();
      await tab.addInitScript(seed);
      // Both replies must fill the viewport: reaching the end clears the URL hash, so a short
      // final answer would make selecting its prompt indistinguishable from resuming follow.
      const id = session.id + 'keys';
      const now = Date.now();
      const imported = await tab.request.post(origin + importPath, {
        data: { info: { ...session, id, title: 'Keyboard navigation' }, messages: [1, 2].flatMap(n => [
          { id: `msg_keys_u${n}`, type: 'user', text: `Question ${n}`, time: { created: now + n * 4 } },
          { id: `msg_keys_a${n}`, type: 'assistant', agent: 'build', model: { providerID: 'test', id: 'test' },
            finish: 'stop', time: { created: now + n * 4 + 1, completed: now + n * 4 + 2 },
            content: [{ type: 'text', text: `Answer ${n}.\n\n`.repeat(35) }] },
          { id: `msg_keys_i${n}`, type: 'idle', outcome: 'succeeded', time: { created: now + n * 4 + 3 } },
        ]) },
      });
      assert(imported.ok(), `Keyboard transcript import failed: ${await imported.text()}`);
      const url = `${origin}/server/${serverKey}/session/${id}`;
      await tab.goto(url);
      const editor = tab.locator('main [contenteditable=true]').first();
      await editor.waitFor();
      await tab.locator('[data-component="text-part"]').first().waitFor();
      const dispatch = async name => {
        await tab.evaluate(() => {
          window.__keyHandled = false;
          window.addEventListener('keydown', e => queueMicrotask(() => { window.__keyHandled = e.defaultPrevented; }),
            { once: true, capture: true });
        });
        await tab.evaluate(snippets.commands[name]);
        assert(await tab.evaluate(() => window.__keyHandled), `OpenCode did not handle ${name}`);
      };
      const navigationTimeout = 15000;
      const waitForURL = async (destination, command) => {
        try {
          await tab.waitForURL(destination, { timeout: navigationTimeout });
        } catch (error) {
          throw new Error(`${command}: navigation to ${String(destination)} timed out at ${tab.url()}: ${error.message}`,
            { cause: error });
        }
      };
      const picker = async (name, placeholder) => {
        await dispatch(name);
        const field = tab.getByPlaceholder(placeholder).first();
        await field.waitFor({ timeout: navigationTimeout });
        await field.press('Escape');
        await field.waitFor({ state: 'hidden', timeout: navigationTimeout });
      };
      await editor.evaluate(el => el.blur());
      await dispatch('FocusInput');
      await tab.waitForFunction(() => document.activeElement?.isContentEditable);
      await picker('CommandPalette', /files, commands, and sessions/i);
      await picker('ChooseMcp', /search mcps/i);
      await picker('FindInSession', /find/i);
      await dispatch('ToggleShell');
      const exitShell = tab.locator('[data-action="composer-exit-shell"]').first();
      await exitShell.waitFor();
      await dispatch('ToggleShell');
      await exitShell.waitFor({ state: 'hidden' });
      // The second answer fills the viewport, so Previous targets the first prompt.
      // Advancing past the last prompt returns the timeline to follow mode.
      for (const [command, anchor] of [
        ['PreviousMessage', '#message-msg_keys_u1'],
        ['NextMessage', '#message-msg_keys_u2'], ['NextMessage', ''],
      ]) {
        await dispatch(command);
        await waitForURL(url + anchor, `${command} ${anchor}`);
        if (anchor) await tab.waitForFunction(hash => {
          const top = document.getElementById(hash.slice(1))?.getBoundingClientRect().top;
          return top >= 0 && top < innerHeight / 3;
        }, anchor, { timeout: navigationTimeout });
      }
      await picker('SelectProject', /search projects/i);
      await tab.waitForURL(u => u.pathname === '/new-session');
      const draft = tab.url();
      await tab.waitForFunction(() => document.querySelector('main')?.innerText.includes('fixture-branch'));
      await dispatch('CycleLocation');
      await picker('ChooseBranch', /search branches/i);
      await picker('SelectWorktree', /search worktrees/i);
      for (const [command, destination] of [
        ['PreviousSession', url], ['NextSession', draft], ['GoBack', url], ['GoForward', draft], ['CloseSession', url],
      ]) {
        await dispatch(command);
        await waitForURL(destination, command);
        await editor.waitFor();
      }
      const archived = tab.waitForResponse(r => r.url().includes(`/api/session/${id}`) &&
        r.request().method() === 'PATCH' && r.request().postDataJSON().archived === true, { timeout: navigationTimeout });
      await dispatch('ToggleArchive');
      assert((await archived).ok(), 'Archive did not update the selected session');
    } finally { await context.close(); }
  }
  if (v2) {
    // Click individual words in native Markdown, including punctuation outside code spans.
    // Each case gives the clicked substring and the exact callback (null = leave alone).
    const conversations = [
      ['Where did compilation fail?', 'See `src/App.kt`:12:7 and `src/View.tsx`#L24:3.',
        [['App.kt', 'src/App.kt:12:7'], ['12:7', 'src/App.kt:12:7'], ['View.tsx', 'src/View.tsx#L24:3']]],
      ['Which frames matter?', '```\nat run (/work/src/app.js:17:9)\nat demo.Test.run(Test.java:42)\n```',
        [['app.js', '/work/src/app.js:17:9'], ['Test.java', 'Test.java:42']]],
      ['What did the compiler print?', '```\nC:\\work\\src\\App.cs(15, 8): error\nsrc/lib.rs:32:11: warning\n```',
        [['App.cs', 'C:\\work\\src\\App.cs(15, 8)'], ['8)', 'C:\\work\\src\\App.cs(15, 8)'], ['lib.rs', 'src/lib.rs:32:11']]],
      ['Which module?', 'Check (pkg/core/util.py:8), then src/config.test.ts:19.',
        [['util.py', 'pkg/core/util.py:8'], ['config.test', 'src/config.test.ts:19']]],
      ['What changed?', 'Review src/main.go (L27) before merging.',
        [['main.go', 'src/main.go(L27)'], ['L27', 'src/main.go(L27)']]],
      ['Is it safe?', 'See src/check.kt:13 before proceeding.',
        [['before', null], ['check.kt', 'src/check.kt:13']]],
      ['What is the upstream example?', '```\n(https://example.org/src/example.js:18)\n```',
        [['example.js', null]]],
      ['Where is the traceback?', '```\nFile "lib/my module.py", line 14, in start\n```',
        [['module.py', 'lib/my module.py:14']]],
      ['Which tests?', 'Compare **`spec/a.test.ts`**:L5–L8 with `spec/b.test.ts:9:4`.',
        [['a.test', 'spec/a.test.ts:L5–L8'], ['L5–L8', 'spec/a.test.ts:L5–L8'], ['b.test', 'spec/b.test.ts:9:4']]],
      ['What failed in CI?', '```\n`tools/check.py`:7:2\nREADME.md\n```',
        [['check.py', 'tools/check.py:7:2'], ['7:2', 'tools/check.py:7:2'], ['README.md', null]]],
      ['Where is the parser?', 'See `/src/My Parser.kt#L8:3` or [src/parser.kt:12].',
        [['My Parser', '/src/My Parser.kt#L8:3'], ['parser.kt', 'src/parser.kt:12']]],
      ['Any references?', 'Inspect /app.ts:16 and src/ui/index.vue#L4-L6.',
        [['app.ts', '/app.ts:16'], ['index.vue', 'src/ui/index.vue#L4-L6']]],
      ['Can you link the changes?', 'See [first fix](src/Main.kt#L12-L15) and [second fix](docs/My%20Guide.md#L7:4).',
        [['first fix', 'src/Main.kt#L12-L15'], ['second fix', 'docs/My%20Guide.md#L7:4']], 'file'],
      ['Which line?', 'Check [source](/src/App.kt:25:6) and [handler](/src/View.cs(18,3)).',
        [['source', '/src/App.kt:25:6'], ['handler', '/src/View.cs(18,3)']], 'file'],
      ['Where to set a breakpoint?', 'In [the entry point](src/Main.kt):42:3.',
        [['entry point', 'src/Main.kt:42:3']], 'file'],
      ['Which call site?', 'Compare [call](src/foo.ts:9:2) with [call](src/foo.ts:9:8).',
        [['call', 'src/foo.ts#L9']], 'file'],
      ['What if message lookup fails?', 'Try [fallback](src/bar.ts:18:6).',
        [['fallback', 'src/bar.ts#L18']], 'file'],
      ['Which folder?', '[Explicit directory](/src/) and [implicit directory](src) and [file](/src/Makefile).',
        [['Explicit directory', '/src/'], ['implicit directory', 'src'], ['file', '/src/Makefile']], 'file'],
      ['How are the paths spelled?', '[percent](src/100%2520%20%23%3F.md) [colon](line.md%3A42) [spaces](%20note.md%20)',
        [['percent', 'src/100%2520%20%23%3F.md'], ['colon', 'line.md%3A42'], ['spaces', '%20note.md%20']], 'file'],
      ['Which part?', ['See [source](src/Main.kt:20:3).', 'Check [source](src/Main.kt:20:5).'],
        [['source', 'src/Main.kt:20:3', 0], ['source', 'src/Main.kt:20:5', 1]], 'file'],
      ['Where are the build files?', 'Open `src/Makefile` and `src/nested/`.',
        [['Makefile', 'src/Makefile'], ['nested', 'src/nested/']]],
    ];
    const failures = [];
    for (const [i, [question, answer, clicks, channel = 'code']] of conversations.entries()) {
      if (channel === 'file' && !isAtLeast25) continue; // Pin CLI 2.5's local-link normalization.
      const now = Date.now();
      const id = session.id + 'nav' + i;
      const result = await page.request.post(origin + importPath, {
        headers: { Authorization: authorization },
        data: { info: { ...session, id, title: question }, messages: [
          { id: `msg_nav_user${i}`, type: 'user', text: question, time: { created: now } },
          { id: `msg_nav_reply${i}`, type: 'assistant', agent: 'build', model: { providerID: 'test', id: 'test' },
            finish: 'stop', time: { created: now + 1, completed: now + 2 },
            content: [answer].flat().map(text => ({ type: 'text', text })) },
          { id: `msg_nav_idle${i}`, type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
        ] },
      });
      assert(result.ok(), `Navigation import failed: ${await result.text()}`);
      await page.goto(`${origin}/server/${serverKey}/session/${id}`, { waitUntil: 'domcontentloaded' });
      const parts = page.locator('[data-component="text-part"] [data-component="markdown"]');
      const markdown = parts.first();
      await markdown.waitFor();
      await page.evaluate(snippets.files);
      await page.evaluate(snippets.code);
      if (answer.includes('[fallback]')) await page.evaluate(() => {
        const fetch = window.fetch;
        window.fetch = (url, ...args) => String(url).includes('/message/')
          ? Promise.reject(new Error('offline')) : fetch(url, ...args);
      });
      for (const [word, expected, index = 0] of clicks) {
        const point = await parts.nth(index).evaluate((root, word) => {
          window.__codeCalls = [];
          window.__fileCalls = [];
          const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
          while (walker.nextNode()) {
            const node = walker.currentNode;
            const start = node.data.indexOf(word);
            if (start < 0) continue;
            const range = document.createRange();
            range.setStart(node, start);
            range.setEnd(node, start + word.length);
            const box = range.getBoundingClientRect();
            return [box.x + box.width / 2, box.y + box.height / 2];
          }
          throw new Error(`Missing ${word} in ${root.innerHTML}`);
        }, word);
        await page.mouse.click(...point);
        if (channel === 'file') await page.waitForFunction(() => window.__fileCalls.length, null, { timeout: 2000 }).catch(() => {});
        const actual = await page.evaluate(() => [
          ...window.__codeCalls.map(ref => `code:${ref}`),
          ...window.__fileCalls.map(call => `${call.markdown ? 'file' : 'missing-markdown'}:${call.href}`),
        ]);
        if (JSON.stringify(actual) !== JSON.stringify(expected ? [`${channel}:${expected}`] : []))
          failures.push({ question, word, expected, actual });
      }
      if (answer.includes('[first fix]')) {
        // Hold the real source response across a newer click, then let its continuation run.
        await page.evaluate(() => {
          window.__fileCalls = [];
          const fetch = window.fetch;
          window.fetch = async (...args) => {
            const response = await fetch(...args);
            if (!String(args[0]).includes('/message/')) return response;
            window.fetch = fetch;
            await new Promise(resolve => { window.__finishSource = resolve; });
            return response;
          };
        });
        await markdown.getByText('first fix').click();
        await page.waitForFunction(() => !!window.__finishSource);
        await markdown.getByText('second fix').click();
        await page.waitForFunction(() => window.__fileCalls.length);
        await page.evaluate(() => window.__finishSource());
        await page.waitForTimeout(150);
        assert(await page.evaluate(() => window.__fileCalls.length === 1 &&
          window.__fileCalls[0].href === 'docs/My%20Guide.md#L7:4'),
        'An older Markdown source response displaced the newer click');
        // A malformed envelope must not supply a column stripped by the Solid renderer.
        await page.evaluate(() => {
          window.__fileCalls = [];
          const fetch = window.fetch;
          window.fetch = (url, init) => {
            if (!String(url).includes('/message/')) return fetch(url, init);
            window.__sourceRedirect = init.redirect;
            return Promise.resolve(Response.json({
              data: null, id: url.split('/').pop(), type: 'assistant',
              content: [{ type: 'text', text: '[second fix](docs/My%20Guide.md#L7:999)' }],
            }));
          };
        });
        await markdown.getByText('second fix').click();
        await page.waitForFunction(() => window.__fileCalls.length);
        assert(await page.evaluate(() => window.__sourceRedirect === 'error' &&
          window.__fileCalls.length === 1 && window.__fileCalls[0].href === 'docs/My Guide.md'),
        'Solid used a malformed or redirectable source instead of its rendered link');
      }
      if (answer.includes('`src/Makefile`')) {
        // Releasing Alt before pointerup lets the app preview the file. Keep that tab
        // independent of the Review and Files tests in the main transcript below.
        const code = markdown.locator('code').filter({ hasText: /^src\/Makefile$/ });
        await code.hover();
        await page.evaluate(() => { window.__codeCalls = []; window.__fileCalls = []; });
        await page.keyboard.down('Alt');
        await page.mouse.down();
        await page.keyboard.up('Alt');
        await page.mouse.up();
        assert(await page.evaluate(() => !window.__codeCalls.length && !window.__fileCalls.length),
          'Solid inline click lost its modifier before release');
      }
    }
    assert(!failures.length, `Navigation failures: ${JSON.stringify(failures)}`);
  }
  await page.goto(`${origin}/server/${serverKey}/session/${session.id}`, { waitUntil: 'domcontentloaded' });
  await page.locator('main [contenteditable=true]').waitFor();
  const composer = page.locator('main [contenteditable=true]').first();
  if (v2) {
    const row = page.locator('[data-timeline-row="AssistantPart"]').first();
    const dock = page.locator('[data-component="session-composer-dock"] > div').first();
    const text = page.locator('[data-component="text-part"] [data-component="markdown"]').first();
    const composerBox = dock.locator('[data-component="composer"]').first();
    const widths = async () => Promise.all([row, dock].map(locator => locator.evaluate(el => ({
      width: el.getBoundingClientRect().width, available: el.parentElement.clientWidth,
    }))));
    await page.setViewportSize({ width: 2000, height: 1000 });
    await row.waitFor();
    if (Number(version[2]) > 0 || Number(version[3]) >= 28) {
      const toggle = snippets.sharedAutoAcceptDispatch.replaceAll('FIXTURE_URL', page.url());
      const projectKey = `local\0${session.projectID}`;
      // A previous Rune version may have left its own settings on the same origin.
      await page.evaluate(key => localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
        permissions: { autoApprove: false, autoApproveProjects: { [key]: true } },
      })), projectKey);
      await page.evaluate(`window.__states = []; ${snippets.autoAcceptState.replaceAll('FIXTURE_PROJECT_ID', session.projectID)}`);
      assert(await page.evaluate(() => window.__states.at(-1)) === '0',
        'Solid Auto-Accept read the Rune settings generation');
      await page.evaluate(snippets.sharedAutoAcceptDispatch); // stale URL: must not dispatch
      await page.evaluate(toggle);
      await page.waitForFunction(key => {
        const permissions = JSON.parse(localStorage.getItem('settings.v3'))?.permissions;
        return permissions?.autoApproveProjects?.[key] === true && !permissions.autoApprove && window.__states.at(-1) === '1';
      }, projectKey, { timeout: 5000 });
      await page.evaluate(toggle);
      await page.waitForFunction(key => {
        const permissions = JSON.parse(localStorage.getItem('settings.v3'))?.permissions;
        return !permissions?.autoApproveProjects?.[key] && window.__states.at(-1) === '0';
      }, projectKey, { timeout: 5000 });
      await page.evaluate(() => localStorage.removeItem('opencode.global.dat:settings.v3'));
    }
    const native = await widths();
    const nativeText = (await text.boundingBox()).width;
    const nativeComposer = (await composerBox.boundingBox()).width;
    await page.evaluate(snippets.fullWidth);
    const expanded = await widths();
    for (const [i, box] of expanded.entries()) {
      assert(box.width > native[i].width + 50 && Math.abs(box.width - box.available) <= 2,
        `Full-width ${i === 0 ? 'timeline' : 'composer'}: ${JSON.stringify({ native: native[i], box })}`);
    }
    assert((await text.boundingBox()).width > nativeText + 50, 'Rendered response text stayed capped');
    assert((await composerBox.boundingBox()).width > nativeComposer + 50, 'Visible composer stayed capped');
    assert(await page.evaluate(() => matchMedia('(min-width: 768px)').matches &&
      matchMedia('(min-width: 768px)') instanceof MediaQueryList), 'Wide CLI 2 page lost native breakpoints');
    await page.setViewportSize({ width: 650, height: 900 });
    assert(await page.evaluate(() => matchMedia('(max-width: 767px)').matches), 'Narrow breakpoint lost after resize');
    for (const box of await widths())
      assert(box.width <= box.available + 2 && box.width <= 650, 'Full-width content overflowed the narrow panel');
    await page.setViewportSize({ width: 2000, height: 1000 });
    await page.reload();
    await row.waitFor();
    const restored = await widths();
    assert(restored.every((box, i) => Math.abs(box.width - native[i].width) <= 2), 'Reload did not restore native widths');
    assert(await page.evaluate(() => !window.__opencodeIntellijFullWidthInstalled), 'Disabled stylesheet survived reload');
    await page.setViewportSize({ width: 1500, height: 1000 });
  } else {
    const legacy = await page.context().newPage();
    try {
      await legacy.setExtraHTTPHeaders({ Authorization: authorization });
      await legacy.setViewportSize({ width: 1500, height: 1000 });
      await legacy.addInitScript(snippets.compact);
      await legacy.goto(origin);
      await legacy.locator('[data-component="home-session-search"]').waitFor();
      assert(await legacy.evaluate(() => !matchMedia('(min-width: 768px)').matches &&
        matchMedia('(max-width: 767px)').matches && !window.__opencodeIntellijFullWidthInstalled),
        'OpenCode 1 lost forced compact layout');
    } finally { await legacy.close(); }
  }
  await composer.evaluate(async input => {
    input.focus();
    document.execCommand('insertText', false, 'before OLD after');
    // Let the composer synchronize its initial cursor before making the user's selection.
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    if (input.textContent !== 'before OLD after' || document.activeElement !== input)
      throw new Error(`Composer changed before selection: ${JSON.stringify(input.textContent)}`);
    const range = document.createRange(); range.setStart(input.firstChild, 7); range.setEnd(input.firstChild, 10);
    getSelection().removeAllRanges(); getSelection().addRange(range);
    if (getSelection().toString() !== 'OLD') throw new Error('Composer selection not established');
  });
  const clipboard = snippets.solidClipboard;
  await page.evaluate(clipboard.capturePaste);
  await page.evaluate(clipboard.paste);
  assert(await page.evaluate(() => window.__pasteResult) === 'accepted', 'Clipboard paste was not acknowledged');
  const pasted = (await composer.textContent()).replace(/\u200b/g, '');
  assert(pasted === 'before NEW after', `Clipboard paste lost its selection: ${JSON.stringify(pasted)}`);
  await page.evaluate(clipboard.capturePaste);
  await composer.evaluate(input => input.blur());
  await page.evaluate(clipboard.nativePaste);
  assert(await page.evaluate(() => window.__pasteResult) === 'stale', 'Unavailable clipboard replayed into a changed destination');
  await page.evaluate(clipboard.capturePaste);
  await page.evaluate(clipboard.mixedPaste);
  assert(await page.evaluate(() => window.__pasteResult) === 'rejected',
    'Project file paste outside the composer requested native clipboard access');
  await composer.focus();
  await page.evaluate(clipboard.capturePaste);
  await page.evaluate(clipboard.nativePaste);
  assert(await page.evaluate(() => window.__pasteResult) === 'native', 'Unavailable clipboard did not request native fallback');
  await page.evaluate(() => {
    window.__pasteResult = null;
    window.addEventListener('drop', event => event.stopImmediatePropagation(), { capture: true, once: true });
  });
  await page.evaluate(clipboard.capturePaste);
  await page.evaluate(clipboard.mixedPaste);
  assert(await page.evaluate(() => window.__pasteResult) === 'rejected',
    'Solid rejected the first project reference but requested native clipboard access');
  await page.evaluate(clipboard.chat);
  assert(await page.evaluate(() => window.__dropResult) === true &&
    (await composer.textContent()).includes('from IDE'), 'IDE text did not reach the Solid composer');
  if (v2) {
    if (version && (Number(version[1]) > 2 || Number(version[2]) >= 3)) {
      // Exercise the actual promo queue on the real page. Accelerate only its two-minute startup
      // delay; no synthetic cards or translated-text selectors. Both known products must display
      // in the opt-out control, disappear when enabled, and return after toggle-off + reload.
      for (const tip of ['browse', 'hex']) {
        const context = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization },
        });
        try {
          const promo = await context.newPage();
          await promo.addInitScript(seed);
          await promo.addInitScript(({ tip, script }) => {
            const key = 'opencode.global.dat:tips.queue';
            window.__nativeTipRead = Storage.prototype.getItem;
            if (!localStorage.getItem(key)) {
              const now = Date.now();
              localStorage.setItem(key, JSON.stringify({
                current: tip, shownAt: now, dismissed: [], dismissedAt: 0, firstSeen: now,
              }));
            }
            const previous = window.setTimeout;
            window.setTimeout = function(fn, ms) {
              return previous.apply(this, [fn, ms === 120000 ? 0 : ms, ...Array.prototype.slice.call(arguments, 2)]);
            };
            if (sessionStorage.getItem('hide-tips-test') === 'on') {
              // The native page can normalize history (e.g. firstSeen) while it shuts down.
              // Compare against what was on disk immediately before installing the patch.
              window.__tipHistoryBeforePatch = localStorage.getItem(key);
              (0, eval)(script);
            }
          }, { tip, script: snippets.promotions });
          await promo.goto(origin);
          const card = promo.locator('[data-sonner-toast]').filter({
            has: promo.locator('[data-slot="toast-v2-actions"]'),
          });
          await card.waitFor({ state: 'visible', timeout: 30000 });
          const title = await card.locator('[data-title]').textContent();
          await promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'on'));
          await promo.reload();
          await promo.locator('[data-component="home-session-search"]').waitFor();
          await promo.waitForFunction(() => window.__opencodeIntellijHidePromotionalTipsInstalled === true);
          const checks = await promo.evaluate(() => {
            const key = 'opencode.global.dat:tips.queue';
            const view = JSON.parse(localStorage.getItem(key));
            localStorage.setItem(key, '{"current":"browse"}');
            localStorage.removeItem(key);
            localStorage.setItem('promo-control', 'kept');
            sessionStorage.setItem(key, 'session-only');
            const result = {
              view,
              beforePatch: window.__tipHistoryBeforePatch,
              original: window.__nativeTipRead.call(localStorage, key),
              other: localStorage.getItem('promo-control'),
              session: sessionStorage.getItem(key),
            };
            localStorage.removeItem('promo-control');
            result.removed = localStorage.getItem('promo-control') === null;
            return result;
          });
          assert(checks.view.current === '' && checks.view.shownAt === Number.MAX_SAFE_INTEGER,
            'Promotional queue was not snoozed');
          assert(checks.beforePatch && checks.original === checks.beforePatch,
            'Promotion suppression overwrote saved history');
          assert(checks.other === 'kept' && checks.removed && checks.session === 'session-only',
            'Promotion suppression intercepted unrelated storage');
          // Queue startup has fired; allow its live location/MCP bootstrap and rendering to settle.
          await promo.waitForTimeout(1500);
          assert(await card.count() === 0, `${tip} promotional card remained visible`);
          await promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'off'));
          await promo.reload();
          await card.waitFor({ state: 'visible', timeout: 30000 });
          assert(await card.locator('[data-title]').textContent() === title, 'Toggle-off lost the original promotion');
          assert(await promo.evaluate(() => !window.__opencodeIntellijHidePromotionalTipsInstalled),
            'Toggle-off left the storage patch installed');
          console.log(`PASS promotional tips: ${tip}, persisted history preserved, clean toggle-off`);
        } finally {
          await context.close();
        }
      }
    }
    const home = await page.context().newPage();
    await home.setExtraHTTPHeaders({ Authorization: authorization });
    await home.addInitScript(`
      const originalTimeout = window.setTimeout;
      ${snippets.pathHover}
      window.__pathHoverKeptNativeTimer = window.setTimeout === originalTimeout;
    `);
    await home.goto(origin);
    const gridSelector = 'div:has(> section [data-component="home-session-search"])';
    await home.setViewportSize({ width: 1600, height: 1000 });
    const homeGrid = home.locator(gridSelector);
    const list = homeGrid.locator(':scope > section');
    await list.waitFor();
    const listWidth = (await list.boundingBox()).width;
    const sidebar = homeGrid.locator(':scope > aside');
    const sidebarWidth = await sidebar.count() ? (await sidebar.boundingBox()).width : null;
    await home.evaluate(snippets.fullWidth);
    assert((await list.boundingBox()).width > listWidth + 50, 'Home session list stayed capped');
    const fullSidebarWidth = await sidebar.count() ? (await sidebar.boundingBox()).width : null;
    assert(fullSidebarWidth === sidebarWidth, 'Full-width Home changed its native project sidebar');
    assert(await home.evaluate(() => window.__pathHoverKeptNativeTimer), 'CLI 2 hover changed the global timer');
    // Some Home generations keep the session id on an ancestor, others render only its title.
    // The fixture title is unique and owned by this test, independent of translated UI labels.
    const sessionRow = home.locator('[data-component="home-session-row"]').filter({ hasText: session.title });
    // Scrolling cancels previews. Finish any scroll past the imported navigation sessions first.
    await sessionRow.scrollIntoViewIfNeeded();
    await sessionRow.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    await sessionRow.hover();
    const preview = home.locator('[data-opencode-intellij-path-preview]');
    await preview.waitFor({ timeout: 6000 }).catch(error => {
      throw new Error(`Home list preview missing after hover: ${error.message}`);
    });
    const previewPath = await preview.locator('[data-slot="detail"]').textContent();
    assert(normalizeTempPath(previewPath) === normalizeTempPath(workspace), 'Home hover lost the session directory');
    assert(await preview.locator('[data-slot="title"]').textContent() === session.title, 'Home hover lost the session title');
    const search = home.locator('input[aria-controls="home-session-search-results"]');
    await search.fill('before OLD after');
    await search.evaluate(input => input.setSelectionRange(7, 10));
    await home.evaluate(clipboard.capturePaste);
    await home.evaluate(clipboard.paste);
    assert(await search.inputValue() === 'before NEW after', 'Plain input swallowed synthetic paste');
    await home.evaluate(() => document.execCommand('undo'));
    assert(await search.inputValue() === 'before OLD after', 'Plain input paste lost native undo');
    if (isAtLeast25) {
      await search.hover();
      await preview.waitFor({ state: 'hidden' });
      const searched = home.waitForResponse(response => {
        const [route, query] = response.url().split('?');
        return route === `${origin}/api/session` && query?.split('&').some(param =>
          decodeURIComponent(param.replace(/\+/g, ' ')) === `search=${session.title}`);
      });
      await search.fill(session.title);
      assert((await searched).ok(), 'Home session search failed on the server');
      await home.locator('[data-component="home-session-search-row"]').filter({ hasText: session.title }).hover();
      await preview.waitFor({ timeout: 6000 }).catch(error => {
        throw new Error(`Search result preview missing after hover: ${error.message}`);
      });
      const resultPath = await preview.locator('[data-slot="detail"]').textContent();
      assert(normalizeTempPath(resultPath) === normalizeTempPath(workspace), 'Home search hover lost its session directory');
    }
    await home.close();

    // OpenCode 2.x drops agent and model from the response line below 768px; the panel adds them back.
    const metaLabel = () => {
      const meta = document.querySelector('[data-slot="text-part-meta"]');
      return meta && { text: meta.textContent, label: meta.getAttribute('data-opencode-intellij-response-model') };
    };
    const observeMetadataRequests = () => {
      window.__messageRequests = 0;
      window.__singleReads = [];
      const original = window.fetch;
      window.fetch = function(input, init) {
        const url = typeof input === 'string' ? input : (input && input.url) || '';
        const reply = window.__reply;
        if (reply && reply.url === url) {
          const response = Response.json(reply.json);
          Object.defineProperties(response, {
            redirected: { value: !!reply.redirected },
            url: { value: new URL(reply.final || url, location.href).href },
          });
          if (reply.defer) return new Promise(resolve => { window.__resume = () => resolve(response); });
          return Promise.resolve(response);
        }
        const path = new URL(url, location.href).pathname;
        if (/\/api\/session\/[^/]+\/message\/[^/?]+/.test(path)) {
          window.__messageRequests += 1;
          window.__singleReads.push({ path, redirect: init?.redirect, bounded: init?.signal instanceof AbortSignal });
        }
        return original.apply(this, arguments);
      };
      window.__supply = async reply => {
        window.__reply = reply;
        let pending;
        try { pending = fetch(reply.url, { method: reply.method || 'GET' }); }
        finally { window.__reply = null; }
        await pending;
        await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      };
    };
    for (const early of [true, false]) {
      const narrowContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, viewport: { width: 700, height: 900 },
      });
      const narrow = await narrowContext.newPage();
      await narrow.addInitScript(seed);
      await narrow.addInitScript({ content: `(${observeMetadataRequests})();\n${snippets.pathHover}\n${early ? snippets.responseModel : ''}` });
      await narrow.goto(`${origin}/server/${serverKey}/session/${session.id}`);
      await narrow.locator('[data-slot="text-part-meta"]').waitFor({ state: 'attached' });
      // OpenCode before #54775 (e.g. 2.0.x) still names the model below 768px.
      const native = (await narrow.evaluate(metaLabel)).text.split(' \u00B7 ').includes('test');
      // Late install misses the page's history response, like a turn that finishes after load.
      if (!early) await narrow.evaluate(snippets.responseModel);
      if (native) {
        await narrow.evaluate(() => new Promise(resolve => setTimeout(resolve, 500)));
        assert(!(await narrow.evaluate(metaLabel)).label, 'Response model repeated a model OpenCode already shows');
      } else {
        await narrow.waitForFunction(() => document.querySelector('[data-slot="text-part-meta"]')
          ?.getAttribute('data-opencode-intellij-response-model') === 'Build \u00B7 test \u00B7 ')
          .catch(async () => { throw new Error('Response model label missing: ' + JSON.stringify(await narrow.evaluate(metaLabel))); });
        assert(await narrow.evaluate(() => window.__messageRequests) === (early ? 0 : 1),
          early ? 'Response model ignored the page history response' : 'Late response model did not fetch its message once');
        if (!early) assert(await narrow.evaluate(() => window.__singleReads.every(read =>
          read.redirect === 'error' && read.bounded)), 'Late model lookup could redirect or stall');
      }
      if (early) {
        const trigger = narrow.locator('[data-slot="mobile-tabs-trigger"]:visible').first();
        const detail = narrow.locator('[data-opencode-intellij-path-preview] [data-slot="detail"]');
        await trigger.hover();
        await detail.waitFor();
        assert(normalizeTempPath(await detail.textContent()) === normalizeTempPath(workspace), 'Missing active tab Location');
        const sessionPath = '/api/session/' + session.id;
        const messagePath = sessionPath + '/message/msg_contract_assistant';
        const model = { type: 'assistant', id: 'msg_contract_assistant', agent: 'build',
          model: { providerID: 'test', id: 'unrelated' }, time: { completed: 1 } };
        const other = { id: session.id, location: { directory: '/other-checkout' } };
        const before = (await narrow.evaluate(metaLabel)).label;
        const supply = reply => narrow.evaluate(reply => window.__supply(reply), reply);
        const hold = reply => narrow.evaluate(reply => {
          window.__deferred = window.__supply({ ...reply, defer: true });
        }, reply);
        const release = () => narrow.evaluate(() => {
          window.__resume();
          return window.__deferred;
        });
        for (const flags of [{ redirected: true }, { method: 'POST' }, { final: '/another-route' }, { foreign: true }]) {
          const host = flags.foreign ? 'https://other.invalid' : '';
          await supply({ ...flags, url: host + sessionPath, json: { data: other } });
          await supply({ ...flags, url: host + messagePath, json: { data: model } });
        }
        for (const [url, json] of [
          ['/api/session/ses_unrelated/message/' + model.id, { data: model }],
          ['/api/session/ses_unrelated/message', { data: [model] }],
          [sessionPath + '/message/msg_other', { data: model }],
          [sessionPath + '/message', { data: model }],
          [messagePath, { data: [model] }],
          [messagePath, { ...model, data: null }],
          [messagePath, { data: { ...model, sessionID: 'ses_unrelated' } }],
          ['/api/session/ses_unrelated', { data: other }],
          [sessionPath, { data: [other] }],
          [sessionPath, { data: { id: session.id, location: null, directory: '/other-checkout' } }],
          [sessionPath, { id: session.id, directory: '/other-checkout', data: null }],
        ]) await supply({ url, json });
        assert((await narrow.evaluate(metaLabel)).label === before, 'Unrelated response replaced the visible model');
        assert(normalizeTempPath(await detail.textContent()) === normalizeTempPath(workspace),
          'Unrelated response replaced the active preview path');
        // A pending session list can straddle a move and arrive after a fresh session read.
        await hold({ url: '/api/session', json: { data: [other] } });
        await supply({ url: sessionPath, json: { data: { id: session.id, location: { directory: workspace } } } });
        await release();
        assert(normalizeTempPath(await detail.textContent()) === normalizeTempPath(workspace),
          'An older list overwrote the latest tab Location');
        await trigger.click();
        const drawer = narrow.locator('[data-slot="mobile-drawer-content"] [data-slot="titlebar-tab-item"]')
          .filter({ has: narrow.locator(`[data-slot="tab-link"][href$="/session/${session.id}"]`) });
        await drawer.hover();
        await detail.waitFor();
        assert(normalizeTempPath(await detail.textContent()) === normalizeTempPath(workspace), 'Drawer tab Location missing');
        await narrow.keyboard.press('Escape');
        if (!native) {
          const catalog = [{ providerID: 'test', id: 'test', name: 'Catalog model' }];
          const modelsUrl = dir => '/api/model?location%5Bdirectory%5D=' + encodeURIComponent(dir);
          await supply({ url: modelsUrl('/other'), json: { location: { directory: '/other' }, data: catalog } });
          await supply({ url: modelsUrl(workspace), json: { location: { directory: '/other' }, data: catalog } });
          assert((await narrow.evaluate(metaLabel)).label === before, 'Another checkout supplied a model name');
          await hold({ url: modelsUrl(workspace), json: { location: { directory: workspace }, data: [] } });
          await supply({ url: modelsUrl(workspace), json: { location: { directory: workspace }, data: catalog } });
          await release();
          assert((await narrow.evaluate(metaLabel)).label === 'Build · Catalog model · ', 'Session catalog ignored');
          await hold({ url: messagePath, json: { data: model } });
          await supply({ url: sessionPath + '/message', json: { data: [{ ...model, model: catalog[0] }] } });
          await release();
          assert((await narrow.evaluate(metaLabel)).label === 'Build · Catalog model · ', 'Obsolete message overwrote history');
          await hold({ url: sessionPath, json: { data: other } });
          await supply({ url: sessionPath, json: { data: { id: session.id, location: { directory: workspace } } } });
          await release();
          assert((await narrow.evaluate(metaLabel)).label === 'Build · Catalog model · ', 'Obsolete Location changed catalog');
          await narrow.evaluate(() => history.replaceState(history.state, '', '?tab=review'));
          assert((await narrow.evaluate(metaLabel)).label === 'Build · Catalog model · ' &&
            await narrow.evaluate(() => !window.__messageRequests), 'View change lost the active response');
          await hold({ url: messagePath, json: { data: model } });
          const route = narrow.url();
          await narrow.evaluate(() => history.replaceState(history.state, '', '/server/foreign/session/ses_unrelated'));
          assert(!(await narrow.evaluate(metaLabel)).label, 'Session change left a stale response label');
          await narrow.evaluate(url => history.replaceState(history.state, '', url), route);
          await release();
          await narrow.waitForFunction(() => document.querySelector('[data-slot="text-part-meta"]')
            ?.getAttribute('data-opencode-intellij-response-model') === 'Build · test · ');
          assert(await narrow.evaluate(() => window.__messageRequests) === 1,
            'Restoring the session reused a stale capture or read another server’s message');
          // A catalog is keyed by Location. A response that crosses a tab change still
          // applies after the destination session has proved it belongs to that Location.
          const next = session.id + 'prefetch';
          await hold({ url: modelsUrl(workspace), json: { location: { directory: workspace },
            data: [{ ...catalog[0], name: 'Updated model' }] } });
          await supply({ url: '/api/session/' + next, json: { data: { id: next, location: { directory: workspace } } } });
          await supply({ url: '/api/session/' + next + '/message', json: { data: [{ ...model, model: catalog[0] }] } });
          await narrow.evaluate(id => history.replaceState(history.state, '', id), next);
          assert((await narrow.evaluate(metaLabel)).label === 'Build · Catalog model · ', 'Lost prefetched tab metadata');
          await release();
          assert((await narrow.evaluate(metaLabel)).label === 'Build · Updated model · ', 'Lost catalog across tab switch');
          // Solid mounts a cached transcript before updating history on a drawer-tab switch.
          // A synchronous fallback would request the new message from the previous session.
          const second = session.id + 'other';
          const now = Date.now();
          const imported = await narrow.request.post(origin + importPath, {
            data: { location: { directory: workspace }, info: { ...session, id: second, title: 'Second tab' }, messages: [
              { id: 'msg_tab_user', type: 'user', text: 'Tab switch', time: { created: now } },
              { id: 'msg_tab_answer', type: 'assistant', agent: 'build', model: { providerID: 'test', id: 'second' },
                finish: 'stop', time: { created: now + 1, completed: now + 2 }, content: [{ type: 'text', text: 'Second reply.' }] },
              { id: 'msg_tab_idle', type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
            ] },
          });
          assert(imported.ok(), `Second tab import failed: ${imported.status()}`);
          await narrow.evaluate(ids => localStorage.setItem('opencode.window.browser.dat:tabs',
            JSON.stringify(ids.map(sessionId => ({ type: 'session', server: location.origin, sessionId })))),
          [session.id, second]);
          const tabURL = id => `${origin}/server/${serverKey}/session/${id}`;
          const waitLabel = label => narrow.waitForFunction(value => document.querySelector('[data-slot="text-part-meta"]')
            ?.getAttribute('data-opencode-intellij-response-model') === value, `Build · ${label} · `, { timeout: 8000 })
            .catch(async error => {
              throw new Error(`Expected ${label} on ${narrow.url()}, saw ${JSON.stringify(await narrow.evaluate(metaLabel))}`,
                { cause: error });
            });
          await narrow.goto(tabURL(session.id));
          await waitLabel('test');
          await supply({ url: modelsUrl(workspace), json: { location: { directory: workspace }, data: catalog } });
          await waitLabel('Catalog model');
          for (const [id, label] of [[second, 'second'], [session.id, 'Catalog model'], [second, 'second'], [session.id, 'Catalog model']]) {
            await trigger.click();
            await narrow.locator(`[data-slot="mobile-drawer-content"] [data-slot="tab-link"][href$="/session/${id}"]`).click();
            await narrow.waitForURL(tabURL(id));
            await waitLabel(label);
          }
          const paths = await narrow.evaluate(() => window.__singleReads.filter(read => read.redirect === 'error').map(read => read.path));
          assert(paths.every(path => path === messagePath || path === `/api/session/${second}/message/msg_tab_answer`),
            `Cross-session response lookup: ${JSON.stringify(paths)}`);
        }
      }
      await narrow.setViewportSize({ width: 1300, height: 900 });
      await narrow.waitForFunction(() => {
        const meta = document.querySelector('[data-slot="text-part-meta"]');
        return meta && meta.textContent.includes('test') && !meta.hasAttribute('data-opencode-intellij-response-model');
      }).catch(async () => { throw new Error('Wide response line repeated the model: ' + JSON.stringify(await narrow.evaluate(metaLabel))); });
      await narrowContext.close();
    }
  }
  if (v2 && version && (Number(version[1]) > 2 || Number(version[2]) > 3 ||
      (Number(version[2]) === 3 && Number(version[3]) >= 1))) {
    // Solid 2.3.1+ can collapse adjacent file tools into one row with comma-joined part IDs.
    // Exercise both real timeline renderers, including their separate turn-diff rows.
    for (const newTimeline of [false, true]) {
      const context = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      });
      try {
        const grouped = await context.newPage();
        await grouped.addInitScript(seed);
        await grouped.addInitScript((variant) => {
          const settings = JSON.parse(localStorage.getItem('settings.v3') || '{}');
          settings.general = { ...settings.general, newTimeline: variant, showTurnDiffs: true };
          localStorage.setItem('settings.v3', JSON.stringify(settings));
        }, newTimeline);
        const suffix = Date.now().toString(36);
        const id = session.id + 'grouped' + suffix;
        const userID = `msg_contract_group_user_${suffix}`;
        const partIDs = ['edit', 'write', 'patch'].map(name => `call-contract-group-${name}-${suffix}`);
        const now = Date.now();
        const patch = (file, text) => `--- a/${file}\n+++ b/${file}\n@@ -1 +1 @@\n-old\n+${text}\n`;
        const tool = (name, path, text) => ({
          type: 'tool', id: partIDs[['edit', 'write', 'patch'].indexOf(name)], name,
          time: { created: now + 1, completed: now + 2 },
          state: { status: 'completed', input: { path }, content: [{ type: 'text', text: 'Updated.' }],
            metadata: { files: [{ file: path, additions: 1, deletions: 1, status: 'modified', patch: patch(path, text) }] } },
        });
        const imported = await grouped.request.post(origin + importPath, {
          headers: { Authorization: authorization },
          data: { info: { ...session, id, title: 'Grouped diff contract' }, messages: [
            { id: userID, type: 'user', text: 'Grouped fixture', time: { created: now } },
            { id: `msg_contract_group_assistant_${suffix}`, type: 'assistant', agent: 'build',
              model: { providerID: 'test', id: 'test' }, finish: 'stop',
              time: { created: now + 1, completed: now + 2 }, snapshot: { files: ['src/Main.kt', 'README.md'] },
              content: [tool('edit', 'src/Main.kt', 'edit'), tool('write', 'README.md', 'write'),
                tool('patch', 'src/Main.kt', 'patch'), { type: 'text', text: 'Grouped complete.' }] },
            { id: `msg_contract_group_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
          ] },
        });
        assert(imported.ok(), `Grouped transcript import failed: ${await imported.text()}`);
        // Imports have no server-side Git snapshot. Supply only the diff response so the real
        // TurnDiff renderer keeps its rows; the wire gate checks the actual REST contract separately.
        await grouped.route('**/api/session/*/diff*', route => route.fulfill({
          status: 200, contentType: 'application/json', body: JSON.stringify({ data: [
            { file: 'src/Main.kt', patch: patch('src/Main.kt', 'turn'), additions: 1, deletions: 1, status: 'modified' },
            { file: 'README.md', patch: patch('README.md', 'turn'), additions: 1, deletions: 1, status: 'modified' },
          ] }),
        }));
        await grouped.goto(`${origin}/server/${serverKey}/session/${id}`);
        await grouped.locator('main [contenteditable=true]').waitFor();
        await grouped.evaluate(() => {
          window.__diffCalls = [];
          window.__fileCalls = [];
          window.__historyReads = 0;
          const fetch = window.fetch;
          window.fetch = function(url, init) {
            if (init?.redirect === 'error' && String(url).includes('/message?')) window.__historyReads++;
            return fetch.apply(this, arguments);
          };
        });
        await grouped.evaluate(snippets.diffs);
        const expectedIDs = partIDs.join(',');
        const group = grouped.locator('[data-component="collapsed-tool-group"]').first();
        const trigger = group.locator(':scope > [data-component="collapsible"] > [data-slot="collapsible-trigger"]');
        const count = () => grouped.evaluate(() => [window.__diffCalls.length, window.__fileCalls.length, window.__historyReads]);
        const delivered = async (before, channel = 'diff') => {
          const index = channel === 'diff' ? 0 : 1;
          await grouped.waitForFunction(([index, previous]) =>
            [window.__diffCalls, window.__fileCalls][index].length > previous, [index, before[index]], { timeout: 8000 });
          const after = await count();
          assert(after[index] === before[index] + 1 && after[1 - index] === before[1 - index],
            `Duplicate Solid ${channel} delivery: ${before} → ${after}`);
          const call = await grouped.evaluate(i => [window.__diffCalls, window.__fileCalls][i].at(-1), index);
          if (call.partID) assert(call.partID === expectedIDs &&
            partIDs.every(id => call.messageByPart?.[id] === `msg_contract_group_assistant_${suffix}`),
          `Missing grouped assistant owner: ${JSON.stringify(call)}`);
          return call;
        };
        const activate = async (target, channel) => {
          const before = await count();
          await target.click();
          return delivered(before, channel);
        };
        await group.waitFor();
        assert(await grouped.locator('[data-timeline-part-ids]').first().getAttribute('data-timeline-part-ids') === expectedIDs,
          'Grouped timeline did not expose its ordered part IDs');
        let call = await activate(trigger);
        assert(call?.messageID === userID && call?.filePath === '' && call?.partID === expectedIDs &&
          call.frontend === 'solid-summary' && await trigger.getAttribute('aria-expanded') === 'false',
          `Collapsed group lost its diff target: ${JSON.stringify(call)}`);
        const beforeNativeExpansion = await grouped.evaluate(() => window.__diffCalls.length);
        await trigger.click({ modifiers: ['Alt'] });
        assert(await grouped.evaluate(() => window.__diffCalls.length) === beforeNativeExpansion,
          'Modified group expansion opened an IDE diff');
        const rows = group.locator('[data-slot="apply-patch-trigger-content"]');
        await rows.first().waitFor();
        call = await activate(rows.filter({ hasText: 'Main.kt' }));
        assert(call?.messageID === userID && call?.filePath === 'src/Main.kt' && call?.partID === expectedIDs &&
          call.frontend === 'solid',
          `Grouped edit row lost its path or IDs: ${JSON.stringify(call)}`);
        call = await activate(rows.filter({ hasText: 'README.md' }));
        assert(call?.filePath === 'README.md' && call?.partID === expectedIDs,
          `Grouped write row lost its path or IDs: ${JSON.stringify(call)}`);
        const turnRow = grouped.locator('[data-slot="session-turn-diffs"] [data-slot="apply-patch-trigger-content"]')
          .filter({ hasText: 'Main.kt' }).first();
        await turnRow.waitFor();
        call = await activate(turnRow);
        assert(call?.messageID === userID && call?.filePath === 'src/Main.kt' && call?.partID === '' &&
          call.frontend === 'solid-turn' && !call.messageByPart,
          `Turn diff incorrectly used a tool part: ${JSON.stringify(call)}`);
        const modifiedDiffCount = await grouped.evaluate(() => window.__diffCalls.length);
        await turnRow.click({ modifiers: ['Alt'] });
        await grouped.waitForTimeout(250);
        assert(await grouped.evaluate(() => window.__diffCalls.length) === modifiedDiffCount,
          'Modified grouped diff click opened an IDE diff instead of native behavior');
        await grouped.evaluate(snippets.files);
        const icon = group.locator('[data-slot="opencode-intellij-open-file"]').first();
        await icon.waitFor();
        const fileCall = await activate(icon, 'file');
        assert(fileCall?.href === 'src/Main.kt' && fileCall?.partID === expectedIDs,
          `Grouped open-file icon lost its path or IDs: ${JSON.stringify(fileCall)}`);

        const assertNativeTransition = async (locator, downModifier, upModifier) => {
          const before = await grouped.evaluate(() => window.__diffCalls.length);
          const box = await locator.boundingBox();
          assert(box, 'Solid modifier-transition target has no click geometry');
          await grouped.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
          if (downModifier) await grouped.keyboard.down(downModifier);
          await grouped.mouse.down();
          if (downModifier !== upModifier) {
            if (downModifier) await grouped.keyboard.up(downModifier);
            if (upModifier) await grouped.keyboard.down(upModifier);
          }
          await grouped.mouse.up();
          if (upModifier) await grouped.keyboard.up(upModifier);
          await grouped.waitForTimeout(250);
          assert(await grouped.evaluate(() => window.__diffCalls.length) === before,
            `Solid modifier transition ${downModifier || 'plain'}->${upModifier || 'plain'} opened an IDE diff`);
          await grouped.keyboard.press('Escape');
        };
        await assertNativeTransition(rows.filter({ hasText: 'Main.kt' }).first(), null, 'Alt');
        await assertNativeTransition(rows.filter({ hasText: 'README.md' }).first(), 'Alt', null);

        const beforeCancel = await count();
        const cancellation = await trigger.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 777, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          const afterDown = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointercancel', { ...init, buttons: 0 }));
          const afterCancel = window.__diffCalls.length;
          element.dispatchEvent(new MouseEvent('click', { ...init, detail: 0, buttons: 0 }));
          return { before, afterDown, afterCancel };
        });
        const keyboardCall = await delivered(beforeCancel);
        assert(cancellation.afterDown === cancellation.before &&
          cancellation.afterCancel === cancellation.before &&
          keyboardCall.frontend === 'solid-summary',
          `Solid canceled pointer contaminated keyboard activation: ${JSON.stringify(cancellation)}`);

        // Keep declined clicks from closing the native disclosure during these synthetic
        // gestures. Even an attempted history read would indicate incorrect ownership.
        const beforeDeclined = await count();
        const canceledPhysical = await trigger.evaluate(element => {
          element.addEventListener('click', event => event.stopImmediatePropagation(), true);
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true, detail: 1,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 779, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          element.dispatchEvent(new PointerEvent('pointercancel', { ...init, buttons: 0 }));
          element.dispatchEvent(new PointerEvent('click', { ...init, buttons: 0 }));
          return window.__diffCalls.length - before;
        });
        assert(canceledPhysical === 0, 'Solid canceled physical click opened an IDE diff');

        const modifiedKeyboard = await trigger.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 780, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', {
            ...init, buttons: 1, altKey: true,
          }));
          element.dispatchEvent(new MouseEvent('click', { ...init, detail: 0, buttons: 0, altKey: false }));
          return window.__diffCalls.length - before;
        });
        assert(modifiedKeyboard === 0, 'Solid detail-zero click ignored its latched modifier');

        const changedTarget = await grouped.evaluate(() => {
          const all = [...document.querySelectorAll('[data-slot="apply-patch-trigger-content"]')];
          const first = all.find(element => element.textContent.includes('Main.kt'));
          const second = all.find(element => element.textContent.includes('README.md'));
          if (!first || !second) return -1;
          const rect = first.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 781, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          const before = window.__diffCalls.length;
          first.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          second.dispatchEvent(new PointerEvent('click', { ...init, detail: 1, buttons: 0 }));
          return window.__diffCalls.length - before;
        });
        assert(changedTarget === 0, `Solid changed physical target opened an IDE diff: ${changedTarget}`);
        assert(String(await count()) === String(beforeDeclined), 'Solid requested a diff for a declined click');

        for (const [target, channel] of [[trigger, 'diff'], [icon, 'file']]) {
          for (const moved of [false, true]) {
            const before = await count();
            const press = { pointerId: 782, pointerType: 'mouse', isPrimary: true, button: 0 };
            await target.dispatchEvent('pointerdown', { ...press, buttons: 1 });
            if (moved) {
              await grouped.evaluate(snippets.invalidateNavigation);
              // Keep a declined group click from unmounting the icon under test.
              await target.evaluate(node => node.addEventListener('click', event => {
                event.preventDefault();
                event.stopImmediatePropagation();
              }, { capture: true, once: true }));
            }
            await target.dispatchEvent('pointerup', { ...press, buttons: 0 });
            await target.dispatchEvent('click', { ...press, detail: 1, buttons: 0 });
            if (moved) assert(String(await count()) === String(before), `Solid ${channel} press survived a session move`);
            else await delivered(before, channel);
          }
        }

        const nonPrimary = await trigger.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const before = window.__historyReads;
          for (const type of ['pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click']) {
            const init = {
              bubbles: true, cancelable: true, composed: true, button: 2, buttons: 2,
              clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              pointerId: 778, pointerType: 'mouse', isPrimary: false,
            };
            element.dispatchEvent(type.startsWith('pointer')
              ? new PointerEvent(type, init) : new MouseEvent(type, init));
          }
          return window.__historyReads - before;
        });
        assert(nonPrimary === 0, 'Solid non-primary click opened an IDE diff');

        const beforeModifiedIcon = await grouped.evaluate(() => window.__fileCalls.length);
        await icon.click({ modifiers: ['Alt'] });
        await grouped.waitForTimeout(250);
        assert(await grouped.evaluate(() => window.__fileCalls.length) === beforeModifiedIcon,
          'Modified Solid tool-open icon opened an IDE editor');
        console.log(`PASS grouped Solid diff/edit rows and turn-diff guard (newTimeline=${newTimeline})`);
      } finally { await context.close(); }
    }
  }
  await page.evaluate(() => { window.__fileCalls = []; window.__codeCalls = []; window.__diffCalls = []; window.__chunkCalls = []; });
  await page.evaluate(snippets.diffs);
  await page.evaluate(snippets.files);
  await page.evaluate(snippets.code);
  await page.evaluate(snippets.chunks);

  // Capture native delivery after the plugin's capture listeners. Never leave the fixture.
  await page.evaluate(() => {
    window.__nativeOpens = [];
    window.__externalCalls = [];
    window.open = url => window.__nativeOpens.push(url);
  });
  await page.evaluate(snippets.external);
  const webLink = 'https://example.invalid/reference';
  if (!v2) await page.evaluate(href => {
    const anchor = document.createElement('a');
    anchor.href = href;
    anchor.textContent = 'Web reference';
    Object.assign(anchor.style, { position: 'fixed', top: '10px', left: '10px', zIndex: '1000' });
    document.body.append(anchor);
  }, webLink);
  const webAnchor = page.locator(`a[href="${webLink}"]`).first();
  await webAnchor.evaluate(anchor => {
    // macOS delivers Control-click as contextmenu.
    for (const type of ['click', 'auxclick', 'contextmenu']) anchor.addEventListener(type, event => {
      event.preventDefault();
      event.stopImmediatePropagation();
      window.open(anchor.href);
    }, true);
  });
  await webAnchor.click();
  for (const key of ['Alt', 'Control', 'Meta']) await webAnchor.click({ modifiers: [key] });
  // Web ownership uses click-time modifiers. A cancelled or secondary press must not
  // change how a later independent window.open is handled.
  await webAnchor.hover();
  await page.keyboard.down('Alt');
  await page.mouse.down();
  await page.keyboard.up('Alt');
  await page.mouse.up();
  await webAnchor.click({ button: 'middle' });
  const opens = await webAnchor.evaluate(async anchor => {
    const independent = async suffix => {
      await new Promise(resolve => setTimeout(resolve, 0));
      window.open(anchor.href + suffix);
    };
    await independent('/after-middle');
    const press = { bubbles: true, isPrimary: true, pointerId: 951, pointerType: 'mouse', altKey: true };
    anchor.dispatchEvent(new PointerEvent('pointerdown', press));
    anchor.dispatchEvent(new PointerEvent('pointercancel', press));
    await independent('/after-cancel');
    return [window.__externalCalls, window.__nativeOpens];
  });
  assert(JSON.stringify(opens) === JSON.stringify([
    [webLink, webLink, webLink + '/after-middle', webLink + '/after-cancel'], Array(4).fill(webLink),
  ]), `Solid external ownership: ${JSON.stringify(opens)}`);
  if (!v2) await webAnchor.evaluate(anchor => anchor.remove());

  if (v2) {
    // Use native chat Markdown, including its path-kind annotation and adjacent line locator.
    const inlinePath = page.locator('[data-component="markdown"] code').filter({ hasText: /^src\/Main\.kt$/ });
    await inlinePath.waitFor();
    assert(await inlinePath.getAttribute('data-inline-code-kind') === 'path', 'Native inline path annotation is missing');
    await inlinePath.click();
    assert(await page.evaluate(() => window.__codeCalls.at(-1)) === 'src/Main.kt:L1', 'Inline code navigation lost its adjacent locator');
    await page.locator('[data-component="markdown"] code').filter({ hasText: /^Dockerfile$/ }).click();
    assert(await page.evaluate(() => window.__codeCalls.at(-1)) === 'Dockerfile', 'Extensionless inline path was ignored');
    await page.locator('[data-component="markdown"] code').filter({ hasText: /^example\/Tool\.java$/ }).click();
    assert(await page.evaluate(() => window.__codeCalls.at(-1)) === 'example/Tool.java:99–109',
      'En dash line range was dropped from an inline path');
    const group = page.locator('[data-component="context-tool-group-trigger"]').first();
    if (await group.count()) await group.click({ modifiers: ['Alt'] });
    const icon = page.locator('[data-slot="opencode-intellij-open-file"]').first();
    await icon.click();
    await page.waitForFunction(() => window.__fileCalls.length, null, { timeout: 8000 });
    assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt' &&
      window.__fileCalls.at(-1)?.partID === 'call-contract-edit' &&
      window.__fileCalls.at(-1)?.messageByPart?.['call-contract-edit'] === 'msg_contract_assistant'),
    'Dynamically rendered tool icon lost its file, part or assistant');
    await page.evaluate(() => { window.__fileCalls = []; });
    // Exercise real file-tree rows and Markdown rendered from a real workspace file.
    // CLI 2.2.5 moved the review panel into the side-pane tab bar: the toggle opens the pane and
    // the Review action creates the tab. Earlier 2.x opens the panel directly.
    const changes = page.locator('[data-slot="session-review-v2-sidebar"]:visible [data-component="select-v2"]');
    if (usesSidePane) {
      const reviewAction = page.locator('[role="tabpanel"]:visible button:has(use[href="#opencode-v2-icon-review"])');
      if (!await changes.count() && !await reviewAction.count()) await page.evaluate(snippets.commands.ToggleReviewPanel);
      await changes.or(reviewAction).first().waitFor({ timeout: 10000 }).catch(async error => {
        throw new Error(`Missing Review pane: ${(await page.locator('main').innerText()).slice(-400)}: ${error.message}`);
      });
      if (!await changes.count()) await reviewAction.first().click();
    } else {
      await page.locator('[data-slot="session-review-toggle"]').click();
    }
    const reviewHeader = page.locator('[data-slot="session-review-v2-file-name"]').first();
    await reviewHeader.waitFor();
    const expectReview = async (count, mode) => {
      await page.waitForFunction(count => window.__diffCalls.length >= count, count, { timeout: 8000 });
      const { calls, last } = await page.evaluate(() =>
        ({ calls: window.__diffCalls.length, last: window.__diffCalls.at(-1) }));
      assert(calls === count && last?.frontend === 'solid-review' && last.vcsMode === mode &&
        last.reviewLocation?.sessionID === session.id && last.reviewLocation.directory === workspace,
      `Expected ${count} Review calls in ${mode}: ${JSON.stringify({ calls, last })}`);
    };
    const pierreTree = page.locator('file-tree-container:visible');
    const usesPierre = !!await pierreTree.count();
    // The earliest 2.0 builds show raw Markdown in Files. Exercise their real chat anchors.
    const markdownLink = path => page.locator(legacyMarkdown
      ? `[data-markdown-key*=":msg_contract_assistant:"] a[target="_blank"][href="${path}"]`
      : `[data-component="markdown"] a[data-local-link="${path}"]`);
    if (isAtLeast25) assert(usesPierre, 'Missing the native Pierre tree in Changes');
    const filter = page.locator('[data-slot="session-review-v2-sidebar"]:visible input[type="search"]');
    const nestedResult = page.locator('[data-slot="file-tree-v2-row"][data-path="nested/README.md"]');
    const filterNestedReadme = async context => {
      await filter.fill('README');
      await nestedResult.click({ timeout: 8000 }).catch(async error => {
        const state = await filter.evaluate(field => ({
          value: field.value, focused: field === document.activeElement,
          rows: [...field.closest('[data-slot="session-review-v2-sidebar"]')
            .querySelectorAll('[data-path]')].map(row => row.getAttribute('data-path')),
        }));
        throw new Error(`${context} filter: ${JSON.stringify(state)}: ${error.message}`);
      });
    };
    if (usesPierre) {
      const readme = pierreTree.locator('button[role="treeitem"][data-item-path="README.md"]');
      const before = await page.evaluate(() => window.__diffCalls.length);
      await readme.click();
      await expectReview(before + 1, 'working');
      assert(await page.evaluate(before => window.__diffCalls.length === before + 1 &&
        window.__diffCalls.at(-1)?.filePath === 'README.md' &&
        window.__diffCalls.at(-1)?.vcsMode === 'working' && !window.__fileCalls.length, before),
      'Pierre Changes row did not deliver exactly one IDE diff');
      await readme.click({ modifiers: ['Alt'] });
      assert(await page.evaluate(() => window.__diffCalls.length) === before + 1,
        'Modified Pierre Changes click opened an IDE diff');
      await filterNestedReadme('Changes');
      await expectReview(before + 2, 'working');
      assert(await page.evaluate(before => window.__diffCalls.length === before + 2 &&
        window.__diffCalls.at(-1)?.filePath === 'nested/README.md' &&
        window.__diffCalls.at(-1)?.vcsMode === 'working' && !window.__fileCalls.length, before),
      'Filtered Changes click did not preserve the nested path');
      await filter.fill('');
      await readme.waitFor();
    }
    const beforeHeader = await page.evaluate(() => window.__diffCalls.length);
    await reviewHeader.click();
    await expectReview(beforeHeader + 1, 'working');
    const mode = page.locator('[data-slot="session-review-v2-sidebar-header"] [data-component="select-v2"]');
    await mode.click();
    await page.locator('[data-slot="select-v2-listbox"] [data-key="branch"]').click();
    await page.waitForFunction(() => document.querySelector('[data-opencode-intellij-review-mode="branch"]'))
      .catch(() => { throw new Error('Review mode did not follow mouse selection'); });
    await reviewHeader.click();
    await expectReview(beforeHeader + 2, 'branch');
    const modifiedReviewCount = await page.evaluate(() => window.__diffCalls.length);
    await reviewHeader.click({ modifiers: ['Alt'] });
    await page.waitForTimeout(250);
    assert(await page.evaluate(() => window.__diffCalls.length) === modifiedReviewCount,
      'Modified Review header click opened an IDE diff instead of native behavior');
    await mode.press('Enter');
    // Kobalte refocuses the selected option on the next frame, even after Home moved focus.
    const focusedMode = key => page.waitForFunction(key =>
      document.activeElement?.matches(`[data-slot="select-v2-listbox"] [data-key="${key}"]`), key);
    await focusedMode('branch');
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    await page.keyboard.press('Home');
    await focusedMode('git');
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => document.querySelector('[data-opencode-intellij-review-mode="git"]'))
      .catch(() => { throw new Error('Review mode did not follow keyboard selection'); });
    // Another popup with the same option keys must not change this review panel's mode.
    await page.evaluate(async () => {
      const popup = document.createElement('div');
      popup.setAttribute('data-slot', 'select-v2-listbox');
      popup.innerHTML = '<div data-key="branch" data-selected></div>';
      document.body.append(popup);
      await new Promise(resolve => setTimeout(resolve, 0));
      popup.remove();
    });
    assert(await mode.getAttribute('data-opencode-intellij-review-mode') === 'git', 'Unrelated dropdown overwrote review mode');
    // 2.2.5 opens the file browser as a new side-pane tab action; 2.1.x has an "Open file" button
    // in the review panel's own tab bar. Both are the same plus icon, so scope by container.
    const sidePaneAdd = page.locator('[data-slot="session-side-pane"] [data-slot="tabs-list"] button:has(use[href="#opencode-v2-icon-plus"])');
    if (await sidePaneAdd.count()) {
      await sidePaneAdd.first().click();
      // Since 2.4.6 the plus opens a menu; earlier builds open a launcher tab.
      const fileLauncher = page.locator('[role="tabpanel"]:visible button:has(use:is([href="#opencode-v2-icon-file-tree"], [href="#opencode-v2-icon-folder"]))');
      await page.getByRole('menuitem', { name: /^Open file\b/ }).or(fileLauncher).first().click();
    } else {
      await page.locator('[data-slot="session-review-content"] [data-slot="tabs-list"] button:has(use[href="#opencode-v2-icon-plus"])').first().click();
    }
    // Click through the open shadow root so the page receives retargeted, composed events.
    if (usesPierre) {
      const tree = pierreTree.first();
      const folder = tree.locator('[data-item-path="src/"]');
      const file = tree.locator('[data-item-path="src/Main.kt"]');
      const readme = tree.locator('[data-item-path="README.md"]');
      const before = await page.evaluate(() => window.__diffCalls.length);
      // The Changes search box remains visible while the Files tab loads its own combobox.
      await folder.waitFor();
      await page.locator('[data-slot="session-review-v2-sidebar"]:visible input[role="combobox"]').waitFor();
      await filterNestedReadme('Files');
      assert(await page.evaluate(() => window.__fileCalls.length === 1 &&
        window.__fileCalls.at(-1)?.href === 'nested/README.md' && window.__fileCalls[0].literal),
      'Filtered Files click did not preserve the nested path');
      await filter.focus();
      await filter.press('Home');
      await filter.press('ArrowDown');
      await filter.press('Enter');
      assert(await page.evaluate(() => window.__fileCalls.length === 2 &&
        window.__fileCalls.at(-1)?.literal), 'Files Enter was not delivered exactly once');
      await filter.fill('');
      await folder.waitFor();
      await page.evaluate(() => { window.__fileCalls = []; });
      await folder.click();
      assert(await page.evaluate(() => window.__fileCalls.length === 1 &&
        window.__fileCalls[0].href === 'src/' && window.__fileCalls[0].literal) &&
        await folder.getAttribute('aria-expanded') === 'false',
      'Pierre folder did not reveal the literal directory exclusively');
      await folder.click({ modifiers: ['Alt'] });
      await file.waitFor();
      assert(await folder.getAttribute('aria-expanded') === 'true' &&
        await page.evaluate(() => window.__fileCalls.length) === 1,
      'Modified Pierre directory click did not expand natively');
      await file.click();
      await readme.click();
      await page.waitForTimeout(250);
      assert(await page.evaluate(before => window.__fileCalls.length === 3 &&
        window.__fileCalls[1].href === 'src/Main.kt' && window.__fileCalls[1].literal &&
        window.__fileCalls[2].href === 'README.md' && window.__fileCalls[2].literal &&
        window.__diffCalls.length === before, before) &&
        !await markdownLink('src/Main.kt').count(),
      'Pierre files also opened a native preview or lost the full literal path');
      await file.click({ modifiers: ['Alt'] });
      const title = page.locator('[data-slot="artifact-filename"][title="src/Main.kt"]:visible');
      await title.waitFor();
      await title.click();
      assert(await page.evaluate(before => window.__fileCalls.length === 4 &&
        window.__fileCalls.at(-1)?.href === 'src/Main.kt' && window.__fileCalls.at(-1)?.literal &&
        window.__diffCalls.length === before, before), 'Files preview did not open only its literal editor path');
      await title.click({ modifiers: ['Alt'] });
      await readme.click({ modifiers: ['Alt'] });
      await markdownLink('src/Main.kt').waitFor();
      assert(await page.evaluate(() => window.__fileCalls.length === 4), 'Modified Pierre preview was intercepted');
    } else {
      const folder = page.locator('[data-slot="file-tree-v2-row"][data-path="src"]');
      await folder.click();
      assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href) === 'src/',
        'Plain directory click did not reveal Project View');
      assert(await folder.getAttribute('aria-expanded') !== 'true',
        'Plain directory click also expanded the native tree');
      const afterDirectoryCalls = await page.evaluate(() => window.__fileCalls.length);
      await folder.click({ modifiers: ['Alt'] });
      await page.locator('[data-slot="file-tree-v2-row"][data-path="src/Main.kt"]').waitFor();
      assert(await folder.getAttribute('aria-expanded') === 'true',
        'Modified directory click did not expand natively');
      assert(await page.evaluate(() => window.__fileCalls.length) === afterDirectoryCalls,
        'Modified directory click opened an IDE destination');
      const readmeRow = page.locator('[data-slot="file-tree-v2-row"][data-path="README.md"]');
      await readmeRow.click();
      assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href) === 'README.md',
        'Plain file-tree click did not open the IDE editor');
      const afterFileCalls = await page.evaluate(() => window.__fileCalls.length);
      const read = legacyMarkdown && page.waitForResponse(response =>
        response.url().split('?')[0] === origin + '/api/fs/read/README.md' && response.ok());
      await readmeRow.click({ modifiers: ['Alt'] });
      if (read) {
        await read;
        await page.locator('[data-slot="session-review-v2-preview"] diffs-container').waitFor();
      }
      await markdownLink('src/Main.kt').waitFor();
      assert(await page.evaluate(() => window.__fileCalls.length) === afterFileCalls,
        'Modified file-tree click opened an IDE destination instead of native preview');
    }
    await markdownLink('src/Main.kt').click();
    assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt'), 'Semantic Markdown file link was ignored');
    const absolute = markdownLink('/src/Main.kt');
    await absolute.focus();
    await absolute.press('Enter');
    assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === '/src/Main.kt'), 'Keyboard/root-relative Markdown link was ignored');
    if (isAtLeast25) {
      await page.evaluate(snippets.commands.OpenFile);
      const field = page.locator('[role="dialog"] input[role="combobox"]');
      await field.fill('README');
      const option = page.locator('button[data-slot="search-list-row"][id$="-file%3Anested%2FREADME.md"]');
      await option.waitFor();
      await page.evaluate(() => { window.__fileCalls = []; });
      await option.click();
      await option.click();
      assert(await page.evaluate(() => window.__fileCalls.length === 2 &&
        window.__fileCalls.every(call => call.literal && call.href === 'nested/README.md')),
      'Distinct palette clicks lost a path or were discarded as duplicates');
      await field.focus();
      await field.press('Enter');
      assert(await page.evaluate(() => window.__fileCalls.length === 3 &&
        window.__fileCalls.at(-1)?.literal), 'Palette Enter did not deliver its selected file once');
      await page.keyboard.press('Escape');
    }
    if (!usesPierre) {
      const beforeModifiedTree = await page.evaluate(() => window.__fileCalls.length);
      await page.locator('[data-slot="file-tree-v2-row"][data-path="src/Main.kt"]').click({ modifiers: ['Alt'] });
      await page.waitForTimeout(250);
      assert(await page.evaluate(() => window.__fileCalls.length) === beforeModifiedTree,
        'Modified file-tree click opened an IDE destination instead of native preview');
    }
  }

  // Compatibility canaries on the real page: older Markdown hrefs and future SPA routes.
  // These supplement the native V2 DOM checks, rather than substituting a synthetic page.
  const links = await page.evaluate(() => {
    const markdown = document.createElement('div');
    markdown.setAttribute('data-component', 'markdown');
    document.body.append(markdown);
    const outcomes = {};
    for (const href of ['/src/Main.kt', '/src/Main.kt:42', 'src/Main.kt', '/future-page', '/server/key/session/ses_test', 'custom:thing']) {
      const anchor = document.createElement('a');
      anchor.href = href;
      anchor.target = '_blank';
      markdown.append(anchor);
      const event = new MouseEvent('click', { bubbles: true, cancelable: true });
      // Prevent browser navigation only after the plugin has had its capture-phase opportunity.
      anchor.addEventListener('click', event => { event.preventDefault(); event.stopPropagation(); });
      const before = window.__fileCalls.length;
      anchor.dispatchEvent(event);
      outcomes[href] = window.__fileCalls.length > before;
    }
    markdown.remove();
    return outcomes;
  });
  for (const href of ['/src/Main.kt', '/src/Main.kt:42', 'src/Main.kt']) assert(links[href], `Legacy file href rejected: ${href}`);
  for (const href of ['/future-page', '/server/key/session/ses_test', 'custom:thing']) assert(!links[href], `Non-file link intercepted: ${href}`);

  // Pasted engine text and a removed error field must not reload a healthy session.
  const falseAlarm = await page.evaluate(async () => {
    const editable = document.createElement('textarea');
    editable.value = 'Failed to fetch dynamically imported module';
    const removed = document.createElement('textarea');
    removed.readOnly = true;
    document.body.append(editable, removed);
    // Let the observer queue its retries, then detach before the timers fire.
    await new Promise(resolve => queueMicrotask(resolve));
    removed.remove();
    removed.value = editable.value;
    await new Promise(resolve => setTimeout(resolve, 1100));
    editable.remove();
    return window.__chunkCalls.length;
  });
  assert(falseAlarm === 0, 'Chunk recovery fired for an editable or detached field');

  // Streaming unrelated text must not rescan every tool header, dropdown, and input in the page.
  const scans = await page.evaluate(async () => {
    const original = document.querySelectorAll;
    const scans = [];
    document.querySelectorAll = function(selector) {
      if (/edit-trigger|select-v2-listbox|sidebar-header|input-input/.test(selector)) scans.push(selector);
      return original.call(this, selector);
    };
    const text = document.createTextNode('');
    const unrelated = document.createElement('div');
    unrelated.append(text);
    document.body.append(unrelated);
    try {
      for (let i = 0; i < 20; i++) {
        text.data += ' streaming';
        unrelated.append(document.createElement('span'));
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      return scans;
    } finally {
      document.querySelectorAll = original;
      unrelated.remove();
    }
  });
  assert(scans.length === 0, `Unrelated mutations triggered document scans: ${scans.join(', ')}`);

  // Exercise Solid's actual error boundary, hiding DOM error events to require field detection.
  // A fresh context avoids the app's service worker serving an already cached route chunk.
  const brokenContext = await page.context().browser().newContext({
    serviceWorkers: 'block', extraHTTPHeaders: { Authorization: authorization },
  });
  const broken = await brokenContext.newPage();
  const blockedScripts = [];
  await broken.addInitScript(`
    try { localStorage.setItem('opencode.global.dat:language', JSON.stringify({ locale: 'en' })); } catch (_) {}
    window.__chunkCalls = [];
    window.addEventListener('error', event => event.stopImmediatePropagation(), true);
    window.addEventListener('unhandledrejection', event => event.stopImmediatePropagation(), true);
    ${seed}
    ${snippets.chunks}
  `);
  await broken.route(/\/(?:_?assets)\/(?:new-session|route)-[^/]*\.js/, route => {
    blockedScripts.push(route.request().url());
    return route.abort();
  });
  await broken.goto(v2 ? `${origin}/server/${serverKey}/session/${session.id}` : origin, { waitUntil: 'domcontentloaded' });
  if (!v2) await broken.getByRole('button', { name: 'New session', exact: true }).first().click();
  await broken.waitForFunction(() => window.__chunkCalls.length === 1)
    .catch(async () => { throw new Error('Chunk error boundary was not detected; blocked: ' + blockedScripts.join(', ') + '\n' + await broken.locator('body').innerText()); });
  assert(blockedScripts.length > 0, 'Chunk-failure scenario did not block a lazy route');
  assert(await broken.locator('textarea[readonly], input[readonly], [data-slot="input-input"][readonly]').count() > 0,
    'Chunk recovery did not come from the real error details field');
  await brokenContext.close();

  // Exercise the real SPA's reconnect loop; merely finding watchdog text in a bundle is insufficient.
  const stalled = await page.context().newPage();
  await stalled.setExtraHTTPHeaders({ Authorization: authorization });
  await stalled.addInitScript(() => { window.__originalFetch = window.fetch; });
  const watchdog = v2 ? snippets.nativeWatchdog : snippets.watchdog;
  if (watchdog) await stalled.addInitScript(watchdog);
  await stalled.goto(stallOrigin, { waitUntil: 'domcontentloaded' });
  assert(await stalled.evaluate(() => window.fetch === window.__originalFetch) === v2, 'Wrong protocol owns the fetch watchdog');
  await stalled.waitForFunction(async () => {
    const streams = await fetch('/__contract/streams').then(response => response.json());
    return streams.some((stream, index) => stream.closed && stream.firstByte &&
      stream.closed - stream.firstByte >= 40_000 && streams[index + 1]?.firstByte);
  }, null, { timeout: 65_000, polling: 1000 });
  await stalled.close();
  // Release the original tab's live event stream too. On 1.x, leaving the SPA running can
  // stall later contexts while they fetch the Markdown worker or the Branch file list.
  await page.goto('about:blank');
}
