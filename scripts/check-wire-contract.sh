#!/usr/bin/env bash
# Checks the OpenAPI operations and live response roots consumed by the plugin.
# Usage: OPENCODE_SERVER_PASSWORD=testpw123 scripts/check-wire-contract.sh [base-url] [directory]

set -euo pipefail

BASE_URL="${1:-http://127.0.0.1:4096}"
DIRECTORY="${2:-$PWD}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
get() { node "$SCRIPT_DIR/contract-get.mjs" "$BASE_URL$1"; }
WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT
ENCODED_DIRECTORY="$(node -e 'console.log(encodeURIComponent(process.argv[1]))' -- "$DIRECTORY")"

cli_identity_ok() {
  local path="$1"
  local out="$2"
  get "$path" > "$out" 2>/dev/null && node -e '
    const data = JSON.parse(require("node:fs").readFileSync(process.argv[1], "utf8"));
    if (!Number.isInteger(data?.pid) || !/^v?2\.\d+\.\d+/i.test(data.version)) process.exit(1);
  ' "$out" 2>/dev/null
}

PROTOCOL="${3:-}"
IDENTITY=""
if [ "$PROTOCOL" != v1 ]; then
  for path in /api/info /api/status /api/health; do
    if cli_identity_ok "$path" "$WORKDIR/status.json"; then
      IDENTITY="$path"
      PROTOCOL=v2
      break
    fi
  done
fi

if [ "$PROTOCOL" = "v2" ]; then
  if [ -z "$IDENTITY" ]; then
    echo "FAIL: CLI 2.x identity missing (/api/info, /api/status or /api/health)" >&2
    exit 1
  fi
  get /openapi.json > "$WORKDIR/doc.json"
  LOCATION="location%5Bdirectory%5D=$ENCODED_DIRECTORY"
  get "/api/location?$LOCATION" > "$WORKDIR/location.json"
  # Config documents can contain secrets. Check the envelope in memory and retain no content.
  get "/api/config?$LOCATION" | node -e '
    let data;
    try { data = JSON.parse(require("node:fs").readFileSync(0, "utf8")); } catch {}
    if (!Array.isArray(data) || data.some(entry => {
      if (entry?.type === "directory") return typeof entry.path !== "string";
      if (entry?.type !== "document" || !entry.info || typeof entry.info !== "object") return true;
      const commands = entry.info.commands;
      return commands !== undefined && (!commands || typeof commands !== "object" || Array.isArray(commands) ||
        Object.values(commands).some(command => typeof command?.template !== "string"));
    })) {
      console.error("FAIL: /api/config entry shape changed");
      process.exit(1);
    }
  '
  get "/api/command?$LOCATION" > "$WORKDIR/command.json"
  get /api/session/active > "$WORKDIR/active.json"
  get "/api/permission/request?$LOCATION" > "$WORKDIR/permission.json"
  FORM_PATH="$(node -e '
    const match = /^v?2\.0\.(\d+)/i.exec(require(process.argv[1]).version);
    console.log(match && Number(match[1]) < 4 ? "/api/form/request" : "/api/form");
  ' "$WORKDIR/status.json")"
  get "$FORM_PATH?$LOCATION" > "$WORKDIR/form.json"
  get "/api/vcs?$LOCATION" > "$WORKDIR/vcs.json"
  get "/api/vcs/diff?mode=working&$LOCATION" > "$WORKDIR/vcs-diff.json"
  if node -e 'process.exit(/^v?2\.(\d+)\./i.exec(require(process.argv[1]).version)?.[1] >= 6 ? 0 : 1)' "$WORKDIR/status.json"; then
    get "/api/experimental/flag?$LOCATION" > "$WORKDIR/flags.json"
  fi
else
  FORM_PATH=""
  get /doc > "$WORKDIR/doc.json"
  get /global/health > "$WORKDIR/health.json"
  get "/session/status?directory=$ENCODED_DIRECTORY" > "$WORKDIR/status.json"
  get "/permission?directory=$ENCODED_DIRECTORY" > "$WORKDIR/permission.json"
  get "/question?directory=$ENCODED_DIRECTORY" > "$WORKDIR/question.json"
  get "/vcs?directory=$ENCODED_DIRECTORY" > "$WORKDIR/vcs.json"
  get "/vcs/diff?mode=git&directory=$ENCODED_DIRECTORY" > "$WORKDIR/vcs-diff.json"
fi
get "/api/session?order=desc&limit=1&directory=$ENCODED_DIRECTORY" > "$WORKDIR/sessions.json"

node --input-type=module - "$WORKDIR" "$IDENTITY" "$FORM_PATH" <<'JS'
import { readFileSync } from 'node:fs';
import { join, posix, win32 } from 'node:path';

const [, , root, identity, formPath] = process.argv;
const load = name => JSON.parse(readFileSync(join(root, `${name}.json`), 'utf8'));
const doc = load('doc');
const status = load('status');
const version = /^v?2\.(\d+)\.(\d+)/i.exec(status?.version);
const shared = version && (Number(version[1]) > 0 || Number(version[2]) >= 17);
const rune = version && Number(version[1]) >= 6;
const legacyForm = version && Number(version[1]) === 0 && Number(version[2]) < 4;
const operations = !identity ? [
  ['/api/health', 'get', 'v2.health.get'],
  ['/global/health', 'get', 'global.health'],
  ['/global/dispose', 'post', 'global.dispose'],
  ['/global/event', 'get', 'global.event'],
  ['/session/status', 'get', 'session.status'],
  ['/config', 'get', 'config.get'],
  ['/session', 'post', 'session.create'],
  ['/session/{sessionID}/prompt_async', 'post', 'session.prompt_async'],
  ['/session/{sessionID}', 'get', 'session.get'],
  ['/session/{sessionID}/children', 'get', 'session.children'],
  ['/session/{sessionID}/diff', 'get', 'session.diff'],
  ['/session/{sessionID}/message', 'get', 'session.messages'],
  ['/session/{sessionID}/message/{messageID}', 'get', 'session.message'],
  ['/vcs', 'get', 'vcs.get'],
  ['/vcs/diff', 'get', 'vcs.diff'],
  ['/permission', 'get', 'permission.list'],
  ['/question', 'get', 'question.list'],
  ['/permission/{requestID}/reply', 'post', 'permission.reply'],
  ['/api/session', 'get', 'v2.session.list'],
] : [
  [identity, 'get'],
  ...(shared ? [
    ['/api/pair', 'post', 'server.pair'],
    ['/auth/connect/{code}', 'get', 'server.connect'],
  ] : []),
  ['/api/location', 'get', legacyForm ? 'v2.location.get' : 'location.get'],
  ['/api/config', 'get', legacyForm ? 'v2.config.get' : 'config.get'],
  ['/api/command', 'get', legacyForm ? 'v2.command.list' : 'command.list'],
  ['/api/session/{sessionID}/command', 'post', legacyForm ? 'v2.session.command' : 'session.command'],
  ['/api/event', 'get'],
  ['/api/session', 'get'],
  ['/api/session', 'post'],
  ['/api/session/active', 'get'],
  ['/api/session/{sessionID}', 'get'],
  ['/api/session/{sessionID}/message', 'get'],
  ['/api/session/{sessionID}/message/{messageID}', 'get'],
  ['/api/model', 'get'],
  ...(rune ? [['/api/experimental/flag', 'get', 'experimental.flag.get']] : []),
  ['/api/session/{sessionID}/diff', 'get'],
  ['/api/vcs', 'get', legacyForm ? 'v2.vcs.get' : 'vcs.get'],
  ['/api/vcs/diff', 'get'],
  ['/api/session/{sessionID}/prompt', 'post'],
  ['/api/permission/request', 'get'],
  [formPath, 'get', legacyForm ? 'v2.form.request.list' : 'form.list'],
  ['/api/session/{sessionID}/permission/{requestID}/reply', 'post'],
];
function operationFailures(candidate) {
  const failures = [];
  for (const [path, method, id] of operations) {
    const name = `${method.toUpperCase()} ${path}`;
    const operation = candidate.paths?.[path]?.[method];
    if (!operation) failures.push(`missing ${name}`);
    else if (operation.deprecated === true) failures.push(`${name}: deprecated`);
    else if (id && operation.operationId !== id) failures.push(`${name}: operationId=${operation.operationId}`);
  }
  return failures;
}
const failures = operationFailures(doc);
for (const [path, method] of operations) {
  const mutated = structuredClone(doc);
  delete mutated.paths?.[path]?.[method];
  const name = `${method.toUpperCase()} ${path}`;
  if (!operationFailures(mutated).includes(`missing ${name}`)) {
    failures.push(`checker self-test did not reject missing ${name}`);
  }
}
function finish(summary) {
  if (failures.length) {
    for (const failure of failures) console.error(`FAIL: ${failure}`);
    process.exit(1);
  }
  console.log(`OK: ${operations.length} operations, ${summary}`);
}
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const absoluteDirectory = value => typeof value === 'string' && !value.includes('\0') &&
  (posix.isAbsolute(value) || win32.isAbsolute(value));
const projectId = value => typeof value === 'string' && value.length > 0 &&
  value === value.trim() && !/\p{Cc}/u.test(value);
const jsonResponse = operation => operation?.responses?.[200]?.content?.['application/json']?.schema;
const sessions = load('sessions');
if (!Array.isArray(sessions?.data) || !object(sessions.cursor) ||
    (sessions.cursor.next != null && typeof sessions.cursor.next !== 'string') ||
    sessions.data.some(row => typeof row?.id !== 'string' || !Number.isInteger(row?.time?.updated) ||
      (identity ? !absoluteDirectory(row.location?.directory) || !projectId(row.projectID)
        : !absoluteDirectory(row.location?.directory ?? row.directory)))) {
  failures.push('/api/session envelope or session identity changed');
}
if (!identity) {
  // The classic web client uses bare records, independent of the embedded /api/session list.
  const session = doc.components?.schemas?.Session;
  const ref = '#/components/schemas/Session';
  if (!session?.required?.includes('directory') || session.properties?.directory?.type !== 'string' ||
      session.properties.location || session.properties.data) {
    failures.push('Session missing an unambiguous directory');
  }
  for (const [path, method] of [['/session', 'post'], ['/session/{sessionID}', 'get']]) {
    if (jsonResponse(doc.paths?.[path]?.[method])?.$ref !== ref) {
      failures.push(`${method.toUpperCase()} ${path} missing bare Session response`);
    }
  }
  const children = jsonResponse(doc.paths?.['/session/{sessionID}/children']?.get);
  if (children?.type !== 'array' || children.items?.$ref !== ref) {
    failures.push('GET /session/{sessionID}/children missing Session list');
  }
  const health = load('health');
  if (health?.healthy !== true || typeof health.version !== 'string') failures.push('/global/health root/version shape changed');
  if (!object(status)) failures.push('/session/status root is not object');
  for (const endpoint of ['permission', 'question']) {
    const requests = load(endpoint);
    if (!Array.isArray(requests)) failures.push(`/${endpoint} root is not array`);
    else requests.forEach((request, index) => {
      if (typeof request?.id !== 'string' || typeof request.sessionID !== 'string') {
        failures.push(`/${endpoint}[${index}] request identity shape changed`);
      }
    });
  }
  const vcs = load('vcs');
  if (!object(vcs) || ['branch', 'default_branch'].some(key => key in vcs && typeof vcs[key] !== 'string')) {
    failures.push('/vcs branch shape changed');
  }
  if (!Array.isArray(load('vcs-diff'))) failures.push('/vcs/diff root is not array');
  const events = [
    'session.status', 'session.idle', 'session.error', 'session.created', 'session.updated', 'session.deleted',
    'permission.asked', 'permission.replied', 'question.asked', 'question.replied', 'question.rejected',
  ];
  const text = JSON.stringify(doc);
  for (const event of events) if (!text.includes(event)) failures.push(`event missing from /doc: ${event}`);
  finish(`7 live response roots, ${events.length} event types; OpenCode ${health?.version}`);
  process.exit(0);
}
const schemas = doc.components?.schemas;
// Creation, lookup and child pagination must all identify the same Location and project.
for (const [path, method] of [['/api/session', 'post'], ['/api/session/{sessionID}', 'get']]) {
  const result = jsonResponse(doc.paths?.[path]?.[method]);
  if (!result?.required?.includes('data') || result.properties?.data?.$ref !== '#/components/schemas/Session.Info' ||
      ['id', 'projectID', 'location', 'directory'].some(key => key in result.properties)) {
    failures.push(`${method.toUpperCase()} ${path} missing Session.Info response`);
  }
}
const sessionInfo = schemas?.['Session.Info'];
const requiredString = (schema, key, name) => {
  const field = schema?.properties?.[key];
  const type = field?.$ref === `#/components/schemas/${name}` ? schemas?.[name] : field;
  return schema?.required?.includes(key) && type?.type === 'string';
};
if (!requiredString(sessionInfo, 'projectID', 'Project.ID')) {
  failures.push('Session.Info missing required string projectID');
}
const locationRef = sessionInfo?.properties?.location?.$ref;
const locationName = ['Location.Ref', 'Location.PublicRef'].find(name => locationRef === `#/components/schemas/${name}`);
if (!sessionInfo?.required?.includes('location') || !locationName ||
    !requiredString(schemas[locationName], 'directory', 'AbsolutePath')) {
  failures.push('Session.Info missing required location.directory');
}
// session.list filters by directory directly. A Location query can silently return other projects.
const sessionList = doc.paths?.['/api/session']?.get;
const list = schemas?.SessionsResponse;
if (jsonResponse(sessionList)?.$ref !== '#/components/schemas/SessionsResponse' ||
    !list?.required?.includes('data') || list.properties?.data?.type !== 'array' ||
    list.properties.data.items?.$ref !== '#/components/schemas/Session.Info') {
  failures.push('GET /api/session missing Session.Info list');
}
for (const name of ['directory', 'parentID', 'limit', 'order', 'cursor']) {
  if (!sessionList?.parameters?.some(param => param.in === 'query' && param.name === name)) {
    failures.push(`GET /api/session missing query parameter ${name}`);
  }
}
if (!list?.properties?.cursor?.properties?.next) {
  failures.push('GET /api/session missing cursor.next');
}
const eventData = doc.paths?.['/api/event']?.get?.responses?.[200]?.content?.['text/event-stream']
  ?.schema?.properties?.data;
// Early 2.0.x publishes the SSE payload as a JSON-encoded string, without event variants.
const encodedEvents = version && Number(version[1]) === 0 &&
  eventData?.$ref === '#/components/schemas/V2EventEncoded' &&
  schemas?.V2EventEncoded?.type === 'string' && schemas.V2EventEncoded.contentMediaType === 'application/json' &&
  !schemas['session.created'] && !schemas['session.moved'];
if (encodedEvents) {
  console.log('INFO: CLI 2.0 SSE schema covers the JSON envelope only; event fields unavailable');
} else {
  const lifecycle = [
    'session.created', 'session.moved', 'session.deleted',
    'session.execution.started', 'session.execution.succeeded',
    'session.execution.failed', 'session.execution.interrupted',
  ];
  if (Number(version?.[1]) >= 5) lifecycle.push('session.archived', 'session.unarchived');
  for (const type of lifecycle) {
    const data = schemas?.[type]?.properties?.data;
    if (!data?.properties?.sessionID) failures.push(`${type} missing data.sessionID`);
  }
  if (!schemas?.['session.execution.failed']?.properties?.data?.properties?.error) {
    failures.push('session.execution.failed missing data.error');
  }
}
if (rune) {
  for (const type of ['form.created', 'form.replied', 'form.cancelled']) {
    if (!doc.components?.schemas?.[type]) failures.push(`missing event schema ${type}`);
  }
}
if (!Number.isInteger(status?.pid) || typeof status?.version !== 'string') {
  failures.push(`${identity} shape changed`);
}
const directory = load('location')?.directory;
const commands = load('command');
if (commands.location?.directory !== directory || !Array.isArray(commands.data) ||
    commands.data.some(entry => typeof entry?.name !== 'string' ||
      (entry.description !== undefined && typeof entry.description !== 'string'))) {
  failures.push('/api/command Location or registry shape changed');
}
const vcs = load('vcs');
const branch = vcs.data?.branch;
if (vcs.location?.directory !== directory || !branch || typeof branch !== 'object' ||
    Array.isArray(branch) || ['current', 'default'].some(key => key in branch && typeof branch[key] !== 'string')) {
  failures.push('/api/vcs changed Location or branch shape');
}
if (rune) {
  const flags = load('flags');
  if (flags.location?.directory !== directory || typeof flags.data?.full_codemode !== 'boolean') {
    failures.push('/api/experimental/flag changed Location or full_codemode shape');
  }
}
const project = load('location')?.project;
if (shared && (!projectId(project?.id) || typeof project.canonical !== 'string')) {
  failures.push('/api/location did not identify its project and canonical checkout');
}
if (!absoluteDirectory(directory)) {
  failures.push('/api/location did not return an absolute directory');
}
const active = load('active')?.data;
if (!active || typeof active !== 'object' || Array.isArray(active) ||
    Object.entries(active).some(([id, state]) => !/^ses_[\w-]+$/.test(id) || state?.type !== 'running')) {
  failures.push('/api/session/active envelope changed');
}
for (const [name, path] of [
  ['permission', '/api/permission/request'],
  ['form', formPath],
  ['vcs-diff', '/api/vcs/diff'],
]) {
  const body = load(name);
  if (!Array.isArray(body?.data) || body?.location?.directory !== directory) {
    failures.push(`${path} Location or data envelope changed`);
  }
}
finish(`${rune ? 11 : 10} live response roots; OpenCode ${status.version}`);
JS
