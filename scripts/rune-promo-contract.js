async (page, { origin, workspace, authorization, snippets, evidenceDir, promoTip }) => {
  const assert = (condition, message) => { if (!condition) throw new Error(message); };
  assert(promoTip === 'browse' || promoTip === 'hex', `Unsupported promotion fixture: ${promoTip}`);
  const browser = page.context().browser();
  const queueKey = 'opencode.global.dat:tips.queue';
  const providerKey = 'opencode.global.dat:new-session.provider-tip';
  const setup = await browser.newContext({
    extraHTTPHeaders: { Authorization: authorization }, serviceWorkers: 'block',
  });
  try {
    for (const title of ['Promo fixture A', 'Promo fixture B']) {
      const created = await setup.request.post(`${origin}/api/session`, {
        data: { title, location: { directory: workspace } },
      });
      assert(created.ok(), `Promo session creation failed: ${created.status()}`);
    }
  } finally {
    await setup.close();
  }

  const openCase = async ({ suppress, waitMs, provider = 'ancient' }) => {
    const context = await browser.newContext({
      extraHTTPHeaders: { Authorization: authorization }, locale: 'en-US', serviceWorkers: 'block',
    });
    const promo = await context.newPage();
    await promo.addInitScript(({ tip, suppress, provider, script }) => {
      if (sessionStorage.getItem('promo-seeded') !== 'yes') {
        sessionStorage.setItem('promo-seeded', 'yes');
        const firstSeen = Date.now() - 2 * 3600000;
        localStorage.setItem('opencode.global.dat:tips.queue', JSON.stringify({
          current: tip, shownAt: 123, dismissed: [], dismissedAt: 456, firstSeen,
        }));
        if (provider === 'ancient') {
          localStorage.setItem('opencode.global.dat:new-session.provider-tip', '{"dismissedAt":123}');
        } else {
          localStorage.removeItem('opencode.global.dat:new-session.provider-tip');
        }
        localStorage.setItem('promo-other', 'kept');
      }
      if (sessionStorage.getItem('hide-tips-test') === null) {
        sessionStorage.setItem('hide-tips-test', suppress ? 'on' : 'off');
      }
      window.__nativePromoGet = Storage.prototype.getItem;
      if (sessionStorage.getItem('hide-tips-test') === 'on') (0, eval)(script);
    }, { tip: promoTip, suppress, provider, script: snippets.promotions });
    await promo.goto(origin);
    await promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await promo.waitForTimeout(waitMs);
    await promo.bringToFront();
    const home = promo.locator('[data-rune-a11y] button').filter({ hasText: /^Home$/ });
    if (await home.count()) {
      await home.first().evaluate(element => element.click());
      await promo.waitForTimeout(2000);
    }
    return { context, promo };
  };

  const capture = async promo => promo.evaluate(({ queueKey, providerKey }) => {
    const visible = element => {
      const style = getComputedStyle(element);
      return element.getClientRects().length > 0 && style.display !== 'none' && style.visibility !== 'hidden';
    };
    const nodes = [...document.querySelectorAll('[data-rune-a11y] *')].filter(visible).map(element => ({
      path: element._a11yPath || '',
      text: (element.getAttribute('aria-label') || element.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 500),
    })).filter(node => node.text);
    const paths = nodes.map(node => node.path);
    const keys = [];
    for (let index = 0; index < localStorage.length; index++) keys.push(localStorage.key(index));
    const raw = key => window.__nativePromoGet
      ? window.__nativePromoGet.call(localStorage, key)
      : localStorage.getItem(key);
    return {
      installed: window.__opencodeIntellijHidePromotionalTipsInstalled === true,
      focused: document.hasFocus(),
      hidden: document.hidden,
      hasProvider: paths.some(path => path.includes('/home-tip-place/home-tip/home-tip-open')),
      hasToast: paths.some(path => path.includes('/toast-stack/') && path.includes('/toast-tip-install')),
      views: {
        queue: localStorage.getItem(queueKey),
        provider: localStorage.getItem(providerKey),
      },
      raw: { queue: raw(queueKey), provider: raw(providerKey), other: raw('promo-other') },
      enumeration: { length: localStorage.length, keys },
      matchingNodes: nodes.filter(node => /hex|browse|mobile|voice|install|browser|tips?|upsell|provider|workspace/i.test(node.text + ' ' + node.path)),
      text: document.body.innerText,
    };
  }, { queueKey, providerKey });

  const screenshot = async (promo, name) => {
    if (evidenceDir) await promo.screenshot({ path: evidenceDir + '/' + name + '.png', fullPage: true });
  };
  const evidence = [];
  const record = async (name, promo, result) => {
    await screenshot(promo, name);
    evidence.push({ scenario: name, route: promo.url(), ...result });
    console.log('PROMO_CASE=' + JSON.stringify({ scenario: name, route: promo.url(), ...result }));
  };

  // Native control: both independent surfaces must be visible with the same raw seed.
  const native = await openCase({ suppress: false, waitMs: 125000 });
  try {
    const result = await capture(native.promo);
    assert(result.hasProvider, `Native provider tip missing: ${JSON.stringify(result)}`);
    assert(result.hasToast, `Native ${promoTip} toast missing: ${JSON.stringify(result)}`);
    assert(!result.installed && result.raw.provider === '{"dismissedAt":123}' && result.raw.other === 'kept',
      `Native storage changed: ${JSON.stringify(result)}`);
    assert(JSON.parse(result.raw.queue).current === promoTip,
      `Native queue fixture changed: ${JSON.stringify(result)}`);
    await record(`${promoTip}-due-native`, native.promo, result);
  } finally {
    await native.context.close();
  }

  // The absent-key control must be visibly eligible natively; otherwise a hidden suppressed
  // result could only mean that integrations or the Home route had not finished loading.
  const nativeAbsent = await openCase({ suppress: false, waitMs: 3000, provider: 'absent' });
  let absentProviderDelay = 3000;
  try {
    const started = Date.now();
    await nativeAbsent.promo.waitForFunction(() => [...document.querySelectorAll('[data-rune-a11y] *')].some(element =>
      (element._a11yPath || '').includes('/home-tip-place/home-tip/home-tip-open')), null, { timeout: 30000 });
    absentProviderDelay = Date.now() - started;
    const result = await capture(nativeAbsent.promo);
    assert(result.hasProvider, `Native absent-key provider tip missing: ${JSON.stringify(result)}`);
    assert(result.raw.provider === null && result.raw.other === 'kept',
      `Native absent-key storage changed: ${JSON.stringify(result)}`);
    await record(`${promoTip}-provider-absent-native`, nativeAbsent.promo, result);
  } finally {
    await nativeAbsent.context.close();
  }

  // Suppressed: both surfaces stay hidden while raw history and unrelated keys remain untouched.
  const suppressed = await openCase({ suppress: true, waitMs: 125000 });
  try {
    const result = await capture(suppressed.promo);
    assert(result.installed, `Promotion safeguard was not installed: ${JSON.stringify(result)}`);
    assert(!result.hasProvider, `Provider tip remained visible: ${JSON.stringify(result)}`);
    assert(!result.hasToast, `${promoTip} toast remained visible: ${JSON.stringify(result)}`);
    assert(result.raw.provider === '{"dismissedAt":123}' && result.raw.other === 'kept',
      `Suppression overwrote raw provider/unrelated state: ${JSON.stringify(result)}`);
    const rawQueue = JSON.parse(result.raw.queue);
    assert(rawQueue.current === promoTip && rawQueue.shownAt === 123 && rawQueue.dismissedAt === 456,
      `Suppression overwrote raw queue state: ${JSON.stringify(result)}`);
    const queueView = JSON.parse(result.views.queue);
    const providerView = JSON.parse(result.views.provider);
    assert(queueView.current === '' && queueView.shownAt === Number.MAX_SAFE_INTEGER &&
      queueView.firstSeen === Number.MAX_SAFE_INTEGER && providerView.dismissedAt === Number.MAX_SAFE_INTEGER,
      `Synthetic views are incomplete: ${JSON.stringify(result)}`);
    const writes = await suppressed.promo.evaluate(({ queueKey, providerKey }) => {
      localStorage.setItem(queueKey, '{"current":"hex"}');
      localStorage.setItem(providerKey, '{"dismissedAt":999}');
      localStorage.removeItem(queueKey);
      localStorage.removeItem(providerKey);
      return {
        queue: window.__nativePromoGet.call(localStorage, queueKey),
        provider: window.__nativePromoGet.call(localStorage, providerKey),
      };
    }, { queueKey, providerKey });
    assert(writes.queue === result.raw.queue && writes.provider === result.raw.provider,
      `Suppression overwrote raw state through setItem/removeItem: ${JSON.stringify(writes)}`);
    await record(`${promoTip}-due-suppressed`, suppressed.promo, { ...result, writes });

    // Toggle off restores native methods and raw state. Provider visibility returns immediately;
    // the native case above covers the queue creative's independent startup timing.
    await suppressed.promo.evaluate(() => sessionStorage.setItem('hide-tips-test', 'off'));
    await suppressed.promo.reload();
    await suppressed.promo.locator('canvas[data-rune-canvas]').waitFor({ timeout: 30000 });
    await suppressed.promo.waitForTimeout(3000);
    await suppressed.promo.bringToFront();
    const home = suppressed.promo.locator('[data-rune-a11y] button').filter({ hasText: /^Home$/ });
    if (await home.count()) {
      await home.first().evaluate(element => element.click());
      await suppressed.promo.waitForTimeout(2000);
    }
    const restored = await capture(suppressed.promo);
    assert(!restored.installed && restored.hasProvider,
      `Toggle-off did not restore the provider surface: ${JSON.stringify(restored)}`);
    assert(restored.raw.provider === '{"dismissedAt":123}' && restored.raw.other === 'kept' &&
      JSON.parse(restored.raw.queue).current === promoTip && JSON.parse(restored.raw.queue).shownAt === 123 &&
      JSON.parse(restored.raw.queue).dismissedAt === 456,
      `Toggle-off did not restore raw history: ${JSON.stringify(restored)}`);
    await record(`${promoTip}-toggle-off`, suppressed.promo, restored);
  } finally {
    await suppressed.context.close();
  }

  // Missing raw key: boot enumeration must expose the synthetic provider value without writing it.
  const absent = await openCase({ suppress: true, waitMs: 3000, provider: 'absent' });
  try {
    // Give a broken patch the same opportunity to render as the native absent-key control.
    await absent.promo.waitForTimeout(absentProviderDelay + 2000);
    const result = await capture(absent.promo);
    assert(result.raw.provider === null, `Absent provider key was written: ${JSON.stringify(result)}`);
    assert(result.enumeration.keys.includes(providerKey),
      `Synthetic provider key missing from boot enumeration: ${JSON.stringify(result)}`);
    assert(!result.hasProvider && JSON.parse(result.views.provider).dismissedAt === Number.MAX_SAFE_INTEGER,
      `Absent provider key was not suppressed: ${JSON.stringify(result)}`);
    await record('provider-absent-enumeration', absent.promo, result);

    const cleared = await absent.promo.evaluate(({ queueKey, providerKey }) => {
      localStorage.setItem('promo-other', 'kept');
      localStorage.clear();
      const raw = key => window.__nativePromoGet.call(localStorage, key);
      return { queue: raw(queueKey), provider: raw(providerKey), other: localStorage.getItem('promo-other') };
    }, { queueKey, providerKey });
    assert(cleared.queue !== null && cleared.provider === null && cleared.other === null,
      `clear() did not preserve raw promotional state correctly: ${JSON.stringify(cleared)}`);
    await absent.promo.evaluate(snippets.clearStorage);
    const reset = await absent.promo.evaluate(({ queueKey, providerKey }) => ({
      queue: window.__nativePromoGet.call(localStorage, queueKey),
      provider: window.__nativePromoGet.call(localStorage, providerKey),
      other: localStorage.getItem('promo-other'),
    }), { queueKey, providerKey });
    assert(reset.queue === null && reset.provider === null && reset.other === null,
      `Explicit reset did not clear raw state: ${JSON.stringify(reset)}`);
    await record('provider-reset', absent.promo, { cleared, reset });
  } finally {
    await absent.context.close();
  }

  return ['OCWP_BROWSER_CONTRACT_OK', JSON.stringify(evidence)];
}
