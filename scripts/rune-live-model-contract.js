async (page, { origin, workspace, authorization, snippets, liveModel, evidenceDir }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  const hash = liveModel.indexOf('#');
  const reference = hash < 0 ? liveModel : liveModel.slice(0, hash);
  const variant = hash < 0 ? '' : liveModel.slice(hash + 1);
  const slash = reference.indexOf('/');
  const providerID = reference.slice(0, slash);
  const id = reference.slice(slash + 1);
  assert(slash > 0 && providerID && id && variant, `Invalid live model reference: ${liveModel}`);

  const context = await page.context().browser().newContext({
    extraHTTPHeaders: { Authorization: authorization },
    locale: 'en-US',
    serviceWorkers: 'block',
    viewport: { width: 650, height: 900 },
  });
  await context.addInitScript({ content: snippets.runeResponseModel });
  const live = await context.newPage();
  const screenshot = async name => {
    if (evidenceDir) await live.screenshot({ path: `${evidenceDir}/${name}` });
  };
  const api = async (path, body) => {
    const response = body === undefined
      ? await live.request.get(origin + path)
      : await live.request.post(origin + path, { data: body });
    const text = await response.text();
    assert(response.ok(), `${path} returned ${response.status()}: ${text.slice(0, 800)}`);
    return text ? JSON.parse(text) : {};
  };

  try {
    let target;
    const catalogDeadline = Date.now() + 60_000;
    while (!target && Date.now() < catalogDeadline) {
      const query = `location%5Bdirectory%5D=${encodeURIComponent(workspace)}`;
      const catalog = await api(`/api/model?${query}`);
      target = catalog.data?.find(model => model.providerID === providerID && model.id === id);
      if (!target) await live.waitForTimeout(500);
    }
    assert(target, `Live model ${providerID}/${id} was not present in the catalog`);
    assert(target.variants?.some(item => item.id === variant),
      `Live model ${providerID}/${id} does not offer variant ${variant}`);
    console.log('LIVE_MODEL_CATALOG=' + JSON.stringify({
      providerID: target.providerID,
      id: target.id,
      name: target.name,
      variants: target.variants.map(item => item.id),
    }));

    const session = (await api('/api/session', {
      title: 'Rune live variant proof',
      location: { directory: workspace },
      model: { providerID, id, variant },
      permissions: [{ action: '*', resource: '*', effect: 'deny' }],
    })).data;
    const sessionID = session.id;
    await api(`/api/session/${sessionID}/prompt`, { text: 'Reply with exactly: variant proof' });

    let info;
    const turnDeadline = Date.now() + 120_000;
    while (Date.now() < turnDeadline) {
      info = (await api(`/api/session/${sessionID}`)).data;
      if (info.outcome || info.error) break;
      await live.waitForTimeout(1000);
    }
    if (info?.outcome !== 'succeeded') {
      const failureMessages = await api(`/api/session/${sessionID}/message`).catch(() => []);
      throw new Error(`Live provider turn failed: ${JSON.stringify({ info, messages: failureMessages })}`);
    }
    const tokens = info.tokens || {};
    const input = Number(tokens.input || 0) + Number(tokens.cache?.read || 0);
    const output = Number(tokens.output || 0);
    assert(input > 0 && output > 0, `Live provider returned no token usage: ${JSON.stringify(tokens)}`);
    const messages = (await api(`/api/session/${sessionID}/message`)).data;
    const reply = messages.find(message => message.type === 'assistant' &&
      message.content?.some(part => part.type === 'text' && part.text === 'variant proof'));
    assert(reply, 'Live assistant reply was not persisted');
    assert(reply.model?.providerID === providerID && reply.model?.id === id &&
      reply.model?.variant === variant,
    `Answering message has wrong model metadata: ${JSON.stringify(reply.model)}`);
    console.log('LIVE_ASSISTANT_MODEL=' + JSON.stringify(reply.model));
    console.log('LIVE_PROVIDER_TOKENS=' + JSON.stringify(info.tokens));

    await live.goto(`${origin}/?session=${encodeURIComponent(sessionID)}&directory=${encodeURIComponent(workspace)}`);
    await live.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    const source = live.getByText('variant proof', { exact: true }).first();
    await source.waitFor({ timeout: 30000 });
    await live.setViewportSize({ width: 1500, height: 1000 });
    await source.click({ force: true });
    await live.waitForFunction(text => {
      const candidate = [...document.querySelectorAll('[data-rune-a11y] p')]
        .find(element => element.textContent === text);
      if (!candidate) return false;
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
      return identified.length === 1 ||
        (identified.length === 0 && candidates.length === 1 && !candidates[0]._a11yPath);
    }, 'variant proof', { timeout: 15000 });
    const widePoint = await source.evaluate(candidate => {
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
      if (!copy) throw new Error('Live Copy anchor was not found or was ambiguous');
      const copyRect = copy.getBoundingClientRect();
      return [copyRect.left + copyRect.width / 2, copyRect.top + copyRect.height / 2];
    });
    await live.mouse.move(...widePoint);
    await live.waitForTimeout(1500);
    await screenshot('live-native-wide.png');
    const variantLabel = variant.charAt(0).toUpperCase() + variant.slice(1);
    await live.setViewportSize({ width: 650, height: 900 });
    const label = live.locator(`[data-opencode-intellij-response-model="${reply.id}"]`);
    let visible = false;
    let lastError;
    for (let attempt = 0; attempt < 4 && !visible; attempt++) {
      try {
        const point = await source.evaluate(element => {
          const rect = element.getBoundingClientRect();
          return [rect.left + rect.width / 2, rect.top + rect.height / 2];
        });
        await live.mouse.move(...point);
        await label.waitFor({ state: 'attached', timeout: attempt === 0 ? 15000 : 3000 });
        if (await label.isVisible()) {
          visible = true;
          break;
        }
        // Hidden labels are positioned four pixels right of the structural copy anchor. Move
        // into that anchor's hover margin rather than assuming the text center remains stationary.
        const copyPoint = await label.evaluate(element => {
          const rect = element.getBoundingClientRect();
          return [rect.left - 2, rect.top + rect.height / 2];
        });
        await live.mouse.move(...copyPoint);
        await label.waitFor({ state: 'visible', timeout: 3000 });
        visible = true;
      } catch (error) {
        lastError = error;
      }
    }
    assert(visible, `Live Rune label did not become visible: ${lastError ?? ''}; ${await live.locator('body').innerText()}`);
    const labelGap = await label.evaluate(element => {
      const model = element.children[0].getBoundingClientRect();
      const variant = element.children[1].getBoundingClientRect();
      return variant.left - model.right;
    });
    assert(labelGap > 0 && labelGap <= 8,
      `Rune model and variant have no visual separator: ${labelGap}px`);
    await screenshot('live-rune-label.png');
    const labelText = await label.textContent();
    assert(labelText.includes(target.name),
      `Rune label did not use the answering message's catalog model: ${labelText}`);
    assert(labelText.includes(variantLabel),
      `Rune label did not use the answering message's variant: ${labelText}`);
    console.log('LIVE_RUNE_LABEL=' + labelText);
    return [
      'OCWP_BROWSER_CONTRACT_OK',
      'LIVE_MODEL_CATALOG=' + JSON.stringify({
        providerID: target.providerID,
        id: target.id,
        name: target.name,
        variants: target.variants.map(item => item.id),
      }),
      'LIVE_ASSISTANT_MODEL=' + JSON.stringify(reply.model),
      'LIVE_PROVIDER_TOKENS=' + JSON.stringify(info.tokens),
      'LIVE_LABEL_GAP_PX=' + labelGap,
      'LIVE_RUNE_LABEL=' + labelText,
      'OK: real provider model/variant turn and Rune label',
    ].join('\n');
  } finally {
    await context.close();
  }
}
