#!/usr/bin/env node
// Provider-free by default, isolated real-server browser regression gate. Requires Node and playwright-cli.
// Usage: node scripts/check-browser-contract.mjs [/path/to/opencode]
// Targeted Rune open regressions: OPENCODE_RUNE_OPEN_CONTRACT=1 (skips other gates).
// Targeted Rune promotions: OPENCODE_RUNE_PROMO_CONTRACT=1 (OPENCODE_PROMO_TIP=browse|hex).
import { execFile, spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { createServer, request } from 'node:http';
import { mkdtemp, mkdir, readFile, realpath, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { promisify } from 'node:util';
import { classicReviewFixture } from './classic-review-fixture.mjs';

const repo = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const cli = process.argv[2] || 'opencode';
const executable = /[/\\]/.test(cli) ? path.resolve(cli) : cli;
const openContractOnly = process.env.OPENCODE_RUNE_OPEN_CONTRACT === '1';
const promoContractOnly = process.env.OPENCODE_RUNE_PROMO_CONTRACT === '1';
const promoTip = process.env.OPENCODE_PROMO_TIP?.trim() || 'browse';
const evidenceDir = process.env.OPENCODE_LIVE_EVIDENCE_DIR?.trim() || '';
if (!['browse', 'hex'].includes(promoTip)) throw new Error('OPENCODE_PROMO_TIP must be browse or hex');
if (promoContractOnly && openContractOnly) {
  throw new Error('Promotion and targeted open lanes are mutually exclusive');
}
const base = path.join(tmpdir(), 'opencode');
await mkdir(base, { recursive: true });
const root = await realpath(await mkdtemp(path.join(base, 'browser-contract-')));
if (evidenceDir) await mkdir(path.resolve(evidenceDir), { recursive: true });
const workspace = path.join(root, 'workspace');
const password = randomBytes(24).toString('base64url');
const authorization = `Basic ${Buffer.from(`opencode:${password}`).toString('base64')}`;
const session = `ocwp-contract-${process.pid}`;
let server;
let browserOpened = false;
let stallProxy;
const execFileAsync = promisify(execFile);
const browser = args => execFileAsync('playwright-cli', ['--session=' + session, ...args], {
  cwd: root, timeout: 360_000, maxBuffer: 2 * 1024 * 1024,
});

// Serialized into Playwright's run-code sandbox. Browser fetches on 2.x don't get a Basic
// challenge. Navigate to a protected endpoint first so Chromium scopes credentials to that
// origin, including across redirects. `send` covers Playwright's separate request client.
async function openContext(browser, { origins, password, identityPath, omit }, { origin = origins[0], ...options } = {}) {
  if (!origins.includes(origin)) throw new Error('Unexpected browser fixture origin');
  const context = await browser.newContext({
    locale: 'en-US', serviceWorkers: 'block', ...options,
    httpCredentials: { origin, username: 'opencode', password, send: 'always' },
  });
  try {
    const login = await context.newPage();
    const response = await login.goto(origin + identityPath);
    if (!response?.ok() || response.url() !== origin + identityPath ||
        !response.headers()['content-type']?.includes('application/json')) {
      throw new Error(`Fixture authentication failed: HTTP ${response?.status()}`);
    }
    await login.close();
    // Rune 2.6.0–1 opts out of Chromium's auth cache even for its own API. JCEF adds
    // credentials on the network request. In Playwright, let Chromium do that for
    // these fetches without giving a page script the password or overriding headers.
    if (omit) await context.addInitScript(origin => {
      if (location.origin !== origin || window !== window.top) return;
      const fetch = window.fetch;
      window.fetch = function(input, init) {
        if ((init?.credentials ?? input?.credentials) === 'omit') {
          const url = new URL(input instanceof Request ? input.url : input, document.baseURI);
          if (url.origin === origin && url.pathname.startsWith('/api/')) {
            return fetch.call(this, input, { ...init, credentials: 'same-origin' });
          }
        }
        return fetch.apply(this, arguments);
      };
    }, origin);
    return context;
  } catch (error) {
    await context.close();
    throw error;
  }
}

async function stallingProxy(origin) {
  const target = new URL(origin);
  const streams = [];
  stallProxy = createServer((incoming, outgoing) => {
    if (incoming.url === '/__contract/streams') {
      outgoing.setHeader('Content-Type', 'application/json');
      outgoing.end(JSON.stringify(streams));
      return;
    }
    const event = ['/global/event', '/api/event'].includes(new URL(incoming.url, origin).pathname);
    const stream = event ? { started: Date.now(), firstByte: null, closed: null } : null;
    if (stream) streams.push(stream);
    const upstream = request({ hostname: target.hostname, port: target.port, path: incoming.url, method: incoming.method,
      headers: { ...incoming.headers, host: target.host } }, response => {
      outgoing.writeHead(response.statusCode, response.headers);
      if (!stream) { response.pipe(outgoing); return; }
      response.on('data', chunk => {
        if (stream.firstByte !== null) return;
        stream.firstByte = Date.now();
        outgoing.write(chunk);
      });
      // Intentionally keep the client socket open but silent after server.connected.
    });
    upstream.on('error', () => outgoing.destroy());
    outgoing.on('close', () => {
      if (stream) stream.closed = Date.now();
      upstream.destroy();
    });
    incoming.pipe(upstream);
  });
  await new Promise(resolve => stallProxy.listen(0, '127.0.0.1', resolve));
  return `http://127.0.0.1:${stallProxy.address().port}`;
}

async function run(command, args, options = {}) {
  // Keep draining serve's log pipes while gates fetch assets. spawnSync blocks this event loop
  // and can deadlock a verbose server once its stdout/stderr pipe fills.
  const maxAttempts = command === './gradlew' ? 4 : 1;
  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    try {
      const { stdout } = await execFileAsync(command, args, {
        cwd: repo, encoding: 'utf8', timeout: 180_000, maxBuffer: 8 * 1024 * 1024, ...options,
      });
      return stdout;
    } catch (error) {
      const details = `${error.message}\n${error.stdout ?? ''}\n${error.stderr ?? ''}`;
      const transient = command === './gradlew' &&
        /(?:Received status code 429|Could not download|Could not GET|Could not resolve all files)/i.test(details);
      if (!transient || attempt === maxAttempts) {
        throw new Error(`${command} ${args.join(' ')} failed: ${error.code ?? error.message}\n${error.stdout ?? ''}\n${error.stderr ?? ''}`);
      }
      const waitSeconds = attempt * 10;
      console.error(`${command} ${args.join(' ')}: transient dependency resolution failure ` +
        `(attempt ${attempt}/${maxAttempts}); retrying in ${waitSeconds}s`);
      await delay(waitSeconds * 1000);
    }
  }
}

const isolatedEnv = {
  PATH: process.env.PATH, HOME: path.join(root, 'home'), OPENCODE_TEST_HOME: path.join(root, 'home'),
  XDG_CONFIG_HOME: path.join(root, 'config'), XDG_DATA_HOME: path.join(root, 'data'),
  XDG_CACHE_HOME: path.join(root, 'cache'), XDG_STATE_HOME: path.join(root, 'state'),
  OPENCODE_DISABLE_PROJECT_CONFIG: '1',
  OPENCODE_DISABLE_MODELS_FETCH: '1',
  // 1.x attempts a background npm install even with an empty config.
  npm_config_offline: 'true',
  OPENCODE_DISABLE_AUTOUPDATE: '1', OPENCODE_SERVER_PASSWORD: password,
};

async function startServer(origin) {
  let serverLog = '';
  let spawnError;
  const { port } = new URL(origin);
  server = spawn(executable, ['serve', '--hostname', '127.0.0.1', '--port', port, '--print-logs'], {
    cwd: workspace, stdio: ['ignore', 'pipe', 'pipe'], env: isolatedEnv,
  });
  server.stdout.on('data', data => { serverLog += data; });
  server.stderr.on('data', data => { serverLog += data; });
  server.on('error', error => { spawnError = error; });
  const deadline = Date.now() + 60_000;
  let started;
  while (!(started = serverLog.match(/listening on (http:\/\/127\.0\.0\.1:\d+)/)?.[1])) {
    if (spawnError || server.exitCode !== null || server.signalCode !== null || Date.now() > deadline) {
      throw new Error(`Server startup failed: ${spawnError ?? serverLog}`);
    }
    await delay(100);
  }
  if (started !== origin) throw new Error(`OpenCode listened on ${started} instead of ${origin}`);
}

async function stopServer() {
  if (!server?.pid || server.exitCode !== null || server.signalCode !== null) return;
  const exited = once(server, 'exit');
  server.kill('SIGTERM');
  const kill = setTimeout(() => server.kill('SIGKILL'), 5_000);
  try {
    await exited;
  } finally {
    clearTimeout(kill);
  }
}

// Rune has a boot module instead of Solid's asset graph. Review the Linux startup
// workaround if the optional worker disappears or its constructor changes.
async function checkRuneBoot(origin) {
  const read = async path => {
    const response = await fetch(new URL(path, origin), {
      headers: { Authorization: authorization }, redirect: 'error', signal: AbortSignal.timeout(30_000),
    });
    if (!response.ok) throw new Error(`Rune ${path}: HTTP ${response.status}`);
    return response.text();
  };
  const html = await read('/');
  const boot = html.match(/<script\b[^>]*\bsrc=["'](\/?boot\.js(?:\?v=[\w.-]+)?)["']/)?.[1];
  if (!boot || !/<script\b[^>]*\bid=["']page["']/.test(html)) throw new Error('Rune boot document changed');
  const source = await read(boot);
  if (!source.includes('warm.js') || !/new Worker\([^;]{0,160}\bname\s*:\s*['"`]warm['"`]/.test(source)) {
    throw new Error('Rune warm-up worker changed; review the Linux JCEF boot script');
  }
  if (!/addEventListener\(['"`]runepresent['"`]/.test(source)) {
    throw new Error('Rune first paint signal changed; review Shared Service offline recovery');
  }
  console.log('OK: Rune boot document, warm-up worker and first paint signal');
}

try {
  for (const dir of ['workspace/src', 'workspace/nested', 'home', 'config/opencode', 'data', 'cache', 'state']) {
    await mkdir(path.join(root, dir), { recursive: true });
  }
  await writeFile(path.join(root, 'config/opencode/opencode.json'), '{}');
  await writeFile(path.join(workspace, 'README.md'), '# Browser contract\n\nOriginal.\n');
  await writeFile(path.join(workspace, 'nested/README.md'), '# Nested note\n');
  await writeFile(path.join(workspace, 'x\u202especial.md'), 'Original\n');
  await writeFile(path.join(workspace, 'src/Main.kt'), 'fun main() = Unit\n');
  await run('git', ['init', '-q', '-b', 'main'], { cwd: workspace });
  await run('git', ['add', '.'], { cwd: workspace });
  await run('git', ['-c', 'user.name=Contract test', '-c', 'user.email=contract@example.invalid', 'commit', '-qm', 'Fixture'], { cwd: workspace });
  const other = path.join(root, 'other-checkout');
  await run('git', ['init', '-q', '-b', 'main', other]);
  await run('git', ['-c', 'user.name=Contract test', '-c', 'user.email=contract@example.invalid', 'commit', '--allow-empty', '-qm', 'Other checkout'], { cwd: other });
  await run('git', ['checkout', '-qb', 'fixture-branch'], { cwd: workspace });
  await writeFile(path.join(workspace, 'README.md'), '# Browser contract\n\nCommitted change.\n');
  await run('git', ['-c', 'user.name=Contract test', '-c', 'user.email=contract@example.invalid', 'commit', '-qam', 'Branch fixture'], { cwd: workspace });
  await writeFile(path.join(workspace, 'README.md'), '# Browser contract\n\nChanged.\n\n[Relative file](src/Main.kt)\n\n[Absolute file](/src/Main.kt)\n');
  // Export against a reserved origin before starting the server, so Gradle can take a cold build.
  const listener = createServer().listen(0, '127.0.0.1');
  await once(listener, 'listening');
  const port = String(listener.address().port);
  const origin = `http://127.0.0.1:${port}`;
  let snippets;
  try {
    await run('./gradlew', ['exportBrowserContract', `-PbrowserContractDirectory=${workspace}`, `-PbrowserContractOrigin=${origin}`, '--console=plain'], { timeout: 420_000 });
    snippets = JSON.parse(await readFile(path.join(repo, 'build/browser-contract/snippets.json'), 'utf8'));
  } finally {
    await new Promise(resolve => listener.close(resolve));
  }
  await startServer(origin);
  const env = { ...process.env, OPENCODE_SERVER_PASSWORD: password };
  // CLI 2.x serves SPA HTML at /global/health; 1.x can do the same at /api/info.
  // Accept only the documented JSON shapes, never a successful HTML response.
  const readJson = async path => {
    const response = await fetch(`${origin}${path}`, {
      headers: { Authorization: authorization }, redirect: 'error', signal: AbortSignal.timeout(30_000),
    });
    if (!response.ok) return null;
    try {
      return await response.json();
    } catch {
      return null;
    }
  };
  // 1.x challenges on a root-level API path, 2.x on a path below /api/.
  let identityPath = '/permission';
  const readCliIdentity = async path => {
    const value = await readJson(path);
    if (typeof value?.version !== 'string' || !Number.isInteger(value?.pid)) return null;
    identityPath = path;
    return value;
  };
  const globalHealth = await readJson('/global/health');
  const legacy = globalHealth?.healthy === true;
  const identity = legacy
    ? null
    : (await readCliIdentity('/api/info')) ?? (await readCliIdentity('/api/status')) ??
      (await readCliIdentity('/api/health'));
  if (!legacy && !identity) throw new Error('OpenCode JSON identity/health probe failed');
  const version = (identity || globalHealth)?.version?.match(/(\d+)\.(\d+)\.(\d+)/)?.slice(1).map(Number);
  if (!version) throw new Error('OpenCode version missing from JSON identity');
  const rune = identity !== null && (version[0] > 2 || (version[0] === 2 && version[1] >= 6));
  if (rune && version[0] === 2 && version[1] === 6 && version[2] < 7) {
    snippets.runeDiffs = snippets.runeDiffsSoloWait;
  }
  if (!rune) {
    // Solid displays these characters literally and also uses direction controls as
    // decoration on certain tool paths. Only the latter should be removed.
    await writeFile(path.join(workspace, 'x\u202especial.md'), 'Changed\n');
    if (legacy) {
      snippets.diffs = snippets.classicDiffs;
      snippets.files = snippets.classicFiles;
    } else if (version[1] === 0 && version[2] < 22) snippets.diffs = snippets.layoutDiffs;
    else if (version[1] < 2) snippets.diffs = snippets.extensionDiffs;
  }
  if (identity && !rune && (version[1] > 2 || (version[1] === 2 && version[2] >= 5))) {
    // Changes collapses untracked folders into a single entry. Modify a tracked file so
    // Files, Changes and the palette all have two individually addressable README rows.
    await writeFile(path.join(workspace, 'nested/README.md'), '# Changed nested note\n');
  }
  if (openContractOnly && !rune) throw new Error('Targeted open lane requires Rune 2.6+');
  if (promoContractOnly && !rune) throw new Error('Promotion lane requires Rune 2.6+');
  if (!openContractOnly && !promoContractOnly) {
    if (rune) await checkRuneBoot(origin);
    else process.stdout.write(await run('bash', ['scripts/check-dom-contract.sh', origin], { env, timeout: 360_000 }));
    process.stdout.write(await run('bash', ['scripts/check-wire-contract.sh', origin, workspace], { env }));
  }
  let fileWorkspace = '';
  let navigationWorkspace = '';
  let fileSpecialNames = [];
  let fileNestedSpecialName = '';
  if (rune && !openContractOnly && !promoContractOnly) {
    fileWorkspace = path.join(root, 'file-workspace');
    await mkdir(path.join(fileWorkspace, 'toolkit/nested'), { recursive: true });
    await writeFile(path.join(fileWorkspace, 'README.md'), '# File browser\n');
    await run('git', ['init', '-q', '-b', 'main'], { cwd: fileWorkspace });
    await run('git', ['add', 'README.md'], { cwd: fileWorkspace });
    await run('git', ['-c', 'user.name=Contract test', '-c', 'user.email=contract@example.invalid',
      'commit', '-qm', 'Fixture'], { cwd: fileWorkspace });
    await writeFile(path.join(fileWorkspace, 'notes.md'), '# Untracked note\n');
    await writeFile(path.join(fileWorkspace, 'toolkit/toolkit.sh'), '#!/bin/sh\n');
    await writeFile(path.join(fileWorkspace, 'toolkit/nested/spec.yaml'), 'kind: mixin\n');
    fileSpecialNames = ['100%.md', '100%20.md', 'notes#1.md', 'percent%25.md', '\u202Enotes.md'];
    if (process.platform !== 'win32') {
      fileSpecialNames.push('what?.md', 'line.md:42', ' notes.md ', 'line\nbreak.md');
      fileNestedSpecialName = 'toolkit/100% #?:.md';
    }
    for (const name of fileSpecialNames) {
      await writeFile(path.join(fileWorkspace, name), `literal ${name}\n`);
    }
    if (fileNestedSpecialName) {
      await writeFile(path.join(fileWorkspace, fileNestedSpecialName), 'nested literal\n');
    }
    // Keep repeated basenames and multiple Review rows separate from the single-file fixtures.
    navigationWorkspace = path.join(root, 'navigation-workspace');
    await mkdir(path.join(navigationWorkspace, 'src/nested'), { recursive: true });
    const files = ['CHANGELOG.md', 'Makefile', 'README.md', 'gradle.properties', 'notes.md', 'src/Main.kt', 'src/Makefile', 'src/other.txt',
      'src/nested/CHANGELOG.md', 'src/nested/100%20.md', 'src/a~b~1.md'];
    if (process.platform !== 'win32') {
      files.push('line.md:42', ' note.md ', 'src/100%20 #?.md', 'src/nested/100%20 #?:.md');
    }
    for (const file of files) await writeFile(path.join(navigationWorkspace, file), 'Original\n');
    await run('git', ['init', '-q', '-b', 'main'], { cwd: navigationWorkspace });
    await run('git', ['add', '.'], { cwd: navigationWorkspace });
    await run('git', ['-c', 'user.name=Contract test', '-c', 'user.email=contract@example.invalid',
      'commit', '-qm', 'Fixture'], { cwd: navigationWorkspace });
    const changes = ['CHANGELOG.md', 'src/Main.kt', 'src/nested/CHANGELOG.md', 'src/a~b~1.md'];
    if (process.platform !== 'win32') changes.push('src/nested/100%20 #?:.md');
    for (const file of changes) {
      await writeFile(path.join(navigationWorkspace, file), 'Changed\n');
    }
  }
  const suites = [promoContractOnly ? 'rune-promo' : openContractOnly ? 'rune-open' : rune ? 'rune' : 'browser'];
  if (identity && !rune) suites.push('solid-review', 'solid-timeline');
  if (!rune) suites.push('solid-compact', 'solid-gestures');
  const helpers = [];
  if (navigationWorkspace || openContractOnly) {
    for (const [name, file] of [['paintedLinks', 'canvas-links'], ['buttonPoint', 'button-point'], ['hoverLink', 'hover-link']]) {
      const source = await readFile(path.join(repo, `scripts/rune-${file}.js`), 'utf8');
      helpers.push(`args.${name} = (${source});`);
    }
  }
  if (navigationWorkspace) {
    suites.push('rune-shortcuts', 'rune-modifiers', 'rune-keyboard', 'rune-navigation', 'rune-references',
      'rune-rows', 'rune-timeline', 'rune-open');
  }
  if (!openContractOnly && !promoContractOnly) suites.push('draft');
  const stallOrigin = rune ? null : await stallingProxy(origin);
  const serverKey = Buffer.from(origin).toString('base64url');
  const omit = version[0] === 2 && version[1] === 6 && version[2] <= 1;
  const auth = { password, identityPath, omit, origins: [origin, rune ? snippets.sharedOrigin : stallOrigin] };
  const args = { origin, serverKey, version, rune, fileWorkspace, fileSpecialNames, fileNestedSpecialName,
    snippets, stallOrigin, promoTip, evidenceDir: evidenceDir ? path.resolve(evidenceDir) : '' };
  // 1.x can stall on new connections after the asset crawl. Exercise the UI with a fresh
  // process from the same executable and workspace.
  await stopServer();
  if (legacy) {
    const fixture = classicReviewFixture(workspace, globalHealth.version);
    const file = path.join(root, 'review-session.json');
    await writeFile(file, JSON.stringify(fixture));
    await run(executable, ['import', file], { cwd: workspace, env: isolatedEnv });
    args.classicSessionID = fixture.info.id;
  }
  await browser(['open']);
  browserOpened = true;
  await startServer(origin);
  // Keep the command deadline and failure diagnostics local to each suite. All run against
  // the same real server and exported scripts, with fresh browser contexts inside each suite.
  for (const suite of suites) {
    if (suite === 'draft') {
      // Other suites depend on the exact Git status and file-picker inventory.
      args.draftPath = process.platform === 'win32' ? 'src/100%20 #.kt' : 'src/100%20 #?.kt';
      await writeFile(path.join(workspace, args.draftPath), 'package sample\n');
    }
    const script = ['rune-modifiers', 'rune-keyboard'].includes(suite) ? 'rune' : suite;
    const scenario = await readFile(path.join(repo, `scripts/${script}-contract.js`), 'utf8');
    const directory = ['rune-navigation', 'rune-references', 'rune-rows', 'rune-timeline'].includes(suite)
      ? navigationWorkspace : workspace;
    const returnResult = openContractOnly || promoContractOnly ? 'result' : "'OCWP_BROWSER_CONTRACT_OK'";
    const code = `async (page) => { const args = ${JSON.stringify({ ...args, workspace: directory, suite })};
      const context = (${openContext}).bind(null, page.context().browser(), ${JSON.stringify(auth)});
      ${helpers.join('\n')} const result = await (${scenario})(context, args); return ${returnResult}; }`;
    const filename = path.join(root, `${suite}-contract.js`);
    await writeFile(filename, code, { mode: 0o600 });
    let output;
    try {
      ({ stdout: output } = await browser(['--raw', 'run-code', '--filename', filename]));
    } catch (error) {
      throw new Error(`${suite}: ${error.killed ? 'browser command timed out' : error.message}\n` +
        `${error.stdout ?? ''}\n${error.stderr ?? ''}`, { cause: error });
    }
    // The CLI can return exit 0 for a failed browser command. Require the completion marker.
    if (!output.includes('OCWP_BROWSER_CONTRACT_OK')) throw new Error(`${suite}: ${output || 'incomplete scenario'}`);
    if (openContractOnly || promoContractOnly) process.stdout.write(output);
    else console.log(`OK: ${suite} real-page behavior`);
  }
} catch (error) {
  console.error(error.message.replaceAll(authorization, '[redacted]').replaceAll(password, '[redacted]'));
  process.exitCode = 1;
} finally {
  if (browserOpened) await browser(['close']).catch(() => {});
  if (stallProxy) {
    stallProxy.closeAllConnections();
    await new Promise(resolve => stallProxy.close(resolve));
  }
  await stopServer();
  await rm(root, { recursive: true, force: true });
}
