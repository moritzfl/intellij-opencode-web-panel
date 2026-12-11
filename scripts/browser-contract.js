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
  const identity = health?.healthy === true ? null : (await getJson('/api/info')) ?? (await getJson('/api/status'));
  const v2 = Number.isInteger(identity?.pid) && typeof identity?.version === 'string';
  const version = v2 ? identity.version.match(/(\d+)\.(\d+)\.(\d+)/) : null;
  const usesProjectIds = version && (Number(version[1]) > 2 || Number(version[2]) >= 2);
  const isAtLeast25 = version && (Number(version[1]) > 2 || Number(version[2]) >= 5);
  const seed = usesProjectIds ? snippets.seedProjectIds : snippets.seed;
  const normalizeTempPath = value => value.replace(/^\/private(?=\/var\/)/, '');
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
    const imported = await page.request.post(`${origin}/api/experimental/session/import`, {
      headers: { Authorization: authorization },
      data: {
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
            }, { type: 'text', text: 'Fixture complete. See `src/Main.kt`:L1, `Dockerfile` and `example/Tool.java`:99–109.' }],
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
  await composer.evaluate(input => {
    input.focus(); document.execCommand('insertText', false, 'before OLD after');
    const range = document.createRange(); range.setStart(input.firstChild, 7); range.setEnd(input.firstChild, 10);
    getSelection().removeAllRanges(); getSelection().addRange(range);
  });
  await page.evaluate(snippets.capturePaste);
  await page.evaluate(snippets.paste);
  assert(await page.evaluate(() => window.__pasteResult) === 'accepted', 'Clipboard paste was not acknowledged');
  assert((await composer.textContent()).replace(/\u200b/g, '') === 'before NEW after', 'Clipboard paste lost its selection');
  await page.evaluate(snippets.capturePaste);
  await composer.evaluate(input => input.blur());
  await page.evaluate(snippets.nativePaste);
  assert(await page.evaluate(() => window.__pasteResult) === 'stale', 'Unavailable clipboard replayed into a changed destination');
  await composer.focus();
  await page.evaluate(snippets.capturePaste);
  await page.evaluate(snippets.nativePaste);
  assert(await page.evaluate(() => window.__pasteResult) === 'native', 'Unavailable clipboard did not request native fallback');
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
    await sessionRow.hover();
    const preview = home.locator('[data-opencode-intellij-path-preview]');
    await preview.waitFor();
    const previewPath = await preview.locator('[data-slot="detail"]').textContent();
    assert(normalizeTempPath(previewPath) === normalizeTempPath(workspace), 'Home hover lost the session directory');
    assert(await preview.locator('[data-slot="title"]').textContent() === session.title, 'Home hover lost the session title');
    const search = home.locator('input[aria-controls="home-session-search-results"]');
    await search.fill('before OLD after');
    await search.evaluate(input => input.setSelectionRange(7, 10));
    await home.evaluate(snippets.capturePaste);
    await home.evaluate(snippets.paste);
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
      await preview.waitFor();
      const resultPath = await preview.locator('[data-slot="detail"]').textContent();
      assert(normalizeTempPath(resultPath) === normalizeTempPath(workspace), 'Home search hover lost its session directory');
    }
    await home.close();

    // OpenCode 2.x drops agent and model from the response line below 768px; the panel adds them back.
    const metaLabel = () => {
      const meta = document.querySelector('[data-slot="text-part-meta"]');
      return meta && { text: meta.textContent, label: meta.getAttribute('data-opencode-intellij-response-model') };
    };
    const countMessageRequests = () => {
      window.__messageRequests = 0;
      const original = window.fetch;
      window.fetch = function(input) {
        const url = typeof input === 'string' ? input : (input && input.url) || '';
        if (/\/api\/session\/[^/]+\/message\/[^/?]+/.test(new URL(url, location.href).pathname)) window.__messageRequests += 1;
        return original.apply(this, arguments);
      };
    };
    for (const early of [true, false]) {
      const narrowContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, viewport: { width: 700, height: 900 },
      });
      const narrow = await narrowContext.newPage();
      await narrow.addInitScript(countMessageRequests);
      await narrow.addInitScript(seed);
      if (early) await narrow.addInitScript(snippets.responseModel);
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
      }
      await narrow.setViewportSize({ width: 1300, height: 900 });
      await narrow.waitForFunction(() => {
        const meta = document.querySelector('[data-slot="text-part-meta"]');
        return meta && meta.textContent.includes('test') && !meta.hasAttribute('data-opencode-intellij-response-model');
      }).catch(async () => { throw new Error('Wide response line repeated the model: ' + JSON.stringify(await narrow.evaluate(metaLabel))); });
      await narrowContext.close();
    }
  }
  await page.evaluate(() => { window.__fileCalls = []; window.__codeCalls = []; window.__diffCalls = []; window.__chunkCalls = []; });
  await page.evaluate(snippets.diffs);
  await page.evaluate(snippets.files);
  await page.evaluate(snippets.code);
  await page.evaluate(snippets.chunks);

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
    if (await group.count()) await group.click();
    const icon = page.locator('[data-slot="opencode-intellij-open-file"]').first();
    await icon.click();
    assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt' &&
      window.__fileCalls.at(-1)?.partID === 'call-contract-edit'), 'Dynamically rendered tool icon lost its file/part');
    await page.evaluate(() => { window.__fileCalls = []; });
    // Exercise real file-tree rows and Markdown rendered from a real workspace file.
    // CLI 2.2.5 moved the review panel into the side-pane tab bar: the toggle opens the pane and
    // the Review action creates the tab. Earlier 2.x opens the panel directly.
    if (isAtLeast25) await page.evaluate(snippets.dispatchReview);
    else await page.locator('[data-slot="session-review-toggle"]').click();
    await page.waitForTimeout(500);
    if (!(await page.locator('[data-slot="session-review-v2-sidebar"]').count())) {
      const reviewAction = page.locator('[role="tabpanel"] button:has(use[href="#opencode-v2-icon-review"])');
      if (await reviewAction.count()) await reviewAction.first().click();
    }
    await page.locator('[data-slot="session-review-v2-file-name"]').waitFor();
    await page.locator('[data-slot="session-review-v2-file-name"]').click({ modifiers: ['Alt'] });
    assert(await page.evaluate(() => window.__diffCalls.at(-1)?.vcsMode === 'working'), 'Preview header did not open working-tree diff');
    const mode = page.locator('[data-slot="session-review-v2-sidebar-header"] [data-component="select-v2"]');
    await mode.click();
    await page.locator('[data-slot="select-v2-listbox"] [data-key="branch"]').click();
    await page.waitForFunction(() => document.querySelector('[data-opencode-intellij-review-mode="branch"]'))
      .catch(() => { throw new Error('Review mode did not follow mouse selection'); });
    await page.locator('[data-slot="session-review-v2-file-name"]').click({ modifiers: ['Alt'] });
    assert(await page.evaluate(() => window.__diffCalls.at(-1)?.vcsMode === 'branch'), 'Selected branch mode was lost');
    await mode.press('Enter');
    // Kobalte transfers focus after opening; sending Home before that loses the key.
    await page.waitForFunction(() => document.querySelector('[data-slot="select-v2-listbox"]')?.contains(document.activeElement));
    await page.keyboard.press('Home');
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
    // CLI 2.2.5 replaced the DOM file tree with a virtualized pierre web component (open shadow
    // root, no data-path rows), so the plugin cannot intercept its rows; plain clicks must reach
    // the component and preview the file. Older 2.x keeps data-path rows.
    const pierreTree = page.locator('file-tree-container');
    if (await pierreTree.count()) {
      const tree = pierreTree.first();
      await tree.getByText('src', { exact: true }).first().click();
      await tree.getByText('Main.kt', { exact: true }).first().waitFor();
      assert(await page.evaluate(() => window.__fileCalls.length === 0), 'Plain directory click was intercepted');
      await tree.getByText('README.md', { exact: true }).first().click();
      await page.locator('[data-component="markdown"] a[data-local-link="src/Main.kt"]').waitFor();
      assert(await page.evaluate(() => window.__fileCalls.length === 0), 'Plain file preview was intercepted');
    } else {
      const folder = page.locator('[data-slot="file-tree-v2-row"][data-path="src"]');
      await folder.click();
      await page.locator('[data-slot="file-tree-v2-row"][data-path="src/Main.kt"]').waitFor();
      assert(await page.evaluate(() => window.__fileCalls.length === 0), 'Plain directory click was intercepted');
      await page.locator('[data-slot="file-tree-v2-row"][data-path="README.md"]').click();
      await page.locator('[data-component="markdown"] a[data-local-link="src/Main.kt"]').waitFor();
      assert(await page.evaluate(() => window.__fileCalls.length === 0), 'Plain file preview was intercepted');
    }
    await page.locator('[data-component="markdown"] a[data-local-link="src/Main.kt"]').click();
    assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt'), 'Semantic Markdown file link was ignored');
    const absolute = page.locator('[data-component="markdown"] a[data-local-link="/src/Main.kt"]');
    await absolute.focus();
    await absolute.press('Enter');
    assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === '/src/Main.kt'), 'Keyboard/root-relative Markdown link was ignored');
    if (!(await pierreTree.count())) {
      await page.locator('[data-slot="file-tree-v2-row"][data-path="src/Main.kt"]').click({ modifiers: ['Alt'] });
      assert(await page.evaluate(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt'), 'Modified file-tree click was ignored');
    }
  }

  // Compatibility canaries on the real page: older Markdown hrefs and future SPA routes.
  // These supplement the native V2 DOM checks, rather than substituting a synthetic page.
  // The file handler ignores a repeated href for 750ms (double-delivery guard); let the last
  // real click expire before replaying the same paths.
  await page.waitForTimeout(800);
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
}
