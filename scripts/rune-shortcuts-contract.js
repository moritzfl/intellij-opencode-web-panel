// Exercise the exported IDE dispatchers against Rune's real editor, including its shared textarea.
async (page, { origin, workspace, authorization, snippets }) => {
  const commands = snippets.runeCommands;
  for (const [platform, chord] of [['MacIntel', 'alt'], ['Win32', 'ctrl+alt']]) {
    for (const width of [1500, 480]) {
      const context = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, serviceWorkers: 'block',
        viewport: { width, height: 980 }, locale: 'en-US',
      });
      const tab = await context.newPage();
      let step = 'startup';
      let submitted = false;
      try {
        const response = await context.request.post(origin + '/api/session', {
          data: { title: 'Shortcut fixture', location: { directory: workspace } },
        });
        if (!response.ok()) throw new Error(`Session fixture: ${response.status()}`);
        const { id } = (await response.json()).data;
        await tab.route(/\/api\/session\/[^/]+\/prompt(?:_async)?(?:\?|$)/, route => {
          submitted = true;
          return route.abort();
        });
        await tab.addInitScript(({ platform, chord }) => {
          Object.defineProperty(navigator, 'platform', { get: () => platform });
          Object.defineProperty(navigator, 'userAgentData', { get: () => undefined });
          localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({ keybinds: {
            'model.choose': `${chord}+1`, 'settings.open': `${chord}+j`,
            'command.palette': `${chord}+q`, 'sessions.search': `${chord}+s`,
            'file.open': `${chord}+f`, 'mcp.toggle': `${chord}+m`, 'review.toggle': `${chord}+h`,
            'session.search': `${chord}+i`, 'model.variant.cycle': `${chord}+e`,
          } }));
        }, { platform, chord });
        await tab.goto(`${origin}/?session=${id}&directory=${encodeURIComponent(workspace)}`);
        tab.setDefaultTimeout(7000);
        await tab.waitForFunction(() => document.activeElement?.matches('textarea[enterkeyhint="send"]:not([inert])') &&
          document.querySelector('#composer[role="form"]'), null, { timeout: 30000 });
        await tab.keyboard.type('draft');
        await tab.waitForFunction(() => document.activeElement.value === 'draft');
        await tab.keyboard.press('Shift+ArrowLeft');
        const selected = async () => {
          await tab.waitForFunction(() => {
            const field = document.activeElement;
            return field?.enterKeyHint === 'send' && field.value === 'draft' &&
              field.selectionStart === 4 && field.selectionEnd === 5;
          });
          if (submitted) throw new Error('Shortcut submitted a prompt');
        };
        await selected();
        const findVisible = visible => !document.querySelector('#find-split-loading') &&
          [...document.querySelectorAll('[data-rune-a11y] button')]
            .some(button => button._a11yPath?.endsWith('/find-actions/find-close')) === visible;
        const dialog = '[data-rune-a11y] [role="dialog"]';
        for (const [action, selector] of [
          ['ChooseModel', dialog], ['CommandPalette', '#switcher'], ['OpenFile', '#switcher'],
          ['SearchSessions', '#switcher'], ['ChooseMcp', '#mcp-dialog'], ['FindInSession', null],
        ]) {
          step = `open ${action}`;
          const form = await tab.locator('#composer').elementHandle();
          await tab.evaluate(commands[action]);
          if (selector) await tab.locator(selector).waitFor();
          else await tab.waitForFunction(findVisible, true);
          step = `dismiss ${action}`;
          await tab.keyboard.press('Escape');
          await tab.locator(dialog).waitFor({ state: 'detached' });
          if (!selector) await tab.waitForFunction(findVisible, false);
          await tab.locator('#composer').waitFor();
          step = `return to draft after ${action}`;
          // 2.6.0 destroys the whole form in a picker. Do not automatically focus a new owner.
          if (!await form.evaluate(el => el.isConnected)) await tab.evaluate(commands.FocusInput);
          await form.dispose();
          await selected();
        }

        step = 'ToggleReviewPanel';
        const toggle = () => tab.evaluate(commands.ToggleReviewPanel);
        if (width === 480) {
          const activeTab = suffix => tab.waitForFunction(suffix =>
            [...document.querySelectorAll('#narrow-view-tabs [aria-selected="true"]')]
              .some(el => el._a11yPath?.endsWith('/narrow-view-' + suffix)), suffix);
          await tab.waitForFunction(() => [...document.querySelectorAll('#narrow-view-tabs [role="tab"]')]
            .some(el => el._a11yPath?.endsWith('/narrow-view-review:changes')));
          await activeTab('session');
          await toggle();
          await activeTab('review:changes');
          await toggle();
          await activeTab('session');
        } else {
          await toggle();
          await tab.locator('#side-panel').waitFor();
          await toggle();
          await tab.locator('#side-panel').waitFor({ state: 'detached' });
        }
        await tab.locator('#composer').waitFor();
        await tab.evaluate(commands.FocusInput);
        await selected();

        // Even when the model offers no effort levels or Rune has no matching handler,
        // dispatch must leave the draft intact. Exercise stale bindings without reloading Rune.
        const changeBinding = spec => tab.evaluate(spec => {
          const key = 'opencode.global.dat:settings.v3';
          const settings = JSON.parse(localStorage.getItem(key));
          settings.keybinds['model.variant.cycle'] = spec;
          localStorage.setItem(key, JSON.stringify(settings));
        }, spec);
        if (platform === 'Win32') {
          step = 'unmatched Alt chord outside the prompt';
          await tab.locator('canvas[data-rune-canvas]').focus();
          await changeBinding('alt+j');
          await tab.evaluate(commands.CycleThinkingEffort);
          await tab.evaluate(commands.FocusInput);
          await selected();
        }
        for (const spec of [`${chord}+e`, 'j', `${chord}+space`, 'backspace', 'delete', 'mod+x',
          'left', 'up', 'home', 'enter', `${chord}+y ${chord}+z`, ...(platform === 'MacIntel' ? ['ctrl+k'] : [])]) {
          step = `CycleThinkingEffort ${spec}`;
          await changeBinding(spec);
          await tab.evaluate(commands.CycleThinkingEffort);
          await selected();
        }
        step = 'typing after remaps';
        await tab.keyboard.type('y');
        await tab.waitForFunction(() => document.activeElement.value === 'drafy');
        step = 'OpenSettings';
        await tab.evaluate(commands.OpenSettings);
        await tab.waitForFunction(() => new URLSearchParams(location.search).has('settings'));
        if (submitted) throw new Error('Shortcut submitted a prompt');
      } catch (error) {
        const state = await tab.evaluate(() => ({
          focus: document.activeElement?.tagName, hint: document.activeElement?.enterKeyHint,
          text: document.activeElement?.value, selection: [document.activeElement?.selectionStart,
            document.activeElement?.selectionEnd], dialog: document.querySelector('[role="dialog"]')?.id,
          side: !!document.querySelector('#side-panel'),
        }));
        throw new Error(`${platform}/${width} ${step}: ${error.message} ${JSON.stringify({ ...state, submitted })}`);
      } finally { await context.close(); }
    }
  }
}
