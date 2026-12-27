#!/usr/bin/env node
// Classify directly declared Persist.global/window/workspace/server keys in a SPA bundle.
// Print unclassified/missing keys, write "<count> <failed>", and fail closed on either.
import { readFileSync, writeFileSync } from 'node:fs';

const classified = new Set([
  // Origin-owned onboarding/account notices and extension/layout state, never mirrored.
  'global:chatgpt-plan-welcome.v1',
  'global:chatgpt-usage-limit',
  'global:command.catalog.v1',
  'global:extension.servers',
  'global:free-limit',
  'global:go-upsell',
  'global:home.servers',
  'global:language',
  // Solid 1.x and CLI through 2.0.21: read sessionView.reviewMode in place. Later session
  // keys come from the extension/plugin host. Both wide and compact Review exercise them.
  'global:layout',
  'global:layout.scoped',
  'global:model',
  // OpenCode owns preset definitions (including effort/speed) and the associated notice.
  'global:model.presets',
  'global:navigation.groups',
  'global:navigation.list-snapshot',
  'global:navigation.open-sessions',
  'global:navigation.pins',
  'global:navigation.recent-view',
  'global:new-session.workspace-tip',
  'global:open.app',
  'global:plugin.servers',
  'global:project-icons',
  'global:prompt-history',
  'global:prompt-history-shell',
  'global:review-panel-v2',
  'global:server',
  'global:session.preferences',
  'global:sidebar.inbox',
  'global:sidebar.organize',
  'global:sidebar.recent',
  'global:sidebar.view',
  // Page-local snoozed views when hidePromotionalTips is on; original history is never written/mirrored.
  'global:new-session.provider-tip',
  'global:tips.queue',
  // OpenCode 1.19.6 stores the upgrade prompt's "Later" timestamp on this origin.
  'global:update.major',
  'global:voice.panel',
  'global:workspace-onboarding',
  'window:navigation.sessions',
  'window:navigation.tabs',
  // Verify a new chat's owner before adding context. Shared Service can seed an empty window.
  'window:tabs',
  'window:tabs.autoGroups',
  'window:tabs.closed',
  'window:tabs.groups',
  'window:tabs.info',
  'window:tabs.panes',
  'window:tabs.panes.shared',
  'window:tabs.recent',
]);

const [bundlePath, countPath] = process.argv.slice(2);
if (!bundlePath || !countPath) {
  console.error('Usage: node classify-persist-keys.mjs <bundle.js> <count-file>');
  process.exit(1);
}
const text = readFileSync(bundlePath, 'utf8');
// The identifier boundary avoids retrying at every byte of long embedded base64 literals.
const pattern = /(?<![\w$])[A-Za-z_$][\w$]*\.(global|window|workspace|server)\((?:"([^"]+)"|'([^']+)'|`([^`]+)`)/g;
const keys = new Set();
for (const match of text.matchAll(pattern)) keys.add(`${match[1]}:${match[2] ?? match[3] ?? match[4]}`);

let failed = 0;
if (!keys.has('global:home.servers')) {
  console.log('MISSING: Persist.global(home.servers)');
  failed++;
}
for (const key of keys) {
  if (classified.has(key)) continue;
  console.log(`UNCLASSIFIED PERSIST KEY: ${key}`);
  failed++;
}
writeFileSync(countPath, `${keys.size} ${failed}\n`);
process.exitCode = failed ? 1 : 0;
