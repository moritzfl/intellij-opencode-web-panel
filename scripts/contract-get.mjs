// Keep credentials out of process arguments and never forward them to a redirect.
import { pipeline } from 'node:stream/promises';

const password = process.env.OPENCODE_SERVER_PASSWORD;
if (!password) throw new Error('Set OPENCODE_SERVER_PASSWORD');
const url = new URL(process.argv[2]);
const response = await fetch(url, {
  headers: { authorization: `Basic ${Buffer.from(`opencode:${password}`).toString('base64')}` },
  redirect: 'error',
  signal: AbortSignal.timeout(30_000),
});
if (!response.ok || !response.body) throw new Error(`GET ${url.pathname}: HTTP ${response.status}`);
await pipeline(response.body, process.stdout);
