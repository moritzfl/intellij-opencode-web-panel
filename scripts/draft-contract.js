// Verify the real composer's text and attachments. Only this test's explicit submit may issue a
// prompt; the route intercepts it before the server can invoke a provider.
async (openContext, { origin, serverKey, workspace, snippets, rune, classicSessionID, draftPath, version }) => {
  const clipboard = rune ? snippets.runeClipboard : snippets.solidClipboard;
  const legacy = !!classicSessionID;
  const assert = (ok, message) => { if (!ok) throw new Error(message); };
  const newContext = () => openContext({ viewport: { width: 480, height: 980 } });
  let context = await newContext();
  let step = 'startup';
  let submitted = 0, explicit = 0;
  try {
    const calls = /\/session\/[^/]+\/(?:message|prompt(?:_async)?|command|shell)(?:\?|$)/;
    const client = async () => {
      await context.addInitScript({ content: clipboard.draftActivity });
      if (legacy) await context.addInitScript({ content: snippets.seed });
      await context.route(calls, route => {
        if (route.request().method() !== 'POST') return route.continue();
        submitted++;
        return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
      });
      const tab = await context.newPage();
      tab.setDefaultTimeout(12000);
      const field = tab.locator(rune ? 'textarea[enterkeyhint=send]:not([inert])' : 'main [contenteditable=true]').last();
      return { tab, field };
    };
    let { tab, field } = await client();
    const text = () => field.evaluate(n => n.value ?? n.innerText);
    const open = async () => {
      const response = await context.request.post(origin + (legacy ? '/session' : '/api/session'), {
        data: { title: 'Unsent context', ...(!legacy && { location: { directory: workspace } }) },
      });
      assert(response.ok(), `Session fixture: ${response.status()}`);
      const data = await response.json();
      const id = (data.data ?? data).id;
      if (rune) {
        // Early 2.6 mirrors the composer before its model catalog arrives. Enter can then
        // open a picker instead of submitting. Wait for this document's Location response.
        const [models] = await Promise.all([
          tab.waitForResponse(r => r.url().startsWith(origin + '/api/model?') && r.ok()),
          tab.goto(`${origin}/?session=${id}&directory=${encodeURIComponent(workspace)}`),
        ]);
        await models.finished();
        await tab.waitForFunction(id => document.getElementById(`scroll-${id}`) &&
          document.activeElement?.enterKeyHint === 'send', id);
      } else {
        await tab.goto(`${origin}/server/${serverKey}/session/${id}`);
        await field.focus();
      }
      return id;
    };
    const start = async () => {
      await tab.waitForFunction(() => window.__ocwpDraftActivity.last < Date.now());
      return tab.evaluate(() => Date.now());
    };
    const add = async (name, expected, { route = tab.url(), started, interrupt, batch, prepared, code } = {}) => {
      const script = clipboard[name].replaceAll('FIXTURE_URL', route)
        .replace("const batchId = '", `const batchId = '${batch ?? ''}`)
        .replace('src/100%20 #?.kt', draftPath)
        .replace('fun main() = Unit', () => code ?? 'fun main() = Unit')
        .replace('const preparedAt = Date.now();', `const preparedAt = ${prepared ?? 'Date.now()'};`)
        .replace('const startedAt = 0;', `const startedAt = ${started ?? await start()};`);
      await tab.evaluate(() => { window.__draftResult = null; });
      await tab.evaluate(script);
      if (interrupt) await interrupt();
      await tab.waitForFunction(() => window.__draftResult !== null);
      const result = await tab.evaluate(() => window.__draftResult);
      assert(result === expected, `${name}: expected ${expected}, got ${result}`);
      assert(submitted === explicit, `${name} submitted a prompt`);
    };

    if (rune) {
      step = 'new chat and same-address tab change';
      await tab.goto(`${origin}/?directory=${encodeURIComponent(workspace)}`);
      const ready = () => tab.waitForFunction(() => {
        const id = Object.keys(sessionStorage).find(k => k.startsWith('opencode.tab_window_id.'));
        const key = 'opencode.window.' + sessionStorage.getItem(id) + '.dat:tabs';
        return document.querySelector('#composer')?._a11yPath?.endsWith('/draft-composer/composer') &&
          JSON.parse(localStorage.getItem(key + '.recent'))?.key?.startsWith('draft:') &&
          performance.now() - window.__ocwpDraftActivity.changed > 5250;
      });
      await ready();
      await add('draftProject', 'foreign');
      const old = await start();
      await tab.evaluate(snippets.runeCommands.NewSession);
      await add('draftRoot', 'interrupted', { started: old });
      await add('draftRoot', 'retry');
      await ready();
      await add('draftRoot', 'accepted');
      assert(await text() === 'from IDE', 'Wrong draft text');
      step = 'new worktree at the same address';
      await tab.evaluate(snippets.runeCommands.CycleLocation);
      await tab.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
        .some(b => b._a11yPath?.endsWith('/location-pickers/location-branch')));
      await ready();
      await add('draftRoot', 'foreign', { batch: 'narrow-' });
      await tab.setViewportSize({ width: 1400, height: 980 });
      await tab.waitForFunction(() => document.querySelector('[data-rune-a11y] [aria-selected=true]'));
      await add('draftRoot', 'foreign', { batch: 'wide-' });
      assert(await text() === 'from IDE', 'New worktree received context');
      await tab.setViewportSize({ width: 480, height: 980 });
    }

    step = 'stale address, other input and shell';
    let session = await open();
    await add('draftSnippet', 'retry', { route: tab.url() + '#stale' });
    await add('draftSnippet', 'interrupted', { prepared: 'performance.timeOrigin - 1' });
    await add('draftSnippet', 'interrupted', { prepared: 'Date.now() - 10001' });
    assert(!(await text()).trim(), 'An expired or previous-document attempt edited the draft');
    await tab.evaluate(() => {
      const input = document.createElement('input');
      input.id = 'other-input';
      document.body.append(input);
      input.focus();
    });
    await add('draftSnippet', 'busy', { batch: 'other-input-' });
    assert(await tab.evaluate(() => document.activeElement.id === 'other-input' && !document.activeElement.value),
      'Context stole focus from another field');
    await tab.evaluate(() => document.querySelector('#other-input').remove());
    if (rune) await tab.evaluate(snippets.runeCommands.FocusInput);
    else await field.focus();
    await tab.waitForFunction(() => document.activeElement?.enterKeyHint === 'send' || document.activeElement?.isContentEditable);
    await tab.keyboard.type('!');
    await tab.waitForFunction(() => document.activeElement?.getAttribute('autocapitalize') === 'off' ||
      [...document.querySelectorAll('#composer button')].some(b => b._a11yPath?.endsWith('/exit-shell')));
    await add('draftFile', 'shell');
    assert(!(await text()).trim(), 'Shell input changed');

    step = 'mention picker';
    // Reuse the 1.x session. Reloading during its /provider requests can leave the next
    // composer with no model even after it has loaded the prompt field.
    if (legacy) {
      await tab.keyboard.press('Backspace');
      await tab.waitForFunction(() => document.activeElement?.isContentEditable &&
        document.activeElement.getAttribute('autocapitalize') !== 'off');
    } else session = await open();
    await tab.keyboard.type('@src');
    await tab.waitForFunction(() => {
      const form = document.activeElement.closest('form');
      return document.querySelector('#mentions[role=listbox], [data-component=composer-suggestions]') ||
        form?.previousElementSibling?.matches('div') || form?.parentElement?.previousElementSibling?.matches('div');
    });
    await add('draftSnippet', 'busy', { batch: 'picker-' });
    assert(await text() === '@src', 'Open picker lost its query');

    if (rune) {
      step = 'interrupted file lookup';
      await open();
      await add('draftMissingFile', 'interrupted', { interrupt: () => tab.keyboard.type('x') });
      assert(await text() === '@src/Missing.ktx', 'Picker overrode typing');
      await add('draftMissingFile', 'interrupted');
    }

    step = 'append to selected text';
    if (legacy) {
      for (const char of '@src') await tab.keyboard.press('Backspace');
      await tab.waitForFunction(() => document.activeElement?.isContentEditable &&
        !document.activeElement.textContent.replace(/\u200b/g, '').trim());
    } else session = await open();
    const before = 'Review @sample and keep this:';
    const started = await start();
    // Insert the whole prefix as one input. Typing through "@sample" can open a delayed
    // suggestion list on older Rune clients even after the following words are visible.
    await tab.keyboard.insertText(before);
    await tab.waitForFunction(value => {
      const editor = document.activeElement;
      return (editor?.value ?? editor?.innerText) === value &&
        !document.querySelector('#mentions, [data-component=composer-suggestions]');
    }, before);
    await add('draftSnippet', 'interrupted', { started });
    assert(await text() === before, 'Late IDE action displaced newer input');
    // The attempt was prepared in this document but reached the renderer after its edit window.
    // Only the fresh attempt may collapse the selection and append the snippet.
    await tab.waitForFunction(() => performance.now() > 3200);
    await field.evaluate(input => {
      if (input.isContentEditable) getSelection().setBaseAndExtent(input.firstChild, 7, input.firstChild, 14);
      else {
        input.setSelectionRange(7, 14);
        input.dispatchEvent(new Event('select', { bubbles: true }));
        document.dispatchEvent(new Event('selectionchange'));
      }
    });
    await add('draftSnippet', 'retry', { prepared: 'Date.now() - 3001' });
    assert(await text() === before && await field.evaluate(input =>
      (input.isContentEditable ? getSelection().toString() :
        input.value.slice(input.selectionStart, input.selectionEnd)) === '@sample'),
    'An expired attempt changed the text or selection');
    await add('draftSnippet', 'accepted');
    await add('draftSnippet', 'accepted', { prepared: 'Date.now() - 3001' });
    step = 'consecutive file mentions';
    await add('draftFile', 'accepted');
    await add('draftFile', 'accepted');
    await add('draftSpacedFile', 'accepted');
    if (rune) await add('draftMissingFile', 'path');
    const expected = `${before}\nsrc/Main.kt lines 1:\n\`\`\`kt\nfun main() = Unit\n\`\`\`\n@src/Main.kt @${draftPath}` +
      (rune ? ' @src/Missing.kt' : '');
    assert((await text()).trimEnd() === expected, 'Existing text, snippet or file order changed');
    assert(await field.evaluate(n => n === document.activeElement), 'Composer lost focus');

    const submit = async expected => {
      // The legacy selector also has a label when no model is selected.
      if (legacy) await tab.locator('main [data-action=prompt-model] [data-component=provider-icon]').waitFor();
      assert(submitted === explicit, 'Draft submitted before the user pressed Send');
      explicit++;
      const [request] = await Promise.all([
        tab.waitForRequest(r => calls.test(r.url()) && r.method() === 'POST'),
        rune ? tab.keyboard.press('Enter')
          : tab.locator('main [data-action=prompt-submit], main [data-action=composer-submit]').last().click(),
      ]);
      assert(request.url().includes(`/session/${session}/prompt`), 'The draft moved to another conversation');
      const payload = request.postDataJSON();
      const message = legacy ? payload.parts.find(p => p.type === 'text').text : payload.text;
      const files = legacy ? payload.parts.filter(p => p.type === 'file') : payload.files;
      assert(message.trimEnd() === expected && files.length === 2, 'Submitted text or attachment count changed');
      const paths = await tab.evaluate(files => files.map(file => {
        const url = new URL(file.uri ?? file.url);
        if (url.protocol !== 'file:' || url.search || url.hash) return null;
        return decodeURIComponent(url.pathname);
      }), files);
      for (const [i, path] of ['src/Main.kt', draftPath].entries()) {
        const file = files[i];
        const mention = legacy ? file.source.text : file.mention;
        assert(paths[i]?.endsWith('/' + path) &&
          message.slice(mention.start, mention.end) === '@' + path, `Wrong attachment or mention offsets: ${path}`);
      }
      await request.response();
      assert(submitted === explicit, 'Expected exactly one prompt per explicit submit');
    };
    step = 'explicit submit';
    await submit(expected);

    if (rune) {
      step = 'selected text near the start of a long Rune draft';
      // The intercepted POST never appears in server history. On reload Rune resends that
      // earlier prompt from local storage, so give each explicit submission a clean profile.
      await context.close();
      context = await newContext();
      ({ tab, field } = await client());
      session = await open();
      const long = 'Review @sample ' + 'Y'.repeat(5500) + ' keep this:';
      await tab.keyboard.insertText(long);
      await tab.waitForFunction(() => document.activeElement.value.endsWith(' keep this:'));
      // The proxy only mirrors the neighborhood of the caret. Move to a selection in the
      // first window without assuming a platform-specific shortcut for Start of Document.
      await field.evaluate(input => {
        const select = (a, b) => {
          input.setSelectionRange(a, b);
          input.dispatchEvent(new Event('select', { bubbles: true }));
        };
        for (let i = 0; i < 16 && !input.value.startsWith('Review '); i++) select(0, 0);
        select(7, 14);
        if (input.value.slice(input.selectionStart, input.selectionEnd) !== '@sample' ||
            input.value.endsWith(' keep this:')) throw new Error('Expected a windowed start selection');
      });
      const code = 'X'.repeat(50000);
      await add('draftSnippet', 'accepted', { code });
      // 2.7 also stages short pastes with 200 or more line breaks as attachments.
      const lines = 'val x = 1\n'.repeat(200) + 'last';
      await add('draftSnippet', 'accepted', { batch: 'lines-', code: lines.replaceAll('\n', '\\n') });
      await add('draftFile', 'accepted');
      await add('draftSpacedFile', 'accepted');
      step = 'long Rune draft and attachment offsets';
      const snippet = body => `src/Main.kt lines 1:\n\`\`\`kt\n${body}\n\`\`\`\n`;
      await submit(`${long}\n${snippet(code)}${snippet(lines)}@src/Main.kt @${draftPath}`);
    }

    // A new context has no tabs to restore. Exercise the same native Home transition as the IDE.
    if (rune) return;
    const slowHome = version.join('.') === '1.18.0';
    const homeAction = legacy ? 'draftHome' : 'draftHomeCli';
    const modes = slowHome ? ['slow', 'interrupt'] : legacy ? ['normal'] : ['normal', 'create', 'cancel', 'failed'];
    for (const mode of modes) {
      const create = mode === 'create';
      step = create ? 'saved new-worktree default' : `Solid Home and new draft (${mode})`;
      const fresh = await newContext();
      try {
        let created = false;
        await fresh.route(/\/(?:api\/)?session(?:\/|\?|$)/, route => {
          if (route.request().method() !== 'POST') return route.continue();
          created = true;
          return route.abort();
        });
        const home = await fresh.newPage();
        home.setDefaultTimeout(12000);
        const project = legacy ? null : (await (await fresh.request.get(
          `${origin}/api/location?location%5Bdirectory%5D=${encodeURIComponent(workspace)}`)).json()).project;
        const seed = !legacy && version?.[1] >= 2 ? snippets.seedProjectIds : snippets.seed;
        await home.addInitScript({ content: seed + '\n' + clipboard.draftActivity });
        if (create) await home.addInitScript(() => localStorage.setItem('settings.v3',
          JSON.stringify({ workspaces: { defaultDestination: 'new', lastUsed: {} } })));
        await home.goto(origin);
        await home.locator('main [data-action=home-new-session]').waitFor();
        const settle = () => home.waitForFunction(() => performance.now() - window.__ocwpDraftActivity.changed >= 350);
        const deliver = async (name, id, age = 0, started = 'Date.now() + 1') => {
          await home.evaluate(() => { window.__draftResult = null; });
          await home.evaluate(clipboard[name].replaceAll('FIXTURE_URL', home.url())
            .replace("const batchId = '", `const batchId = '${id}-`)
            .replace('const preparedAt = Date.now();', `const preparedAt = Date.now() - ${age};`)
            .replaceAll('contractProjectID', project?.id ?? '')
            .replace('const startedAt = 0;', `const startedAt = ${started};`));
          await home.waitForFunction(() => window.__draftResult !== null);
          return home.evaluate(() => window.__draftResult);
        };
        await settle();
        if (!create) {
          await home.evaluate(() => {
            const key = 'opencode.window.browser.dat:tabs';
            window.__previousTabs = localStorage.getItem(key);
            localStorage.setItem(key, JSON.stringify([{ type: 'draft', draftID: 'restoring' }]));
          });
          assert(await deliver(homeAction, 'restoring') === 'foreign', 'Home displaced a restoring tab');
          await home.evaluate(() => {
            const key = 'opencode.window.browser.dat:tabs';
            if (window.__previousTabs == null) localStorage.removeItem(key);
            else localStorage.setItem(key, window.__previousTabs);
          });
        }
        // 1.18 loads the new-session module on first use. Simulate a slow cold load: the
        // frontend can persist a draft several seconds before it publishes its route.
        let delayed = false;
        if (slowHome) await home.route(/\/new-session-[^/]+\.js(?:\?|$)/, async route => {
          delayed = true;
          if (mode === 'interrupt') await home.keyboard.press('Shift');
          else await home.waitForTimeout(3200);
          await route.continue();
        }, { times: 1 });
        await home.evaluate(() => {
          window.__draftClicks = 0;
          window.__homeFocus = document.activeElement;
          document.querySelector('main [data-action=home-new-session]')
            .addEventListener('click', () => window.__draftClicks++);
        });
        if (mode === 'slow') {
          await home.waitForFunction(() => performance.now() > 3200);
          assert(await deliver(homeAction, 'open', 3001) === 'retry' &&
            await home.evaluate(() => window.__draftClicks === 0), 'A late Home attempt clicked New session');
        }
        const startedAt = await home.evaluate(() => Date.now());
        if (!legacy) {
          // On Solid 2.x the tab save timer can expire before the lazy route commits.
          // Hold the real module across another attempt, then let the IDE recheck Home.
          let release;
          const gate = new Promise(resolve => { release = resolve; });
          const module = /\/_assets\/route-[^/]+\.js(?:\?|$)/;
          await home.route(module, async route => {
            await gate;
            if (mode === 'failed') return route.abort();
            await route.continue();
          }, { times: 1 });
          try {
            const [, result] = await Promise.all([
              home.waitForRequest(module),
              deliver(homeAction, 'open', 0, startedAt),
            ]);
            assert(result === 'retry' && await deliver(homeAction, 'open', 0, startedAt) === 'retry',
              'Home did not wait for the lazy draft route');
            assert(await home.evaluate(() => !window.__draftClicks && location.pathname === '/' &&
              document.activeElement === window.__homeFocus && !document.querySelector('a[hidden][href$="/new-session"]') &&
              !JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))?.length),
            'Preloading changed focus, navigation or tabs');
            if (mode === 'cancel') await home.keyboard.press('Shift');
          } finally {
            release();
          }
          await home.unrouteAll({ behavior: 'wait' });
          await home.waitForFunction(() => window.__ocwpDraftActivity.draftAssets.pending === 0);
          if (mode === 'cancel' || mode === 'failed') {
            const expected = mode === 'cancel' ? 'interrupted' : 'load-failed';
            assert(await deliver(homeAction, 'open', 0, startedAt) === expected && !created &&
              await home.evaluate(() => !window.__draftClicks && location.pathname === '/'),
            `Home activated after ${mode}`);
            continue;
          }
        }
        const opened = await deliver(homeAction, 'open', 0, startedAt);
        if (slowHome) await home.unrouteAll({ behavior: 'wait' });
        const outcome = await home.evaluate(result => {
          const id = new URLSearchParams(location.search).get('draftId');
          return {
            matched: !!id && result === 'opened:' + id,
            clicks: window.__draftClicks,
            draft: location.pathname === '/new-session',
            tabs: JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))?.length,
          };
        }, opened);
        assert(!slowHome || delayed, 'Cold draft did not exercise a delayed module');
        if (mode === 'interrupt') {
          assert(opened === 'foreign' && outcome.draft && outcome.clicks === 1 && !created,
            `Navigation followed user input: ${opened.split(':')[0]} ${JSON.stringify(outcome)}`);
          continue;
        }
        assert(outcome.matched && outcome.clicks === 1,
          `No matching new draft: ${opened.split(':')[0]} ${JSON.stringify(outcome)}`);
        const editor = home.locator('main [contenteditable=true]').last();
        await editor.waitFor();
        await home.waitForFunction(() => location.pathname === '/new-session' &&
          JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))?.some(t =>
            t.draftID === new URLSearchParams(location.search).get('draftId'))).catch(async error => {
              const details = await home.evaluate(() => ({
                path: location.pathname, hasId: new URLSearchParams(location.search).has('draftId'),
                tabs: JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))?.map(t => t.type),
              }));
              throw new Error(`Missing active draft: ${JSON.stringify(details)}`, { cause: error });
            });
        const newWorkspace = () => home.waitForFunction(() => document.querySelector(
          'main button[aria-haspopup] use[href="#opencode-v2-icon-branch-out"],' +
          'main button[aria-haspopup] use[href="#opencode-v2-icon-outline-worktree"]'));
        if (create) await newWorkspace();
        assert(await deliver('draftRoot', 'initial') === (create ? 'foreign' : 'accepted'),
          'New session resolved to the wrong checkout');
        if (!legacy && !create) {
          step = 'Solid worktree switch before tab persistence';
          await home.evaluate(snippets.commands.CycleLocation);
          assert(['foreign', 'retry'].includes(await deliver('draftRoot', 'switching')),
            'Context followed a stale worktree');
          await newWorkspace();
          await settle();
          assert(await deliver('draftRoot', 'changed') === 'foreign', 'Context followed the new worktree');
        }
        assert((await editor.innerText()).trim() === (create ? '' : 'from IDE'), 'Unexpected new draft contents');
        assert(!created, 'Opening a draft created a session or sent a prompt');
      } finally {
        await fresh.close();
      }
    }
  } catch (error) {
    throw new Error(`${step}: ${error.message}`, { cause: error });
  } finally {
    await context.close();
  }
}
