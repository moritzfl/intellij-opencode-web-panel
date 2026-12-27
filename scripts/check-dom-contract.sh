#!/usr/bin/env bash
# Checks that the DOM/JS contract markers the plugin's injected scripts rely on still exist in
# the SPA bundle served by a live OpenCode server. Run this after an OpenCode update, before
# trusting the injections (see AGENTS.md "Validating Against a Real Server").
#
# Usage:
#   OPENCODE_SERVER_PASSWORD=testpw123 scripts/check-dom-contract.sh [base-url]
#
# Default base-url: http://127.0.0.1:4096
#
# 1.18 and CLI 2.x both run this script. CLI 2.x ships session/review/composer slots in lazy
# imports under `/_assets/`; an index-only crawl is not a contract check. Follow both static
# imports/re-exports and dynamic imports, with single, double or backtick quotes.
# Quoted attribute markers (`"data-file"`) also match the backtick form CLI 2.x minifies to.

set -euo pipefail
export LC_ALL=C

BASE_URL="${1:-http://127.0.0.1:4096}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
get() { node "$SCRIPT_DIR/contract-get.mjs" "$BASE_URL$1"; }

WORKDIR="$(mktemp -d)"
trap 'rm -rf "$WORKDIR"' EXIT

get / > "$WORKDIR/index.html"

CLI2X=0
ASSET_PREFIX="assets"
if grep -q '/_assets/' "$WORKDIR/index.html"; then
  CLI2X=1
  ASSET_PREFIX="_assets"
fi

export BASE_URL ASSET_PREFIX
# Fetch the graph over reused connections. CLI 2.4 has over 2,000 chunks; starting
# a subprocess or storing a separate file per chunk can exhaust the gate's budget.
node --input-type=module - "$WORKDIR" > "$WORKDIR/assets.count" <<'JS'
import { open, readFile } from 'node:fs/promises';
import { join } from 'node:path';

const root = process.argv[2];
const { OPENCODE_SERVER_PASSWORD, BASE_URL, ASSET_PREFIX } = process.env;
const authorization = `Basic ${Buffer.from(`opencode:${OPENCODE_SERVER_PASSWORD}`).toString('base64')}`;
const asset = /_?assets\/([A-Za-z0-9._-]+\.js)/g;
const imports = /(?:from\s*|import\s*\(?\s*)(["'`])\.\/([A-Za-z0-9._-]+\.js)\1/g;
const lazy = /^(?:route|file|shell|screen|session|command|dialog|incompatible|composer|panel|home|titlebar|new-session|server|select|loader)-/;
// Vite's browser-external placeholders contain no UI and early 2.0 omits them from the server.
const excluded = /^(?:alert|bip-bop|nope|yup|staplebops|mermaid|__vite-browser-external)-/;
const entries = new Set(Array.from((await readFile(join(root, 'index.html'), 'utf8')).matchAll(asset), match => match[1]));
const queued = new Set();
const queue = [];
const enqueue = name => {
  if (queued.has(name) || excluded.test(name)) return;
  queued.add(name);
  queue.push(name);
};
entries.forEach(enqueue);
if (!queue.length) throw new Error(`FAIL: no JS assets found in ${BASE_URL}/`);

const bundle = await open(join(root, 'bundle.js'), 'w');
try {
  for (let offset = 0; offset < queue.length;) {
    const names = queue.slice(offset, offset + 16);
    offset += names.length;
    const bodies = await Promise.all(names.map(async name => {
      const url = `${BASE_URL}/${ASSET_PREFIX}/${name}`;
      const response = await fetch(url, {
        headers: { authorization }, redirect: 'error', signal: AbortSignal.timeout(30_000),
      });
      if (!response.ok) throw new Error(`FAIL fetch ${url}: HTTP ${response.status}`);
      return response.text();
    }));
    for (const [index, body] of bodies.entries()) {
      for (const match of body.matchAll(imports)) enqueue(match[2]);
      if (entries.has(names[index])) {
        for (const match of body.matchAll(asset)) {
          if (lazy.test(match[1])) enqueue(match[1]);
        }
      }
    }
    await bundle.appendFile(bodies.join('\n') + '\n');
  }
} finally {
  await bundle.close();
}
console.log(queue.length);
JS
read -r ASSET_COUNT < "$WORKDIR/assets.count"

# Shared markers: present on both 1.18 and CLI 2.x after lazy chunks are included.
# Generic attrs stay in their compiled quoted form so `data-file` does not match `data-filename`.
MARKERS_COMMON=(
  '"data-message-id"'
  '"data-file"'
  'apply-patch-trigger-content'
  'apply-patch-trigger-actions'
  'apply-patch-directory'
  'apply-patch-filename'
  'edit-tool'
  'write-tool'
  'apply-patch-tool'
  'diff-changes'
  'tool-part-wrapper'
  'collapsible-trigger'
  'AssistantPart'
  '"data-timeline-row"'
  '"data-timeline-part-id"'
  'inlineCodeKind'
  'data-component=markdown'
  '"data-path"'
  'session-review-view-button'
  'session-review-trigger-content'
  'session-review-title'
  'accordion-item'
  'accordion-trigger'
  'session-review-file-info'
  'session-review-directory'
  'session-review-filename'
  'session-review-v2-file-title'
  'session-review-v2-file-name'
  'session-review-v2-file-path'
  'session-review-v2-sidebar'
  'session-review-v2-preview'
  'session-review-v2-sidebar-header'
  'session-review-v2-file-header'
  'file-tree-v2-row'
  'select-v2'
  'select-v2-listbox'
  'toast-icon'
  'toast-v2-icon'
  'toast-v2-actions'
  'toast-close-button'
  'toast-v2-close-button'
  'checklist'
  'bubble-5'
  '(min-width: 768px)'
  '(max-width: 767px)'
  'tab.new'
  'mod+t'
  'tab.close'
  'mod+w'
  'session.new'
  'home.toggle'
  'sidebar.toggle'
  'mod+b'
  'titlebar-v2'
  'model.choose'
  "mod+'"
  'agent.cycle'
  'mod+.'
  'agent.cycle.reverse'
  'shift+mod+.'
  'model.variant.cycle'
  'shift+mod+d'
  'file.attach'
  'mod+u'
  'opencode.global.dat'
  'lastProject'
  'https://opencode.ai'
  'session-tab-popover-trigger'
  'home-project-row'
  'home-session-row'
  'home-session-search'
  'home-session-search-row'
  'data-session-id'
  'location.directory'
  # IDE context insertion checks the active draft and avoids the shell composer.
  'draftID'
  'draftId'
  'home-new-session'
  'autocapitalize'
  'worktree'
)

# 1.18-only. Absent on CLI 2.x (composer-editor, toast-v2 / opencode-v2-icon, window tabs).
MARKERS_V1=(
  'message-part-directory'
  'message-part-title-filename'
  'message-part-actions'
  'edit-trigger'
  'write-trigger'
  'DiffSummary'
  'session-turn-diffs-group'
  'session-turn-diff-trigger'
  'session-turn-diff-directory'
  'session-turn-diff-filename'
  'session-turn-diff-meta'
  'select-select-trigger'
  'select-select-content-list'
  'toast-action'
  'opencode-icon-'
  'prompt-input'
  'lastProjectSession'
  'layout.page'
  # CLI 2.2 replaced the classic new-session chord with tabs (`tab.new` = `mod+t,mod+n`);
  # `session.new` survives only as a palette/slash command without a keybind.
  'mod+shift+s'
)

# CLI 2.x-only. Dual-selector injections already cover these alongside the 1.18 names.
# `home-session-project-name` has no 1.18 counterpart (that title span only exists on CLI 2.x
# Home rows); the shared session/search rows and 1.18 sidebar `data-session-id` live in COMMON.
MARKERS_V2=(
  'mod+n'
  # Solid Router preloads the lazy draft route before the native New session click.
  'focusin'
  'modulepreload'
  '/new-session'
  'composer-editor'
  'session-composer-dock'
  '"data-timeline-part-ids"'
  'collapsed-tool-group'
  'context-tool-group-trigger'
  'session-preparing'
  'user-message'
  'new-session-wordmark'
  'home-session-project-name'
  'mobile-tabs-trigger'
  'mobile-tab-title'
  'opencode-v2-icon'
  'session-review-summary-open-file'
  # Also in 1.18, but only the CLI 2.x response-model label depends on it.
  'text-part-meta'
)

# The first two 1.18 releases only bind tab.new to mod+t. The dispatcher tries it
# when mod+n is unhandled. The alternate chord is present from 1.18.2 onwards.
if [ "$CLI2X" = 0 ]; then
  if ! get /global/health | node --input-type=module -e '
import { readFileSync } from "node:fs";
const health = JSON.parse(readFileSync(0, "utf8"));
process.exit(health.healthy === true && /^v?1\.18\.[01](?:$|[-+])/.test(health.version) ? 0 : 1);
'; then
    MARKERS_V1+=('mod+n')
  fi
fi

# Shared-service drafts, project selection and the 2.3 promotional queue.
if [ "$CLI2X" = 1 ]; then
  LEVEL=$(get /api/info | node --input-type=module -e '
import { readFileSync } from "node:fs";
try {
  const version = JSON.parse(readFileSync(0, "utf8")).version?.match(/(\d+)\.(\d+)\.(\d+)/);
  const [major, minor, patch] = version.slice(1).map(Number);
  console.log(major > 2 ? 500 : minor * 100 + patch);
} catch { console.log(0); }
' || true)
  # 2.0.12 introduced inert local Markdown links. Older CLI 2.x uses href/target instead.
  if [ "$LEVEL" -ge 12 ]; then
    MARKERS_V2+=('data-local-link')
  fi
  if [ "$LEVEL" -ge 17 ]; then
    MARKERS_V2+=('composer-model' 'composer-submit' 'composer-exit-shell' 'composer-suggestions' 'data-mention')
    MARKERS_V2+=('defaultDestination' 'lastUsed' 'branch-out' 'outline-worktree')
  fi
  if [ "$LEVEL" -ge 28 ]; then
    MARKERS_V2+=('autoApproveProjects' 'permissions.autoaccept')
  fi
  if [ "$LEVEL" -ge 200 ]; then
    MARKERS_V2+=('lastProjectID' 'usedProjectIDs')
  fi
  if [ "$LEVEL" -ge 300 ]; then
    MARKERS_V2+=('tips.queue' 'shownAt' 'dismissedAt')
  fi
  if [ "$LEVEL" -ge 301 ]; then
    MARKERS_V2+=('session-turn-diffs' 'TurnDiff')
  fi
  if [ "$LEVEL" -ge 404 ]; then
    MARKERS_V2+=('file-tree-container' 'data-item-path' 'data-item-type'
      'data-script-change' 'file-counts-filename' 'file-counts-directory'
      'artifact-toolbar' 'artifact-filename' 'artifact-filename-directory' 'artifact-filename-name')
  fi
  if [ "$LEVEL" -ge 500 ]; then
    MARKERS_V2+=(
      'search-list-results' 'search-list-row'
      'command.palette' 'mod+k' 'mod+shift+p' 'input.focus' 'ctrl+l'
      'session.search' 'mod+f' 'prompt.mode.toggle' 'mod+shift+x' 'mcp.toggle' 'mod+;'
      'message.previous' 'mod+alt+[' 'message.next' 'mod+alt+]'
      'session.previous' 'alt+arrowup' 'session.next' 'alt+arrowdown'
      'common.goBack' 'mod+[' 'common.goForward' 'mod+]' 'tab.closeSession' 'mod+alt+w'
      'session.archive' 'mod+shift+s'
      'project.select' 'mod+shift+o' 'session.location.select' 'mod+alt+o'
      'session.location.cycle' 'mod+alt+l' 'session.branch.choose' 'mod+alt+b'
    )
  fi
  if [ "$LEVEL" -ge 501 ]; then
    MARKERS_V2+=('new-session.provider-tip')
  fi
fi

marker_present() {
  local marker="$1"
  if grep -qF -- "$marker" "$WORKDIR/bundle.js"; then
    return 0
  fi
  case "$marker" in
    \"*\")
      local inner="${marker#\"}"
      inner="${inner%\"}"
      grep -qF -- "\`$inner\`" "$WORKDIR/bundle.js"
      return
      ;;
  esac
  return 1
}

check_markers() {
  local marker
  for marker in "$@"; do
    if ! marker_present "$marker"; then
      echo "MISSING: $marker"
      MISSING=$((MISSING + 1))
    fi
  done
}

MISSING=0
if [ "$CLI2X" = 1 ]; then
  check_markers "${MARKERS_COMMON[@]}" "${MARKERS_V2[@]}"
  TOTAL=$((${#MARKERS_COMMON[@]} + ${#MARKERS_V2[@]}))
else
  check_markers "${MARKERS_COMMON[@]}" "${MARKERS_V1[@]}"
  TOTAL=$((${#MARKERS_COMMON[@]} + ${#MARKERS_V1[@]}))
fi

# Persist keys: 1.18 minifies to .global("key"); CLI 2.x uses backticks. Classify every
# direct Persist.global/window/workspace/server key; extras fail until allowlisted.
node "$SCRIPT_DIR/classify-persist-keys.mjs" "$WORKDIR/bundle.js" "$WORKDIR/persist.count"
read -r PERSIST_COUNT PERSIST_FAILED < "$WORKDIR/persist.count"
MISSING=$((MISSING + PERSIST_FAILED))

if [ "$MISSING" -gt 0 ]; then
  echo "FAIL: $MISSING contract check(s) failed for $BASE_URL bundle ($TOTAL DOM markers checked, $ASSET_COUNT asset(s))" >&2
  exit 1
fi
if [ "$CLI2X" = 1 ]; then
  echo "OK: all $TOTAL CLI 2.x contract markers present in $BASE_URL bundle ($ASSET_COUNT asset(s))"
else
  echo "OK: all $TOTAL contract markers present in $BASE_URL bundle ($ASSET_COUNT asset(s))"
fi
echo "OK: all ${PERSIST_COUNT:-0} directly declared Persist keys classified"
