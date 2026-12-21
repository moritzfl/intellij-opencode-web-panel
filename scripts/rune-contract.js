async (page, { origin, workspace, fileWorkspace, fileSpecialNames, fileNestedSpecialName, authorization, snippets, paintedLinks, buttonPoint, suite }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  let step = 'setup';
  const hoverElement = async (page, locator) => {
    let lastError;
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        await locator.waitFor({ state: 'visible', timeout: 30000 });
        const point = await locator.evaluate(async element => {
          let previous = element.getBoundingClientRect();
          let stableFrames = 0;
          for (let frame = 0; frame < 20; frame++) {
            await new Promise(resolve => requestAnimationFrame(resolve));
            if (!element.isConnected) throw new Error('Rune hover target detached during layout');
            const current = element.getBoundingClientRect();
            if (current.x === previous.x && current.y === previous.y &&
                current.width === previous.width && current.height === previous.height) {
              stableFrames++;
              if (stableFrames >= 2) {
                return [current.left + current.width / 2, current.top + current.height / 2];
              }
            } else {
              stableFrames = 0;
            }
            previous = current;
          }
          throw new Error('Rune hover target did not stabilize');
        });
        await page.mouse.move(...point);
        await page.waitForTimeout(50);
        const current = await locator.evaluate(element => {
          const rect = element.getBoundingClientRect();
          return [rect.left + rect.width / 2, rect.top + rect.height / 2];
        });
        if (Math.abs(current[0] - point[0]) <= 1 && Math.abs(current[1] - point[1]) <= 1) return;
        lastError = new Error(`Rune hover target moved after pointer delivery: ${point} -> ${current}`);
      } catch (error) {
        lastError = error;
      }
    }
    throw lastError || new Error('Rune hover target did not stabilize');
  };
  const hoverResponseLabel = async (page, source, label) => {
    let lastError;
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        await hoverElement(page, source);
        await label.waitFor({ state: 'attached', timeout: 15000 });
        if (await label.isVisible()) return;
        // The label is positioned four pixels right of its Copy response anchor. Its hover
        // region includes that anchor plus a four-pixel margin, even while the label is hidden.
        const point = await label.evaluate(element => {
          const rect = element.getBoundingClientRect();
          return [rect.left - 2, rect.top + rect.height / 2];
        });
        await page.mouse.move(...point);
        await label.waitFor({ state: 'visible', timeout: 3000 });
        return;
      } catch (error) {
        lastError = error;
      }
    }
    throw lastError || new Error('Rune response label did not enter its hover region');
  };
  const visibleTextPoint = async (page, search, length = search.length) => page.evaluate(({ search, length }) => {
    const root = document.querySelector('[data-rune-a11y]');
    if (!root) throw new Error('Rune accessibility mirror is missing');
    if (!search) throw new Error('Visible text search must not be empty');
    const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
    while (walker.nextNode()) {
      const node = walker.currentNode;
      const text = node.nodeValue || '';
      const parent = node.parentElement;
      const style = parent ? getComputedStyle(parent) : null;
      if (style && (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse')) {
        continue;
      }
      const clips = [{ left: 0, top: 0, right: innerWidth, bottom: innerHeight }];
      let hidden = false;
      for (let ancestor = parent; ancestor; ancestor = ancestor.parentElement) {
        const parentStyle = getComputedStyle(ancestor);
        if (parentStyle.display === 'none') { hidden = true; break; }
        if (!/(?:auto|scroll|hidden|clip|overlay)/.test(
          [parentStyle.overflow, parentStyle.overflowX, parentStyle.overflowY].join(' '))) continue;
        clips.push(ancestor.getBoundingClientRect());
      }
      if (hidden) continue;
      let at = text.indexOf(search);
      while (at >= 0) {
        const range = document.createRange();
        range.setStart(node, at); range.setEnd(node, at + length);
        const rect = Array.from(range.getClientRects()).map(current => clips.reduce((result, clip) => ({
          left: Math.max(result.left, clip.left), top: Math.max(result.top, clip.top),
          right: Math.min(result.right, clip.right), bottom: Math.min(result.bottom, clip.bottom),
          width: Math.min(result.right, clip.right) - Math.max(result.left, clip.left),
          height: Math.min(result.bottom, clip.bottom) - Math.max(result.top, clip.top),
        }), current)).find(current => current.width > 0 && current.height > 0);
        if (rect) return [rect.left + rect.width / 2, rect.top + rect.height / 2];
        at = text.indexOf(search, at + search.length);
      }
    }
    throw new Error(`Visible text not found: ${search}`);
  }, { search, length });
  const responseModelRefreshScript = snippets.runeResponseModel.replace(
    'refresh().catch(() => {});',
    'refresh().then(() => { window.__contractOverlayRefreshes = ' +
      '(window.__contractOverlayRefreshes || 0) + 1; }).catch(() => {});',
  );
  assert(responseModelRefreshScript !== snippets.runeResponseModel,
    'Rune response refresh instrumentation did not bind to the production script');
  const appendSyntheticReply = async (page, text, sourceText = 'Plain response.') => {
    await page.evaluate(({ text, sourceText }) => {
      const root = document.querySelector('[data-rune-a11y]');
      const source = [...root.querySelectorAll('p')].filter(element => element.textContent === sourceText).at(-1);
      if (!source) throw new Error('Synthetic reply source is missing');
      const rect = source.getBoundingClientRect();
      const copyVisible = (element) => {
        for (let current = element; current; current = current.parentElement) {
          if (current.inert || current.getAttribute('aria-hidden') === 'true' ||
              current.getAttribute('aria-disabled') === 'true') return false;
          const style = getComputedStyle(current);
          if (style.display === 'none' || style.visibility === 'hidden' ||
              style.visibility === 'collapse' || style.opacity === '0') return false;
        }
        return true;
      };
      const candidates = [...root.querySelectorAll('button')].filter(element => {
        if (!copyVisible(element) || element.hasAttribute('aria-expanded') ||
            element.hasAttribute('aria-haspopup')) return false;
        const other = element.getBoundingClientRect();
        return other.width >= 12 && other.width <= 32 && Math.abs(other.width - other.height) <= 2 &&
          other.top >= rect.bottom - 4 && other.top <= rect.bottom + 80 &&
          other.left >= rect.left - 8 && other.left <= rect.right + 8;
      });
      const identified = candidates.filter(element =>
        element._a11yPath?.endsWith('/actions/copy') === true);
      const copy = identified.length === 1 ? identified[0] :
        candidates.length === 1 && !candidates[0]._a11yPath ? candidates[0] : null;
      if (!copy) throw new Error('Synthetic reply Copy anchor is missing or ambiguous');
      const parent = copy.parentElement;
      const left = parseFloat(copy.style.left) || 20;
      const top = (parseFloat(copy.style.top) || 0) + 40;
      const part = document.createElement('p');
      part.textContent = text;
      part.style.cssText = `position:absolute;left:${left}px;top:${top}px;width:300px;height:24px;` +
        'margin:0;padding:0;border:0;pointer-events:none;';
      parent.appendChild(part);
      const secondCopy = copy.cloneNode(true);
      secondCopy.style.left = `${left}px`;
      secondCopy.style.top = `${top + 32}px`;
      parent.appendChild(secondCopy);
      window.__lastSyntheticPart = part;
      if (text === 'Second plain response.') window.__secondPlainPart = part;
    }, { text, sourceText });
  };
  const context = await page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
  });
  const errors = [];
  try {
    const rune = await context.newPage();
    rune.on('pageerror', error => errors.push(error.message));
    const created = await rune.request.post(`${origin}/api/session`, {
      data: { title: 'Rune contract', location: { directory: workspace } },
    });
    assert(created.ok(), `Rune session creation failed: ${created.status()}`);
    const session = (await created.json()).data;
    const suffix = Date.now().toString(36);
    const id = session.id + 'rune' + suffix;
    const userID = `msg_rune_user_${suffix}`;
    const editID = `call_rune_edit_${suffix}`;
    const writeID = `call_rune_write_${suffix}`;
    const patchID = `call_rune_patch_${suffix}`;
    const now = Date.now();
    const patch = (file, text) => `--- a/${file}\n+++ b/${file}\n@@ -1 +1 @@\n-old\n+${text}\n`;
    const tool = (toolID, name, path, text) => ({
      type: 'tool', id: toolID, name, time: { created: now + 1, completed: now + 2 },
      state: { status: 'completed', input: { path }, content: [{ type: 'text', text: 'Updated.' }],
        metadata: { files: [{ file: path, additions: 1, deletions: 1, status: 'modified', patch: patch(path, text) }] } },
    });
    const imported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { location: { directory: workspace }, info: { ...session, id, title: 'Rune diff contract' }, messages: [
        { id: userID, type: 'user', text: 'Rune fixture', time: { created: now } },
        { id: `msg_rune_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test', variant: 'high' }, finish: 'stop',
          time: { created: now + 1, completed: now + 2 }, snapshot: { files: ['src/Main.kt', 'README.md'] },
          content: [tool(editID, 'edit', 'src/Main.kt', 'edit'), tool(writeID, 'write', 'README.md', 'write'),
            tool(patchID, 'patch', 'src/Main.kt', 'patch'), { type: 'text', text: 'Rune complete. [Main.kt](src/Main.kt) [absolute](/src/Main.kt) [external](https://example.com) [lines](src/Main.kt#L2-L3), and src/Main.kt:L1.' },
            { type: 'text', text: 'Plain response.' }] },
        { id: `msg_rune_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 3 } },
      ] },
    });
    assert(imported.ok(), `Rune transcript import failed: ${await imported.text()}`);
    // Each group uses a fresh transcript and only imports the fixtures it needs. Keep
    // commands bounded on CI machines that compile Rune's Wasm for every context.
    const modifierID = session.id + 'modifier' + suffix;
    const modifierUserID = `msg_modifier_user_${suffix}`;
    const modifierEditID = `call_modifier_edit_${suffix}`;
    const modifierWriteID = `call_modifier_write_${suffix}`;
    const modifierPatchID = `call_modifier_patch_${suffix}`;
    if (suite === 'rune-modifiers' || suite === 'rune-keyboard') {
      const modifierImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
        data: { location: { directory: workspace }, info: { ...session, id: modifierID, title: 'Rune modifier contract' }, messages: [
          { id: modifierUserID, type: 'user', text: 'Modifier fixture', time: { created: now + 50 } },
          { id: `msg_modifier_assistant_${suffix}`, type: 'assistant', agent: 'build',
            model: { providerID: 'test', id: 'test' }, time: { created: now + 51, completed: now + 52 },
            snapshot: { files: ['src/Edit.kt', 'README.md', 'src/Patch.kt'] },
            content: [tool(modifierEditID, 'edit', 'src/Edit.kt', 'edit'),
              tool(modifierWriteID, 'write', 'README.md', 'write'),
              tool(modifierPatchID, 'patch', 'src/Patch.kt', 'patch'),
              { type: 'text', text: 'Modifier response. [Edit.kt](src/Edit.kt)' }] },
          { id: `msg_modifier_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 53 } },
        ] },
      });
      assert(modifierImported.ok(), `Rune modifier transcript import failed: ${await modifierImported.text()}`);
      if (suite === 'rune-keyboard') {
        await runDispatchContractSuite();
        await runHeldPhysicalExternalSuite();
        await runHeldPhysicalKeyboardTransitionSuite();
        await runKeyboardLinkSuite();
        await runKeyboardMirrorSuite();
        await runKeyboardEdgeSuite();
        await runComposerKeyboardSuite();
        return;
      }
      await runModifierSuite('MacIntel', 'Meta', 'Control');
      await runModifierSuite('Linux x86_64', 'Control', 'Meta');
      await runModifierLinkSuite('MacIntel', 'Meta', 'Control');
      await runModifierLinkSuite('Linux x86_64', 'Control', 'Meta');
      await runLinkProvenanceSuite();
      await runScriptedExternalSuite();
      await runExternalGestureSuite();
      return;
    }
    const duplicateID = session.id + 'duplicate' + suffix;
    const duplicateImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: duplicateID, title: 'Rune duplicate response' }, messages: [
        { id: `msg_duplicate_user_${suffix}`, type: 'user', text: 'Duplicate fixture', time: { created: now + 10 } },
        { id: `msg_duplicate_assistant_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 11, completed: now + 12 },
          content: [{ type: 'text', text: 'Plain response.' }] },
        { id: `msg_duplicate_assistant_b_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 13, completed: now + 14 },
          content: [{ type: 'text', text: 'Plain response.' }] },
      ] },
    });
    assert(duplicateImported.ok(), `Rune duplicate transcript import failed: ${await duplicateImported.text()}`);
    const boundaryID = session.id + 'boundary' + suffix;
    const boundaryImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: boundaryID, title: 'Rune boundary fixture' }, messages: [
        { id: `msg_boundary_user_${suffix}`, type: 'user', text: 'Boundary fixture', time: { created: now - 40_000 } },
        { id: `msg_boundary_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 39_000, firstToken: now - 38_000, streamed: now - 37_000, completed: now - 36_000 },
          tokens: { input: 0, output: 10_000, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'Before shell.' }] },
        { id: `msg_boundary_shell_${suffix}`, type: 'shell', shellID: `sh_boundary_${suffix}`,
          command: 'echo boundary', status: 'exited', time: { created: now - 35_000, completed: now - 34_000 } },
        { id: `msg_boundary_b_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 33_000, firstToken: now - 32_000, streamed: now - 31_000, completed: now - 30_000 },
          tokens: { input: 0, output: 10_000, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'After shell.' }] },
        { id: `msg_boundary_restart_${suffix}`, type: 'synthetic', text: 'restart',
          metadata: { kind: 'restart' }, time: { created: now - 29_000 } },
        { id: `msg_boundary_c_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 28_000, firstToken: now - 27_000, streamed: now - 26_000, completed: now - 25_000 },
          tokens: { input: 0, output: 20, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'After restart.' }] },
        { id: `msg_boundary_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 24_000 } },
      ] },
    });
    assert(boundaryImported.ok(), `Rune boundary transcript import failed: ${await boundaryImported.text()}`);
    const shellBoundaryID = session.id + 'shellboundary' + suffix;
    const shellBoundaryImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: shellBoundaryID, title: 'Rune shell-final fixture' }, messages: [
        { id: `msg_shell_user_${suffix}`, type: 'user', text: 'Shell final fixture', time: { created: now - 40_000 } },
        { id: `msg_shell_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 39_000, firstToken: now - 38_000, streamed: now - 37_000, completed: now - 36_000 },
          tokens: { input: 0, output: 10_000, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'Before shell.' }] },
        { id: `msg_shell_shell_${suffix}`, type: 'shell', shellID: `sh_shell_${suffix}`,
          command: 'echo shell', status: 'exited', time: { created: now - 35_000, completed: now - 34_000 } },
        { id: `msg_shell_b_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 33_000, firstToken: now - 32_000, streamed: now - 31_000, completed: now - 30_000 },
          tokens: { input: 0, output: 10_000, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'After shell.' }] },
        { id: `msg_shell_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 24_000 } },
      ] },
    });
    assert(shellBoundaryImported.ok(), `Rune shell-final transcript import failed: ${await shellBoundaryImported.text()}`);
    const syntheticBoundaryID = session.id + 'syntheticboundary' + suffix;
    const syntheticBoundaryImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: syntheticBoundaryID, title: 'Rune synthetic-final fixture' }, messages: [
        { id: `msg_synthetic_user_${suffix}`, type: 'user', text: 'Synthetic final fixture', time: { created: now - 40_000 } },
        { id: `msg_synthetic_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 39_000, firstToken: now - 38_000, streamed: now - 37_000, completed: now - 36_000 },
          tokens: { input: 0, output: 10_000, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'Before restart.' }] },
        { id: `msg_synthetic_restart_${suffix}`, type: 'synthetic', text: 'restart',
          metadata: { kind: 'restart' }, time: { created: now - 29_000 } },
        { id: `msg_synthetic_c_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now - 28_000, firstToken: now - 27_000, streamed: now - 26_000, completed: now - 25_000 },
          tokens: { input: 0, output: 20, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'After restart.' }] },
        { id: `msg_synthetic_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 24_000 } },
      ] },
    });
    assert(syntheticBoundaryImported.ok(), `Rune synthetic-final transcript import failed: ${await syntheticBoundaryImported.text()}`);
    const reasoningID = session.id + 'reasoning' + suffix;
    const reasoningImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: reasoningID, title: 'Rune reasoning footer fixture' }, messages: [
        { id: `msg_reasoning_user_hidden_${suffix}`, type: 'user', text: 'Hidden reasoning fixture', time: { created: now - 40_000 } },
        { id: `msg_reasoning_hidden_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' },
          time: { created: now - 39_000, firstToken: now - 38_000, streamed: now - 37_000, completed: now - 36_000 },
          tokens: { input: 0, output: 0, reasoning: 100, cache: { read: 0, write: 0 } },
          content: [{ type: 'reasoning', text: 'short' }, { type: 'text', text: 'Hidden reasoning.' }] },
        { id: `msg_reasoning_idle_hidden_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 35_000 } },
        { id: `msg_reasoning_user_visible_${suffix}`, type: 'user', text: 'Visible reasoning fixture', time: { created: now - 30_000 } },
        { id: `msg_reasoning_visible_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' },
          time: { created: now - 29_000, firstToken: now - 28_000, streamed: now - 27_000, completed: now - 26_000 },
          tokens: { input: 0, output: 0, reasoning: 10, cache: { read: 0, write: 0 } },
          content: [{ type: 'reasoning', text: 'This reasoning is visible.' }, { type: 'text', text: 'Visible reasoning.' }] },
        { id: `msg_reasoning_idle_visible_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 25_000 } },
        { id: `msg_reasoning_user_equal_${suffix}`, type: 'user', text: 'Threshold equality fixture', time: { created: now - 20_000 } },
        { id: `msg_reasoning_equal_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' },
          time: { created: now - 19_000, firstToken: now - 18_000, streamed: now - 16_000, completed: now - 15_000 },
          tokens: { input: 0, output: 6_000, reasoning: 0, cache: { read: 0, write: 0 } },
          content: [{ type: 'text', text: 'Threshold equality.' }] },
        { id: `msg_reasoning_idle_equal_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 14_000 } },
        { id: `msg_reasoning_user_legacy_${suffix}`, type: 'user', text: 'Legacy reasoning fixture', time: { created: now - 10_000 } },
        { id: `msg_reasoning_legacy_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' },
          time: { created: now - 9_000, firstToken: now - 8_000, streamed: now - 7_000, completed: now - 6_000 },
          tokens: { input: 0, output: 0, reasoning: 100, cache: { read: 0, write: 0 } },
          content: [{ type: 'reasoning', text: 'short' }, { type: 'text', text: 'Legacy reasoning.' }] },
        { id: `msg_reasoning_idle_legacy_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now - 5_000 } },
      ] },
    });
    assert(reasoningImported.ok(), `Rune reasoning transcript import failed: ${await reasoningImported.text()}`);
    const busyID = session.id + 'busy' + suffix;
    const busyImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: busyID, title: 'Rune busy fixture',
        time: { ...session.time, busy: now + 20, idle: undefined } }, messages: [
        { id: `msg_busy_user_${suffix}`, type: 'user', text: 'Busy start', time: { created: now + 21 } },
        { id: `msg_busy_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 22, completed: now + 23 },
          content: [{ type: 'text', text: 'Busy response' }] },
        { id: `msg_busy_latest_${suffix}`, type: 'user', text: 'Busy fixture', time: { created: now + 24 } },
      ] },
    });
    assert(busyImported.ok(), `Rune busy transcript import failed: ${await busyImported.text()}`);
    const busyInfoResponse = await rune.request.get(`${origin}/api/session/${busyID}`);
    assert(busyInfoResponse.ok(), `Rune busy session was not readable: ${busyInfoResponse.status()}`);
    const busyMessagesResponse = await rune.request.get(`${origin}/api/session/${busyID}/message`);
    const busyMessagesBody = await busyMessagesResponse.text();
    assert(busyMessagesResponse.ok() && busyMessagesBody.includes('Busy fixture'),
      `Rune busy messages were not imported: ${busyMessagesBody}`);
    const secondID = session.id + 'second' + suffix;
    const secondImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: secondID, title: 'Rune second session' }, messages: [
        { id: `msg_second_user_${suffix}`, type: 'user', text: 'Second session fixture', time: { created: now + 30 } },
        { id: `msg_second_assistant_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 31, completed: now + 32 },
          content: [{ type: 'text', text: 'Second session response.' }] },
      ] },
    });
    assert(secondImported.ok(), `Rune second transcript import failed: ${await secondImported.text()}`);
    const modelFallbackID = session.id + 'modelfallback' + suffix;
    const modelFallbackImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { info: { ...session, id: modelFallbackID, title: 'Rune model fallback' }, messages: [
        { id: `msg_model_fallback_user_${suffix}`, type: 'user', text: 'Model fallback fixture', time: { created: now } },
        { id: `msg_model_fallback_tool_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test', variant: 'high' },
          time: { created: now + 1, completed: now + 2 },
          content: [tool(`call_model_fallback_${suffix}`, 'edit', 'src/Main.kt', 'edit')] },
        { id: `msg_model_fallback_reply_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: '', id: '' },
          time: { created: now + 3, completed: now + 1000 },
          content: [{ type: 'text', text: 'Model fallback response.' }] },
        { id: `msg_model_fallback_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 1001 } },
      ] },
    });
    assert(modelFallbackImported.ok(), `Rune model-fallback import failed: ${await modelFallbackImported.text()}`);
    const turnsID = session.id + 'turns' + suffix;
    const turnEditA = `call_turn_a_${suffix}`;
    const turnEditOld = `call_turn_old_${suffix}`;
    const turnEditNew = `call_turn_new_${suffix}`;
    const turnsImported = await rune.request.post(`${origin}/api/experimental/session/import`, {
      data: { location: { directory: workspace }, info: { ...session, id: turnsID, title: 'Rune turn ownership' }, messages: [
        { id: `msg_turn_user_a_${suffix}`, type: 'user', text: 'First turn', time: { created: now + 70 } },
        { id: `msg_turn_assistant_a_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 71, completed: now + 72 },
          content: [tool(turnEditA, 'edit', 'src/Main.kt', 'first'), { type: 'text', text: 'First turn response.' }] },
        { id: `msg_turn_idle_a_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 73 } },
        { id: `msg_turn_user_b_${suffix}`, type: 'user', text: 'Second turn', time: { created: now + 80 } },
        { id: `msg_turn_assistant_b_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 81, completed: now + 82 },
          content: [tool(turnEditOld, 'edit', 'src/Main.kt', 'old'), tool(turnEditNew, 'edit', `${workspace}/src/Main.kt`, 'new'),
            { type: 'text', text: 'Second turn response.' }] },
        { id: `msg_turn_idle_b_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 83 } },
      ] },
    });
    assert(turnsImported.ok(), `Rune turn-ownership transcript import failed: ${await turnsImported.text()}`);
    step = 'boot';
    await rune.goto(origin);
    await rune.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    // The original 2.6.0 Wasm build never loads chunk-loader.js. The boot document
    // opts into that module explicitly for builds with a split manifest.
    const splitBoot = await rune.evaluate(() =>
      JSON.parse(document.querySelector('script#page[type="application/json"]').textContent).split === true);
    const query = 'session=' + encodeURIComponent(id) + '&directory=' + encodeURIComponent(workspace);
    await rune.goto(`${origin}/?${query}`);
    const summary = rune.locator('[data-rune-a11y] button[aria-expanded]').filter({ hasText: 'Main.kt' })
      .filter({ hasText: 'README.md' }).first();
    await summary.waitFor({ timeout: 30000 });
    step = 'diff';
    await rune.evaluate(() => { window.__diffCalls = []; });
    await rune.evaluate(snippets.runeDiffs);
    assert(await rune.evaluate(() => window.__opencodeIntellijRuneDiffNavInstalled === true),
      'Rune diff adapter did not install');
    const waitDiffCalls = async (count, label) => {
      try {
        await rune.waitForFunction(expected => window.__diffCalls.length === expected, count,
          { timeout: 15000 });
      } catch (error) {
        const diagnostic = await rune.evaluate(() => ({
          calls: window.__diffCalls,
          url: location.href,
          text: document.body.innerText.slice(-3000),
          buttons: [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
            .map(button => ({
              text: button.textContent,
              expanded: button.getAttribute('aria-expanded'),
              rect: button.getBoundingClientRect().toJSON(),
            })),
        }));
        throw new Error(`${label}: ${error.message}; ${JSON.stringify(diagnostic)}`, { cause: error });
      }
    };
    await summary.click({ force: true });
    await waitDiffCalls(1, 'initial summary');
    let call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === '' && call?.partID === [editID, writeID, patchID].join(',') &&
      call?.frontend === 'rune-summary', `Rune summary target mismatch: ${JSON.stringify(call)}`);
    assert(await summary.getAttribute('aria-expanded') === 'false', 'Plain IDE click toggled the Rune summary');
    await summary.click({ modifiers: ['Alt'], force: true });
    assert(await rune.evaluate(() => window.__diffCalls.length) === 1,
      'Modified native summary expansion opened an IDE diff');
    const main = rune.getByRole('button', { name: 'src/Main.kt', exact: true }).first();
    const readme = rune.getByRole('button', { name: 'README.md', exact: true }).first();
    await main.waitFor();
    await main.click({ force: true });
    await waitDiffCalls(2, 'main file row');
    call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'src/Main.kt' && call?.partID === patchID &&
      call?.frontend === 'rune', `Rune repeated-edit target mismatch: ${JSON.stringify(call)}`);
    assert(await main.getAttribute('aria-expanded') === 'false', 'Plain IDE click toggled the Rune file row');
    await readme.click({ force: true });
    await waitDiffCalls(3, 'README file row');
    call = await rune.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.messageID === userID && call?.filePath === 'README.md' && call?.partID === writeID &&
      call?.frontend === 'rune', `Rune write target mismatch: ${JSON.stringify(call)}`);
    await main.click({ modifiers: ['Alt'], force: true });
    await rune.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
      .some(button => button.textContent === 'src/Main.kt' && button.getAttribute('aria-expanded') === 'true'),
      null, { timeout: 5000 });
    assert(await rune.evaluate(() => window.__diffCalls.length) === 3,
      'Modified native file-row expansion opened an IDE diff');
    step = 'read-disclosure';
    const readContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1000 },
    });
    const readPage = await readContext.newPage();
    try {
      await readPage.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await readPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await readPage.locator('[data-rune-a11y] button[aria-expanded]').first().waitFor({ timeout: 30000 });
      await readPage.evaluate(() => { window.__diffCalls = []; });
      await readPage.evaluate(snippets.runeDiffs);
      const injected = await readPage.evaluate(() => {
        const scroll = document.querySelector('[data-rune-scroll-content]');
        const anchors = [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
          .filter(button => button.closest('[data-rune-scroll-content]') &&
            button.getBoundingClientRect().width > 0 && button.getBoundingClientRect().height > 0);
        const anchor = anchors[0];
        if (!scroll || !anchor) return null;
        const anchorRect = anchor.getBoundingClientRect();
        const wrapper = document.createElement('div');
        wrapper.setAttribute('data-read-tool-wrapper', '');
        const button = document.createElement('button');
        button.type = 'button';
        button.setAttribute('aria-expanded', 'false');
        button.textContent = 'Read VeryLongReadFileName.kt';
        button.style.cssText = anchor.style.cssText;
        button.style.left = anchor.style.left;
        button.style.top = `${parseFloat(anchor.style.top || anchorRect.top) - 36}px`;
        button.style.width = anchor.style.width;
        button.style.height = anchor.style.height;
        wrapper.appendChild(button);
        anchor.parentElement.insertBefore(wrapper, anchor);
        const canvas = document.querySelector('canvas[data-rune-canvas]');
        window.__nativeReadToggles = 0;
        const listener = event => {
          const rect = button.getBoundingClientRect();
          if (event.clientX < rect.left || event.clientX > rect.right ||
              event.clientY < rect.top || event.clientY > rect.bottom) return;
          window.__nativeReadToggles++;
          button.setAttribute('aria-expanded', button.getAttribute('aria-expanded') === 'true' ? 'false' : 'true');
        };
        canvas.addEventListener('pointerdown', listener);
        window.__readNativeCleanup = () => {
          canvas.removeEventListener('pointerdown', listener);
          wrapper.remove();
        };
        const rect = button.getBoundingClientRect();
        return {
          x: rect.left + rect.width / 2, y: rect.top + rect.height / 2,
          parentID: button.parentElement?.id || '',
          inScrollContent: !!button.closest('[data-rune-scroll-content]'),
        };
      });
      assert(injected?.inScrollContent, 'Wrapped read disclosure fixture was not installed');
      await readPage.keyboard.down('Alt');
      await readPage.mouse.click(injected.x, injected.y);
      await readPage.keyboard.up('Alt');
      await readPage.waitForTimeout(500);
      const outcome = await readPage.evaluate(() => ({
        toggles: window.__nativeReadToggles,
        calls: window.__diffCalls,
        expanded: document.querySelector('[data-read-tool-wrapper] button')?.getAttribute('aria-expanded'),
      }));
      assert(outcome.toggles === 1 && outcome.calls.length === 0 && outcome.expanded === 'true',
        `Rune wrapped read disclosure was captured: ${JSON.stringify({ injected, outcome })}`);
    } finally {
      await readPage.evaluate(() => window.__readNativeCleanup?.()).catch(() => {});
      await readContext.close();
    }
    step = 'turn-ownership';
    const turnContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1000 },
    });
    const turnPage = await turnContext.newPage();
    await turnPage.goto(`${origin}/?session=${encodeURIComponent(turnsID)}&directory=${encodeURIComponent(workspace)}`);
    const turnSummaries = turnPage.locator('[data-rune-a11y] button[aria-expanded]')
      .filter({ hasText: /^Edited .*Main\.kt/ });
    await turnSummaries.first().waitFor({ timeout: 30000 });
    assert(await turnSummaries.count() === 2,
      `Rune repeated-turn summaries were not both visible: ${JSON.stringify(await turnPage.locator('[data-rune-a11y] button[aria-expanded]').allTextContents())}`);
    const firstSummary = `/timeline/c-${turnEditA}/#0/trigger`;
    const secondSummary = `/timeline/c-${turnEditOld}/#0/trigger`;
    const clickTurn = async (key, expand = false) => {
      const { x, y, expanded } = await buttonPoint(turnPage, key);
      assert(expanded === 'false', `Unexpected disclosure state for ${key}: ${expanded}`);
      if (expand) await turnPage.keyboard.down('Alt');
      try { await turnPage.mouse.click(x, y); }
      finally { if (expand) await turnPage.keyboard.up('Alt'); }
      if (expand) await turnPage.waitForFunction(key =>
        [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded="true"]')]
          .some(row => row._a11yPath?.endsWith(key)), key, { timeout: 5000 });
    };
    await turnPage.evaluate(() => { window.__diffCalls = []; });
    await turnPage.evaluate(snippets.runeDiffs);
    const waitTurnCalls = async (count, label) => {
      try {
        await turnPage.waitForFunction(expected => window.__diffCalls.length === expected, count, { timeout: 15000 });
      } catch (error) {
        const diagnostic = await turnPage.evaluate(() => ({
          calls: window.__diffCalls,
          buttons: [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')].map(element => ({
            text: element.textContent, expanded: element.getAttribute('aria-expanded'),
          })),
        }));
        throw new Error(`${label}: ${error.message}; ${JSON.stringify(diagnostic)}`);
      }
    };
    await clickTurn(firstSummary);
    await waitTurnCalls(1, 'first summary');
    let turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_a_${suffix}` && turnCall?.frontend === 'rune-summary',
      `Rune older summary resolved to the newest turn: ${JSON.stringify(turnCall)}`);
    await clickTurn(secondSummary);
    await waitTurnCalls(2, 'second summary');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_b_${suffix}`,
      `Rune second summary lost its clicked identity: ${JSON.stringify(turnCall)}`);
    await clickTurn(firstSummary, true);
    await clickTurn(`/head/tool-${turnEditA}`);
    await waitTurnCalls(3, 'first-turn file row');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_a_${suffix}` && turnCall?.partID === turnEditA,
      `Rune older file row used another turn's part: ${JSON.stringify(turnCall)}`);
    // Keep both turns open. Folding the first moves the second while its aria-expanded
    // change is already visible. The stable key distinguishes three identical row labels.
    await clickTurn(secondSummary, true);
    await clickTurn(`/head/tool-${turnEditOld}`);
    await waitTurnCalls(4, 'aliased file row');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_b_${suffix}` && turnCall?.partID === turnEditNew,
      `Rune canonical aliases did not preserve the newest equivalent call: ${JSON.stringify(turnCall)}`);
    await clickTurn(`/head/tool-${turnEditA}`);
    await waitTurnCalls(5, 'older row with both turns open');
    turnCall = await turnPage.evaluate(() => window.__diffCalls.at(-1));
    assert(turnCall?.messageID === `msg_turn_user_a_${suffix}` && turnCall?.partID === turnEditA,
      `Rune identical labels crossed turns: ${JSON.stringify(turnCall)}`);
    await turnContext.close();
    function reviewTreeVisible(page) {
      return page.evaluate(() => {
        const tree = document.querySelector('#review-tree-rows');
        if (!tree) return false;
        const rect = tree.getBoundingClientRect();
        const style = getComputedStyle(tree);
        return rect.width > 0 && rect.height > 0 && style.display !== 'none' && style.visibility === 'visible';
      });
    }
    async function openReviewPanel(page) {
      try {
        await page.evaluate(snippets.runeCommands.ToggleReviewPanel);
        await page.waitForFunction(() => {
          const tree = document.querySelector('#review-tree-rows');
          if (tree) {
            const rect = tree.getBoundingClientRect();
            const style = getComputedStyle(tree);
            if (rect.width > 0 && rect.height > 0 && style.display !== 'none' && style.visibility === 'visible') {
              return true;
            }
          }
          return [...document.querySelectorAll('[data-rune-a11y] button')].some(button =>
            button._a11yPath?.endsWith('/side-tab-review-changes') === true ||
            button._a11yPath?.endsWith('/side-launch-review-open') === true);
        }, null, { timeout: 15000 });
        if (!await reviewTreeVisible(page)) {
          const tab = await page.evaluateHandle(() => {
            const buttons = [...document.querySelectorAll('[data-rune-a11y] button')];
            return buttons.find(button => button._a11yPath?.endsWith('/side-tab-review-changes') === true) ||
              buttons.find(button => button._a11yPath?.endsWith('/side-launch-review-open') === true) || null;
          });
          const element = tab.asElement();
          if (!element) await tab.dispose();
          assert(element, 'Rune Review tab or launcher did not appear');
          await tab.evaluate(element => element.click());
          await tab.dispose();
        }
        await page.locator('#review-tree-rows').waitFor({ timeout: 15000 });
      } catch (error) {
        const diagnostic = await page.evaluate(() => ({
          url: location.href,
          text: document.body.innerText.slice(-3000),
          panel: !!document.querySelector('#side-panel'),
          tree: !!document.querySelector('#review-tree-rows'),
          buttons: [...document.querySelectorAll('[data-rune-a11y] button')].map(button => ({
            text: button.textContent,
            path: button._a11yPath || '',
            expanded: button.getAttribute('aria-expanded'),
            rect: button.getBoundingClientRect().toJSON(),
          })),
        }));
        throw new Error(`Rune Review panel did not open: ${error.message}; ${JSON.stringify(diagnostic)}`,
          { cause: error });
      }
    }
    function reviewScopeButton(page) {
      return page.waitForFunction(() => [...document.querySelectorAll('#side-panel button')]
        .find(button => button._a11yPath?.endsWith('/review-mode-btn')), null, { timeout: 8000 });
    }
    async function runModifierSuite(platform, primaryModifier, rejectedModifier) {
      step = `modifiers: ${platform} diff`;
      const modifierContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
        viewport: { width: 1500, height: 1000 },
      });
      await modifierContext.addInitScript({ content: `
        Object.defineProperty(navigator, 'platform', { configurable: true, get: () => ${JSON.stringify(platform)} });
        Object.defineProperty(navigator, 'userAgentData', { configurable: true, get: () => null });
      ` });
      const modifierPage = await modifierContext.newPage();
      try {
        assert(await modifierPage.evaluate(() => navigator.platform) === platform,
          `Rune modifier platform emulation failed for ${platform}`);
        await modifierPage.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
        await modifierPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        const modifierSummary = `/timeline/c-${modifierEditID}/#0/trigger`;
        await modifierPage.locator('[id^="scroll-ses_"] button[aria-expanded]').first().waitFor({ timeout: 30000 });
        await modifierPage.evaluate(() => { window.__diffCalls = []; });
        await modifierPage.evaluate(snippets.runeDiffs);
        await modifierPage.evaluate(() => {
          window.__releases = 0;
          window.__historyReads = 0;
          window.addEventListener('pointerup', event => {
            if (!event.defaultPrevented && event.target.matches('canvas[data-rune-canvas]')) window.__releases++;
          }, true);
          const original = window.fetch;
          window.fetch = function(input, init) {
            if (init?.redirect === 'error' && /\/message\?limit=50/.test(input.url || input)) window.__historyReads++;
            return original.apply(this, arguments);
          };
        });
        const point = key => buttonPoint(modifierPage, key);
        const counts = () => modifierPage.evaluate(() => ({
          calls: window.__diffCalls.slice(), releases: window.__releases, reads: window.__historyReads,
        }));
        const clickAndRead = async (key, down = '', up = down, between = '') => {
          const { x, y, expanded } = await point(key);
          const initial = await counts();
          const before = initial.calls.length;
          const label = `${platform} ${down || 'plain'}→${between ? between + '→' : ''}${up || 'plain'} ${key}`;
          await modifierPage.mouse.move(x, y);
          if (down) await modifierPage.keyboard.down(down);
          await modifierPage.mouse.down();
          if (between) await modifierPage.keyboard.press(between);
          if (down !== up) {
            if (down) await modifierPage.keyboard.up(down);
            if (up) await modifierPage.keyboard.down(up);
          }
          await modifierPage.mouse.up();
          if (up) await modifierPage.keyboard.up(up);
          if (!down && !up && !between) {
            try {
              await modifierPage.waitForFunction(count => window.__diffCalls.length >= count,
                before + 1, { timeout: 15000 });
            } catch (error) {
              const diagnostic = await modifierPage.evaluate(() => ({
                calls: window.__diffCalls,
                releases: window.__releases,
                reads: window.__historyReads,
                buttons: [...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')]
                  .map(button => ({ key: button._a11yPath, y: button.getBoundingClientRect().y,
                    expanded: button.getAttribute('aria-expanded') })),
                url: location.href,
              }));
              throw new Error(`${label}: callback timeout ${JSON.stringify({ x, y, initial, diagnostic })}`, { cause: error });
            }
          } else if (key === modifierSummary && down === 'Alt' && up === 'Alt') {
            await modifierPage.waitForFunction(({ key, expanded }) =>
              [...document.querySelectorAll('[id^="scroll-ses_"] button[aria-expanded]')]
                .some(row => row._a11yPath?.endsWith(key) && row.getAttribute('aria-expanded') !== expanded),
            { key, expanded }, { timeout: 5000 });
          }
          // A native Control-click can put Rune's context menu in front of the canvas.
          if (down || up || between) await modifierPage.keyboard.press('Escape');
          const after = await point(key);
          const { releases, reads, calls } = await counts();
          if (down || up || between) {
            assert(releases === initial.releases + 1 && reads === initial.reads && calls.length === before,
              `${label}: modified gesture did not stay native ${JSON.stringify({ initial, releases, reads, calls })}`);
          } else {
            assert(releases === initial.releases && calls.length === before + 1 && after.expanded === expanded,
              `${label}: expected exactly one IDE delivery and no native release`);
          }
          return { call: calls.at(-1), expanded: after.expanded };
        };
        for (const modifier of ['Alt', primaryModifier, rejectedModifier]) {
          await clickAndRead(modifierSummary, modifier);
        }
        const counted = await clickAndRead(modifierSummary);
        assert(counted.call?.messageID === modifierUserID &&
          counted.call?.partID === [modifierEditID, modifierWriteID, modifierPatchID].join(',') &&
          counted.call?.frontend === 'rune-summary',
        `${platform} counted edit group lost its call IDs: ${JSON.stringify(counted)}`);
        if (counted.expanded !== 'true') await clickAndRead(modifierSummary, 'Alt');
        for (const target of [
          { path: 'src/Edit.kt', partID: modifierEditID },
          { path: 'README.md', partID: modifierWriteID },
          { path: 'src/Patch.kt', partID: modifierPatchID },
        ]) {
          const row = `/head/tool-${target.partID}`;
          const plain = await clickAndRead(row);
          assert(plain.call?.messageID === modifierUserID &&
            plain.call?.filePath === target.path && plain.call?.partID === target.partID &&
            plain.call?.frontend === 'rune',
            `${platform} plain ${target.path} payload mismatch: ${JSON.stringify(plain)}`);
          assert(plain.expanded === 'false', `${platform} plain IDE click toggled ${target.path}`);
          for (const modifier of ['Alt', primaryModifier, rejectedModifier]) {
            await clickAndRead(row, modifier);
          }
        }
        await openReviewPanel(modifierPage);
        const reviewRow = '/review-tree-rows/rt:README.md';
        const plainReview = await clickAndRead(reviewRow);
        assert(plainReview.call?.filePath === 'README.md' && plainReview.call?.partID === '' &&
          plainReview.call?.vcsMode === 'working' && plainReview.call?.frontend === 'rune-review',
          `${platform} plain Review payload mismatch: ${JSON.stringify(plainReview)}`);
        for (const modifier of ['Alt', primaryModifier, rejectedModifier]) {
          await clickAndRead(reviewRow, modifier);
        }

        await clickAndRead(`/head/tool-${modifierEditID}`, '', 'Alt');
        await clickAndRead(`/head/tool-${modifierWriteID}`, 'Alt', '');
        await clickAndRead(`/head/tool-${modifierPatchID}`, '', '', 'Alt');

        await modifierPage.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
        await modifierPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await modifierPage.evaluate(() => { window.__diffCalls = []; });
        await modifierPage.evaluate(snippets.runeDiffs);
        await modifierPage.evaluate(() => {
          const toggle = [...document.querySelectorAll('[data-rune-a11y] button')]
            .find(button => button._a11yPath?.endsWith('/side-toggle'));
          toggle?.click();
        });
        await modifierPage.locator('#review-tree-rows').waitFor({ timeout: 15000 });
        const keyboardReviewRow = modifierPage.locator('#review-tree-rows button[role="treeitem"]')
          .filter({ hasText: 'README.md' }).first();
        await keyboardReviewRow.waitFor({ timeout: 15000 });
        await point(reviewRow);
        const keyboardBefore = await modifierPage.evaluate(() => {
          const row = [...document.querySelectorAll('#review-tree-rows button[role="treeitem"]')]
            .find(element => element.textContent === 'README.md');
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          if (!row || !canvas) return -1;
          const rect = row.getBoundingClientRect();
          const proxy = document.createElement('div');
          proxy.id = '__contract_review_proxy';
          proxy.setAttribute('role', 'treeitem');
          proxy.setAttribute('aria-label', row.getAttribute('aria-label') || row.textContent);
          proxy.textContent = row.textContent;
          proxy.style.cssText = `position:fixed;pointer-events:none;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
          document.body.append(proxy);
          canvas.focus();
          canvas.setAttribute('aria-activedescendant', proxy.id);
          return window.__diffCalls.length;
        });
        assert(keyboardBefore >= 0, 'Rune Review keyboard fixture is missing');
        await modifierPage.waitForTimeout(50);
        await modifierPage.keyboard.press('Enter');
        await modifierPage.waitForFunction(count => window.__diffCalls.length === count,
          keyboardBefore + 1, { timeout: 5000 });
        await modifierPage.waitForTimeout(100);
        const keyboardActivation = await modifierPage.evaluate(() => {
          const result = { after: window.__diffCalls.length, call: window.__diffCalls.at(-1) };
          document.getElementById('__contract_review_proxy')?.remove();
          document.querySelector('canvas[data-rune-canvas]')?.removeAttribute('aria-activedescendant');
          return result;
        });
        assert(keyboardActivation.after === keyboardBefore + 1 &&
          keyboardActivation.call?.filePath === 'README.md' &&
          keyboardActivation.call?.frontend === 'rune-review',
          `${platform} Rune Review canvas-proxy Enter did not deliver exactly one IDE diff: ${JSON.stringify(keyboardActivation)}`);

        const changedDuringEnter = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          const enter = type => element.dispatchEvent(new KeyboardEvent(type, {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          const click = () => element.dispatchEvent(new PointerEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, pointerId: -1,
          }));
          enter('keydown');
          const nativeClick = click();
          const during = window.__diffCalls.length;
          const key = element._a11yPath;
          element._a11yPath = key.replace(/rt:[^/]+$/, 'rt:other.md');
          enter('keyup');
          element._a11yPath = key;
          click();
          const stale = window.__diffCalls.length;
          enter('keydown');
          enter('keyup');
          click();
          return { before, nativeClick, during, stale, after: window.__diffCalls.length };
        });
        assert(!changedDuringEnter.nativeClick && changedDuringEnter.during === changedDuringEnter.before &&
          changedDuringEnter.stale === changedDuringEnter.before &&
          changedDuringEnter.after === changedDuringEnter.before + 1,
        `${platform} stale Rune Enter or Chromium duplicate was delivered: ${JSON.stringify(changedDuringEnter)}`);

        const heldEnter = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          const keydown = (repeat, altKey = false) => new KeyboardEvent('keydown', {
            key: 'Enter', repeat, altKey, bubbles: true, cancelable: true, composed: true,
          });
          const keyup = (altKey = false) => new KeyboardEvent('keyup', {
            key: 'Enter', altKey, bubbles: true, cancelable: true, composed: true,
          });
          element.dispatchEvent(keydown(false));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
          }));
          const afterClick = window.__diffCalls.length;
          element.dispatchEvent(keydown(true));
          const afterRepeat = window.__diffCalls.length;
          element.dispatchEvent(keyup());
          const first = window.__diffCalls.length;
          element.dispatchEvent(keydown(false));
          const afterSecondPress = window.__diffCalls.length;
          let nativeModified = 0;
          const nativeListener = event => {
            if (event.type === 'keydown' || event.type === 'click') nativeModified++;
          };
          element.addEventListener('keydown', nativeListener);
          element.addEventListener('click', nativeListener);
          element.dispatchEvent(keydown(true, true));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
          }));
          element.dispatchEvent(keydown(true));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
          }));
          element.dispatchEvent(keyup());
          element.removeEventListener('keydown', nativeListener);
          element.removeEventListener('click', nativeListener);
          element.dispatchEvent(keydown(false));
          element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Control', ctrlKey: true, bubbles: true }));
          element.dispatchEvent(new KeyboardEvent('keyup', { key: 'Control', bubbles: true }));
          element.dispatchEvent(keyup());
          return {
            before, first, afterClick, afterRepeat, afterSecondPress, nativeModified,
            modifiedDelta: window.__diffCalls.length - afterSecondPress,
          };
        });
        assert(heldEnter.first === heldEnter.before + 1 &&
          heldEnter.afterClick === heldEnter.before && heldEnter.afterRepeat === heldEnter.before &&
          heldEnter.afterSecondPress === heldEnter.first && heldEnter.modifiedDelta === 0 &&
          heldEnter.nativeModified >= 4,
          `${platform} Rune held Enter repeat lifecycle was wrong: ${JSON.stringify(heldEnter)}`);

        const modifiedPendingClick = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.removeEventListener('click', listener);
          return { before, after: window.__diffCalls.length, native };
        });
        assert(modifiedPendingClick.after === modifiedPendingClick.before && modifiedPendingClick.native >= 1,
          `${platform} modified pending click delivered IDE instead of native: ${JSON.stringify(modifiedPendingClick)}`);

        const earlyRelease = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', altKey: true, bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new PointerEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, pointerId: -1,
          }));
          element.removeEventListener('click', listener);
          return { delta: window.__diffCalls.length - before, native };
        });
        assert(!earlyRelease.delta && earlyRelease.native === 1,
          `${platform} modified Enter lost native ownership after key release: ${JSON.stringify(earlyRelease)}`);

        const physicalPendingClick = await keyboardReviewRow.evaluate(element => {
          const before = window.__diffCalls.length;
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0, pointerType: 'mouse',
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          const afterPlain = window.__diffCalls.length;
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
            pointerType: 'mouse', altKey: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.removeEventListener('click', listener);
          return { before, afterPlain, afterModified: window.__diffCalls.length, native };
        });
        assert(physicalPendingClick.afterPlain === physicalPendingClick.before &&
          physicalPendingClick.afterModified === physicalPendingClick.before &&
          physicalPendingClick.native >= 2,
          `${platform} physical click did not cancel pending diff cleanly: ${JSON.stringify(physicalPendingClick)}`);

        const pendingBefore = await modifierPage.evaluate(() => window.__diffCalls.length);
        await keyboardReviewRow.evaluate(element => {
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
        });
        const afterKeyUp = await modifierPage.evaluate(() => window.__diffCalls.length);
        const modifiedPending = await keyboardReviewRow.evaluate(element => {
          let native = 0;
          const listener = () => { native++; };
          element.addEventListener('click', listener);
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
          }));
          element.removeEventListener('click', listener);
          return { count: window.__diffCalls.length, native };
        });
        assert(modifiedPending.count === afterKeyUp && modifiedPending.native >= 1,
          `${platform} immediate modified pending click was suppressed as a duplicate: ${JSON.stringify(modifiedPending)}`);
        await modifierPage.waitForTimeout(20);
        await keyboardReviewRow.evaluate(element => {
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
          }));
        });
        const afterIndependent = await modifierPage.evaluate(() => window.__diffCalls.length);
        assert(afterKeyUp === pendingBefore + 1 && afterIndependent === afterKeyUp + 1,
          `${platform} retained pending click blocked independent activation: ${JSON.stringify({ pendingBefore, afterKeyUp, afterIndependent })}`);

        await point('/inner/file-header');
        const nativeOverlay = await modifierPage.evaluate(() => {
          const header = [...document.querySelectorAll('#side-panel button[aria-expanded]')]
            .find(button => button._a11yPath?.endsWith('/inner/file-header'));
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          const root = document.querySelector('[data-rune-a11y]');
          if (!header || !canvas || !root) return { error: 'Overlay fixture is missing' };
          const rect = header.getBoundingClientRect();
          const button = document.createElement('button');
          button.textContent = 'Open file';
          button._a11yPath = '/switcher/sw-command:file.browse';
          button.style.cssText = `position:fixed;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
          root.append(button);
          let native = 0;
          const listener = event => {
            if (event.type === 'pointerdown' || event.type === 'click') native++;
          };
          canvas.addEventListener('pointerdown', listener);
          canvas.addEventListener('click', listener);
          const before = window.__diffCalls.length;
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 785, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          canvas.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          canvas.dispatchEvent(new PointerEvent('pointerup', { ...init, buttons: 0 }));
          canvas.dispatchEvent(new MouseEvent('click', { ...init, detail: 1, buttons: 0 }));
          const result = { before, after: window.__diffCalls.length, native };
          canvas.removeEventListener('pointerdown', listener);
          canvas.removeEventListener('click', listener);
          button.remove();
          return result;
        });
        assert(!nativeOverlay.error && nativeOverlay.after === nativeOverlay.before &&
          nativeOverlay.native >= 2,
          `${platform} Rune diff stole an overlapping native control: ${JSON.stringify(nativeOverlay)}`);

        // The previous gesture reached Rune and can animate the disclosure or replace
        // its mirror node. Sample its current position before testing the hidden overlay.
        await point('/inner/file-header');
        const hiddenOverlay = await modifierPage.evaluate(() => {
          const header = [...document.querySelectorAll('#side-panel button[aria-expanded]')]
            .find(button => button._a11yPath?.endsWith('/inner/file-header'));
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          const root = document.querySelector('[data-rune-a11y]');
          if (!header || !canvas || !root) return { error: 'Hidden overlay fixture is missing' };
          const rect = header.getBoundingClientRect();
          const container = document.createElement('div');
          container.style.cssText = `visibility:hidden;position:fixed;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
          const button = document.createElement('button');
          button.textContent = 'Open file';
          button._a11yPath = '/switcher/sw-command:file.browse';
          container.append(button);
          root.append(container);
          const before = window.__diffCalls.length;
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 786, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          canvas.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          canvas.dispatchEvent(new PointerEvent('pointerup', { ...init, buttons: 0 }));
          canvas.dispatchEvent(new MouseEvent('click', { ...init, detail: 1, buttons: 0 }));
          const result = { before, after: window.__diffCalls.length, call: window.__diffCalls.at(-1) };
          container.remove();
          return result;
        });
        assert(!hiddenOverlay.error && hiddenOverlay.after === hiddenOverlay.before + 1 &&
          hiddenOverlay.call?.filePath === 'README.md' && hiddenOverlay.call?.frontend === 'rune-review',
          `${platform} hidden overlay caused false diff ambiguity: ${JSON.stringify(hiddenOverlay)}`);

        const keyboardCancellation = await keyboardReviewRow.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 782, pointerType: 'mouse', isPrimary: true, button: 0,
          };
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', { ...init, buttons: 1 }));
          const afterDown = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointercancel', { ...init, buttons: 0 }));
          const afterCancel = window.__diffCalls.length;
          element.dispatchEvent(new MouseEvent('click', { ...init, detail: 0, buttons: 0 }));
          return { before, afterDown, afterCancel, afterClick: window.__diffCalls.length };
        });
        assert(keyboardCancellation.afterDown === keyboardCancellation.before &&
          keyboardCancellation.afterCancel === keyboardCancellation.before &&
          keyboardCancellation.afterClick === keyboardCancellation.before + 1,
          `${platform} Rune canceled pointer contaminated keyboard diff: ${JSON.stringify(keyboardCancellation)}`);

        const nonPrimaryUp = await keyboardReviewRow.evaluate(element => {
          const rect = element.getBoundingClientRect();
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
            pointerId: 784, pointerType: 'mouse', button: 0,
          };
          let nativeUp = false;
          let nativeClick = false;
          element.addEventListener('pointerup', () => { nativeUp = true; }, { once: true });
          element.addEventListener('click', () => { nativeClick = true; }, { once: true });
          const before = window.__diffCalls.length;
          element.dispatchEvent(new PointerEvent('pointerdown', {
            ...init, buttons: 1, isPrimary: true,
          }));
          element.dispatchEvent(new PointerEvent('pointerup', {
            ...init, buttons: 2, button: 2, isPrimary: false,
          }));
          element.dispatchEvent(new PointerEvent('click', {
            ...init, detail: 1, buttons: 2, button: 2, isPrimary: false,
          }));
          return { delta: window.__diffCalls.length - before, nativeUp, nativeClick };
        });
        assert(nonPrimaryUp.delta === 0 && nonPrimaryUp.nativeUp && nonPrimaryUp.nativeClick,
          `${platform} Rune non-primary pointerup was suppressed or delivered to IDE: ${JSON.stringify(nonPrimaryUp)}`);
      } finally {
        await modifierContext.close();
      }
    }
    async function runModifierLinkSuite(platform, primaryModifier, rejectedModifier) {
      step = `modifiers: ${platform} links`;
      const linkContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
        viewport: { width: 1500, height: 1000 },
      });
      await linkContext.addInitScript({ content: `
        Object.defineProperty(navigator, 'platform', { configurable: true, get: () => ${JSON.stringify(platform)} });
        Object.defineProperty(navigator, 'userAgentData', { configurable: true, get: () => null });
      ` });
      const linkPage = await linkContext.newPage();
      try {
        for (const modifier of [null, 'Alt', primaryModifier, rejectedModifier]) {
          await linkPage.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
          await linkPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const link = linkPage.locator('[data-rune-a11y] a[aria-description="src/Edit.kt"]').first();
          await link.waitFor({ timeout: 30000 });
          await linkPage.evaluate(() => {
            window.__fileCalls = [];
            window.__diffCalls = [];
            window.__sourceReads = 0;
            const original = window.fetch;
            window.fetch = function(input, init) {
              if (init?.redirect === 'error' && /\/message\/msg_/.test(input.url || input)) window.__sourceReads++;
              return original.apply(this, arguments);
            };
          });
          await linkPage.evaluate(snippets.runeFiles);
          await linkPage.evaluate(snippets.runeDiffs);
          await linkPage.evaluate(() => {
            window.__nativeRelease = false;
            window.addEventListener('pointerup', event => { window.__nativeRelease = !event.defaultPrevented; }, true);
          });
          await link.click({ modifiers: modifier ? [modifier] : [], force: true });
          if (!modifier) {
            // Rune hides the URL behind an opaque anchor. Wait for the real message read.
            await linkPage.waitForFunction(() => window.__fileCalls.length, null, { timeout: 8000 });
          }
          const outcome = await linkPage.evaluate(() => ({
            files: window.__fileCalls.map(call => call.href), diffs: window.__diffCalls.length,
            reads: window.__sourceReads, native: window.__nativeRelease,
          }));
          if (modifier === null) {
            assert(outcome.files.length === 1 && outcome.files[0] === 'src/Edit.kt' && !outcome.diffs &&
              outcome.reads === 1 && !outcome.native,
              `${platform} plain Markdown link did not open the IDE file: ${JSON.stringify(outcome)}`);
          } else {
            assert(!outcome.files.length && !outcome.diffs && !outcome.reads && outcome.native,
              `${platform} ${modifier} opened a file or diff for a native Markdown link: ${JSON.stringify(outcome)}`);
          }
        }
      } finally {
        await linkContext.close();
      }
    }
    async function runLinkProvenanceSuite() {
      step = 'link provenance';
      const provenanceContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
        viewport: { width: 1500, height: 1000 },
      });
      const provenance = await provenanceContext.newPage();
      try {
        await provenance.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
        await provenance.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await provenance.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
        await provenance.evaluate(snippets.runeFiles);
        await provenance.evaluate(snippets.runeExternal);
        const cases = [
          { name: 'opaque action', href: '#', description: 'Retry', files: [], external: [] },
          { name: 'opaque web help', href: '#', description: 'https://example.com', files: [], external: [] },
          { name: 'route help', href: '#', description: '/chat/123', files: [], external: [] },
          { name: 'scheme with numeric suffix', href: 'javascript:123', description: 'javascript:123', files: [], external: [] },
          { name: 'slash prose', href: '#', description: 'and/or', files: [], external: [] },
          { name: 'numeric prose', href: '#', description: '24/7', files: [], external: [] },
          { name: 'extensionless prose', href: '#', description: 'src/Makefile', files: [], external: [] },
          { name: 'real external beats description', href: 'https://example.com', description: 'src/Main.kt', files: [], external: ['https://example.com'] },
          { name: 'real local beats description', href: '/src/Main.kt', description: 'https://example.com', files: ['/src/Main.kt'], external: [] },
          { name: 'Windows drive', href: 'C:/work/Main.kt', description: 'C:/work/Main.kt', files: ['C:/work/Main.kt'], external: [] },
          { name: 'Windows backslash drive', href: 'C:\\work\\Main.kt', description: 'C:\\work\\Main.kt', files: ['C:\\work\\Main.kt'], external: [] },
          { name: 'numeric locator', href: 'README.md:12', description: 'README.md:12', files: ['README.md:12'], external: [] },
          { name: 'explicit extensionless path', href: './Makefile', description: './Makefile', files: ['./Makefile'], external: [] },
          { name: 'explicit file extensionless', href: 'file:Makefile', description: 'file:Makefile', files: ['file:Makefile'], external: [] },
          { name: 'explicit sandbox extensionless', href: 'sandbox:Makefile', description: 'sandbox:Makefile', files: ['sandbox:Makefile'], external: [] },
        ];
        for (const [index, test] of cases.entries()) {
          const point = await provenance.evaluate(({ test, index }) => {
            document.querySelector('#__contract_link')?.remove();
            const anchor = document.createElement('a');
            anchor.id = '__contract_link';
            anchor.setAttribute('href', test.href);
            anchor.setAttribute('aria-description', test.description);
            anchor.textContent = test.description;
            anchor.style.cssText = `position:absolute;left:1200px;top:${100 + index * 40}px;` +
              'width:180px;height:24px;pointer-events:none;color:transparent;';
            (document.querySelector('[data-rune-a11y]') || document.body).appendChild(anchor);
            const rect = anchor.getBoundingClientRect();
            window.__fileCalls = [];
            window.__externalCalls = [];
            return [rect.left + rect.width / 2, rect.top + rect.height / 2];
          }, { test, index });
          await provenance.mouse.click(...point);
          await provenance.waitForTimeout(120);
          const outcome = await provenance.evaluate(() => ({
            files: window.__fileCalls.map(call => call.href),
            external: window.__externalCalls.slice(),
          }));
          assert(JSON.stringify(outcome.files) === JSON.stringify(test.files) &&
            JSON.stringify(outcome.external) === JSON.stringify(test.external),
            `${test.name} produced wrong navigation: ${JSON.stringify(outcome)}`);
        }
        const gestureRoute = provenance.url();
        const gesturePoint = await provenance.evaluate(() => {
          document.querySelector('#__contract_link')?.remove();
          const anchor = document.createElement('a');
          anchor.id = '__contract_link';
          anchor.setAttribute('href', '#');
          anchor.setAttribute('aria-description', '/src/Main.kt');
          anchor.textContent = 'Main.kt';
          anchor.style.cssText = 'position:absolute;left:1200px;top:800px;width:180px;height:24px;pointer-events:none;color:transparent;';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(anchor);
          const rect = anchor.getBoundingClientRect();
          window.__fileCalls = [];
          return [rect.left + rect.width / 2, rect.top + rect.height / 2];
        });
        await provenance.mouse.move(...gesturePoint);
        await provenance.mouse.down();
        await provenance.evaluate(() => history.replaceState(history.state, '', '/?session=ses_other&directory=%2Fother'));
        await provenance.mouse.up();
        await provenance.waitForTimeout(120);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 0,
          'Rune pointer gesture crossed a route change');
        await provenance.evaluate(route => history.replaceState(history.state, '', route), gestureRoute);
        await provenance.mouse.move(...gesturePoint);
        await provenance.mouse.down();
        await provenance.evaluate(() => document.querySelector('#__contract_link').setAttribute('aria-description', '/README.md'));
        await provenance.mouse.up();
        await provenance.waitForTimeout(120);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 0,
          'Rune pointer gesture reused a changed destination');
        await provenance.evaluate(() => document.querySelector('#__contract_link')?.remove());
        const enterPoint = await provenance.evaluate(() => {
          document.querySelector('#__contract_link')?.remove();
          document.querySelector('#__contract_focus')?.remove();
          const anchor = document.createElement('a');
          anchor.id = '__contract_link';
          anchor.setAttribute('href', '#');
          anchor.setAttribute('aria-description', 'src/Main.kt');
          anchor.textContent = 'Main.kt';
          anchor.style.cssText = 'position:absolute;left:1200px;top:900px;width:180px;height:24px;pointer-events:none;';
          const proxy = document.createElement('div');
          proxy.id = '__contract_focus';
          proxy.setAttribute('role', 'link');
          proxy.setAttribute('aria-label', 'Main.kt');
          proxy.setAttribute('aria-description', 'src/Main.kt');
          proxy.style.cssText = 'position:absolute;left:1200px;top:900px;width:180px;height:24px;pointer-events:none;';
          const root = document.querySelector('[data-rune-a11y]') || document.body;
          root.appendChild(anchor);
          document.body.appendChild(proxy);
          const canvas = document.querySelector('canvas[data-rune-canvas]');
          canvas.setAttribute('aria-activedescendant', proxy.id);
          canvas.focus();
          window.__fileCalls = [];
          return [1200, 900];
        });
        await provenance.keyboard.press('Enter');
        await provenance.waitForTimeout(150);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 1 &&
          await provenance.evaluate(() => window.__fileCalls[0].href) === 'src/Main.kt',
          'Canvas active-descendant Enter did not forward exactly one file link');
        await provenance.evaluate(() => {
          const first = document.querySelector('#__contract_link');
          const second = first.cloneNode(true);
          second.id = '__contract_link_duplicate';
          first.parentElement.appendChild(second);
          window.__fileCalls = [];
        });
        await provenance.keyboard.press('Enter');
        await provenance.waitForTimeout(150);
        assert(await provenance.evaluate(() => window.__fileCalls.length) === 0,
          'Ambiguous active-descendant anchors opened an arbitrary file');
      } finally {
        await provenanceContext.close();
      }
    }
    async function runScriptedExternalSuite() {
      step = 'scripted external links';
      const scriptedContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      });
      await scriptedContext.addInitScript(() => {
        window.__nativeOpenCalls = [];
        window.open = (...args) => {
          window.__nativeOpenCalls.push(args);
          return 'native';
        };
      });
      const scripted = await scriptedContext.newPage();
      try {
        await scripted.goto(origin);
        await scripted.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await scripted.evaluate(() => { window.__externalCalls = []; });
        await scripted.evaluate(snippets.runeExternal);
        const outcome = await scripted.evaluate(() => {
          const externalResult = window.open('https://example.com/scripted', '_blank');
          const sameOriginResult = window.open('/?session=ses_native', '_self');
          return {
            calls: window.__externalCalls.slice(),
            externalResult,
            sameOriginResult,
            nativeCalls: window.__nativeOpenCalls,
          };
        });
        assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com/scripted' &&
          outcome.externalResult === null && outcome.sameOriginResult === 'native' &&
          outcome.nativeCalls.length === 1 && outcome.nativeCalls[0][0] === '/?session=ses_native',
          `Rune scripted external handling was wrong: ${JSON.stringify(outcome)}`);
      } finally {
        await scriptedContext.close();
      }
    }
    async function runExternalGestureSuite() {
      const scenarios = [
        'alt', 'ctrl', 'meta', 'route', 'destination', 'node', 'scheme', 'localized',
        'local-external', 'external-local', 'local-detached', 'external-detached',
      ];
      for (const scenario of scenarios) {
        step = `external gesture: ${scenario}`;
        const externalContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        await externalContext.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        await externalContext.route('https://example.com/**', route => route.fulfill({
          status: 200, contentType: 'text/html', body: 'external',
        }));
        const external = await externalContext.newPage();
        const pages = [];
        externalContext.on('page', opened => pages.push(opened.url()));
        try {
          await external.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await external.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const localStart = ['localized', 'local-external', 'local-detached'].includes(scenario);
          const anchor = external.locator(localStart
            ? '[data-rune-a11y] a[href="/src/Main.kt"]' : '[data-rune-a11y] a[href="https://example.com"]').first();
          await anchor.waitFor({ timeout: 30000 });
          await anchor.evaluate(element => { element.id = '__gesture_anchor'; });
          await external.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
          await external.evaluate(snippets.runeFiles);
          await external.evaluate(snippets.runeExternal);
          const modifier = scenario === 'alt' ? 'Alt' : scenario === 'ctrl' ? 'Control' :
            scenario === 'meta' ? 'Meta' : null;
          if (modifier) {
            await anchor.click({ modifiers: [modifier], force: true });
          } else {
            const box = await anchor.boundingBox();
            await external.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
            await external.mouse.down();
            if (scenario === 'route') {
              await external.evaluate(() => history.replaceState(history.state, '', '/?session=ses_other&directory=%2Fother'));
            }
            if (scenario === 'destination') {
              await external.evaluate(() => {
                window.__deferredOpen = () => window.open('https://example.com/deferred');
                document.querySelector('#__gesture_anchor').setAttribute('href', 'https://example.com/changed');
              });
            }
            if (scenario === 'scheme' || scenario === 'external-local') {
              await external.evaluate(() => document.querySelector('#__gesture_anchor')
                .setAttribute('href', '/src/Main.kt'));
            }
            if (scenario === 'localized' || scenario === 'local-external') {
              await external.evaluate(() => document.querySelector('#__gesture_anchor')
                .setAttribute('href', 'https://example.com/changed'));
            }
            if (scenario === 'node') {
              await external.evaluate(() => {
                const old = document.querySelector('#__gesture_anchor');
                const replacement = old.cloneNode(true);
                replacement.setAttribute('href', 'https://example.com/replaced');
                old.replaceWith(replacement);
              });
            }
            if (scenario === 'local-detached' || scenario === 'external-detached') {
              await external.evaluate(() => document.querySelector('#__gesture_anchor').remove());
            }
            await external.mouse.up();
          }
          await external.waitForTimeout(200);
          const outcome = await external.evaluate(() => ({
            calls: window.__externalCalls.slice(), files: window.__fileCalls.slice(),
            native: window.__nativeOpenCalls.slice(),
          }));
          const externalPages = pages.filter(url => url.startsWith('https://example.com'));
          if (modifier) {
            assert(outcome.calls.length === 0 && outcome.files.length === 0,
              `Rune modified external click reached the IDE: ${scenario} ${JSON.stringify({ outcome, externalPages })}`);
          } else {
            assert(outcome.calls.length === 0 && outcome.files.length === 0 &&
              outcome.native.length === 0 && externalPages.length === 0,
              `Rune rejected external gesture fell through: ${scenario} ${JSON.stringify({ outcome, externalPages })}`);
          }
          if (['destination', 'local-external', 'external-local'].includes(scenario)) {
            // Dispatch cleanup, not a cooldown, makes the next direct open independent.
            await external.waitForTimeout(30);
            if (scenario === 'destination') {
              await external.evaluate(() => window.open('https://example.com/independent'));
              await external.waitForFunction(() => window.__externalCalls.length === 1);
              assert(await external.evaluate(() => window.__externalCalls[0]) === 'https://example.com/independent',
                'Rune rejected gesture cooled down an independent direct open');
            }
            // A new pointer gesture re-baselines the same node's current destination.
            await external.locator('#__gesture_anchor').click({ force: true });
            if (scenario === 'external-local') {
              await external.waitForFunction(() => window.__fileCalls.length === 1);
              assert(await external.evaluate(() => window.__fileCalls[0].href) === '/src/Main.kt' &&
                await external.evaluate(() => window.__externalCalls.length) === 0,
                'Rune independent external-to-local change did not follow the current identity');
            } else {
              const expected = scenario === 'destination' ? 2 : 1;
              await external.waitForFunction(count => window.__externalCalls.length === count, expected);
              assert(await external.evaluate(() => window.__externalCalls.at(-1)) === 'https://example.com/changed',
                `Rune independent same-node change kept a stale destination: ${scenario}`);
            }
            if (scenario === 'destination') {
              // Explicit contract residual: an untagged callback released after dispatch cleanup is
              // independent. Rune's own web openExternal path calls window.open synchronously.
              await external.waitForTimeout(300);
              await external.evaluate(() => window.__deferredOpen());
              await external.waitForFunction(() => window.__externalCalls.length === 3);
              assert(await external.evaluate(() => window.__externalCalls[2]) === 'https://example.com/deferred',
                'Rune untagged post-dispatch callback did not follow the independent-open contract');
            }
          }
        } finally {
          await externalContext.close();
        }
      }
    }
    async function runDispatchContractSuite() {
      step = 'dispatch ownership';
      const handledNeedle = 'const href = runeAnchorHref(anchor).raw;\n                event.preventDefault();';
      const handledScript = snippets.runeExternal.replace(handledNeedle,
        handledNeedle + '\n                window.open(\'https://example.com/handled-duplicate\');');
      const rejectedNeedle = "runeRecordOutcome(dispatch, current, channel, owned ? 'rejected' : 'neutral');";
      const rejectedScript = snippets.runeExternal.replace(rejectedNeedle,
        rejectedNeedle + '\n                if (owned) window.open(\'https://example.com/rejected-duplicate\');');
      assert(handledScript !== snippets.runeExternal && rejectedScript !== snippets.runeExternal,
        'Rune dispatch-attempt instrumentation did not bind to the production script');
      for (const scenario of ['plain-to-alt', 'alt-to-plain', 'neutral', 'handled-duplicate', 'rejected-duplicate']) {
        const context = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        await context.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        const dispatchPage = await context.newPage();
        try {
          await dispatchPage.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await dispatchPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const anchor = dispatchPage.locator('[data-rune-a11y] a[href="https://example.com"]').first();
          await anchor.waitFor({ timeout: 30000 });
          await dispatchPage.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
          await dispatchPage.evaluate(snippets.runeFiles);
          await dispatchPage.evaluate(scenario === 'handled-duplicate' ? handledScript :
            scenario === 'rejected-duplicate' ? rejectedScript : snippets.runeExternal);
          await dispatchPage.evaluate(() => {
            const pluginOpen = window.open;
            window.__openAttempts = [];
            window.open = (...args) => {
              window.__openAttempts.push(args);
              return pluginOpen.apply(window, args);
            };
          });
          if (scenario === 'neutral') {
            await dispatchPage.evaluate(() => {
              const button = document.createElement('button');
              button.textContent = 'Neutral dispatch fixture';
              button.style.cssText = 'position:fixed;left:1200px;top:900px;width:180px;height:30px;';
              button.addEventListener('click', () => window.open('https://example.com/neutral'));
              document.body.appendChild(button);
              const rect = button.getBoundingClientRect();
              button.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, detail: 1, button: 0,
                clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              }));
            });
          } else {
            await dispatchPage.evaluate(scenario => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const anchor = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
              const rect = anchor.getBoundingClientRect();
              const x = rect.left + rect.width / 2;
              const y = rect.top + rect.height / 2;
              canvas.addEventListener('click', () => window.open('https://example.com/bubble'));
              const downModified = scenario === 'alt-to-plain';
              const clickModified = scenario === 'plain-to-alt';
              canvas.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, composed: true, pointerId: 77, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 1, clientX: x, clientY: y,
                altKey: downModified, ctrlKey: false, metaKey: false,
              }));
              if (scenario === 'rejected-duplicate') {
                history.replaceState(history.state, '', '/?session=ses_other&directory=%2Fother');
              }
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 1, button: 0, buttons: 0,
                clientX: x, clientY: y, altKey: clickModified, ctrlKey: false, metaKey: false,
              }));
            }, scenario);
          }
          await dispatchPage.waitForTimeout(50);
          const outcome = await dispatchPage.evaluate(() => ({
            attempts: window.__openAttempts.map(args => args[0]),
            calls: window.__externalCalls.slice(), files: window.__fileCalls.map(call => call.href),
            native: window.__nativeOpenCalls.map(args => args[0]),
          }));
          if (scenario === 'plain-to-alt') {
            assert(outcome.calls.length === 0 && outcome.files.length === 0 &&
              outcome.native.includes('https://example.com/bubble') &&
              outcome.attempts.includes('https://example.com/bubble'),
              `Rune plain-to-Alt click did not preserve bubble-time native behavior: ${JSON.stringify(outcome)}`);
          } else if (scenario === 'alt-to-plain') {
            assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com' &&
              outcome.files.length === 0 && !outcome.native.includes('https://example.com/bubble'),
              `Rune Alt-to-plain click did not use click-time ownership: ${JSON.stringify(outcome)}`);
          } else if (scenario === 'neutral') {
            assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com/neutral' &&
              outcome.files.length === 0 && outcome.native.length === 0,
              `Rune neutral dispatch blocked an independent open: ${JSON.stringify(outcome)}`);
          } else if (scenario === 'handled-duplicate') {
            assert(outcome.calls.length === 1 && outcome.calls[0] === 'https://example.com' &&
              outcome.files.length === 0 && outcome.native.length === 0 &&
              outcome.attempts.includes('https://example.com/handled-duplicate'),
              `Rune handled dispatch allowed a duplicate open: ${JSON.stringify(outcome)}`);
          } else {
            assert(outcome.calls.length === 0 && outcome.files.length === 0 && outcome.native.length === 0 &&
              outcome.attempts.includes('https://example.com/rejected-duplicate'),
              `Rune rejected dispatch allowed a duplicate open: ${JSON.stringify(outcome)}`);
          }
        } finally {
          await context.close();
        }
      }
    }
    async function runHeldPhysicalExternalSuite() {
      step = 'held external link';
      for (const altKey of [false, true]) {
        const physicalContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        await physicalContext.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        const physical = await physicalContext.newPage();
        try {
          await physical.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await physical.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await physical.locator('[data-rune-a11y] a[href="https://example.com"]').first()
            .waitFor({ timeout: 30000 });
          await physical.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
          await physical.evaluate(snippets.runeFiles);
          await physical.evaluate(snippets.runeExternal);
          const outcome = await physical.evaluate(altKey => {
            const anchor = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
            const rect = anchor.getBoundingClientRect();
            anchor.focus();
            anchor.addEventListener('click', event => {
              event.preventDefault();
              window.open('https://example.com/held-physical');
            });
            anchor.dispatchEvent(new KeyboardEvent('keydown', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true,
            }));
            anchor.dispatchEvent(new MouseEvent('click', {
              bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
              pointerType: 'mouse', altKey, clientX: rect.left + rect.width / 2,
              clientY: rect.top + rect.height / 2,
            }));
            anchor.dispatchEvent(new KeyboardEvent('keyup', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true,
            }));
            return {
              external: window.__externalCalls.slice(), files: window.__fileCalls.slice(),
              native: window.__nativeOpenCalls.map(args => args[0]),
            };
          }, altKey);
          assert(outcome.external.length === 0 && outcome.files.length === 0 &&
            outcome.native.filter(url => url === 'https://example.com/held-physical').length === 1,
            `Rune held physical external click lost native window ownership (alt=${altKey}): ${JSON.stringify(outcome)}`);
        } finally {
          await physicalContext.close();
        }
      }
    }
    async function runHeldPhysicalKeyboardTransitionSuite() {
      step = 'keyboard modifier transition';
      const transitionContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
        viewport: { width: 1500, height: 1000 },
      });
      await transitionContext.addInitScript(() => {
        window.__nativeOpenCalls = [];
        window.open = (...args) => {
          window.__nativeOpenCalls.push(args);
          return 'native';
        };
      });
      const transition = await transitionContext.newPage();
      try {
        await transition.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
        await transition.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await transition.locator('[data-rune-a11y] a[href="https://example.com"]').first()
          .waitFor({ timeout: 30000 });
        await transition.evaluate(() => { window.__externalCalls = []; window.__fileCalls = []; });
        await transition.evaluate(snippets.runeFiles);
        await transition.evaluate(snippets.runeExternal);
        const outcome = await transition.evaluate(() => {
          const anchor = document.querySelector('[data-rune-a11y] a[href="https://example.com"]');
          const rect = anchor.getBoundingClientRect();
          anchor.focus();
          anchor.addEventListener('click', event => {
            event.preventDefault();
            window.open('https://example.com/held-physical');
          });
          anchor.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          anchor.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
            pointerType: 'mouse', clientX: rect.left + rect.width / 2,
            clientY: rect.top + rect.height / 2,
          }));
          // A new keyboard activation before the old keyup must not inherit the cancelled
          // gesture's native outcome. Its own plain click-time ownership delivers one IDE open.
          anchor.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
            clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
          }));
          anchor.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          return {
            external: window.__externalCalls.slice(), files: window.__fileCalls.slice(),
            native: window.__nativeOpenCalls.map(args => args[0]),
          };
        });
        assert(JSON.stringify(outcome.external) === JSON.stringify(['https://example.com']) &&
          outcome.files.length === 0 &&
          outcome.native.filter(url => url === 'https://example.com/held-physical').length === 1,
          `Rune plain physical-to-keyboard transition inherited stale native ownership: ${JSON.stringify(outcome)}`);
      } finally {
        await transitionContext.close();
      }
    }
    async function runKeyboardLinkSuite() {
      step = 'keyboard links';
      for (const target of [
        { description: 'src/Main.kt', file: 'src/Main.kt' },
        { description: '/src/Main.kt', file: '/src/Main.kt' },
        { description: 'example.com', external: 'https://example.com' },
        { description: 'src/Main.kt:2-3', file: 'src/Main.kt#L2-L3' },
      ]) {
        const keyboardContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        const keyboard = await keyboardContext.newPage();
        try {
          await keyboard.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await keyboard.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await keyboard.locator(`[data-rune-a11y] a[aria-description="${target.description}"]`).first()
            .waitFor({ timeout: 30000 });
          await keyboard.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
          await keyboard.evaluate(snippets.runeFiles);
          await keyboard.evaluate(snippets.runeExternal);
          await keyboard.locator('canvas[data-rune-canvas]').focus();
          let found = false;
          for (let index = 0; index < 100; index++) {
            await keyboard.keyboard.press('Tab');
            const state = await keyboard.evaluate(() => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const id = canvas?.getAttribute('aria-activedescendant') || '';
              const proxy = id ? document.getElementById(id) : null;
              return {
                role: proxy?.getAttribute('role') || '',
                description: proxy?.getAttribute('aria-description') || '',
              };
            });
            if (state.role === 'link' && state.description === target.description) {
              found = true;
              break;
            }
          }
          assert(found, `Rune Tab traversal did not reach ${target.description}`);
          await keyboard.keyboard.press('Enter');
          const property = target.external ? '__externalCalls' : '__fileCalls';
          await keyboard.waitForFunction(name => window[name].length === 1, property, { timeout: 5000 })
            .catch(async () => {
              throw new Error(`Rune Tab+Enter did not deliver ${target.description}: ` + JSON.stringify({
                calls: await keyboard.evaluate(() => ({
                  files: window.__fileCalls, external: window.__externalCalls,
                })),
                active: await keyboard.evaluate(() => document.activeElement?.outerHTML?.slice(0, 1000)),
                flags: await keyboard.evaluate(() => window.__opencodeIntellijRuneLinkHandlers),
              }));
            });
          const calls = await keyboard.evaluate(() => ({
            files: window.__fileCalls.slice(), external: window.__externalCalls.slice(),
          }));
          if (target.external) {
            assert(calls.external.length === 1 && calls.external[0] === target.external && calls.files.length === 0,
              `Rune external keyboard link was wrong: ${JSON.stringify(calls)}`);
          } else {
            assert(calls.files.length === 1 && calls.files[0].href === target.file && calls.external.length === 0,
              `Rune file keyboard link was wrong for ${target.description}: ${JSON.stringify(calls)}`);
          }
          if (target.external) {
            // Let Enter/keyup finish, then change the same real node without another Tab cycle.
            await keyboard.waitForTimeout(30);
            const changed = await keyboard.evaluate(() => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const id = canvas?.getAttribute('aria-activedescendant') || '';
              const proxy = id ? document.getElementById(id) : null;
              const description = proxy?.getAttribute('aria-description') || '';
              const anchor = [...document.querySelectorAll('[data-rune-a11y] a[href]')].find(candidate =>
                candidate.getAttribute('aria-description') === description &&
                candidate.getAttribute('href') === 'https://example.com');
              if (!anchor) return false;
              anchor.setAttribute('href', 'https://example.com/after-enter');
              return true;
            });
            assert(changed, 'Rune keyboard re-baseline fixture lost its focused anchor');
            await keyboard.keyboard.press('Enter');
            await keyboard.waitForFunction(() => window.__externalCalls.length === 2, null, { timeout: 5000 });
            assert(await keyboard.evaluate(() => window.__externalCalls[1]) === 'https://example.com/after-enter' &&
              await keyboard.evaluate(() => window.__fileCalls.length) === 0,
              'Rune independent Enter kept the previous keyboard generation destination');
          }
        } finally {
          await keyboardContext.close();
        }
      }
    }
    async function runKeyboardMirrorSuite() {
      step = 'keyboard mirror';
      for (const changeDestination of [false, true]) {
        const mirrorContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        const mirror = await mirrorContext.newPage();
        try {
          await mirror.goto(`${origin}/?session=${encodeURIComponent(modifierID)}&directory=${encodeURIComponent(workspace)}`);
          await mirror.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await mirror.locator('[data-rune-a11y] a[aria-description="src/Edit.kt"]').first()
            .waitFor({ timeout: 30000 });
          // Let the first real mirror generation reach the injected cache observer.
          await mirror.waitForTimeout(250);
          await mirror.evaluate(() => { window.__fileCalls = []; });
          await mirror.evaluate(snippets.runeFiles);
          await mirror.locator('canvas[data-rune-canvas]').focus();
          let found = false;
          for (let index = 0; index < 100; index++) {
            await mirror.keyboard.press('Tab');
            const state = await mirror.evaluate(() => {
              const canvas = document.querySelector('canvas[data-rune-canvas]');
              const id = canvas?.getAttribute('aria-activedescendant') || '';
              const proxy = id ? document.getElementById(id) : null;
              return {
                role: proxy?.getAttribute('role') || '',
                description: proxy?.getAttribute('aria-description') || '',
              };
            });
            if (state.role === 'link' && state.description === 'src/Edit.kt') {
              found = true;
              break;
            }
          }
          assert(found, 'Rune mirror rebuild suite did not reach the real Markdown link');
          await mirror.evaluate(change => {
            const canvas = document.querySelector('canvas[data-rune-canvas]');
            const id = canvas?.getAttribute('aria-activedescendant') || '';
            const proxy = id ? document.getElementById(id) : null;
            if (change) proxy?.setAttribute('aria-description', '/README.md');
            // Model Rune's transient clear between Tab and Enter. The focused proxy remains,
            // but no current anchor may be used as a destination until it is re-established.
            for (const anchor of document.querySelectorAll('[data-rune-a11y] a[href]')) anchor.remove();
            window.__fileCalls = [];
          }, changeDestination);
          await mirror.keyboard.press('Enter');
          await mirror.waitForTimeout(250);
          const calls = await mirror.evaluate(() => window.__fileCalls.slice());
          if (changeDestination) {
            assert(calls.length === 0,
              `Rune keyboard cache opened a changed destination: ${JSON.stringify(calls)}`);
          } else {
            assert(calls.length === 1 && calls[0].href === 'src/Edit.kt',
              `Rune keyboard cache lost a real anchor during mirror rebuild: ${JSON.stringify(calls)}`);
          }
        } finally {
          await mirrorContext.close();
        }
      }
    }
    async function runKeyboardEdgeSuite() {
      step = 'keyboard edge cases';
      const cases = [
        { scenario: 'duplicate-destinations', external: [], files: [] },
        { scenario: 'same-destination', external: ['https://example.com'], files: [] },
        { scenario: 'detached-mutation', external: [], files: [] },
        { scenario: 'detached-unchanged', external: ['https://example.com'], files: [] },
        { scenario: 'node-replacement', external: [], files: [] },
        { scenario: 'node-same', external: ['https://example.com'], files: [] },
        { scenario: 'neutral-to-file', external: ['https://example.com/bubble', 'https://example.com/microtask'], files: [], bubble: 1, callbackBubble: true, nativeKey: true },
        { scenario: 'non-link-proxy', external: ['https://example.com/bubble'], files: [], bubble: 1, callbackBubble: true, nativeKey: true },
        { scenario: 'cancelled-pointer-enter', external: ['https://example.com/bubble'], files: [], bubble: 1, callbackBubble: true, nativeKey: true },
        { scenario: 'fresh-after-keyup', external: ['https://example.com', 'https://example.com/after-enter'], files: [] },
        { scenario: 'fresh-zero-initial', external: ['https://example.com/b'], files: [] },
        { scenario: 'pointer-to-enter', external: ['https://example.com/b', 'https://example.com/b'], files: [] },
        { scenario: 'stale-proxy-direct', external: ['https://example.com/b'], files: [] },
        { scenario: 'stale-proxy-local', external: [], files: ['/src/Main.kt'] },
        { scenario: 'native-resulting-external', external: [], files: [], bubble: 1 },
        { scenario: 'native-resulting-local', external: [], files: [], bubble: 1 },
        { scenario: 'native-resulting-mutation', external: [], files: [], nativeKey: true },
      ];
      for (const { scenario, external: expected, files: expectedFiles, bubble = 0, callbackBubble = false, nativeKey = false } of cases) {
        const edgeContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        await edgeContext.addInitScript(() => {
          window.__nativeOpenCalls = [];
          window.open = (...args) => {
            window.__nativeOpenCalls.push(args);
            return 'native';
          };
        });
        await edgeContext.route('https://example.com/**', route => route.fulfill({
          status: 200, contentType: 'text/html', body: 'external',
        }));
        const edge = await edgeContext.newPage();
        const pages = [];
        edgeContext.on('page', opened => pages.push(opened.url()));
        try {
          await edge.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
          await edge.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          await edge.locator('[data-rune-a11y] a[href="https://example.com"]').first()
            .waitFor({ timeout: 30000 });
          await edge.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
          await edge.evaluate(snippets.runeFiles);
          await edge.evaluate(snippets.runeExternal);
          await edge.evaluate(() => {
            const pluginOpen = window.open;
            window.__openAttempts = [];
            window.open = (...args) => {
              window.__openAttempts.push(args);
              return pluginOpen.apply(window, args);
            };
          });
          await edge.evaluate(scenario => {
            for (const id of ['__edge_a', '__edge_b', '__edge_proxy']) document.getElementById(id)?.remove();
            const root = document.querySelector('[data-rune-a11y]');
            const makeAnchor = (id, top, href) => {
              const anchor = document.createElement('a');
              anchor.id = id;
              anchor.setAttribute('href', href);
              anchor.setAttribute('aria-description', 'shared');
              anchor.textContent = 'shared';
              anchor.style.cssText = `position:absolute;left:1200px;top:${top}px;width:100px;height:24px;` +
                'pointer-events:none;color:transparent;';
              root.appendChild(anchor);
              return anchor;
            };
            const firstHref = scenario === 'duplicate-destinations' ? 'https://example.com/a' :
              scenario === 'neutral-to-file' ? '/settings' :
              scenario === 'native-resulting-local' ? '/src/Main.kt' : 'https://example.com';
            const first = makeAnchor('__edge_a', 800, firstHref);
            const withSecond = ['duplicate-destinations', 'same-destination',
              'stale-proxy-direct', 'stale-proxy-local'].includes(scenario);
            const secondHref = scenario === 'stale-proxy-local' ? '/src/Main.kt' :
              scenario === 'duplicate-destinations' || scenario === 'stale-proxy-direct'
                ? 'https://example.com/b' : 'https://example.com';
            const second = withSecond ? makeAnchor('__edge_b', 850, secondHref) : null;
            const rect = first.getBoundingClientRect();
            const proxy = document.createElement('div');
            proxy.id = '__edge_proxy';
            const nonLink = scenario === 'non-link-proxy';
            proxy.setAttribute('role', nonLink ? 'combobox' : 'link');
            proxy.setAttribute('aria-label', nonLink ? 'Prompt' :
              scenario === 'duplicate-destinations' || scenario === 'same-destination' ? 'translated' : 'shared');
            proxy.setAttribute('aria-description', nonLink ? 'prompt' : 'shared');
            proxy.style.cssText = `position:absolute;left:${rect.left}px;top:${rect.top}px;` +
              `width:${rect.width}px;height:${rect.height}px;pointer-events:none;color:transparent;`;
            document.body.appendChild(proxy);
            window.__edgeFixture = { first, second, proxy };
            const canvas = document.querySelector('canvas[data-rune-canvas]');
            canvas.setAttribute('aria-activedescendant', proxy.id);
            canvas.focus();
          }, scenario);
          await edge.waitForTimeout(150);
          await edge.evaluate(scenario => {
            const fixture = window.__edgeFixture;
            const root = document.querySelector('[data-rune-a11y]');
            const detached = scenario === 'detached-mutation' || scenario === 'detached-unchanged';
            if (!detached) {
              if (!fixture.first.isConnected) root.appendChild(fixture.first);
              if (fixture.second && !fixture.second.isConnected) root.appendChild(fixture.second);
            }
            if (!fixture.proxy.isConnected) document.body.appendChild(fixture.proxy);
            if (detached) {
              for (const current of document.querySelectorAll('[data-rune-a11y] a[href]')) current.remove();
              if (scenario === 'detached-mutation') {
                fixture.first.setAttribute('href', 'https://example.com/changed');
              }
            } else if (scenario === 'node-replacement' || scenario === 'node-same') {
              const old = fixture.first;
              const replacement = old.cloneNode(true);
              if (scenario === 'node-replacement') replacement.setAttribute('href', 'https://example.com/replaced');
              if (old.isConnected) old.replaceWith(replacement);
              else root.appendChild(replacement);
              fixture.first = replacement;
            }
            const canvas = document.querySelector('canvas[data-rune-canvas]');
            canvas.setAttribute('aria-activedescendant', '__edge_proxy');
            canvas.focus();
            if (scenario === 'cancelled-pointer-enter') {
              const rect = fixture.first.getBoundingClientRect();
              const x = rect.left + rect.width / 2;
              const y = rect.top + rect.height / 2;
              canvas.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, composed: true, pointerId: 89, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 1, clientX: x, clientY: y,
              }));
              canvas.dispatchEvent(new PointerEvent('pointercancel', {
                bubbles: true, cancelable: true, composed: true, pointerId: 89, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 0, clientX: x, clientY: y,
              }));
              // Enter now has no link proxy or anchor. The cancelled pointer must not own it.
              canvas.removeAttribute('aria-activedescendant');
              fixture.proxy.remove();
              canvas.focus();
            }
            window.__edgeKeyEvents = [];
            document.addEventListener('keydown', event => window.__edgeKeyEvents.push({
              key: event.key, prevented: event.defaultPrevented,
            }), false);
            document.addEventListener('click', () => window.open('https://example.com/bubble'));
            if (scenario === 'fresh-zero-initial') {
              fixture.first.setAttribute('href', 'https://example.com/b');
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: 0, clientY: 0,
              }));
              return;
            }
            if (scenario === 'pointer-to-enter') {
              fixture.first.setAttribute('href', 'https://example.com/b');
              const rect = fixture.first.getBoundingClientRect();
              const x = rect.left + rect.width / 2;
              const y = rect.top + rect.height / 2;
              canvas.dispatchEvent(new PointerEvent('pointerdown', {
                bubbles: true, cancelable: true, composed: true, pointerId: 88, pointerType: 'mouse',
                isPrimary: true, button: 0, buttons: 1, clientX: x, clientY: y,
              }));
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
                clientX: x, clientY: y,
              }));
              canvas.dispatchEvent(new KeyboardEvent('keydown', {
                key: 'Enter', bubbles: true, cancelable: true, composed: true,
              }));
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: 0, clientY: 0,
              }));
              canvas.dispatchEvent(new KeyboardEvent('keyup', {
                key: 'Enter', bubbles: true, cancelable: true, composed: true,
              }));
              return;
            }
            const direct = scenario === 'stale-proxy-direct' || scenario === 'stale-proxy-local';
            if (direct) {
              const rect = fixture.second.getBoundingClientRect();
              fixture.second.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              }));
              return;
            }
            const modified = ['native-resulting-external', 'native-resulting-local',
              'native-resulting-mutation'].includes(scenario);
            canvas.dispatchEvent(new KeyboardEvent('keydown', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true, altKey: modified,
            }));
            if (scenario === 'neutral-to-file') fixture.first.setAttribute('href', '/src/Main.kt');
            if (scenario === 'native-resulting-mutation') {
              fixture.first.setAttribute('href', 'https://example.com/changed');
            }
            if (scenario !== 'fresh-after-keyup') {
              canvas.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: 0, clientY: 0,
              }));
            }
            canvas.dispatchEvent(new KeyboardEvent('keyup', {
              key: 'Enter', bubbles: true, cancelable: true, composed: true,
            }));
            if (scenario === 'neutral-to-file') {
              // Independent work still uses the callback path during a neutral dispatch.
              queueMicrotask(() => window.open('https://example.com/microtask'));
            }
          }, scenario);
          if (scenario === 'fresh-after-keyup') {
            await edge.waitForTimeout(30);
            await edge.evaluate(() => {
              const fixture = window.__edgeFixture;
              fixture.first.setAttribute('href', 'https://example.com/after-enter');
              const rect = fixture.first.getBoundingClientRect();
              fixture.first.dispatchEvent(new MouseEvent('click', {
                bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
                clientX: rect.left + rect.width / 2, clientY: rect.top + rect.height / 2,
              }));
            });
          }
          await edge.waitForTimeout(100);
          const outcome = await edge.evaluate(() => ({
            calls: window.__externalCalls.slice(), files: window.__fileCalls.map(call => call.href),
            attempts: window.__openAttempts.map(args => args[0]),
            native: window.__nativeOpenCalls.map(args => args[0]),
            keys: window.__edgeKeyEvents.slice(),
          }));
          const externalPages = pages.filter(url => url.startsWith('https://example.com'));
          const bubbleAttempts = outcome.attempts.filter(url => url === 'https://example.com/bubble').length;
          const bubbleNative = outcome.native.filter(url => url === 'https://example.com/bubble').length;
          const bubbleCallbacks = outcome.calls.filter(url => url === 'https://example.com/bubble').length;
          const expectedNativeBubble = callbackBubble ? 0 : bubble;
          assert(JSON.stringify(outcome.calls) === JSON.stringify(expected) &&
            JSON.stringify(outcome.files) === JSON.stringify(expectedFiles) &&
            bubbleAttempts === bubble && bubbleNative === expectedNativeBubble &&
            bubbleCallbacks === (callbackBubble ? bubble : 0) &&
            outcome.native.length === expectedNativeBubble && externalPages.length === 0 &&
            (!nativeKey || outcome.keys.some(event => event.key === 'Enter')),
            `Rune keyboard edge ${scenario} was wrong: ${JSON.stringify({
              outcome, externalPages, expected, expectedFiles, bubble, callbackBubble, bubbleAttempts,
              bubbleNative, bubbleCallbacks, expectedNativeBubble, nativeKey,
            })}`);
        } finally {
          await edgeContext.close();
        }
      }
    }
    async function runComposerKeyboardSuite() {
      step = 'composer keyboard';
      const run = async inject => {
        const composerContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
          viewport: { width: 1500, height: 1000 },
        });
        const promptRequests = [];
        try {
          const created = await composerContext.request.post(`${origin}/api/session`, {
            data: { title: 'Rune keyboard contract', location: { directory: workspace } },
          });
          assert(created.ok(), `Rune keyboard session creation failed: ${created.status()}`);
          const sessionID = (await created.json()).data.id;
          const composer = await composerContext.newPage();
          composer.on('request', request => {
            if (/\/api\/session\/[^/]+\/prompt/.test(request.url())) promptRequests.push(request.url());
          });
          await composer.route(/\/api\/session\/[^/]+\/prompt(?:_async)?(?:\?|$)/, route => route.fulfill({
            status: 200, contentType: 'application/json', body: '{}',
          }));
          await composer.goto(`${origin}/?session=${encodeURIComponent(sessionID)}&directory=${encodeURIComponent(workspace)}`);
          await composer.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
          const field = composer.locator('textarea[enterkeyhint="send"]:not([inert])');
          await field.waitFor({ timeout: 15000 });
          await composer.evaluate(() => {
            window.__composerKeyLog = [];
            const record = phase => event => window.__composerKeyLog.push({
              phase, key: event.key, shift: event.shiftKey, prevented: event.defaultPrevented,
            });
            window.__composerRecord = record;
            window.addEventListener('keydown', record('window-pre'), true);
            document.addEventListener('keydown', record('document'), false);
          });
          if (inject) {
            await composer.evaluate(snippets.runeFiles);
            await composer.evaluate(snippets.runeExternal);
          }
          await composer.evaluate(() =>
            window.addEventListener('keydown', window.__composerRecord('window-post'), true));
          await field.focus();
          await composer.keyboard.type('abc');
          const typed = await field.inputValue();
          const beforeShift = promptRequests.length;
          await composer.keyboard.press('Shift+Enter');
          await composer.waitForTimeout(80);
          const shifted = await field.inputValue();
          const shiftRequests = promptRequests.length - beforeShift;
          const beforeEnter = promptRequests.length;
          await composer.keyboard.press('Enter');
          await composer.waitForTimeout(120);
          const enterRequests = promptRequests.length - beforeEnter;
          await composer.keyboard.press('Escape');
          await composer.waitForTimeout(80);
          return {
            typed, shifted, shiftRequests, enterRequests,
            keys: await composer.evaluate(() => window.__composerKeyLog.slice()),
          };
        } finally {
          await composerContext.close();
        }
      };
      const baseline = await run(false);
      const injected = await run(true);
      assert(injected.typed === baseline.typed && injected.typed.includes('abc') &&
        injected.shifted === baseline.shifted && injected.shiftRequests === baseline.shiftRequests &&
        injected.enterRequests === baseline.enterRequests &&
        JSON.stringify(injected.keys) === JSON.stringify(baseline.keys),
        `Rune composer keyboard behavior changed with injections: ${JSON.stringify({ baseline, injected })}`);
    }
    step = 'links';
    await rune.evaluate(() => { window.__fileCalls = []; window.__externalCalls = []; });
    await rune.evaluate(snippets.runeFiles);
    await rune.evaluate(snippets.runeExternal);
    const fileLink = rune.locator('[data-rune-a11y] a[aria-description="src/Main.kt"]').first();
    await fileLink.waitFor();
    await fileLink.click({ force: true });
    await rune.waitForFunction(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt', null, { timeout: 5000 });
    await rune.locator('[data-rune-a11y] a[aria-description="/src/Main.kt"]').first().click({ force: true });
    await rune.waitForFunction(() => window.__fileCalls.at(-1)?.href === '/src/Main.kt', null, { timeout: 5000 });
    // The mirror puts the center of "lines" in the gap after the preceding web link.
    // Use the fourth painted target, with only file and external navigation enabled.
    await rune.mouse.click(...(await paintedLinks(rune, 'Rune complete.', 4))[3]);
    await rune.waitForFunction(() => window.__fileCalls.at(-1)?.href === 'src/Main.kt#L2-L3', null, { timeout: 5000 });
    await rune.waitForFunction(() => window.__opencodeIntellijRuneLinkHandlers?.external === true,
      null, { timeout: 5000 });
    await rune.mouse.click(...(await paintedLinks(rune, 'Rune complete.', 4))[2]);
    await rune.waitForFunction(() => window.__externalCalls.length > 0, null, { timeout: 5000 })
      .catch(async () => { throw new Error('Rune external link was not forwarded: ' +
        JSON.stringify({url:rune.url(), calls:await rune.evaluate(() => window.__externalCalls), flags:await rune.evaluate(() => window.__opencodeIntellijRuneLinkHandlers), errors})); });
    assert(await rune.evaluate(() => window.__externalCalls.at(-1)) === 'https://example.com',
      'Rune external link was not forwarded');
    // The modified file click can open a side panel, moving the remaining inline targets.
    const fileCalls = await rune.evaluate(() => window.__fileCalls.length);
    const diffCalls = await rune.evaluate(() => window.__diffCalls.length);
    await fileLink.click({ modifiers: ['Alt'], force: true });
    assert(await rune.evaluate(() => window.__fileCalls.length) === fileCalls &&
      await rune.evaluate(() => window.__diffCalls.length) === diffCalls,
      'Modified Rune Markdown link did not keep native file-link behavior');

    // Ordinary links retain drag rejection; only modified file-tree rows tolerate intermediate motion.
    const dragContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1000 },
    });
    try {
      const dragPage = await dragContext.newPage();
      await dragPage.goto(rune.url());
      await dragPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      const dragLink = dragPage.locator('[data-rune-a11y] a[aria-description="src/Main.kt"]').first();
      await dragLink.waitFor();
      await dragPage.evaluate(() => { window.__fileCalls = []; window.__diffCalls = []; });
      await dragPage.evaluate(snippets.runeFiles);
      await dragLink.scrollIntoViewIfNeeded();
      const dragBox = await dragLink.boundingBox();
      assert(dragBox, 'Rune ordinary-link drag target has no geometry');
      const dragX = dragBox.x + dragBox.width / 2;
      const dragY = dragBox.y + dragBox.height / 2;
      await dragPage.mouse.move(dragX, dragY);
      await dragPage.mouse.down();
      await dragPage.mouse.move(dragX + 20, dragY, { steps: 4 });
      await dragPage.mouse.move(dragX, dragY, { steps: 4 });
      await dragPage.mouse.up();
      await dragPage.waitForTimeout(250);
      assert(await dragPage.evaluate(() => window.__fileCalls.length) === 0 &&
        await dragPage.evaluate(() => window.__diffCalls.length) === 0,
      'Ordinary Rune link drag-away/back opened a destination');
    } finally {
      await dragContext.close();
    }
    step = 'code';
    await rune.evaluate(() => { window.__codeCalls = []; });
    await rune.evaluate(snippets.runeCode);
    await rune.waitForFunction(() => document.body.innerText.includes('src/Main.kt:L1'), null, { timeout: 10000 });
    await rune.waitForTimeout(250);
    const codePoint = await visibleTextPoint(rune, 'src/Main.kt:L1');
    await rune.mouse.click(...codePoint);
    await rune.waitForFunction(() => window.__codeCalls.length > 0, null, { timeout: 5000 })
      .catch(async () => {
        const diagnostic = await rune.evaluate(({ x, y }) => {
          const base = {
            url: location.href,
            calls: window.__codeCalls,
            files: window.__fileCalls,
            external: window.__externalCalls,
            text: document.body.innerText.slice(-2500),
            element: document.elementFromPoint(x, y)?.outerHTML?.slice(0, 1200) || null,
          };
          const walker = document.createTreeWalker(document.querySelector('[data-rune-a11y]'), NodeFilter.SHOW_TEXT);
          let node = null;
          let at = -1;
          while (walker.nextNode()) {
            at = (walker.currentNode.nodeValue || '').indexOf('src/Main.kt:L1');
            if (at >= 0) { node = walker.currentNode; break; }
          }
          if (!node) return base;
          const range = document.createRange();
          range.setStart(node, at); range.setEnd(node, at + 'src/Main.kt:L1'.length);
          const ancestors = [];
          for (let element = node.parentElement; element && ancestors.length < 4; element = element.parentElement) {
            ancestors.push({
              tag: element.tagName, id: element.id, role: element.getAttribute('role'),
              href: element.getAttribute('href'), text: element.textContent.slice(0, 300),
            });
          }
          return {
            ...base,
            node: node.parentElement?.outerHTML?.slice(0, 2000),
            ancestors,
            range: range.getBoundingClientRect().toJSON(),
            clientRects: Array.from(range.getClientRects()).map(rect => rect.toJSON()),
          };
        }, { x: codePoint[0], y: codePoint[1] });
        throw new Error('Rune code reference was not forwarded: ' + JSON.stringify({
          diagnostic,
          flags: await rune.evaluate(() => window.__opencodeIntellijRuneLinkHandlers),
        }));
      });
    assert(await rune.evaluate(() => window.__codeCalls.at(-1)) === 'src/Main.kt:L1',
      'Rune inline code reference was not forwarded');
    const codeCalls = await rune.evaluate(() => window.__codeCalls.length);
    const prosePoint = await visibleTextPoint(rune, 'Rune complete', 'Rune'.length);
    await rune.mouse.click(...prosePoint);
    await rune.waitForTimeout(250);
    assert(await rune.evaluate(() => window.__codeCalls.length) === codeCalls,
      'Rune prose triggered code navigation');
    step = 'input';
    const clipboard = snippets.runeClipboard;
    // The composer and file picker share both a URL and a textarea. A delayed IDE read
    // may complete only while that same logical field owns the proxy.
    const inputContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'de-DE', serviceWorkers: 'block',
      viewport: { width: 1200, height: 900 },
    });
    try {
      const input = await inputContext.newPage();
      await input.goto(rune.url());
      await input.waitForFunction(() => document.activeElement?.matches('textarea[enterkeyhint="send"]:not([inert])'));
      await input.keyboard.type('Test');
      await input.evaluate(() => {
        window.__prompt = document.activeElement;
        window.__route = location.href;
        window.__pastes = 0;
        window.addEventListener('paste', () => window.__pastes++, true);
      });
      await input.evaluate(clipboard.capturePaste);
      await input.evaluate(snippets.runeCommands.OpenFile);
      await input.waitForFunction(() => document.activeElement === window.__prompt &&
        !window.__prompt.enterKeyHint && document.querySelector('#switcher[role="dialog"]'), null, { timeout: 5000 });
      await input.evaluate(clipboard.paste);
      await input.evaluate(clipboard.chat);
      assert(await input.evaluate(() => window.__pasteResult === 'stale' && window.__dropResult === false &&
        !window.__prompt.value && !window.__pastes && window.__route === location.href),
      'Delayed composer paste or IDE text landed in the Rune switcher');
      await input.evaluate(clipboard.capturePaste);
      await input.evaluate(clipboard.paste);
      assert(await input.evaluate(() => window.__pasteResult === 'accepted' && window.__prompt.value === 'NEW'),
        'An intentional paste into the Rune switcher was lost');
      await input.keyboard.press('Escape');
      await input.locator('#switcher[role="dialog"]').waitFor({ state: 'detached' });
      await input.mouse.click(...await visibleTextPoint(input, 'Rune complete', 'Rune'.length));
      // 2.6.0 restores the prompt mirror a frame after releasing the textarea.
      await input.waitForFunction(() => document.activeElement?.matches('canvas[data-rune-canvas]') &&
        window.__prompt.inert && [...document.querySelectorAll('#composer #editor-scroll [role]')]
          .some(el => el._a11yPath?.endsWith('/prompt-clip/prompt')), null, { timeout: 5000 });
      await input.evaluate(clipboard.chat);
      await input.waitForFunction(() => window.__dropResult === true && document.activeElement === window.__prompt &&
        window.__prompt.value === 'Testfrom IDE', null, { timeout: 5000 });
      step = 'draft location shortcuts';
      await input.evaluate(() => {
        window.__draftKeys = [];
        window.addEventListener('keydown', e => window.__draftKeys.push(e.code), true);
      });
      const { NewSession, SelectWorktree, CycleLocation, ChooseBranch } = snippets.runeCommands;
      for (const command of [SelectWorktree, CycleLocation, ChooseBranch]) await input.evaluate(command);
      assert(await input.evaluate(() => !window.__draftKeys.length), 'Location keys reached a conversation');
      await input.evaluate(NewSession);
      const draftReady = () => input.waitForFunction(() => {
        const query = new URLSearchParams(location.search);
        return query.get('directory') && !query.has('session') &&
          !document.querySelector('[data-rune-a11y] [role="dialog"]') &&
          document.querySelector('#composer[role="form"]')?._a11yPath?.endsWith('/draft-composer/composer') &&
          [...document.querySelectorAll('[data-rune-a11y] button')].some(b =>
            b._a11yPath?.endsWith('/draft-location/location/location-pickers/location-branch'));
      }, null, { timeout: 8000 });
      await draftReady();
      await input.evaluate(SelectWorktree);
      await input.locator('#project-switcher[role="dialog"]').waitFor({ timeout: 5000 });
      await input.evaluate(() => { window.__draftKeys.length = 0; });
      await input.evaluate(CycleLocation);
      assert(await input.evaluate(() => !window.__draftKeys.length), 'Location key reached the open picker');
      await input.keyboard.press('Escape');
      await draftReady();
      await input.evaluate(CycleLocation);
      await input.waitForFunction(() => window.__draftKeys.includes('KeyL'), null, { timeout: 5000 });
      await input.evaluate(ChooseBranch);
      await input.locator('#branch-picker[role="dialog"]').waitFor({ timeout: 5000 });
    } finally { await inputContext.close(); }
    step = 'input';
    await rune.locator('#composer').waitFor({ timeout: 15000 });
    const composerPoint = await rune.evaluate(() => {
      const rect = document.querySelector('#composer').getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + 20];
    });
    await rune.mouse.click(...composerPoint);
    await rune.waitForFunction(() => document.activeElement?.matches('textarea[enterkeyhint="send"]:not([inert])'),
      null, { timeout: 5000 });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.paste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'accepted',
      'Rune plain-text paste was not accepted');
    assert(await rune.evaluate(() => document.activeElement?.value.includes('NEW')),
      'Rune plain-text paste did not reach the Prompt proxy');
    await rune.evaluate(() => {
      window.__pasteResult = null;
      const canvas = document.querySelector('canvas[data-rune-canvas]');
      const field = document.activeElement;
      window.__acceptReference = event => {
        if (event.dataTransfer?.getData('text/plain') === 'file:src/Main.kt') event.preventDefault();
      };
      window.__rejectFilePaste = event => event.stopImmediatePropagation();
      canvas.addEventListener('drop', window.__acceptReference, true);
      field.addEventListener('paste', window.__rejectFilePaste, true);
      window.__cleanupMixedPaste = () => {
        canvas.removeEventListener('drop', window.__acceptReference, true);
        field.removeEventListener('paste', window.__rejectFilePaste, true);
      };
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.mixedPaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'rejected',
      'Rune mixed reference/rejected-file paste reported acceptance or native fallback');
    await rune.evaluate(() => window.__cleanupMixedPaste());
    await rune.evaluate(() => {
      window.__pasteResult = null;
      const field = document.activeElement;
      window.__rejectFileOnlyPaste = event => event.stopImmediatePropagation();
      field.addEventListener('paste', window.__rejectFileOnlyPaste, true);
      window.__cleanupFileOnlyPaste = () =>
        field.removeEventListener('paste', window.__rejectFileOnlyPaste, true);
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.filePaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'native',
      'Rune unhandled file-only paste did not retain native fallback');
    await rune.evaluate(() => window.__cleanupFileOnlyPaste());
    await rune.evaluate(() => {
      window.__pasteResult = null;
      const canvas = document.querySelector('canvas[data-rune-canvas]');
      const field = document.activeElement;
      window.__acceptTextReference = event => {
        if (event.dataTransfer?.getData('text/plain') === 'file:src/Main.kt') event.preventDefault();
      };
      window.__stopTextPaste = event => event.stopImmediatePropagation();
      canvas.addEventListener('drop', window.__acceptTextReference, true);
      field.addEventListener('paste', window.__stopTextPaste, true);
      window.__cleanupTextFallback = () => {
        canvas.removeEventListener('drop', window.__acceptTextReference, true);
        field.removeEventListener('paste', window.__stopTextPaste, true);
      };
    });
    await rune.evaluate(clipboard.capturePaste);
    await rune.evaluate(clipboard.referenceTextPaste);
    assert(await rune.evaluate(() => window.__pasteResult) === 'accepted' &&
      await rune.evaluate(() => document.activeElement?.value.includes('NEW')),
      'Rune successful text fallback after an accepted reference reported rejection');
    await rune.evaluate(() => window.__cleanupTextFallback());
    await rune.evaluate(() => { window.__dropResult = null; });
    await rune.evaluate(clipboard.drop);
    assert(await rune.evaluate(() => window.__dropResult) === true,
      'Rune file/reference drop was not acknowledged');
    const capturedRoute = rune.url();
    const staleRoute = `${origin}/?session=ses_stale`;
    const guardedDrop = clipboard.guardedDrop.split('FIXTURE_URL').join(capturedRoute);
    await rune.evaluate(() => {
      window.__dropResult = null;
      window.__guardedDropEvents = 0;
      document.querySelector('canvas[data-rune-canvas]').addEventListener('drop', () => {
        window.__guardedDropEvents++;
      }, true);
    });
    await rune.evaluate(() => history.replaceState(history.state, '', '/?session=ses_stale'));
    await rune.evaluate(guardedDrop);
    const staleDrop = await rune.evaluate(() => ({
      result: window.__dropResult, events: window.__guardedDropEvents,
    }));
    await rune.evaluate(route => history.replaceState(history.state, '', route), capturedRoute);
    assert(staleDrop.result === false && staleDrop.events === 0,
      `Rune stale drop crossed its captured route: ${JSON.stringify(staleDrop)}`);
    await rune.locator('textarea[enterkeyhint="send"]:not([inert])').focus();
    const guardedCapture = clipboard.guardedCapturePaste.split('FIXTURE_URL').join(capturedRoute);
    const guardedPaste = clipboard.guardedPaste.split('FIXTURE_URL').join(capturedRoute);
    await rune.evaluate(() => {
      window.__pasteResult = null;
      window.__guardedPasteEvents = 0;
      document.activeElement.addEventListener('paste', () => { window.__guardedPasteEvents++; }, true);
    });
    await rune.evaluate(guardedCapture);
    await rune.evaluate(() => history.replaceState(history.state, '', '/?session=ses_stale'));
    await rune.evaluate(guardedPaste);
    const stalePaste = await rune.evaluate(() => ({
      result: window.__pasteResult, events: window.__guardedPasteEvents,
    }));
    await rune.evaluate(route => history.replaceState(history.state, '', route), capturedRoute);
    assert(stalePaste.result === 'stale' && stalePaste.events === 0,
      `Rune stale paste crossed its captured route: ${JSON.stringify(stalePaste)}`);
    await rune.evaluate(() => {
      const field = document.activeElement;
      window.__focusProxy = field;
      field.setSelectionRange(1, 2);
    });
    await rune.waitForTimeout(100);
    await rune.evaluate(() => {
      const field = window.__focusProxy;
      window.__focusBefore = { value: field.value, start: field.selectionStart, end: field.selectionEnd };
    });
    await rune.evaluate(snippets.runeCommands.CancelOrStop);
    await rune.waitForTimeout(100);
    const focusAfter = await rune.evaluate(() => ({
      same: document.activeElement === window.__focusProxy,
      value: document.activeElement?.value,
      start: document.activeElement?.selectionStart,
      end: document.activeElement?.selectionEnd,
      before: window.__focusBefore,
    }));
    assert(focusAfter.same && focusAfter.value === focusAfter.before.value &&
      focusAfter.start === focusAfter.before.start && focusAfter.end === focusAfter.before.end,
      `Rune Cancel/Stop moved the composer caret: ${JSON.stringify(focusAfter)}`);
    step = 'busy-stop';
    const busyContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    const busyPage = await busyContext.newPage();
    await busyPage.route('**/api/session/active', route => route.fulfill({
      contentType: 'application/json',
      body: JSON.stringify({ data: { [busyID]: { type: 'running' } } }),
    }));
    const interruptRequest = busyPage.waitForEvent('request', {
      predicate: request => request.url().includes(`/api/session/${busyID}/interrupt`) && request.method() === 'POST',
      timeout: 8000,
    }).catch(() => null);
    try {
      await busyPage.goto(`${origin}/?session=${encodeURIComponent(busyID)}&directory=${encodeURIComponent(workspace)}`,
        { waitUntil: 'domcontentloaded' });
      await busyPage.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await busyPage.locator('[id^="scroll-ses_"]').waitFor({ timeout: 15000 });
      await busyPage.getByText(/Busy fixture/).first().waitFor({ state: 'attached', timeout: 15000 });
      await busyPage.locator('#composer').waitFor({ timeout: 15000 });
      const busyComposerPoint = await busyPage.evaluate(() => {
        const rect = document.querySelector('#composer').getBoundingClientRect();
        return [rect.left + rect.width / 2, rect.top + 20];
      });
      await busyPage.mouse.click(...busyComposerPoint);
      await busyPage.locator('textarea[enterkeyhint="send"]:not([inert])').focus();
      await busyPage.evaluate(() => {
        window.__busyKeys = [];
        document.addEventListener('keydown', event => window.__busyKeys.push({
          key: event.key, code: event.code, target: event.target?.tagName,
          active: document.activeElement?.tagName,
        }), true);
      });
      await busyPage.evaluate(snippets.runeCommands.CancelOrStop);
      const stopped = await interruptRequest;
      assert(stopped, 'Rune Cancel/Stop did not emit the busy-session interrupt request: ' + JSON.stringify({
        url: busyPage.url(), text: (await busyPage.locator('body').innerText()).slice(-2500),
        keys: await busyPage.evaluate(() => window.__busyKeys),
        active: await busyPage.evaluate(() => document.activeElement?.outerHTML?.slice(0, 500)),
      }));
      assert(await busyPage.evaluate(() => document.activeElement?.matches('textarea')),
        'Rune busy Stop moved focus out of the composer');
    } finally {
      await busyContext.close();
    }
    step = 'commands';
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    await rune.waitForFunction(() => location.search.includes('settings'), null, { timeout: 8000 });
    await rune.keyboard.press('Escape');
    await rune.waitForFunction(() => !location.search.includes('settings'), null, { timeout: 5000 });
    await rune.evaluate(snippets.runeCommands.NewSession);
    await rune.waitForFunction(oldID => !location.href.includes(oldID), id, { timeout: 8000 });
    const existing = await rune.request.get(`${origin}/api/session/${id}`);
    const existingJson = await existing.json();
    const existingInfo = existingJson.data || existingJson;
    assert(existing.ok() && existingInfo.time?.archived !== true,
      'New Session archived the existing Rune conversation');
    const closeSettings = async () => {
      if (!rune.url().includes('settings')) return;
      await rune.keyboard.press('Escape');
      await rune.waitForFunction(() => !location.search.includes('settings'), null, { timeout: 5000 });
    };
    step = 'keybinds';
    const reload = async () => {
      await rune.reload();
      await rune.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await rune.waitForTimeout(400);
      await rune.evaluate(() => {
        window.__keyEvents = [];
        document.addEventListener('keydown', event => window.__keyEvents.push({
          key: event.key, code: event.code, location: event.location,
          ctrlKey: event.ctrlKey, metaKey: event.metaKey,
          altKey: event.altKey, shiftKey: event.shiftKey,
        }), true);
      });
    };
    const setKeybind = async spec => {
      await closeSettings();
      await rune.evaluate(value => {
        const key = 'opencode.global.dat:settings.v3';
        let settings = {};
        try { settings = JSON.parse(localStorage.getItem(key) || '{}'); } catch (_) {}
        settings.keybinds = { ...(settings.keybinds || {}), 'settings.open': value };
        // mod++ is also Rune's default zoom-in chord; remove that competing owner for this case.
        if (value === 'mod++') settings.keybinds['view.zoomIn'] = 'none';
        localStorage.setItem(key, JSON.stringify(settings));
      }, spec);
      await reload();
    };
    const setRawStorage = async (namespacedRaw, bareRaw, reloadAfter = true) => {
      await closeSettings();
      await rune.evaluate(({ namespacedRaw, bareRaw }) => {
        const set = (key, raw) => raw === null ? localStorage.removeItem(key) : localStorage.setItem(key, raw);
        set('opencode.global.dat:settings.v3', namespacedRaw);
        set('settings.v3', bareRaw);
      }, { namespacedRaw, bareRaw });
      if (reloadAfter) await reload();
    };
    const primary = await rune.evaluate(() => {
      const platform = (navigator.userAgentData?.platform || navigator.platform || '').trim();
      return /^(?:mac|iphone|ipad|ipod|ios)/i.test(platform) ? 'metaKey' : 'ctrlKey';
    });
    const expectedEvent = (key, code, mods = {}) => ({
      key, code, location: 0, ctrlKey: false, metaKey: false, altKey: false, shiftKey: false,
      ...mods,
      ...(mods.alt ? { altKey: true } : {}),
      ...(mods.shift ? { shiftKey: true } : {}),
      ...(mods.primary ? { [primary]: true } : {}),
    });
    const assertEvent = (actual, expected, label) => {
      assert(actual, `${label}: no key event dispatched`);
      for (const field of ['key', 'code', 'location', 'ctrlKey', 'metaKey', 'altKey', 'shiftKey']) {
        assert(actual[field] === expected[field],
          `${label}: ${field} was ${actual[field]}, expected ${expected[field]} (${JSON.stringify(actual)})`);
      }
    };
    const openSettings = async label => {
      await rune.evaluate(snippets.runeCommands.OpenSettings);
      await rune.waitForFunction(() => location.search.includes('settings'), null, { timeout: 8000 })
        .catch(async () => {
          throw new Error(`Rune shortcut did not open Settings for ${label}: ` + JSON.stringify({
            url: rune.url(), events: await rune.evaluate(() => window.__keyEvents),
          }));
        });
      return rune.evaluate(() => window.__keyEvents);
    };
    const validCases = [
      ['mod+alt+shift+j', [expectedEvent('J', 'KeyJ', { primary: true, alt: true, shift: true })]],
      ['alt+semicolon', [expectedEvent(';', 'Semicolon', { alt: true })]],
      ['mod+alt+j mod+alt+k', [
        expectedEvent('j', 'KeyJ', { primary: true, alt: true }),
        expectedEvent('k', 'KeyK', { primary: true, alt: true }),
      ]],
      ['alt+,', [expectedEvent(',', 'Comma', { alt: true })]],
      ['mod++', [expectedEvent('+', 'NumpadAdd', { primary: true, location: 3 })]],
      ['ctrl + j', [expectedEvent('j', 'KeyJ', { ctrlKey: true })]],
      ['mod+period', [expectedEvent('.', 'Period', { primary: true })]],
      ['primary+j', [expectedEvent('j', 'KeyJ', { primary: true })]],
      ['opt+j', [expectedEvent('j', 'KeyJ', { alt: true })]],
      ['alt+shift+=', [expectedEvent('+', 'Equal', { alt: true, shift: true })]],
      ['alt+shift+[', [expectedEvent('{', 'BracketLeft', { alt: true, shift: true })]],
    ];
    for (const [spec, expected] of validCases) {
      await setKeybind(spec);
      const events = await openSettings(spec);
      assert(events.length === expected.length, `${spec}: expected ${expected.length} events, got ${events.length}`);
      expected.forEach((event, index) => assertEvent(events[index], event, spec));
      await closeSettings();
    }
    await setKeybind('none');
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    await rune.waitForTimeout(500);
    assert(!rune.url().includes('settings'), 'Unbound Rune command still dispatched');
    assert(await rune.evaluate(() => window.__keyEvents.length) === 0, 'Unbound Rune command emitted a key');
    for (const spec of ['mod+notakey', 'mod+alt+j,mod+notakey', 'mod+k+shift', 'mod+mod+k', ['mod+alt+j']]) {
      await setKeybind(spec);
      const events = await openSettings(`malformed ${JSON.stringify(spec)}`);
      assert(events.length === 1, `Malformed ${JSON.stringify(spec)} dispatched extra events`);
      assertEvent(events[0], expectedEvent(',', 'Comma', { primary: true }), `malformed ${JSON.stringify(spec)}`);
      await closeSettings();
    }
    const bareCustom = JSON.stringify({ keybinds: { 'settings.open': 'alt+j' } });
    await setRawStorage(JSON.stringify({ keybinds: {} }), bareCustom);
    let events = await openSettings('namespaced empty beats bare');
    assertEvent(events[0], expectedEvent(',', 'Comma', { primary: true }), 'namespaced empty beats bare');
    await closeSettings();
    await setRawStorage('{', bareCustom);
    events = await openSettings('namespaced malformed beats bare');
    assertEvent(events[0], expectedEvent(',', 'Comma', { primary: true }), 'namespaced malformed beats bare');
    await closeSettings();
    await setRawStorage(null, bareCustom, false);
    await rune.evaluate(() => { window.__keyEvents = []; });
    await rune.evaluate(snippets.runeCommands.OpenSettings);
    events = await rune.evaluate(() => window.__keyEvents);
    assertEvent(events[0], expectedEvent('j', 'KeyJ', { alt: true }), 'bare fallback without namespaced key');
    await closeSettings();
    step = 'features';
    await rune.evaluate(() => { window.__cursors = []; window.__heartbeats = []; window.__chunkCalls = []; });
    await rune.evaluate(snippets.cursor);
    await rune.evaluate(snippets.heartbeat);
    await rune.evaluate(snippets.runeChunks);
    await rune.locator('#composer').waitFor({ timeout: 15000 });
    const cursorPoint = await rune.evaluate(() => {
      const rect = document.querySelector('#composer').getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + 20];
    });
    await rune.mouse.move(...cursorPoint);
    await rune.waitForFunction(() => window.__cursors.includes('text'), null, { timeout: 5000 });
    assert(await rune.evaluate(() => window.__heartbeats.includes('visible')),
      'Rune renderer heartbeat did not fire');
    await rune.evaluate(() => {
      const reason = new Error('Failed to fetch https://example.com/snippets/session-view/inline0.js');
      window.dispatchEvent(new PromiseRejectionEvent('unhandledrejection', {
        promise: Promise.resolve(), reason,
      }));
    });
    await rune.waitForFunction(() => window.__chunkCalls.length === 1, null, { timeout: 5000 });
    await rune.evaluate(() => {
      const reason = new Error('Failed to fetch https://example.com/snippets/other/inline1.js');
      window.dispatchEvent(new PromiseRejectionEvent('unhandledrejection', {
        promise: Promise.resolve(), reason,
      }));
    });
    await rune.waitForTimeout(150);
    assert(await rune.evaluate(() => window.__chunkCalls.length) === 1,
      'Rune chunk recovery notified more than once');
    const mirror = await context.newPage();
    await mirror.goto(origin);
    await mirror.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await mirror.evaluate(() => { window.__storageReports = []; });
    await mirror.evaluate(snippets.syncStorage);
    await mirror.evaluate(() => {
      localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
        general: { locale: 'en' }, permissions: { autoApprove: true },
      }));
    });
    await mirror.waitForFunction(() => window.__storageReports.length >= 2, null, { timeout: 5000 });
    const mirrored = await mirror.evaluate(() => window.__storageReports.at(-1));
    const mirroredSettings = JSON.parse(mirrored['opencode.global.dat:settings.v3']);
    assert(mirroredSettings.general.locale === 'en' && mirroredSettings.permissions === undefined,
      'Rune settings mirror leaked permissions or lost preferences');
    await mirror.close();
    step = 'promotions';
    const promo = await context.newPage();
    const queueKey = 'opencode.global.dat:tips.queue';
    const providerKey = 'opencode.global.dat:new-session.provider-tip';
    const savedTips = JSON.stringify({ current: 'browse', shownAt: 123, dismissed: ['hex'], dismissedAt: 456, firstSeen: 789 });
    const savedProvider = '{"dismissedAt":123}';
    await promo.addInitScript(({ queueKey, providerKey, savedTips, savedProvider, script }) => {
      if (sessionStorage.getItem('promo-seeded') !== 'yes') {
        sessionStorage.setItem('promo-seeded', 'yes');
        localStorage.setItem(queueKey, savedTips);
        localStorage.setItem(providerKey, savedProvider);
        localStorage.setItem('promo-other', 'kept');
      }
      if (sessionStorage.getItem('hide-tips-test') === null) sessionStorage.setItem('hide-tips-test', 'on');
      window.__nativeGet = Storage.prototype.getItem;
      if (sessionStorage.getItem('hide-tips-test') === 'on') (0, eval)(script);
    }, { queueKey, providerKey, savedTips, savedProvider, script: snippets.promotions });
    await promo.goto(origin);
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForTimeout(1500);
    const readPromo = () => promo.evaluate(({ queueKey, providerKey }) => {
      const paths = [...document.querySelectorAll('[data-rune-a11y] *')].map(element => element._a11yPath || '');
      const keys = [];
      for (let index = 0; index < localStorage.length; index++) keys.push(localStorage.key(index));
      const raw = key => window.__nativeGet.call(localStorage, key);
      return {
        installed: window.__opencodeIntellijHidePromotionalTipsInstalled === true,
        hasProvider: paths.some(path => path.includes('/home-tip-place/home-tip/home-tip-open')),
        enumeration: keys,
        queueView: localStorage.getItem(queueKey),
        providerView: localStorage.getItem(providerKey),
        queueRaw: raw(queueKey),
        providerRaw: raw(providerKey),
        other: raw('promo-other'),
      };
    }, { queueKey, providerKey });
    const suppressed = await readPromo();
    const queueView = JSON.parse(suppressed.queueView);
    const providerView = JSON.parse(suppressed.providerView);
    assert(suppressed.installed && !suppressed.hasProvider,
      `Rune provider tip remained visible: ${JSON.stringify(suppressed)}`);
    assert(queueView.current === '' && queueView.shownAt === Number.MAX_SAFE_INTEGER &&
      queueView.firstSeen === Number.MAX_SAFE_INTEGER && providerView.dismissedAt === Number.MAX_SAFE_INTEGER,
      `Rune promotional views were incomplete: ${JSON.stringify(suppressed)}`);
    assert(suppressed.queueRaw === savedTips && suppressed.providerRaw === savedProvider && suppressed.other === 'kept',
      `Rune promotional suppression changed saved history: ${JSON.stringify(suppressed)}`);
    const writes = await promo.evaluate(({ queueKey, providerKey }) => {
      localStorage.setItem(queueKey, '{"current":"hex"}');
      localStorage.setItem(providerKey, '{"dismissedAt":999}');
      localStorage.removeItem(queueKey);
      localStorage.removeItem(providerKey);
      return {
        queue: window.__nativeGet.call(localStorage, queueKey),
        provider: window.__nativeGet.call(localStorage, providerKey),
      };
    }, { queueKey, providerKey });
    assert(writes.queue === savedTips && writes.provider === savedProvider,
      `Rune setItem/removeItem changed promotional history: ${JSON.stringify(writes)}`);
    const semantics = await promo.evaluate(({ queueKey, providerKey }) => {
      const queueView = localStorage.getItem(queueKey);
      const arrayQueue = localStorage.getItem([queueKey]);
      localStorage.setItem([providerKey], '{"dismissedAt":999}');
      const first = localStorage.key(0);
      let noArgThrew = false;
      try { localStorage.key(); } catch (_) { noArgThrew = true; }
      let coercions = 0;
      const changingKey = { toString() { return ++coercions === 1 ? 'promo-other' : queueKey; } };
      const ordinary = localStorage.getItem(changingKey);
      let writeCoercions = 0;
      const changingWriteKey = { toString() { return ++writeCoercions === 1 ? 'promo-other' : providerKey; } };
      localStorage.setItem(changingWriteKey, 'kept');
      let missingValueThrew = false;
      try { localStorage.setItem(queueKey); } catch (_) { missingValueThrew = true; }
      let symbolValueThrew = false;
      try { localStorage.setItem(queueKey, Symbol('invalid')); } catch (_) { symbolValueThrew = true; }
      return {
        queueView, arrayQueue, first, noArgThrew, ordinary, coercions, writeCoercions,
        missingValueThrew, symbolValueThrew,
        nan: localStorage.key(NaN), infinity: localStorage.key(Infinity),
        queueRaw: window.__nativeGet.call(localStorage, queueKey),
        providerRaw: window.__nativeGet.call(localStorage, providerKey),
      };
    }, { queueKey, providerKey });
    assert(semantics.arrayQueue === semantics.queueView && semantics.providerRaw === savedProvider &&
      semantics.queueRaw === savedTips && semantics.first !== null &&
      semantics.nan === semantics.first && semantics.infinity === semantics.first && semantics.noArgThrew &&
      semantics.ordinary === 'kept' && semantics.coercions === 1 && semantics.writeCoercions === 1 &&
      semantics.missingValueThrew && semantics.symbolValueThrew,
      `Rune storage coercion/index semantics changed: ${JSON.stringify(semantics)}`);
    const cleared = await promo.evaluate(({ queueKey, providerKey }) => {
      localStorage.clear();
      return {
        queue: window.__nativeGet.call(localStorage, queueKey),
        provider: window.__nativeGet.call(localStorage, providerKey),
        other: localStorage.getItem('promo-other'),
      };
    }, { queueKey, providerKey });
    assert(cleared.queue === savedTips && cleared.provider === savedProvider && cleared.other === null,
      `Rune clear() did not preserve promotional history: ${JSON.stringify(cleared)}`);
    await promo.evaluate(() => localStorage.setItem('promo-other', 'kept'));
    await promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'off'));
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] *')].some(element =>
      (element._a11yPath || '').includes('/home-tip-place/home-tip/home-tip-open')), null, { timeout: 15000 });
    const restored = await readPromo();
    assert(!restored.installed && restored.hasProvider && restored.queueRaw === savedTips &&
      restored.providerRaw === savedProvider && restored.other === 'kept',
      `Rune toggle-off did not restore native state: ${JSON.stringify(restored)}`);
    await promo.evaluate(snippets.clearStorage);
    const reset = await promo.evaluate(({ queueKey, providerKey }) => ({
      queue: window.__nativeGet.call(localStorage, queueKey),
      provider: window.__nativeGet.call(localStorage, providerKey),
    }), { queueKey, providerKey });
    assert(reset.queue === null && reset.provider === null,
      `Explicit Reset Web State did not clear promotional history: ${JSON.stringify(reset)}`);

    // Default-gate absent-key boot coverage with a native visible control.
    await promo.evaluate(({ queueKey, providerKey, savedTips }) => {
      localStorage.setItem(queueKey, savedTips);
      localStorage.removeItem(providerKey);
      localStorage.setItem('promo-other', 'kept');
      sessionStorage.setItem('promo-seeded', 'yes');
      sessionStorage.setItem('hide-tips-test', 'off');
    }, { queueKey, providerKey, savedTips });
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const absentStarted = Date.now();
    await promo.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] *')].some(element =>
      (element._a11yPath || '').includes('/home-tip-place/home-tip/home-tip-open')), null, { timeout: 15000 });
    const absentDelay = Date.now() - absentStarted;
    const nativeAbsent = await readPromo();
    assert(!nativeAbsent.installed && nativeAbsent.hasProvider && nativeAbsent.providerRaw === null &&
      nativeAbsent.queueRaw === savedTips && nativeAbsent.other === 'kept',
      `Rune native absent-key control was not visible: ${JSON.stringify(nativeAbsent)}`);
    await promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'on'));
    await promo.reload();
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForTimeout(Math.max(1500, absentDelay + 1500));
    const absent = await readPromo();
    assert(absent.installed && !absent.hasProvider && absent.queueRaw === savedTips &&
      absent.providerRaw === null && absent.other === 'kept' && absent.enumeration.includes(providerKey) &&
      JSON.parse(absent.providerView).dismissedAt === Number.MAX_SAFE_INTEGER,
      `Rune absent-key boot suppression failed: ${JSON.stringify(absent)}`);
    await promo.close();
    step = 'permission-owner';
    const ownerContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    const owner = await ownerContext.newPage();
    await owner.goto(origin);
    await owner.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const sameOwner = await owner.evaluate(({ guard, directory }) => {
      const key = 'opencode.global.dat:settings.v3';
      const bareKey = 'settings.v3';
      const value = JSON.stringify({ permissions: { autoApprove: true }, general: { locale: 'en' } });
      localStorage.setItem(key, value);
      localStorage.setItem(bareKey, value);
      localStorage.setItem('opencode.global.dat:rune.settings', value);
      localStorage.setItem('opencode-intellij-permission-owner',
        JSON.stringify({ backend: 'native:browser-contract', directory }));
      localStorage.removeItem('opencode-intellij-project');
      eval(guard);
      return {
        namespaced: JSON.parse(localStorage.getItem(key)),
        bare: JSON.parse(localStorage.getItem(bareKey)),
        solidMarker: localStorage.getItem('opencode-intellij-project'),
      };
    }, { guard: snippets.runePermissionOwnerGuard, directory: workspace });
    assert(sameOwner.namespaced.permissions?.autoApprove === true &&
      sameOwner.bare.permissions?.autoApprove === true && sameOwner.solidMarker === null,
      `Rune same-owner guard changed permissions or wrote Solid state: ${JSON.stringify(sameOwner)}`);
    await ownerContext.addInitScript({ content: snippets.runePermissionOwnerGuardOther });
    await owner.reload();
    await owner.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const changedOwner = await owner.evaluate(() => {
      const read = key => JSON.parse(localStorage.getItem(key) || '{}');
      return {
        namespaced: read('opencode.global.dat:settings.v3'),
        bare: read('settings.v3'),
        rune: read('opencode.global.dat:rune.settings'),
        owner: JSON.parse(localStorage.getItem('opencode-intellij-permission-owner') || '{}'),
      };
    });
    assert(changedOwner.namespaced.permissions === undefined && changedOwner.bare.permissions === undefined &&
      changedOwner.rune.permissions === undefined &&
      changedOwner.namespaced.general?.locale === 'en' && changedOwner.owner.backend === 'native:other-contract',
      `Rune owner change retained permissions or lost unrelated settings: ${JSON.stringify(changedOwner)}`);
    await ownerContext.close();
    step = 'early-overlays';
    const earlyContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1000 },
    });
    await earlyContext.addInitScript({
      content: snippets.runeResponseModel,
    });
    const early = await earlyContext.newPage();
    await early.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await early.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await early.getByText('Plain response.', { exact: true }).waitFor({ timeout: 30000 });
    const earlyTab = early.getByRole('tab').filter({ hasText: 'Rune diff contract' }).first();
    await earlyTab.waitFor({ timeout: 30000 });
    const earlyPoint = await earlyTab.evaluate(element => {
      const rect = element.getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + rect.height / 2];
    });
    await early.mouse.move(...earlyPoint);
    await early.waitForTimeout(1000);
    assert(await early.locator('[data-opencode-intellij-path-preview]').count() === 0,
      'Rune received a duplicate plugin path-preview card');
    await early.setViewportSize({ width: 650, height: 900 });
    const earlyLabels = early.locator('[data-opencode-intellij-response-model]');
    await hoverResponseLabel(
      early,
      early.getByText('Plain response.', { exact: true }).first(),
      earlyLabels.first(),
    );
    assert(await earlyLabels.count() === 1, 'Rune early response overlay duplicated or missed its label');
    await earlyContext.close();
    step = 'duplicate-response';
    const duplicateContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const duplicate = await duplicateContext.newPage();
    await duplicate.goto(`${origin}/?session=${encodeURIComponent(duplicateID)}&directory=${encodeURIComponent(workspace)}`);
    await duplicate.getByText('Plain response.', { exact: true }).first().waitFor({ timeout: 30000 });
    await duplicate.evaluate(() => {
      window.__contractOverlayRefreshes = 0;
      const nativeFetch = window.fetch;
      window.__contractFetch = {
        pending: 0, info: 0, model: 0, locale: 0, successfulMessages: 0,
      };
      window.fetch = (...args) => {
        const url = String(args[0]?.url || args[0]);
        const message = url.includes('/message');
        const model = url.includes('/api/model');
        const locale = url.includes('i18n/');
        const info = !message && !model && !locale && url.includes('/api/session/');
        const tracked = message || model || locale || info;
        if (tracked) window.__contractFetch.pending++;
        return nativeFetch.apply(window, args).then(response => {
          if (info) window.__contractFetch.info++;
          if (model) window.__contractFetch.model++;
          if (locale) window.__contractFetch.locale++;
          if (message && response.ok) window.__contractFetch.successfulMessages++;
          return response;
        }).finally(() => { if (tracked) window.__contractFetch.pending--; });
      };
    });
    await duplicate.evaluate(responseModelRefreshScript);
    await hoverElement(duplicate, duplicate.getByText('Plain response.', { exact: true }).first());
    await duplicate.waitForFunction(() => window.__contractOverlayRefreshes > 0 &&
      window.__contractFetch.successfulMessages > 0 && window.__contractFetch.info > 0 &&
      window.__contractFetch.model > 0 && window.__contractFetch.locale > 0 &&
      window.__contractFetch.pending === 0, null, { timeout: 15000 })
      .catch(async error => {
        throw new Error('Rune duplicate-response refresh did not settle: ' + JSON.stringify({
          refreshes: await duplicate.evaluate(() => window.__contractOverlayRefreshes),
          fetch: await duplicate.evaluate(() => window.__contractFetch),
          labels: await duplicate.locator('[data-opencode-intellij-response-model]').count(),
        }), { cause: error });
      });
    await duplicate.evaluate(() => new Promise(resolve =>
      requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert(await duplicate.locator('[data-opencode-intellij-response-model]').count() === 0,
      'Rune ambiguous duplicate responses received an arbitrary model label');
    await duplicateContext.close();
    step = 'response-boundaries';
    const boundaryContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const boundary = await boundaryContext.newPage();
    await boundary.goto(`${origin}/?session=${encodeURIComponent(boundaryID)}&directory=${encodeURIComponent(workspace)}`);
    await boundary.getByText('After restart.', { exact: true }).first().waitFor({ timeout: 30000 });
    await boundary.evaluate(snippets.runeResponseModel);
    const boundaryLabel = async (text, id) => {
      await hoverElement(boundary, boundary.getByText(text, { exact: true }).first());
      const label = boundary.locator(`[data-opencode-intellij-response-model="${id}"]`);
      try {
        await label.waitFor({ state: 'attached', timeout: 15000 });
      } catch (error) {
        const diagnostic = await boundary.evaluate(() => ({
          labels: [...document.querySelectorAll('[data-opencode-intellij-response-model]')].map(element => ({
            id: element.getAttribute('data-opencode-intellij-response-model'), text: element.textContent,
          })),
          copyCandidates: [...document.querySelectorAll('[data-rune-a11y] button')].filter(element => {
            if (element.hasAttribute('aria-expanded') || element.hasAttribute('aria-haspopup')) return false;
            const rect = element.getBoundingClientRect();
            return rect.width >= 12 && rect.width <= 32 && Math.abs(rect.width - rect.height) <= 2;
          }).length,
          text: document.querySelector('[data-rune-a11y]')?.textContent?.slice(-3000),
        }));
        throw new Error(`${text}/${id}: ${error.message}; ${JSON.stringify(diagnostic)}`);
      }
      return label.textContent();
    };
    const beforeShell = await boundaryLabel('Before shell.', `msg_boundary_a_${suffix}`);
    assert(beforeShell.includes('4s') && beforeShell.includes('5,000.0 tok/s') &&
      !beforeShell.includes('10,000.0 tok/s'),
      `Rune first turn duration/TPS crossed a boundary or used the wrong rate: ${beforeShell}`);
    await hoverElement(boundary, boundary.getByText('After shell.', { exact: true }).first());
    assert(await boundary.locator(`[data-opencode-intellij-response-model="msg_boundary_b_${suffix}"]`).count() === 0,
      'Rune intermediate reply stole the later reply’s shared Copy response anchor');
    const afterRestart = await boundaryLabel('After restart.', `msg_boundary_c_${suffix}`);
    assert(afterRestart.includes('4s') && afterRestart.includes('20.0 tok/s'),
      `Rune synthetic metadata input was not honored: ${afterRestart}`);
    await boundaryContext.close();
    step = 'response-shell-final';
    const shellContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const shellFinal = await shellContext.newPage();
    await shellFinal.goto(`${origin}/?session=${encodeURIComponent(shellBoundaryID)}&directory=${encodeURIComponent(workspace)}`);
    await shellFinal.getByText('After shell.', { exact: true }).first().waitFor({ timeout: 30000 });
    await shellFinal.evaluate(snippets.runeResponseModel);
    await hoverElement(shellFinal, shellFinal.getByText('After shell.', { exact: true }).first());
    const shellLabel = shellFinal.locator(`[data-opencode-intellij-response-model="msg_shell_b_${suffix}"]`);
    await shellLabel.waitFor({ state: 'attached', timeout: 15000 });
    const shellText = await shellLabel.textContent();
    assert(shellText.includes('3s') && shellText.includes('5,000.0 tok/s') &&
      !shellText.includes('10,000.0 tok/s'),
      `Rune shell became a duration/TPS input or used the wrong rate: ${shellText}`);
    await shellContext.close();
    step = 'response-synthetic-final';
    const syntheticContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const syntheticFinal = await syntheticContext.newPage();
    await syntheticFinal.goto(`${origin}/?session=${encodeURIComponent(syntheticBoundaryID)}&directory=${encodeURIComponent(workspace)}`);
    await syntheticFinal.getByText('After restart.', { exact: true }).first().waitFor({ timeout: 30000 });
    await syntheticFinal.evaluate(snippets.runeResponseModel);
    await hoverElement(syntheticFinal, syntheticFinal.getByText('After restart.', { exact: true }).first());
    const syntheticLabel = syntheticFinal.locator(`[data-opencode-intellij-response-model="msg_synthetic_c_${suffix}"]`);
    await syntheticLabel.waitFor({ state: 'attached', timeout: 15000 });
    const syntheticText = await syntheticLabel.textContent();
    assert(syntheticText.includes('4s') && syntheticText.includes('20.0 tok/s') &&
      !syntheticText.includes('5,010.0 tok/s'),
      `Rune synthetic boundary was overwritten by an older user turn: ${syntheticText}`);
    await syntheticContext.close();
    step = 'response-reasoning';
    const reasoningContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const reasoning = await reasoningContext.newPage();
    await reasoning.goto(`${origin}/?session=${encodeURIComponent(reasoningID)}&directory=${encodeURIComponent(workspace)}`);
    for (const text of ['Hidden reasoning.', 'Visible reasoning.', 'Threshold equality.', 'Legacy reasoning.']) {
      await reasoning.getByText(text, { exact: true }).first().waitFor({ timeout: 30000 });
    }
    await reasoning.route(`**/api/session/${reasoningID}/message*`, async route => {
      const response = await route.fetch();
      const json = await response.json();
      const entries = json.data || json;
      if (Array.isArray(entries)) {
        for (const entry of entries) {
          if (entry.id !== `msg_reasoning_legacy_${suffix}`) continue;
          entry.parts = entry.content;
          delete entry.content;
        }
      }
      await route.fulfill({ contentType: 'application/json', body: JSON.stringify(json) });
    });
    await reasoning.evaluate(snippets.runeResponseModel);
    const reasoningLabel = async (text, id) => {
      await hoverElement(reasoning, reasoning.getByText(text, { exact: true }).first());
      const label = reasoning.locator(`[data-opencode-intellij-response-model="${id}"]`);
      await label.waitFor({ state: 'attached', timeout: 15000 });
      return label.textContent();
    };
    const hiddenReasoning = await reasoningLabel('Hidden reasoning.', `msg_reasoning_hidden_${suffix}`);
    assert(hiddenReasoning.includes('4s') && hiddenReasoning.includes('50.0 tok/s') &&
      !hiddenReasoning.includes('100.0 tok/s'),
      `Rune hidden reasoning did not use request time: ${hiddenReasoning}`);
    const visibleReasoning = await reasoningLabel('Visible reasoning.', `msg_reasoning_visible_${suffix}`);
    assert(visibleReasoning.includes('4s') && visibleReasoning.includes('10.0 tok/s') &&
      !visibleReasoning.includes('5.0 tok/s'),
      `Rune visible reasoning did not use decode time: ${visibleReasoning}`);
    const thresholdEquality = await reasoningLabel('Threshold equality.', `msg_reasoning_equal_${suffix}`);
    assert(thresholdEquality.includes('5s') && thresholdEquality.includes('3,000.0 tok/s') &&
      !thresholdEquality.includes('2,000.0 tok/s'),
      `Rune threshold equality did not use decode time: ${thresholdEquality}`);
    const legacyReasoning = await reasoningLabel('Legacy reasoning.', `msg_reasoning_legacy_${suffix}`);
    assert(legacyReasoning.includes('4s') && legacyReasoning.includes('100.0 tok/s') &&
      !legacyReasoning.includes('50.0 tok/s'),
      `Rune omitted content was treated as hidden reasoning: ${legacyReasoning}`);
    await reasoningContext.close();
    step = 'response-locale';
    for (const fixture of [
      { language: 'de-DE', catalog: 'de', unavailable: 'nicht verfügbar', seconds: 'Sek.', tps: 'Token/s' },
      { language: 'pt-BR', catalog: 'br', unavailable: 'indisponível', seconds: 'seg.', tps: 'tokens/s' },
      { language: 'he-IL', catalog: 'he', unavailable: 'לא זמין', seconds: 'שניות', tps: 'אסימונים/ש' },
      { language: 'nb-NO', catalog: 'no', unavailable: 'ikke tilgjengelig', seconds: 'sek.', tps: 'token/s' },
    ]) {
      const { language, catalog } = fixture;
      const localeContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: language, serviceWorkers: 'block',
        viewport: { width: 650, height: 900 },
      });
      const localized = await localeContext.newPage();
      await localized.goto(`${origin}/?session=${encodeURIComponent(boundaryID)}&directory=${encodeURIComponent(workspace)}`);
      await localized.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      const requests = [];
      await localized.route('**/i18n/*.json', route => {
        requests.push(route.request().url());
        return route.fulfill({ contentType: 'application/json', body: JSON.stringify({
          'dialog.model.unavailable': `{{model}} (${fixture.unavailable})`,
          'ui.message.duration.seconds': `{{count}} ${fixture.seconds}`,
          'ui.message.tokensPerSecond': `{{value}} ${fixture.tps}`,
        }) });
      });
      await localized.evaluate(language => {
        window.opencodeInitialLocale = undefined;
        document.documentElement.lang = language;
      }, language);
      const catalogResponse = localized.waitForResponse(
        response => response.url().endsWith(`/i18n/${catalog}.json`), { timeout: 15000 },
      );
      await localized.evaluate(snippets.runeResponseModel);
      try {
        await catalogResponse;
      } catch (error) {
        throw new Error(`Rune late locale ${language} did not request ${catalog}: ${requests.join(', ')}`);
      }
      assert(!requests.some(url => url.endsWith(`/i18n/${language}.json`)),
        `Rune late locale used a BCP47 catalog filename: ${requests.join(', ')}`);
      const localizedLabel = localized.locator(
        `[data-opencode-intellij-response-model="msg_boundary_a_${suffix}"]`,
      );
      await hoverResponseLabel(
        localized,
        localized.getByText('Before shell.', { exact: true }).first(),
        localizedLabel.first(),
      );
      const localizedText = await localizedLabel.first().textContent();
      const localizedSpans = await localizedLabel.first().evaluate(element =>
        [...element.children].map(child => child.textContent));
      const localizedNumber = new Intl.NumberFormat(language, {
        minimumFractionDigits: 1, maximumFractionDigits: 1,
      }).format(5000);
      assert(await localizedLabel.count() === 1 && await localizedLabel.first().isVisible() &&
        localizedSpans.includes(`test (${fixture.unavailable})`) &&
        localizedSpans.includes(`4 ${fixture.seconds}`) &&
        localizedSpans.includes(`${localizedNumber} ${fixture.tps}`) &&
        !localizedSpans.includes('test (unavailable)'),
        `Rune localized metadata was wrong for ${language}: ${JSON.stringify({ localizedText, localizedSpans })}`);
      await localeContext.close();
    }
    step = 'path-hover';
    const hoverContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    const hover = await hoverContext.newPage();
    await hover.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    const hoverTab = hover.getByRole('tab').filter({ hasText: 'Rune diff contract' }).first();
    await hoverTab.waitFor({ timeout: 30000 });
    await hover.evaluate(() => {
      window.__pathRequests = [];
      const previous = window.fetch;
      window.__previousPathFetch = previous;
      window.fetch = (...args) => {
        window.__pathRequests.push(String(args[0]));
        return previous.apply(window, args);
      };
    });
    const hoverPoint = await hoverTab.evaluate(element => {
      const rect = element.getBoundingClientRect();
      return [rect.left + rect.width / 2, rect.top + rect.height / 2];
    });
    await hover.mouse.move(...hoverPoint);
    await hover.waitForTimeout(1000);
    assert(await hover.locator('[data-opencode-intellij-path-preview]').count() === 0,
      'Rune installed the disabled duplicate path-preview adapter');
    const pathRequests = await hover.evaluate(() => window.__pathRequests);
    assert(!pathRequests.some(url => url.includes('/api/session?') || url.includes('/api/project')),
      'Disabled Rune path preview fetched session or project metadata');
    await hover.evaluate(() => { window.fetch = window.__previousPathFetch; });
    await hover.mouse.move(5, 500);
    await hoverContext.close();
    step = 'response-model';
    const responseContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const response = await responseContext.newPage();
    await response.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await response.getByText('Plain response.', { exact: true }).waitFor({ timeout: 30000 });
    await response.evaluate(snippets.runeResponseModel);
    await hoverElement(response, response.getByText('Plain response.', { exact: true }).first());
    const responseLabel = response.locator('[data-opencode-intellij-response-model]');
    await responseLabel.waitFor({ timeout: 15000 });
    assert(await responseLabel.count() === 1,
      'Rune response overlay labeled Markdown-rich or duplicate text');
    const responseText = await responseLabel.textContent();
    assert(responseText.includes('test (unavailable)') && responseText.includes('High') && responseText.includes('0s') &&
      !responseText.includes('Build') && !responseText.includes('(High)'),
      `Rune footer metadata has wrong model, variant, duration, or agent: ${responseText}`);
    const readFooterGeometry = () => response.evaluate(() => {
      const label = document.querySelector('[data-opencode-intellij-response-model]');
      const candidate = [...document.querySelectorAll('[data-rune-a11y] p')]
        .find(element => element.textContent === 'Plain response.');
      if (!label || !candidate) return { copyFound: false, reason: 'label-or-candidate' };
      const rect = candidate.getBoundingClientRect();
      const copyVisible = (element) => {
        for (let current = element; current; current = current.parentElement) {
          if (current.inert || current.getAttribute('aria-hidden') === 'true' ||
              current.getAttribute('aria-disabled') === 'true') return false;
          const style = getComputedStyle(current);
          if (style.display === 'none' || style.visibility === 'hidden' ||
              style.visibility === 'collapse' || style.opacity === '0') return false;
        }
        return true;
      };
      const candidates = [...document.querySelectorAll('[data-rune-a11y] button')].filter(element => {
        if (!copyVisible(element) || element.hasAttribute('aria-expanded') ||
            element.hasAttribute('aria-haspopup')) return false;
        const other = element.getBoundingClientRect();
        return other.width >= 12 && other.width <= 32 && Math.abs(other.width - other.height) <= 2 &&
          other.top >= rect.bottom - 4 && other.top <= rect.bottom + 80 &&
          other.left >= rect.left - 8 && other.left <= rect.right + 8;
      });
      const identified = candidates.filter(element =>
        element._a11yPath?.endsWith('/actions/copy') === true);
      const copy = identified.length === 1 ? identified[0] :
        candidates.length === 1 && !candidates[0]._a11yPath ? candidates[0] : null;
      if (!copy) {
        return { copyFound: false, reason: 'copy-anchor', candidates: candidates.length,
          identified: identified.length, candidateRect: rect.toJSON() };
      }
      const labelRect = label.getBoundingClientRect();
      const copyRect = copy.getBoundingClientRect();
      return { copyFound: true, copyPath: copy._a11yPath || '',
        labelLeft: labelRect.left, labelTop: labelRect.top, labelBottom: labelRect.bottom,
        copyRight: copyRect.right, copyTop: copyRect.top, copyBottom: copyRect.bottom,
        display: getComputedStyle(label).display };
    });
    const footerGeometry = await readFooterGeometry();
    assert(footerGeometry.copyFound === true,
      `Rune Copy response anchor was not found structurally: ${JSON.stringify(footerGeometry)}`);
    assert(footerGeometry.display === 'flex' && footerGeometry.labelLeft >= footerGeometry.copyRight &&
      footerGeometry.labelTop >= footerGeometry.copyTop && footerGeometry.labelBottom <= footerGeometry.copyBottom,
      `Rune footer metadata is not beside Copy response: ${JSON.stringify(footerGeometry)}`);
    await response.evaluate(() => {
      const copy = [...document.querySelectorAll('[data-rune-a11y] button')]
        .find(element => element._a11yPath?.endsWith('/actions/copy') === true);
      if (!copy) throw new Error('Copy identity fixture is missing');
      const rect = copy.getBoundingClientRect();
      const root = copy.closest('[id^="scroll-ses_"]');
      const makeControl = (path, top, hiddenAncestor) => {
        const button = document.createElement('button');
        button.type = 'button';
        button.textContent = 'Control';
        button._a11yPath = path;
        if (hiddenAncestor) {
          const wrapper = document.createElement('div');
          wrapper.inert = true;
          wrapper.setAttribute('aria-hidden', 'true');
          wrapper.style.cssText = `position:fixed;left:${rect.left}px;top:${top}px;width:20px;height:20px;`;
          button.style.cssText = 'position:absolute;left:0;top:0;width:20px;height:20px;' +
            'margin:0;padding:0;border:0;pointer-events:none;';
          wrapper.appendChild(button);
          root.appendChild(wrapper);
          return wrapper;
        }
        button.style.cssText = `position:fixed;left:${rect.left}px;top:${top}px;width:20px;height:20px;` +
          'margin:0;padding:0;border:0;pointer-events:none;';
        root.appendChild(button);
        return button;
      };
      window.__copyControls = [
        makeControl('/actions/comment', rect.top - 2, false),
        makeControl('/actions/copy', rect.top - 1, true),
      ];
    });
    await response.evaluate(() => new Promise(resolve =>
      requestAnimationFrame(() => requestAnimationFrame(resolve))));
    const controlledGeometry = await readFooterGeometry();
    assert(controlledGeometry.copyFound === true &&
      controlledGeometry.copyPath.endsWith('/actions/copy') &&
      controlledGeometry.labelLeft === footerGeometry.labelLeft &&
      controlledGeometry.labelTop === footerGeometry.labelTop &&
      controlledGeometry.copyRight === footerGeometry.copyRight &&
      controlledGeometry.copyTop === footerGeometry.copyTop,
      `Rune Copy anchor changed for unrelated or hidden controls: ${JSON.stringify({ footerGeometry, controlledGeometry })}`);
    await response.evaluate(() => {
      for (const button of window.__copyControls || []) button.remove();
      window.__copyControls = [];
    });
    await response.evaluate(() => new Promise(resolve =>
      requestAnimationFrame(() => requestAnimationFrame(resolve))));
    let augmentedBody = null;
    let messageRequests = 0;
    await response.route(`**/api/session/${id}/message*`, async route => {
      if (route.request().url().includes('cursor=')) {
        await route.continue();
        return;
      }
      messageRequests++;
      if (augmentedBody) {
        await route.fulfill({ contentType: 'application/json', body: augmentedBody });
        return;
      }
      const apiResponse = await route.fetch();
      const json = await apiResponse.json();
      const entries = json.data || json;
      if (Array.isArray(entries)) entries.unshift(
        { id: `msg_rune_second_idle_${suffix}`, type: 'idle', outcome: 'succeeded', time: { created: now + 43 } },
        { id: `msg_rune_second_${suffix}`, type: 'assistant', agent: 'build',
          model: { providerID: 'test', id: 'test' }, time: { created: now + 41, completed: now + 42 },
          content: [{ type: 'text', text: 'Second plain response.' }] },
        { id: `msg_rune_second_user_${suffix}`, type: 'user', text: 'Second fixture',
          time: { created: now + 40 } },
      );
      augmentedBody = JSON.stringify(json);
      await route.fulfill({ contentType: 'application/json', body: augmentedBody });
    });
    await appendSyntheticReply(response, 'Second plain response.');
    await hoverElement(response, response.getByText('Second plain response.', { exact: true }).first());
    await response.locator(`[data-opencode-intellij-response-model="msg_rune_second_${suffix}"]`)
      .waitFor({ timeout: 15000 })
      .catch(async () => {
        throw new Error('Rune new-turn response label was not refreshed: ' + JSON.stringify({
          messageRequests,
          labels: await response.locator('[data-opencode-intellij-response-model]').allTextContents(),
          part: await response.evaluate(() => ({
            connected: window.__secondPlainPart?.isConnected,
            text: window.__secondPlainPart?.textContent,
            rect: window.__secondPlainPart?.getBoundingClientRect().toJSON(),
          })),
          text: (await response.locator('body').innerText()).slice(-2000),
        }));
      });
    // Let the trailing refresh from mounting/hovering the new turn finish before measuring
    // position-only events. It runs up to 500 ms after the preceding data load completes.
    await response.waitForTimeout(700);
    const beforePositionEvents = messageRequests;
    await response.evaluate(() => {
      document.dispatchEvent(new Event('scroll'));
      window.dispatchEvent(new Event('resize'));
    });
    await response.waitForTimeout(700);
    assert(messageRequests === beforePositionEvents,
      `Rune scroll or same-mode resize triggered a message refresh: ${beforePositionEvents} -> ${messageRequests}`);
    const beforeMutationBurst = messageRequests;
    let afterFirstMutation = beforeMutationBurst;
    for (let index = 0; index < 10; index++) {
      await response.evaluate(index => {
        const part = document.createElement('span');
        part.textContent = `mutation-${index}`;
        document.querySelector('[data-rune-a11y]').appendChild(part);
      }, index);
      await response.waitForTimeout(index === 0 ? 150 : 20);
      if (index === 0) afterFirstMutation = messageRequests;
    }
    assert(messageRequests === afterFirstMutation,
      `Rune mutation burst caused back-to-back reads: ${beforeMutationBurst} -> ${afterFirstMutation} -> ${messageRequests}`);
    await response.waitForTimeout(500);
    assert(messageRequests === afterFirstMutation + 1,
      `Rune mutation burst did not coalesce into one trailing read: ${afterFirstMutation} -> ${messageRequests}`);
    await appendSyntheticReply(response, 'Second session response.', 'Second plain response.');
    await response.evaluate(({ secondID, workspace }) => {
      // Route and mirror can update in separate frames. While they disagree, neither
      // transcript may receive labels from the other session.
      history.replaceState(history.state, '', `/?session=${encodeURIComponent(secondID)}&directory=${encodeURIComponent(workspace)}`);
      window.dispatchEvent(new PopStateEvent('popstate', { state: history.state }));
    }, { secondID, workspace });
    await response.waitForFunction(() => !document.querySelector('[data-opencode-intellij-response-model]'),
      null, { timeout: 5000 });
    await response.evaluate(secondID => {
      window.__lastSyntheticPart.closest('[id^="scroll-ses_"]').id = `scroll-${secondID}`;
    }, secondID);
    await response.getByText('Second session response.', { exact: true }).waitFor({ state: 'attached', timeout: 15000 });
    await hoverElement(response, response.getByText('Second session response.', { exact: true }).first());
    await response.locator(`[data-opencode-intellij-response-model="msg_second_assistant_${suffix}"]`)
      .waitFor({ timeout: 15000 });
    assert(await response.locator(`[data-opencode-intellij-response-model="msg_rune_assistant_${suffix}"]`).count() === 0,
      'Rune response overlay kept the previous session label after navigation');
    await response.mouse.move(5, 500);
    await response.waitForFunction(() => [...document.querySelectorAll('[data-opencode-intellij-response-model]')]
      .every(element => getComputedStyle(element).display === 'none'), null, { timeout: 5000 });
    await response.setViewportSize({ width: 1500, height: 1000 });
    await response.waitForFunction(() => document.querySelectorAll('[data-opencode-intellij-response-model]').length === 0,
      null, { timeout: 5000 });
    await responseContext.close();
    step = 'response-model-fallback';
    const modelFallbackContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 650, height: 900 },
    });
    const modelFallback = await modelFallbackContext.newPage();
    await modelFallback.goto(`${origin}/?session=${encodeURIComponent(modelFallbackID)}&directory=${encodeURIComponent(workspace)}`);
    await modelFallback.getByText('Model fallback response.', { exact: true }).first().waitFor({ timeout: 30000 });
    // Keep Rune's real session intact and supply conflicting Location evidence only to the
    // overlay. Its duration may still come from the reply, but it cannot pick a model catalog.
    await modelFallback.evaluate(() => {
      window.__footerReads = [];
      window.__footerFetch = async (url, init) => {
        window.__footerReads.push({ url, redirect: init.redirect });
        if (/^\/api\/session\/[^/?]+$/.test(url)) {
          return Response.json({ data: { id: 'ses_wrong', location: { directory: '/other' } } });
        }
        if (url.startsWith('/api/model')) return Response.json({ data: [] });
        return fetch(url, init);
      };
    });
    await modelFallback.evaluate(`((fetch) => { ${snippets.runeResponseModel} })(window.__footerFetch)`);
    const fallbackLabel = modelFallback.locator(
      `[data-opencode-intellij-response-model="msg_model_fallback_reply_${suffix}"]`,
    );
    await hoverResponseLabel(
      modelFallback,
      modelFallback.getByText('Model fallback response.', { exact: true }).first(),
      fallbackLabel,
    );
    const fallbackText = await fallbackLabel.textContent();
    assert(fallbackText.includes('1s') && !fallbackText.includes('test (unavailable)') &&
      !fallbackText.includes('High'),
      `Rune response borrowed an earlier step's model: ${fallbackText}`);
    const footerReads = await modelFallback.evaluate(() => window.__footerReads);
    assert(footerReads.some(read => read.url === '/api/session/' + modelFallbackID) &&
      !footerReads.some(read => read.url.startsWith('/api/model')) &&
      footerReads.every(read => read.redirect === 'error'),
      `Rune overlay followed unverified Location evidence: ${JSON.stringify(footerReads)}`);
    const invalidReads = await modelFallback.evaluate(async () => {
      const before = window.__footerReads.length;
      history.replaceState(history.state, '', '/?session=ses_wrong&session=ses_other');
      window.dispatchEvent(new PopStateEvent('popstate', { state: history.state }));
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      return window.__footerReads.slice(before);
    });
    assert(!invalidReads.length && await fallbackLabel.count() === 0,
      `Rune overlay accepted an ambiguous route: ${JSON.stringify(invalidReads)}`);
    await modelFallbackContext.close();
    step = 'review';
    const reviewContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'de-DE', serviceWorkers: 'block',
    });
    const review = await reviewContext.newPage();
    await review.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
    await review.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await review.evaluate(() => { window.__diffCalls = []; });
    await review.evaluate(snippets.runeDiffs);
    await review.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
    await openReviewPanel(review);
    const reviewRow = review.locator('#review-tree-rows button[role="treeitem"]').filter({ hasText: 'README.md' }).first();
    await reviewRow.waitFor({ timeout: 15000 });
    await reviewRow.click({ force: true });
    await review.waitForFunction(() => window.__diffCalls.length > 0, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review tree target mismatch: ${JSON.stringify(call)}`);
    const clickReviewHeader = async label => {
      try {
        const header = await review.waitForFunction(() => {
          const buttons = [...document.querySelectorAll('#side-panel button[aria-expanded]')]
            .filter(button => button._a11yPath?.endsWith('/inner/file-header'));
          return buttons.length === 1 && buttons[0];
        }, null, { timeout: 5000 });
        const before = await header.evaluate(button => button.getAttribute('aria-expanded'));
        await header.asElement().click({ force: true });
        await review.waitForTimeout(150);
        assert(await header.evaluate(button => button.getAttribute('aria-expanded')) === before,
          `${label}: plain click toggled the native Review header`);
      } catch (error) {
        throw new Error(`${label}: ${error.message}; page=${(await review.locator('body').innerText()).slice(-3000)}`);
      }
    };
    await clickReviewHeader('review working header');
    await review.waitForFunction(() => window.__diffCalls.length > 1, null, { timeout: 5000 });
    call = await review.evaluate(() => window.__diffCalls.at(-1));
    assert(call?.filePath === 'README.md' && call?.partID === '' && call?.vcsMode === 'working' &&
      call?.frontend === 'rune-review', `Rune Review header target mismatch: ${JSON.stringify(call)}`);
    let scopeButton = await reviewScopeButton(review);
    assert(scopeButton.asElement(), 'Rune Review scope button was not found structurally');
    const scopeItems = review.locator('#popup-menu [role="menuitem"]');
    const waitForScopeMenu = async index => {
      try {
        await scopeItems.nth(index).waitFor({ timeout: 5000 });
      } catch (error) {
        const button = await scopeButton.evaluate(element => ({
          path: element._a11yPath || '', text: element.textContent,
          html: element.outerHTML.slice(0, 1200),
        }));
        const diagnostic = await review.evaluate(() => ({
          text: document.body.innerText.slice(-3000),
          menus: [...document.querySelectorAll('#popup-menu, [role="menu"]')].map(menu => ({
            id: menu.id, html: menu.outerHTML.slice(0, 2500),
          })),
          buttons: [...document.querySelectorAll('#side-panel button')].map(button => ({
            text: button.textContent, path: button._a11yPath || '',
            rect: button.getBoundingClientRect().toJSON(),
          })),
        }));
        throw new Error(`Rune Review scope menu item ${index} was not visible: ${error.message}; ` +
          JSON.stringify({ button, diagnostic }), { cause: error });
      }
    };
    const chooseScope = async mode => {
      await scopeButton.click({ force: true });
      await waitForScopeMenu(0);
      const item = await review.waitForFunction(mode =>
        [...document.querySelectorAll('#popup-menu [role="menuitem"]')]
          .find(button => button._a11yPath?.endsWith('/popup-item-' + mode)), mode, { timeout: 5000 });
      const point = await item.evaluate(element => {
        const rect = element.getBoundingClientRect();
        return [rect.left + rect.width / 2, rect.top + rect.height / 2];
      });
      await review.mouse.click(...point);
      await review.waitForTimeout(300);
    };
    await scopeButton.click({ force: true });
    await waitForScopeMenu(0);
    const scopeCount = await scopeItems.count();
    assert(scopeCount === 2 || scopeCount === 3,
      `Rune Review exposed an unknown scope menu shape: ${scopeCount}`);
    await review.keyboard.press('Escape');
    if (scopeCount === 3) {
      await chooseScope('branch');
      await clickReviewHeader('review branch header');
      await review.waitForFunction(() => window.__diffCalls.length > 2, null, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.messageID === '' && call?.filePath === 'README.md' && call?.partID === '' &&
        call?.vcsMode === 'branch' && call?.frontend === 'rune-review',
        `Rune branch target mismatch: ${JSON.stringify(call)}`);
      await review.waitForFunction(() => {
        const query = new URLSearchParams(location.search);
        const bytes = new TextEncoder().encode(query.get('directory'));
        const directory = btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
        const key = 'plugin.review:session@local\0' + directory + '/' + query.get('session');
        return JSON.parse(localStorage.getItem(key))?.mode === 'branch';
      }, null, { timeout: 12000 });
      const nativeBranch = review.waitForRequest(request =>
        request.url().split('?')[0] === origin + '/api/vcs/diff' &&
          /[?&]mode=branch(?:&|$)/.test(request.url()), { timeout: 30000 });
      await review.reload();
      await review.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
      await review.evaluate(() => { window.__diffCalls = []; });
      await review.evaluate(snippets.runeDiffs);
      if (!await reviewTreeVisible(review) && !await review.locator('#side-panel').count()) {
        await openReviewPanel(review);
      }
      await nativeBranch;
      await reviewRow.click({ force: true });
      await review.waitForFunction(() => window.__diffCalls.length === 1, null, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.vcsMode === 'branch' && call?.filePath === 'README.md',
        `Rune branch scope lost on reload: ${JSON.stringify(call)}`);
      scopeButton = await reviewScopeButton(review);
    }
    await chooseScope('turn');
    await review.waitForTimeout(500);
    const nativeLastTurnHeader = await review.evaluate(() => {
      const pane = document.querySelector('#side-panel');
      const button = [...(pane?.querySelectorAll('button[aria-expanded]') || [])]
        .find(button => button._a11yPath?.endsWith('/inner/file-header'));
      const heading = pane?.querySelector('h2');
      const rect = button?.getBoundingClientRect();
      return !!button && !!rect?.width && !!rect?.height && heading?.textContent.includes('README.md');
    });
    const lastTurnPath = nativeLastTurnHeader ? 'README.md' : 'README, 2026 final.md';
    const installHeader = async (headingText, structuralPath = null) => {
      await review.evaluate(({ headingText, structuralPath }) => {
        window.__syntheticReviewNodes?.forEach(node => node.remove());
        window.__syntheticReviewNodes = [];
        for (const button of document.querySelectorAll('#side-panel button[aria-expanded]')) {
          if (button._a11yPath?.endsWith('/inner/file-header')) button.remove();
        }
        let pane = document.querySelector('#side-panel');
        if (!pane) {
          pane = document.createElement('section');
          pane.id = 'side-panel';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(pane);
        }
        if (structuralPath) {
          const tree = document.createElement('div');
          tree.id = 'review-tree-rows';
          const selected = document.createElement('button');
          selected.setAttribute('role', 'treeitem');
          selected.setAttribute('aria-level', '1');
          selected.setAttribute('aria-selected', 'true');
          selected.setAttribute('aria-posinset', '1');
          selected.setAttribute('aria-setsize', '1');
          selected.textContent = structuralPath;
          tree.appendChild(selected);
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(tree);
          window.__syntheticReviewNodes.push(tree);
        }
        const heading = document.createElement('h2');
        heading._a11yPath = '/side-panel/review-diff-' +
          new URLSearchParams(location.search).get('session') + '/scroll/rows/df2';
        heading.textContent = headingText;
        heading.style.cssText = 'position:fixed;left:32px;top:200px;width:320px;height:32px;';
        const button = document.createElement('button');
        button.setAttribute('aria-expanded', 'true');
        button._a11yPath = heading._a11yPath + '/inner/file-header';
        button.textContent = 'Collapse file';
        button.style.cssText = 'position:fixed;left:32px;top:240px;width:320px;height:32px;';
        pane.prepend(heading, button);
        window.__syntheticReviewNodes.push(heading, button);
      }, { headingText, structuralPath });
    };
    const assertHeader = async (label, expectedPath) => {
      const before = await review.evaluate(() => window.__diffCalls.length);
      await clickReviewHeader(label);
      await review.waitForFunction(count => window.__diffCalls.length > count, before, { timeout: 5000 });
      call = await review.evaluate(() => window.__diffCalls.at(-1));
      assert(call?.messageID === '' && call?.filePath === expectedPath && call?.partID === '' &&
        call?.vcsMode === '' && call?.frontend === 'rune-review',
        `${label}: ${JSON.stringify(call)}`);
    };
    if (!nativeLastTurnHeader) {
      // This import has no snapshot tree IDs, so native last-turn Review is empty. Remove the
      // native tree and supply explicit structural or numeric fallback fixtures below.
      await review.evaluate(() => {
        window.__nativeReviewTree = document.querySelector('#review-tree-rows');
        window.__nativeReviewTree?.remove();
      });
      await installHeader(lastTurnPath + ', 1 hinzugefügt, 1 entfernt', lastTurnPath);
    }
    await assertHeader('review last-turn header', lastTurnPath);
    await review.evaluate(() => {
      window.__nativeReviewTree = document.querySelector('#review-tree-rows');
      window.__nativeReviewTree?.remove();
    });
    await installHeader('reports, 2026 final.kt, 1 added', 'reports, 2026 final.kt');
    await assertHeader('review comma filename header', 'reports, 2026 final.kt');
    for (const heading of ['reports, 2026 final, 1 added', 'reports, 2026 final, 1 added, 1 removed']) {
      await installHeader(heading, 'reports, 2026 final');
      await assertHeader('review extensionless comma filename', 'reports, 2026 final');
    }
    await installHeader('README.md, 1');
    const numericHeadingBefore = await review.evaluate(() => window.__diffCalls.length);
    await clickReviewHeader('review numeric heading without structural evidence');
    await review.waitForTimeout(300);
    assert(await review.evaluate(() => window.__diffCalls.length) === numericHeadingBefore,
      'Numeric heading text opened a guessed Review target');
    await installHeader('README.md, 1, 2', 'README.md');
    await assertHeader('review structural numeric heading', 'README.md');
    await installHeader('nested/README.md, 1 added', 'README.md');
    const staleHeaderBefore = await review.evaluate(() => window.__diffCalls.length);
    await clickReviewHeader('review stale selection');
    assert(await review.evaluate(() => window.__diffCalls.length) === staleHeaderBefore,
      'A stale Review header opened a different selected file');
    for (const heading of ['README.md, 1, 2', 'reports, 2026, 1']) {
      await installHeader(heading);
      const before = await review.evaluate(() => window.__diffCalls.length);
      await clickReviewHeader('review ambiguous numeric heading');
      await review.waitForTimeout(300);
      assert(await review.evaluate(() => window.__diffCalls.length) === before,
        `Ambiguous heading ${heading} opened a guessed target`);
    }
    await review.evaluate(() => window.__syntheticReviewNodes?.forEach(node => node.remove()));
    await reviewContext.close();
    const geometryContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1000 },
    });
    const geometry = await geometryContext.newPage();
    try {
      await geometry.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await geometry.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await geometry.evaluate(() => { window.__diffCalls = []; });
      await geometry.evaluate(snippets.runeDiffs);
      await geometry.evaluate(snippets.runeCommands.ToggleReviewPanel);
      await geometry.waitForTimeout(400);
      const installTree = async rows => {
        await geometry.evaluate(rows => {
          document.querySelector('#__contract_review_tree')?.remove();
          const tree = document.createElement('div');
          tree.id = '__contract_review_tree';
          tree.setAttribute('role', 'tree');
          tree.style.cssText = 'position:fixed;left:1200px;top:500px;width:280px;height:180px;';
          for (const row of rows) {
            const button = document.createElement('button');
            button.setAttribute('role', 'treeitem');
            button.setAttribute('aria-level', String(row.level));
            button.setAttribute('aria-posinset', String(row.position));
            button.setAttribute('aria-setsize', String(row.size));
            if (row.expanded) button.setAttribute('aria-expanded', 'true');
            button.textContent = row.text;
            button.style.cssText = `position:absolute;left:${row.left || 0}px;top:${row.top || 0}px;` +
              `width:${row.width || 280}px;height:28px;margin:0;padding:0;pointer-events:none;`;
            if (row.clip) {
              const clip = document.createElement('div');
              clip.style.cssText = 'position:absolute;left:0;top:0;width:40px;height:28px;overflow:hidden;';
              clip.appendChild(button);
              tree.appendChild(clip);
            } else {
              tree.appendChild(button);
            }
          }
          // Use the production tree id while keeping the fixture outside native Review geometry.
          document.querySelector('#review-tree-rows')?.remove();
          tree.id = 'review-tree-rows';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(tree);
          window.__diffCalls = [];
        }, rows);
      };
      const clickTree = async (x, y) => {
        await geometry.mouse.click(x, y);
        await geometry.waitForTimeout(180);
        return geometry.evaluate(() => window.__diffCalls.slice());
      };
      await installTree([
        { text: 'folder.kt', level: 1, position: 1, size: 2, expanded: true, top: 0 },
        { text: 'Makefile', level: 2, position: 2, size: 2, top: 30 },
      ]);
      let calls = await clickTree(1340, 514);
      assert(calls.length === 0, `Dotted directory opened a diff: ${JSON.stringify(calls)}`);
      calls = await clickTree(1340, 544);
      assert(calls.length === 1 && calls[0].filePath === 'folder.kt/Makefile',
        `Extensionless file lost its structural path: ${JSON.stringify(calls)}`);
      await geometry.evaluate(() => {
        let pane = document.querySelector('#side-panel');
        if (!pane) {
          pane = document.createElement('section');
          pane.id = 'side-panel';
          (document.querySelector('[data-rune-a11y]') || document.body).appendChild(pane);
        }
        pane.setAttribute('data-contract-review-pane', '');
        const heading = document.createElement('h2');
        heading._a11yPath = '/side-panel/review-diff-' +
          new URLSearchParams(location.search).get('session') + '/scroll/rows/df2';
        heading.textContent = 'dir/Main.kt, 1 added';
        const button = document.createElement('button');
        button.setAttribute('aria-expanded', 'true');
        button._a11yPath = heading._a11yPath + '/inner/file-header';
        pane.append(heading, button);
        button.textContent = 'Collapse file';
        button.style.cssText = 'position:fixed;left:1200px;top:700px;width:280px;height:28px;pointer-events:none;';
      });
      await installTree([
        { text: 'dir', level: 1, position: 1, size: 2, expanded: true, top: 0 },
        { text: 'Main.kt', level: 2, position: 2, size: 2, top: 30 },
      ]);
      calls = await clickTree(1340, 714);
      assert(calls.length === 1 && calls[0].filePath === 'dir/Main.kt',
        `Valid flattened Review rows were rejected: ${JSON.stringify(calls)}`);
      await installTree([{ text: 'Main.kt', level: 2, position: 2, size: 2, top: 0 }]);
      calls = await clickTree(1340, 514);
      assert(calls.length === 0, `Virtualized leaf guessed missing ancestors: ${JSON.stringify(calls)}`);
      await installTree([{ text: 'Clipped.kt', level: 1, position: 1, size: 1, left: 30, width: 200, clip: true }]);
      calls = await clickTree(1300, 514);
      assert(calls.length === 0, `Clipped-out row opened a diff: ${JSON.stringify(calls)}`);
      calls = await clickTree(1235, 514);
      assert(calls.length === 1 && calls[0].filePath === 'Clipped.kt',
        `Visible clipped row was not targetable: ${JSON.stringify(calls)}`);
    } finally {
      await geometryContext.close();
    }
    step = 'boot-recovery';
    const runBootRecoverySuite = async () => {
      for (const asset of ['boot.js', 'app.js', 'app_bg.wasm', ...(splitBoot ? ['chunk-loader.js'] : [])]) {
        const bootContext = await page.context().browser().newContext({
          extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
        });
        const boot = await bootContext.newPage();
        try {
          await bootContext.addInitScript(() => { window.__chunkCalls = []; });
          await bootContext.addInitScript({ content: snippets.runeChunks });
          const assetPattern = url => url.pathname.endsWith('/' + asset);
          let aborted = 0;
          await boot.route(assetPattern, route => { aborted++; return route.abort('failed'); });
          await boot.goto(origin).catch(() => {});
          await boot.waitForFunction(() => window.__chunkCalls.length > 0, null, { timeout: 15000 })
            .catch(async () => {
              throw new Error(`Rune ${asset} boot failure was not reported: ` + JSON.stringify({
                aborted, calls: await boot.evaluate(() => window.__chunkCalls),
                text: await boot.locator('body').innerText().catch(() => ''),
              }));
            });
          assert(aborted > 0 && await boot.evaluate(() => window.__chunkCalls.length === 1),
            `Expected one recovery signal for the failed Rune ${asset} request`);
        } finally {
          await bootContext.close();
        }
      }
      const negativeContext = await page.context().browser().newContext({
        extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      });
      const negative = await negativeContext.newPage();
      try {
        await negativeContext.addInitScript(() => { window.__chunkCalls = []; });
        await negativeContext.addInitScript({ content: snippets.runeChunks });
        await negative.goto(origin);
        await negative.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
        await negative.evaluate(() => {
          for (const reason of [new Error('Failed to fetch'), new Error('WebAssembly.compile()')]) {
            const event = new Event('unhandledrejection');
            Object.defineProperty(event, 'reason', { value: reason });
            window.dispatchEvent(event);
          }
          window.dispatchEvent(new ErrorEvent('error', { message: 'Failed to fetch' }));
          const details = document.createElement('textarea');
          details.readOnly = true;
          details.value = 'Failed to fetch dynamically imported module: /assets/example.js';
          document.body.append(details);
          const status = document.createElement('div');
          status.id = 'status';
          status.dataset.kind = 'error';
          status.textContent = 'Failed to fetch /app.js';
          document.body.append(status);
        });
        await negative.waitForTimeout(400);
        assert(await negative.evaluate(() => window.__chunkCalls.length) === 0,
          'A healthy Rune page reported application text or an unrelated fetch as a failed asset');
      } finally {
        await negativeContext.close();
      }
    };
    await runBootRecoverySuite();
    step = 'auto-accept';
    const autoContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    try {
      const auto = await autoContext.newPage();
      const projectKey = `local\0${session.projectID}`;
      await auto.addInitScript(key => {
        // The entire V3 project map supersedes the older map, including a removed override.
        localStorage.setItem('opencode.global.dat:rune.settings', JSON.stringify({
          permissions: { autoApprove: false, projects: { [key]: true } },
        }));
        localStorage.setItem('opencode.global.dat:settings.v3', JSON.stringify({
          permissions: { autoApprove: false, autoApproveProjects: {} },
        }));
        window.__states = [];
      }, projectKey);
      await auto.goto(`${origin}/?session=${encodeURIComponent(id)}&directory=${encodeURIComponent(workspace)}`);
      await auto.locator(`[id="scroll-${id}"]`).waitFor({ timeout: 30000 });
      await auto.evaluate(snippets.runeAutoAcceptState.replaceAll('FIXTURE_PROJECT_ID', session.projectID));
      assert(await auto.evaluate(() => window.__states.at(-1)) === '0',
        'Rune Auto-Accept restored an obsolete project override');
      for (const enabled of [true, false]) {
        await auto.evaluate(snippets.runeCommands.ToggleAutoAcceptPermissions);
        await auto.waitForFunction(({ key, enabled }) => {
          const permissions = JSON.parse(localStorage.getItem('opencode.global.dat:settings.v3'))?.permissions;
          return !!permissions?.autoApproveProjects?.[key] === enabled && !permissions?.autoApprove &&
            window.__states.at(-1) === (enabled ? '1' : '0');
        }, { key: projectKey, enabled }, { timeout: 8000 })
          .catch(() => { throw new Error(`Rune Auto-Accept did not toggle to ${enabled}`); });
      }
    } finally {
      await autoContext.close();
    }
    step = 'file-browser';
    const fileContext = await page.context().browser().newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
      viewport: { width: 1500, height: 1200 },
    });
    const files = await fileContext.newPage();
    let fileAction = 'setup';
    let fileSequence = 0;
    try {
      assert(fileWorkspace, 'Rune file-browser workspace was not provisioned');
      const created = await fileContext.request.post(`${origin}/api/session`, {
        data: { title: 'Rune file browser', location: { directory: fileWorkspace } },
      });
      assert(created.ok(), `Rune file-browser session creation failed: ${created.status()}`);
      const fileSession = (await created.json()).data;
      await files.goto(`${origin}/?session=${encodeURIComponent(fileSession.id)}&directory=${encodeURIComponent(fileWorkspace)}`);
      await files.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
      await files.locator('[id^="scroll-ses_"]').waitFor({ timeout: 30000 });
      const primaryModifier = await files.evaluate(() =>
        /Mac|iPhone|iPod|iPad/.test(navigator.platform) ? 'Meta' : 'Control');
      const row = text => {
        const escaped = text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
        return files.locator('#files-tree-rows button[role="treeitem"]')
          .filter({ hasText: new RegExp(`^${escaped}$`) });
      };
      const clickPath = async (suffix, modifiers = []) => {
        const handle = await files.evaluateHandle(path =>
          [...document.querySelectorAll('[data-rune-a11y] button')]
            .find(element => element._a11yPath?.endsWith(path)) || null, suffix);
        const element = handle.asElement();
        if (!element) {
          await handle.dispose();
          throw new Error(`Rune structural control was missing: ${suffix}`);
        }
        await element.click({ modifiers, force: true });
        await handle.dispose();
        await files.waitForTimeout(120);
      };
      const clickRow = async (text, modifiers = []) => {
        fileAction = `#${++fileSequence} click ${text} ${modifiers.join('+')}`;
        const target = row(text);
        assert(await target.count() === 1, `Rune file row was missing or ambiguous: ${text}`);
        await target.click({ modifiers, force: true });
        await files.waitForTimeout(120);
      };
      const assertCalls = async expected => {
        fileAction = `calls ${expected.join(',')}`;
        const calls = await files.evaluate(() => window.__fileCalls.map(call => ({
          href: call.href, directory: call.directory, partID: call.partID, literal: call.literal,
        })));
        assert(JSON.stringify(calls.map(call => call.href)) === JSON.stringify(expected) &&
          calls.every(call => call.directory === fileWorkspace && call.partID === '' && call.literal === true) &&
          await files.evaluate(() => window.__diffCalls.length) === 0,
        `Rune file-browser callbacks were wrong: ${JSON.stringify({ calls, expected })}`);
      };
      const assertExpanded = async (text, expected) => {
        fileAction = `expanded ${text} ${expected}`;
        await files.waitForFunction(({ text, expected }) => {
          const row = [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')]
            .find(element => element.textContent === text);
          return row?.getAttribute('aria-expanded') === String(expected);
        }, { text, expected }, { timeout: 5000 });
      };

      const openBrowser = async () => {
        fileAction = 'open browser';
        await files.evaluate(() => { window.__fileCalls = []; window.__diffCalls = []; });
        await files.evaluate(snippets.runeDiffs);
        await files.evaluate(snippets.runeFiles);
        await files.evaluate(snippets.runeExternal);
        await files.evaluate(snippets.runeCode);
        await files.evaluate(snippets.runeCommands.OpenFile);
        await files.waitForFunction(() =>
          !!document.querySelector('#files-tree-rows, #switcher[role="dialog"]'),
        null, { timeout: 5000 });
        if (!(await files.locator('#files-tree-rows').count())) {
          await files.keyboard.type('open file');
          const browse = await files.waitForFunction(() =>
            [...document.querySelectorAll('[data-rune-a11y] button')]
              .find(element => /\/(?:sw|palette-row)-command:file\.browse$/.test(element._a11yPath))?._a11yPath,
          null, { timeout: 5000 });
          await files.waitForTimeout(250);
          await clickPath(await browse.jsonValue());
        }
        await files.locator('#files-tree-rows').waitFor({ timeout: 15000 });
        fileAction = 'initial rows';
        await row('notes.md').waitFor({ state: 'attached', timeout: 15000 });
        await row('toolkit').waitFor({ state: 'attached', timeout: 15000 });
        await files.waitForTimeout(500);
      };
      await openBrowser();
      await row('notes.md').evaluate(element => {
        const duplicate = element.cloneNode(true);
        element.parentElement.appendChild(duplicate);
      });
      assert(await row('notes.md').count() === 2, 'Duplicate-label fixture was not detected');
      await row('notes.md').evaluateAll(elements => elements.slice(1).forEach(element => element.remove()));
      assert(await row('notes.md').count() === 1, 'Duplicate-label cleanup failed');

      // Modified directory clicks keep OpenCode's native expansion and send no IDE callback.
      await clickRow('toolkit', ['Alt']);
      await assertExpanded('toolkit', true);
      await assertCalls([]);
      await row('toolkit.sh').waitFor({ timeout: 5000 });

      // A plain file click opens the exact IDE editor without a native Rune tab.
      await clickRow('toolkit.sh');
      await files.waitForFunction(() => window.__fileCalls.length === 1, null, { timeout: 5000 });
      await assertCalls(['toolkit/toolkit.sh']);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^toolkit.sh$/ }).count() === 0,
      'Plain nested Rune file row also opened a native file tab');

      await clickRow('toolkit', ['Alt']);
      await assertExpanded('toolkit', false);
      await assertCalls(['toolkit/toolkit.sh']);

      // A plain directory click reveals Project View and suppresses native expansion.
      await clickRow('toolkit');
      await files.waitForFunction(() => window.__fileCalls.length === 2, null, { timeout: 5000 });
      await assertExpanded('toolkit', false);
      await assertCalls(['toolkit/toolkit.sh', 'toolkit/']);

      // Modified directory clicks expand natively without another IDE callback.
      await clickRow('toolkit', ['Alt']);
      await assertExpanded('toolkit', true);
      await assertCalls(['toolkit/toolkit.sh', 'toolkit/']);

      const expectedCalls = ['toolkit/toolkit.sh', 'toolkit/'];
      for (const name of fileSpecialNames) {
        expectedCalls.push(name);
        await clickRow(name);
        await files.waitForFunction(count => window.__fileCalls.length === count,
          expectedCalls.length, { timeout: 5000 });
      }
      if (fileNestedSpecialName) {
        expectedCalls.push(fileNestedSpecialName);
        await clickRow(fileNestedSpecialName.split('/').pop());
        await files.waitForFunction(count => window.__fileCalls.length === count,
          expectedCalls.length, { timeout: 5000 });
      }
      await assertCalls(expectedCalls);

      expectedCalls.push('notes.md');
      await clickRow('notes.md');
      await files.waitForFunction(count => window.__fileCalls.length === count,
        expectedCalls.length, { timeout: 5000 });
      await assertCalls(expectedCalls);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^notes.md$/ }).count() === 0,
      'Plain Rune file row also opened a native file tab');

      // Intermediate pointer motion is not stale when a plain click ends on the same row.
      const moveRow = row('notes.md');
      await moveRow.scrollIntoViewIfNeeded();
      const moveBox = await moveRow.boundingBox();
      assert(moveBox, 'Rune pointer-motion row has no click geometry');
      const moveX = moveBox.x + moveBox.width / 2;
      const moveY = moveBox.y + moveBox.height / 2;
      expectedCalls.push('notes.md');
      await files.mouse.move(moveX, moveY);
      await files.mouse.down();
      // Reproduce a canvas drag that lost native capture while the button was held.
      // Rune used to apply the delayed file activation to the next directory click.
      await files.evaluate(() => {
        const canvas = document.querySelector('canvas[data-rune-canvas]');
        if (canvas.hasPointerCapture(1)) canvas.releasePointerCapture(1);
      });
      await files.mouse.move(moveX + 20, moveY, { steps: 4 });
      await files.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      await files.mouse.move(moveX, moveY, { steps: 4 });
      await files.mouse.up();
      await files.waitForFunction(count => window.__fileCalls.length === count,
        expectedCalls.length, { timeout: 5000 });
      await clickRow('toolkit');
      expectedCalls.push('toolkit/');
      await files.waitForTimeout(500);
      await assertCalls(expectedCalls);
      await assertExpanded('toolkit', true);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^notes.md$/ }).count() === 0,
      'Plain pointer motion opened a duplicate native Rune tab');

      // Releasing a modifier between pointer-down and click preserves native OpenCode behavior.
      const releaseRow = row('notes.md');
      await releaseRow.scrollIntoViewIfNeeded();
      const releaseBox = await releaseRow.boundingBox();
      assert(releaseBox, 'Rune modifier-release row has no click geometry');
      await files.keyboard.down(primaryModifier);
      await files.mouse.move(releaseBox.x + releaseBox.width / 2, releaseBox.y + releaseBox.height / 2);
      await files.mouse.down();
      await files.keyboard.up(primaryModifier);
      await files.mouse.up();
      await files.waitForFunction(() =>
        [...document.querySelectorAll('[data-rune-a11y] button[role="tab"]')]
          .some(element => element.textContent === 'notes.md'),
      null, { timeout: 5000 });
      await files.waitForTimeout(500);
      await assertCalls(expectedCalls);
      assert(await files.locator('[data-rune-a11y] button[role="tab"]')
        .filter({ hasText: /^notes.md$/ }).count() === 1,
      'Modified release did not preserve native Rune behavior');

      await openBrowser();

      if (await row('toolkit').getAttribute('aria-expanded') === 'true') {
        await clickRow('toolkit', [primaryModifier]);
        await assertExpanded('toolkit', false);
        await assertCalls([]);
      }
      fileAction = 'keyboard directory';
      const keyboardDirectoryBefore = await files.evaluate(() => {
        const row = [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')]
          .find(element => element.textContent === 'toolkit');
        const canvas = document.querySelector('canvas[data-rune-canvas]');
        if (!row || !canvas) return -1;
        const rect = row.getBoundingClientRect();
        const proxy = document.createElement('div');
        proxy.id = '__contract_directory_proxy';
        proxy.setAttribute('role', 'treeitem');
        proxy.setAttribute('aria-label', row.getAttribute('aria-label') || row.textContent);
        proxy.textContent = row.textContent;
        proxy.style.cssText = `position:fixed;pointer-events:none;left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
        document.body.append(proxy);
        canvas.focus();
        canvas.setAttribute('aria-activedescendant', proxy.id);
        return window.__fileCalls.length;
      });
      assert(keyboardDirectoryBefore >= 0, 'Rune directory keyboard fixture is missing');
      await files.waitForTimeout(50);
      assert(await row('toolkit').getAttribute('aria-expanded') === 'false',
        'Rune directory keyboard fixture did not start collapsed');
      await files.keyboard.press('Enter');
      await files.waitForFunction(count => window.__fileCalls.length === count,
        keyboardDirectoryBefore + 1, { timeout: 5000 });
      await files.waitForTimeout(100);
      assert(await files.evaluate(() => window.__fileCalls.length) === keyboardDirectoryBefore + 1 &&
        await files.evaluate(() => window.__fileCalls.at(-1)?.href) === 'toolkit/' &&
        await files.evaluate(() => window.__diffCalls.length) === 0,
        'Rune canvas-proxy Enter on a directory did not deliver exactly one Project View request');
      await assertExpanded('toolkit', false);
      await files.evaluate(() => {
        document.getElementById('__contract_directory_proxy')?.remove();
        document.querySelector('canvas[data-rune-canvas]')?.removeAttribute('aria-activedescendant');
        window.__fileCalls = []; window.__diffCalls = [];
      });

      const heldDirectory = await row('toolkit').evaluate(element => {
        element.focus();
        const before = window.__fileCalls.length;
        const keydown = (repeat, altKey = false) => new KeyboardEvent('keydown', {
          key: 'Enter', repeat, altKey, bubbles: true, cancelable: true, composed: true,
        });
        const keyup = (altKey = false) => new KeyboardEvent('keyup', {
          key: 'Enter', altKey, bubbles: true, cancelable: true, composed: true,
        });
        element.dispatchEvent(keydown(false));
        element.dispatchEvent(new MouseEvent('click', {
          bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
        }));
        const afterClick = window.__fileCalls.length;
        element.dispatchEvent(keydown(true));
        const afterRepeat = window.__fileCalls.length;
        element.dispatchEvent(keyup());
        const first = window.__fileCalls.length;
        element.dispatchEvent(keydown(false));
        const afterSecondPress = window.__fileCalls.length;
        const expandedAfterHeld = element.getAttribute('aria-expanded');
        const literalPaths = window.__fileCalls.every(call => call.href === 'toolkit/' && call.literal);
        let nativeModified = 0;
        const nativeListener = event => {
          if (event.type === 'keydown' || event.type === 'click') nativeModified++;
        };
        element.addEventListener('keydown', nativeListener);
        element.addEventListener('click', nativeListener);
        element.dispatchEvent(keydown(true, true));
        element.dispatchEvent(new MouseEvent('click', {
          bubbles: true, cancelable: true, composed: true, detail: 0, button: 0, altKey: true,
        }));
        const expandedAfterModified = element.getAttribute('aria-expanded');
        element.dispatchEvent(keydown(true));
        element.dispatchEvent(new MouseEvent('click', {
          bubbles: true, cancelable: true, composed: true, detail: 0, button: 0,
        }));
        element.dispatchEvent(keyup());
        element.removeEventListener('keydown', nativeListener);
        element.removeEventListener('click', nativeListener);
        element.dispatchEvent(keydown(false));
        element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Alt', altKey: true, bubbles: true }));
        element.dispatchEvent(new KeyboardEvent('keyup', { key: 'Alt', bubbles: true }));
        element.dispatchEvent(keyup());
        return {
          before, first, afterClick, afterRepeat, afterSecondPress, expandedAfterHeld,
          expandedAfterModified, literalPaths, nativeModified,
          modifiedDelta: window.__fileCalls.length - afterSecondPress,
        };
      });
      assert(heldDirectory.first === heldDirectory.before + 1 &&
        heldDirectory.afterClick === heldDirectory.before &&
        heldDirectory.afterRepeat === heldDirectory.before &&
        heldDirectory.afterSecondPress === heldDirectory.first &&
        heldDirectory.expandedAfterHeld === 'false' && heldDirectory.expandedAfterModified === 'true' &&
        heldDirectory.literalPaths && heldDirectory.nativeModified >= 4 &&
        heldDirectory.modifiedDelta === 0,
        `Rune held directory Enter repeat lifecycle was wrong: ${JSON.stringify(heldDirectory)}`);
      const physicalHeldClick = await row('toolkit').evaluate(element => {
        element.focus();
        const before = window.__fileCalls.length;
        let native = 0;
        const listener = () => { native++; };
        element.addEventListener('click', listener);
        const gesture = altKey => {
          element.dispatchEvent(new KeyboardEvent('keydown', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
          element.dispatchEvent(new MouseEvent('click', {
            bubbles: true, cancelable: true, composed: true, detail: 1, button: 0,
            pointerType: 'mouse', altKey,
          }));
          element.dispatchEvent(new KeyboardEvent('keyup', {
            key: 'Enter', bubbles: true, cancelable: true, composed: true,
          }));
        };
        gesture(false);
        const afterPlain = window.__fileCalls.length;
        gesture(true);
        element.removeEventListener('click', listener);
        return { before, afterPlain, afterModified: window.__fileCalls.length, native };
      });
      assert(physicalHeldClick.afterPlain === physicalHeldClick.before &&
        physicalHeldClick.afterModified === physicalHeldClick.before && physicalHeldClick.native >= 2,
        `Rune physical click did not cancel held file gesture cleanly: ${JSON.stringify(physicalHeldClick)}`);
      await files.evaluate(() => { window.__fileCalls = []; window.__diffCalls = []; });

      // Both modifier transition directions keep directory delivery and native expansion on the
      // same side of the ownership decision.
      const transitionDirectory = row('toolkit');
      await transitionDirectory.scrollIntoViewIfNeeded();
      if (await transitionDirectory.getAttribute('aria-expanded') === 'true') {
        await clickRow('toolkit', [primaryModifier]);
        await assertExpanded('toolkit', false);
      }
      const directoryCallsBefore = await files.evaluate(() => window.__fileCalls.length);
      const directoryBox = await transitionDirectory.boundingBox();
      assert(directoryBox, 'Rune directory-transition row has no click geometry');
      await files.mouse.move(directoryBox.x + directoryBox.width / 2,
        directoryBox.y + directoryBox.height / 2);
      await files.mouse.down();
      await files.keyboard.down(primaryModifier);
      await files.mouse.up();
      await files.keyboard.up(primaryModifier);
      await assertExpanded('toolkit', true);
      assert(await files.evaluate(() => window.__fileCalls.length) === directoryCallsBefore,
        'Plain-to-modified directory click also revealed Project View');

      await files.keyboard.down(primaryModifier);
      await files.mouse.down();
      await files.keyboard.up(primaryModifier);
      await files.mouse.up();
      await assertExpanded('toolkit', false);
      assert(await files.evaluate(() => window.__fileCalls.length) === directoryCallsBefore,
        'Modified-to-plain directory click also revealed Project View');
      for (const expanded of [true, false]) {
        await files.mouse.down();
        await files.keyboard.press(primaryModifier);
        await files.mouse.up();
        await assertExpanded('toolkit', expanded);
        assert(await files.evaluate(() => window.__fileCalls.length) === directoryCallsBefore,
          'A modifier released during a directory press also revealed Project View');
      }

      const pointForRow = (text = 'toolkit') => row(text).evaluate(element => {
        const rect = element.getBoundingClientRect();
        return {
          clientX: rect.left + rect.width / 2,
          clientY: rect.top + rect.height / 2,
          top: element.style.top,
        };
      });
      const dispatch = async (type, point) => {
        await files.evaluate(({ type, point }) => {
          const init = {
            bubbles: true, cancelable: true, composed: true,
            clientX: point.clientX, clientY: point.clientY, altKey: false,
          };
          const event = type === 'click'
            ? new MouseEvent(type, { ...init, detail: 1, button: 0, buttons: 0 })
            : new PointerEvent(type, {
              ...init, pointerId: 91, pointerType: 'mouse', isPrimary: true,
              button: 0, buttons: type === 'pointerdown' ? 1 : 0,
            });
          document.querySelector('canvas[data-rune-canvas]').dispatchEvent(event);
        }, { type, point });
        await files.waitForTimeout(80);
      };

      let point = await pointForRow();
      await dispatch('pointerdown', point);
      await row('toolkit').evaluate(element => {
        element.style.top = `${element.getBoundingClientRect().top + 140}px`;
      });
      await dispatch('pointerup', point);
      await dispatch('click', point);
      await assertCalls([]);
      await row('toolkit').evaluate((element, top) => { element.style.top = top; }, point.top);

      point = await pointForRow();
      await dispatch('pointerdown', point);
      await dispatch('pointercancel', point);
      await dispatch('click', point);
      await assertCalls([]);

      const downPoint = await pointForRow('toolkit');
      const otherPoint = await pointForRow('notes.md');
      await dispatch('pointerdown', downPoint);
      await dispatch('pointermove', otherPoint);
      await dispatch('pointerup', otherPoint);
      await dispatch('click', otherPoint);
      await assertCalls([]);

      await files.evaluate(() => {
        const tree = document.querySelector('#files-tree-rows');
        for (const existing of tree.querySelectorAll('button[role="treeitem"]')) {
          existing.style.display = 'none';
        }
        const row = document.createElement('button');
        row.setAttribute('role', 'treeitem');
        row.setAttribute('aria-expanded', 'false');
        row.textContent = 'unknown';
        row._a11yPath = '/unknown';
        row.style.cssText = 'position:absolute;left:625px;top:209px;width:217px;height:28px;';
        tree.appendChild(row);
        window.__unknownRow = row;
      });
      point = await pointForRow('unknown');
      const unknownHits = await files.evaluate(({ x, y }) =>
        [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')].filter(row => {
          const style = getComputedStyle(row);
          if (style.display === 'none' || style.visibility === 'hidden') return false;
          const rect = row.getBoundingClientRect();
          return rect.width > 0 && rect.height > 0 && x >= rect.left && x <= rect.right &&
            y >= rect.top && y <= rect.bottom;
        }).length, { x: point.clientX, y: point.clientY });
      assert(unknownHits === 1, `Unknown-path fixture had ${unknownHits} geometric hits`);
      await dispatch('pointerdown', point);
      await dispatch('pointerup', point);
      await dispatch('click', point);
      await assertCalls([]);
      await files.evaluate(() => window.__unknownRow.remove());
      console.log('PASS Rune file-browser plain IDE navigation and modified native behavior');
    } catch (error) {
      const diagnostic = await files.evaluate(() => ({
        calls: window.__fileCalls,
        text: document.body.innerText.slice(-1500),
        rows: [...document.querySelectorAll('#files-tree-rows button[role="treeitem"]')].map(element => ({
          text: element.textContent, expanded: element.getAttribute('aria-expanded'),
        })),
      }));
      throw new Error(`${fileAction}: ${error.message}; ${JSON.stringify(diagnostic)}`);
    } finally {
      await fileContext.close();
    }
    assert(errors.length === 0, `Rune page errors: ${errors.join('; ')}`);
    console.log('PASS Rune routes, diffs, links, input, commands, keybinds, and Auto-Accept');
  } catch (error) {
    throw new Error(`${step}: ${error.message}`);
  } finally {
    await context.close();
  }
}
