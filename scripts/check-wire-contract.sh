#!/usr/bin/env bash
# Checks the OpenAPI operations and live response roots consumed by the plugin.
# Usage: OPENCODE_SERVER_PASSWORD=testpw123 scripts/check-wire-contract.sh [base-url] [directory]

set -euo pipefail

BASE_URL="${1:-http://127.0.0.1:4096}"
DIRECTORY="${2:-$PWD}"
PASSWORD="${OPENCODE_SERVER_PASSWORD:?set OPENCODE_SERVER_PASSWORD}"
AUTH="opencode:${PASSWORD}"
WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT
ENCODED_DIRECTORY="$(python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$DIRECTORY")"

cli_identity_ok() {
  local path="$1"
  local out="$2"
  curl -fsu "$AUTH" "$BASE_URL$path" -o "$out" && node -e '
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
  curl -fsu "$AUTH" "$BASE_URL/openapi.json" -o "$WORKDIR/doc.json"
  LOCATION="location%5Bdirectory%5D=$ENCODED_DIRECTORY"
  curl -fsu "$AUTH" "$BASE_URL/api/location?$LOCATION" -o "$WORKDIR/location.json"
  curl -fsu "$AUTH" "$BASE_URL/api/session/active" -o "$WORKDIR/active.json"
  curl -fsu "$AUTH" "$BASE_URL/api/permission/request?$LOCATION" -o "$WORKDIR/permission.json"
  FORM_PATH="$(python3 - "$WORKDIR/status.json" <<'PY'
import json, re, sys
version = json.load(open(sys.argv[1])).get('version', '').lstrip('vV')
match = re.match(r'^2\.0\.(\d+)', version)
legacy = bool(match and int(match.group(1)) < 4)
print('/api/form/request' if legacy else '/api/form')
PY
)"
  curl -fsu "$AUTH" "$BASE_URL$FORM_PATH?$LOCATION" -o "$WORKDIR/form.json"
  curl -fsu "$AUTH" "$BASE_URL/api/vcs?$LOCATION" -o "$WORKDIR/vcs.json"
  curl -fsu "$AUTH" "$BASE_URL/api/vcs/diff?mode=working&$LOCATION" -o "$WORKDIR/vcs-diff.json"
  if node -e 'process.exit(/^v?2\.(\d+)\./i.exec(require(process.argv[1]).version)?.[1] >= 6 ? 0 : 1)' "$WORKDIR/status.json"; then
    curl -fsu "$AUTH" "$BASE_URL/api/experimental/flag?$LOCATION" -o "$WORKDIR/flags.json"
  fi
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
const operations = [
  [identity, 'get'],
  ...(shared ? [
    ['/api/pair', 'post', 'server.pair'],
    ['/auth/connect/{code}', 'get', 'server.connect'],
  ] : []),
  ['/api/location', 'get', legacyForm ? 'v2.location.get' : 'location.get'],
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
const schemas = doc.components?.schemas;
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
  for (const type of ['session.created', 'session.moved']) {
    const data = schemas?.[type]?.properties?.data;
    if (!data?.properties?.sessionID) failures.push(`${type} missing data.sessionID`);
  }
}
if (rune) {
  for (const type of ['form.created', 'form.replied', 'form.cancelled']) {
    if (!doc.components?.schemas?.[type]) failures.push(`missing event schema ${type}`);
  }
}
for (const [path, method] of operations) {
  const mutated = structuredClone(doc);
  delete mutated.paths?.[path]?.[method];
  const name = `${method.toUpperCase()} ${path}`;
  if (!operationFailures(mutated).includes(`missing ${name}`)) {
    failures.push(`checker self-test did not reject missing ${name}`);
  }
}
if (!Number.isInteger(status?.pid) || typeof status?.version !== 'string') {
  failures.push(`${identity} shape changed`);
}
const directory = load('location')?.directory;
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
if (shared && (!project?.id || typeof project.canonical !== 'string')) {
  failures.push('/api/location did not identify its project and canonical checkout');
}
if (typeof directory !== 'string' || directory.includes('\0') || !(posix.isAbsolute(directory) || win32.isAbsolute(directory))) {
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
if (failures.length) {
  for (const failure of failures) console.error(`FAIL: ${failure}`);
  process.exit(1);
}
console.log(`OK: CLI 2.x ${operations.length} operations, ${rune ? 8 : 7} live response roots; OpenCode ${status.version}`);
JS
  exit 0
fi

curl -fsu "$AUTH" "$BASE_URL/doc" -o "$WORKDIR/doc.json"
curl -fsu "$AUTH" "$BASE_URL/global/health" -o "$WORKDIR/health.json"
curl -fsu "$AUTH" "$BASE_URL/session/status?directory=$ENCODED_DIRECTORY" -o "$WORKDIR/status.json"
curl -fsu "$AUTH" "$BASE_URL/permission?directory=$ENCODED_DIRECTORY" -o "$WORKDIR/permission.json"
curl -fsu "$AUTH" "$BASE_URL/question?directory=$ENCODED_DIRECTORY" -o "$WORKDIR/question.json"
curl -fsu "$AUTH" "$BASE_URL/api/session?order=desc&limit=1&directory=$ENCODED_DIRECTORY" -o "$WORKDIR/sessions.json"

python3 - "$WORKDIR" <<'PY'
import json
import pathlib
import sys
import copy

root = pathlib.Path(sys.argv[1])
load = lambda name: json.loads((root / name).read_text())
doc = load("doc.json")

operations = {
    ("/api/health", "get"): "v2.health.get",
    ("/global/health", "get"): "global.health",
    ("/global/dispose", "post"): "global.dispose",
    ("/global/event", "get"): "global.event",
    ("/session/status", "get"): "session.status",
    ("/config", "get"): "config.get",
    ("/session", "post"): "session.create",
    ("/session/{sessionID}/prompt_async", "post"): "session.prompt_async",
    ("/session/{sessionID}", "get"): "session.get",
    ("/session/{sessionID}/children", "get"): "session.children",
    ("/session/{sessionID}/diff", "get"): "session.diff",
    ("/session/{sessionID}/message", "get"): "session.messages",
    ("/permission", "get"): "permission.list",
    ("/question", "get"): "question.list",
    ("/permission/{requestID}/reply", "post"): "permission.reply",
    ("/api/session", "get"): "v2.session.list",
    ("/api/session/{sessionID}/message", "get"): "v2.session.messages",
    ("/api/session/{sessionID}/prompt", "post"): "v2.session.prompt",
}

def operation_failures(candidate):
    result = []
    for (path, method), operation_id in operations.items():
        operation = candidate.get("paths", {}).get(path, {}).get(method)
        if not operation:
            result.append(f"missing {method.upper()} {path}")
            continue
        if operation.get("operationId") != operation_id:
            result.append(f"{method.upper()} {path}: operationId={operation.get('operationId')!r}")
        if operation.get("deprecated") is True:
            result.append(f"{method.upper()} {path}: deprecated")
    return result

failures = operation_failures(doc)

# Negative fixtures: prove each declared operation is genuinely required by this checker.
for path, method in operations:
    mutated = copy.deepcopy(doc)
    mutated.get("paths", {}).get(path, {}).pop(method, None)
    expected = f"missing {method.upper()} {path}"
    if expected not in operation_failures(mutated):
        failures.append(f"checker self-test did not reject missing {method.upper()} {path}")

health = load("health.json")
if not isinstance(health, dict) or health.get("healthy") is not True or not isinstance(health.get("version"), str):
    failures.append("/global/health root/version shape changed")
if not isinstance(load("status.json"), dict):
    failures.append("/session/status root is not object")
permissions = load("permission.json")
questions = load("question.json")
if not isinstance(permissions, list):
    failures.append("/permission root is not array")
if not isinstance(questions, list):
    failures.append("/question root is not array")
for endpoint, requests in (("/permission", permissions), ("/question", questions)):
    if not isinstance(requests, list):
        continue
    for index, request in enumerate(requests):
        if not isinstance(request, dict) or not isinstance(request.get("id"), str) or not isinstance(request.get("sessionID"), str):
            failures.append(f"{endpoint}[{index}] request identity shape changed")
sessions = load("sessions.json")
if not isinstance(sessions, dict) or not isinstance(sessions.get("data"), list) or not isinstance(sessions.get("cursor"), dict):
    failures.append("/api/session envelope changed")

doc_text = (root / "doc.json").read_text()
for event in (
    "session.status", "session.idle", "session.error", "session.created",
    "permission.asked", "permission.replied",
    "question.asked", "question.replied", "question.rejected",
):
    if event not in doc_text:
        failures.append(f"event missing from /doc: {event}")

if failures:
    for failure in failures:
        print(f"FAIL: {failure}", file=sys.stderr)
    raise SystemExit(1)

print(f"OK: {len(operations)} operations, 5 live response roots, 9 event types; OpenCode {health['version']}")
PY
