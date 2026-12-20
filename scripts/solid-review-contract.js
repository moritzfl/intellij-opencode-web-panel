// Real session, native mode selection and persisted state across page loads. Imported or
// empty sessions lack turn snapshots, so supply that one response to render Last turn.
async (first, { origin, workspace, authorization, serverKey, snippets, version }) => {
  const context = await first.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, serviceWorkers: 'block',
    locale: 'de-DE', viewport: { width: 1600, height: 940 },
  });
  const page = await context.newPage();
  page.setDefaultTimeout(15000);
  const assert = (ok, text) => { if (!ok) throw new Error(text); };
  const legacy = version[1] === 0 && version[2] < 22;
  const mode = page.locator('[data-slot="session-review-v2-sidebar-header"]:visible [data-component="select-v2"]');
  const action = page.locator('[role="tabpanel"]:visible button:has(use[href="#opencode-v2-icon-review"])');
  const header = page.locator('[data-slot="session-review-v2-file-name"]:visible').first();
  let step = 'create';
  try {
    const response = await page.request.post(origin + '/api/session', {
      data: { title: 'Review restoration', location: { directory: workspace } },
    });
    assert(response.ok(), `Session creation failed: ${response.status()}`);
    const { id } = (await response.json()).data;
    await page.route(`**/api/session/${id}/diff*`, route => route.fulfill({
      json: { data: [{ file: 'turn.md', status: 'modified', additions: 1, deletions: 1,
        patch: '--- a/turn.md\n+++ b/turn.md\n@@ -1 +1 @@\n-before\n+after\n' }] },
    }));
    const open = async () => {
      await page.locator('main [contenteditable=true]').first().waitFor();
      await page.evaluate(() => { window.__diffCalls = []; });
      await page.evaluate(snippets.diffs);
      if (!await mode.count() && !await action.count()) {
        await page.locator('[data-slot="session-review-toggle"]').first().click();
      }
      await mode.or(action).first().waitFor();
      if (!await mode.count()) await action.first().click();
      await mode.waitFor();
      await header.waitFor();
    };
    const choose = async key => {
      await mode.click();
      await page.locator(`[data-slot="select-v2-listbox"] [data-key="${key}"]`).click();
      await page.waitForFunction(({ id, key, legacy }) => {
        if (legacy) {
          const entries = JSON.parse(localStorage.getItem('opencode.global.dat:layout'))?.sessionView;
          return Object.entries(entries || {}).some(([k, v]) => k.endsWith('/' + id) && v?.reviewMode === key);
        }
        return Object.keys(localStorage).some(k => k.includes(':session:' + id + ':') &&
          k.endsWith('.review.session') && JSON.parse(localStorage.getItem(k))?.mode === key);
      }, { id, key, legacy });
    };
    const expect = async key => {
      const before = await page.evaluate(() => window.__diffCalls.length);
      await header.click();
      await page.waitForFunction(before => window.__diffCalls.length > before, before, { timeout: 8000 });
      const calls = await page.evaluate(() => window.__diffCalls);
      const call = calls.at(-1);
      assert(calls.length === before + 1 && call.frontend === 'solid-review' && call.vcsMode === key &&
        call.messageID === '' && call.partID === '' && call.reviewLocation.sessionID === id &&
        call.reviewLocation.directory === workspace && (key || call.filePath === 'turn.md'),
      `Unexpected ${key || 'last turn'} target: ${JSON.stringify(calls)}`);
    };
    const reload = async key => {
      await Promise.all([page.waitForRequest(request => {
        // The Playwright CLI's run-code context has no URL constructor.
        const [path, query = ''] = request.url().split('?');
        return key === 'turn' ? path === `${origin}/api/session/${id}/diff` :
          path === `${origin}/api/vcs/diff` && query.split('&').includes(`mode=${key}`);
      }), page.reload().then(open)]);
      assert(!await mode.getAttribute('data-opencode-intellij-review-mode'), 'Reload retained a stale menu selection');
    };
    step = 'select Branch';
    await page.goto(`${origin}/server/${serverKey}/session/${id}`);
    await open();
    await page.waitForFunction(async directory => {
      const res = await fetch('/api/vcs?location%5Bdirectory%5D=' + encodeURIComponent(directory));
      const branch = (await res.json()).data?.branch;
      return branch?.current && branch.default && branch.current !== branch.default;
    }, workspace, { polling: 250 });
    await choose('branch');
    step = 'restore Branch';
    await reload('branch');
    const storage = await page.evaluate(({ id, legacy }) => {
      // Another checkout's choice and the previous client's store must have no authority.
      if (!legacy) {
        const key = Object.keys(localStorage).find(k => k.endsWith('.review.session') &&
          k.includes(':session:' + id + ':'));
        localStorage.setItem(key.replace(/^opencode\.workspace\..*?\.dat:/, 'opencode.workspace.other.0.dat:'),
          JSON.stringify({ mode: 'turn' }));
        localStorage.setItem(key.replace(/(plugin|extension)\.review\.session$/,
          key.endsWith('plugin.review.session') ? 'extension.review.session' : 'plugin.review.session'),
          JSON.stringify({ mode: 'git' }));
        return key;
      } else {
        const key = 'opencode.global.dat:layout';
        const state = JSON.parse(localStorage.getItem(key));
        state.sessionView['local\0other/' + id] = { reviewMode: 'git' };
        localStorage.setItem(key, JSON.stringify(state));
        return key;
      }
    }, { id, legacy });
    await expect('branch');

    step = 'stale and unavailable Review evidence';
    await page.evaluate(({ id, workspace, storage, legacy }) => {
      const get = Storage.prototype.getItem;
      Storage.prototype.getItem = function(key) {
        if (key === storage && window.__fault === 'invalid store') {
          return legacy ? '{"sessionView":null}' : '{"mode":null}';
        }
        return get.apply(this, arguments);
      };
      const original = window.fetch;
      window.__reads = [];
      window.fetch = async (input, init) => {
        const url = new URL(input.url || input, location.href);
        const session = url.pathname === '/api/session/' + id;
        if (init?.redirect !== 'error' || (!session && url.pathname !== '/api/vcs')) return original(input, init);
        window.__reads.push([url.pathname, url.searchParams.get('location[directory]')]);
        const fault = window.__fault;
        if (session && fault === 'wrong session') return Response.json({ data: { id: 'ses_other', location: { directory: workspace } } });
        if (session && fault === 'offline') throw new TypeError('Fixture offline');
        if (!session && fault === 'wrong checkout') {
          return Response.json({ location: { directory: workspace + '/other' }, data: { branch: { current: 'a', default: 'b' } } });
        }
        if (!session && fault === 'incomplete branch') {
          return Response.json({ location: { directory: workspace }, data: { branch: { current: '', default: 'main' } } });
        }
        if (fault === (session ? 'hold session' : 'hold vcs') || (session && fault === 'hold across tabs')) {
          const reply = await original(input, init);
          await new Promise(resolve => { window.__finish = resolve; });
          return reply;
        }
        return original(input, init);
      };
    }, { id, workspace, storage, legacy });
    const reset = async fault => {
      await page.evaluate(fault => {
        window.__fault = fault;
        window.__reads = [];
        window.__finish = null;
        window.__diffCalls = [];
        window.__opencodeIntellijLinkIntent.invalidateSession();
      }, fault);
    };
    const noDelivery = async fault => {
      await reset(fault);
      await header.click();
      if (fault.startsWith('hold')) {
        await page.waitForFunction(() => window.__finish != null);
        if (fault === 'hold session') await page.evaluate(snippets.invalidateNavigation);
        else if (fault === 'hold across tabs') await page.evaluate(() => {
          const current = location.href;
          history.replaceState(history.state, '', '/new-session');
          history.replaceState(history.state, '', current);
        });
        else await page.keyboard.press('Escape');
        await page.evaluate(() => window.__finish());
      }
      const vcs = ['wrong checkout', 'hold vcs', 'incomplete branch'].includes(fault);
      if (vcs) await page.waitForFunction(() => window.__reads.length >= 2);
      await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      const { calls, reads } = await page.evaluate(() => ({ calls: window.__diffCalls, reads: window.__reads }));
      assert(!calls.length && reads.length === (vcs ? 2 : 1) && reads[0][0] === '/api/session/' + id &&
        (!vcs || reads[1][0] === '/api/vcs' && reads[1][1] === workspace),
      `${fault}: ${JSON.stringify({ calls, reads })}`);
    };
    for (const fault of ['wrong session', 'offline', 'hold session', 'hold across tabs', 'wrong checkout', 'hold vcs',
      'incomplete branch', 'invalid store']) {
      await noDelivery(fault);
    }
    step = 'reject ambiguous routes';
    await reset(null);
    await header.evaluate(el => {
      const saved = location.href;
      try {
        for (const url of [location.pathname + '?session=ses_other', location.pathname + '/more',
          location.pathname.replace(/\/server\/[^/]+/, '/server/other'),
          location.pathname + '?directory=%2Fone&directory=%2Ftwo']) {
          history.replaceState(history.state, '', url);
          el.addEventListener('click', event => event.stopImmediatePropagation(), { once: true });
          el.click();
        }
      } finally { history.replaceState(history.state, '', saved); }
    });
    assert(await page.evaluate(() => !window.__reads.length && !window.__diffCalls.length),
      'Ambiguous session route started a Review lookup');
    step = 'reject stale selector and superseded lookup';
    await reset('hold vcs');
    await header.click();
    await page.waitForFunction(() => window.__finish != null);
    await page.evaluate(() => { window.__fault = 'invalid store'; window.__finish(); });
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert(await page.evaluate(() => !window.__diffCalls.length), 'Changed Review store delivered a stale diff');
    await reset('hold session');
    await header.click();
    await page.waitForFunction(() => window.__finish != null);
    await page.evaluate(() => { window.__fault = null; });
    await expect('branch');
    await page.evaluate(() => window.__finish());
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert(await page.evaluate(() => window.__diffCalls.length === 1 && window.__reads.length === 3),
      'Releasing the old lookup reopened a superseded diff');
    step = 'saved Branch on the default Git branch';
    await page.route('**/api/vcs?*', route => route.fulfill({
      json: { location: { directory: workspace }, data: { branch: { current: 'main', default: 'main' } } },
    }));
    await reload('working');
    await expect('working');
    if (!legacy) {
      step = 'restore Last turn';
      await choose('turn');
      await reload('turn');
      await expect('');
    }
  } catch (error) {
    throw new Error(`${step}: ${error.message}`, { cause: error });
  } finally { await context.close(); }
}
