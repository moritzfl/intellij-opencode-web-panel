package de.moritzf.opencodewebpanel.browser.rune

import org.intellij.lang.annotations.Language

/** Resolves Rune timeline keys against a bounded, newest-first session history. */
internal object OpenCodeRuneTimeline {
    @Language("JavaScript")
    val script =
        """
        // The mirror is virtualized. Its direct children carry full paths even when the
        // group's disclosure, previous prompt or sibling file actions are off screen.
        const timelineTarget = button => {
          const session = sessionFromLocation();
          if (!session || button.closest('section[id^="scroll-ses_"]')?.id !== 'scroll-' + session ||
              !(button.parentElement?.hasAttribute('data-rune-scroll-content') ||
                (button.parentElement?.id === 'timeline' &&
                  button.parentElement?.getAttribute('role') === 'document'))) return null;
          const key = button._a11yPath || '';
          const marker = '/scroll-' + session + '/timeline/';
          const start = key.lastIndexOf(marker);
          if (start < 0) return null;
          const row = key.slice(start + marker.length);
          const label = button.textContent;
          const base = { node: button, key, label, expanded: button.getAttribute('aria-expanded') };
          const summary = /^(c-[\w.:|+=-]+)\/#0\/trigger$/.exec(row);
          if (summary) return { ...base, kind: 'summary', group: summary[1] };
          const file = /^(.+)\/files\/(?:files-shown|body-wrap\/files-tail)\/item-([^/]+)\/head\/([^/]+)$/.exec(row);
          if (!file || !label || label.includes('\0') || file[2] !== label.replace(/[\\/]/g, ':')) return null;
          const [, parent, , head] = file;
          const turn = /^td-(msg_[\w-]+)\/session-turn-diffs$/.exec(parent);
          if (turn) {
            const call = 'turn-diff-' + turn[1];
            if (head !== 'tool-' + call &&
                !(head.startsWith('file-' + call + '-') && /^[1-9]\d*$/.test(head.slice(call.length + 6)))) return null;
            return { ...base, kind: 'turn', idle: turn[1], path: label };
          }
          // A separate file card starts at p-{call}. In a group, files-{call}, run-{call}
          // and tm-{call} must all agree on the first change in this particular run.
          const grouped = /^(c-[\w.:|+=-]+)\/#0\/steps-box\/tail-clip\/steps\/rows\/files-([\w.:|+=-]+)\/content\/files-\2\/run-\2\/tm-\2$/.exec(parent);
          const separate = /^p-([\w.:|+=-]+)\/files-\1\/run-\1\/tm-\1$/.exec(parent);
          if (!grouped && !separate) return null;
          const run = grouped ? grouped[2] : separate[1];
          return { ...base, kind: 'file', group: grouped ? grouped[1] : 'p-' + run, run, head, path: label };
        };
        const timelineDetail = () => {
          const read = key => {
            const value = JSON.parse(localStorage.getItem(key));
            return typeof value === 'string' ? JSON.parse(value) : value;
          };
          const rune = read('opencode.global.dat:rune.settings');
          if (rune && Object.hasOwn(rune, 'showAgentPicker')) return rune.timelineDetail || {};
          const key = 'opencode.global.dat:settings.v3';
          const v3 = read(localStorage.getItem(key) === null ? 'settings.v3' : key);
          return v3?.general?.timelineDetail ?? rune?.timelineDetail ?? {};
        };
        const fileTools = new Set(['edit', 'write', 'patch', 'apply_patch', 'multiedit']);
        // Match the native row by the first step of its group and the first call of each
        // consecutive run of edits. Read, error and reasoning steps can all split file runs.
        const timelineOwner = (history, complete, hit, detail) => {
          const legacy = complete && !history.some(msg => msg.type === 'idle');
          let knownStart = complete;
          let messageID = '';
          let group = null;
          let owner = null;
          const conflicts = new Set();
          const seen = new Set();
          const placement = category => {
            const value = detail[category]?.placement;
            if (['separate', 'grouped', 'hidden'].includes(value)) return value;
            return category === 'commentary' || category === 'subagents' ? 'separate' : 'grouped';
          };
          const place = (id, category, change = null, seedOnly = false) => {
            const mode = placement(category);
            if (mode === 'hidden') return;
            const separate = mode === 'separate';
            if (separate && !change) { if (!seedOnly) group = null; return; }
            if (!group || group.separate !== separate) {
              const key = (separate ? 'p-' : 'c-') + id;
              group = { messageID, separate, changes: [], runs: new Map(), run: null };
              if (key === hit.group) {
                if (owner) conflicts.add(key);
                owner = group;
              }
            }
            if (!change) {
              if (!seedOnly) group.run = null;
              return;
            }
            if (!group.run) {
              group.run = [];
              group.runs.set(id, group.run);
            }
            group.run.push(change);
            group.changes.push(change);
          };
          for (const msg of history) {
            if (msg.type === 'idle') {
              if (hit.idle === msg.id) {
                if (owner) return null;
                owner = { messageID };
              }
              messageID = '';
              group = null;
              knownStart = true;
              continue;
            }
            if (msg.type === 'user') {
              // Steering prompts split the visible blocks, but session.diff uses the first
              // user after idle. Only histories without any idle markers use every prompt.
              if (knownStart && (legacy || !messageID)) messageID = msg.id;
              group = null;
              continue;
            }
            if (msg.type !== 'assistant') { group = null; continue; }
            if (!Array.isArray(msg.content)) return null;
            let thoughts = 0, texts = 0;
            for (const part of msg.content) {
              if (part.type === 'reasoning') {
                place(msg.id + '-' + thoughts++, 'thinking', null, !part.text?.trim());
                continue;
              }
              if (part.type === 'text') {
                const id = msg.id + '-t' + texts++;
                if (!part.text?.trim()) continue;
                if (part.native?.phase === 'final_answer') group = null;
                else place(id, 'commentary');
                continue;
              }
              if (part.type !== 'tool') { group = null; continue; }
              const { id, name, state } = part;
              if (seen.has(id)) conflicts.add(id);
              seen.add(id);
              if (name === 'todowrite') continue;
              if (name === 'subagent' || name === 'task') {
                if (placement('subagents') !== 'hidden') group = null;
                continue;
              }
              if (name === 'question' || name === 'request_secret' || name === 'wait' ||
                  (name === 'shell' && state?.input?.background === true && state?.status === 'error')) {
                group = null;
                continue;
              }
              const edit = fileTools.has(name);
              const category = edit ? 'edit' : ['shell', 'bash', 'execute'].includes(name) ? 'shell' : 'tools';
              place(id, category, edit && state?.status === 'completed' ? part : null);
            }
          }
          if (!owner || !/^msg_[\w-]+$/.test(owner.messageID) || conflicts.has(hit.group)) return null;
          if (owner.changes?.some(part => typeof part.id !== 'string' || !/^[\w.:|+=-]+$/.test(part.id) ||
              conflicts.has(part.id))) return null;
          return owner;
        };
        const changedPaths = ({ state: { metadata, input } }) => {
          if (Array.isArray(metadata?.files) && metadata.files.length) {
            // files.rs only assigns item ordinals to real patch cards. Count-only, malformed
            // and unchanged entries must not shift the index onto an adjacent patch.
            return metadata.files.filter(f => typeof f?.file === 'string' && typeof f.patch === 'string' &&
              ['added', 'modified', 'deleted'].includes(f.status) &&
              Number.isInteger(f.additions) && f.additions >= 0 &&
              Number.isInteger(f.deletions) && f.deletions >= 0 && (f.additions || f.deletions))
              .map(f => f.file);
          }
          return [metadata?.filediff?.file ?? input?.path ?? input?.filePath ?? metadata?.filepath];
        };
        const displayedPath = (file, directory) => {
          if (typeof file !== 'string' || !file || file.includes('\0')) return '';
          const windows = /^[A-Za-z]:/.test(directory) || directory.includes('\\');
          const normalize = value => windows
            ? value.replace(/\\/g, '/').replace(/^[A-Z]:/, drive => drive.toLowerCase()) : value;
          const prefix = normalize(directory).replace(/\/+$/, '') + '/';
          return normalize(file).startsWith(prefix) ? file.slice(prefix.length) : file;
        };
        const timelineFilePart = (hit, run, directory) => {
          if (!run?.length || !directory) return '';
          // Rune folds identical raw paths into one item. The first item owned by each
          // call has a tool key; additional items use the run's first ID and item ordinal.
          const paths = new Map(), owners = new Set();
          let latest = '';
          for (const part of run) {
            for (const file of changedPaths(part)) {
              const path = displayedPath(file, directory);
              if (!path) return '';
              if (!paths.has(file)) {
                const key = owners.has(part.id) ? 'file-' + hit.run + '-' + paths.size : 'tool-' + part.id;
                paths.set(file, { key, path });
                owners.add(part.id);
              }
              if (path === hit.path) latest = part.id;
            }
          }
          // A relative row and its absolute alias can name the same file. Choose the most
          // recent change only inside the validated run, never from another card or turn.
          return [...paths.values()].some(row => row.key === hit.head && row.path === hit.path) ? latest : '';
        };
        const resolveTimeline = async (session, hit, current) => {
          const root = '/api/session/' + encodeURIComponent(session);
          const options = { headers: { accept: 'application/json' }, redirect: 'error', signal: AbortSignal.timeout(5000) };
          const read = async url => {
            const response = await fetch(url, options);
            if (!response.ok) throw new Error('Session request failed');
            return response.json();
          };
          const history = [];
          const cursors = new Set();
          const detail = timelineDetail();
          const params = new URLSearchParams({ limit: '50' });
          for (let page = 0; page < 4; page++) {
            const json = await read(root + '/message?' + params);
            if (!current() || !Array.isArray(json.data)) return null;
            history.unshift(...json.data.reverse());
            const next = json.cursor?.next;
            const owner = timelineOwner(history, !next, hit, detail);
            if (owner) {
              const { messageID } = owner;
              if (hit.kind === 'turn') return { messageID, partID: '', frontend: 'rune-turn' };
              if (hit.kind === 'summary') {
                const partID = owner.changes.map(part => part.id).join(',');
                return partID ? { messageID, partID, frontend: 'rune-summary' } : null;
              }
              const { data } = await read(root);
              if (!current() || data?.id !== session) return null;
              const partID = timelineFilePart(hit, owner.runs.get(hit.run), data.location?.directory);
              return partID ? { messageID, partID, frontend: 'rune' } : null;
            }
            if (!next || cursors.has(next)) break;
            cursors.add(next);
            params.set('cursor', next);
          }
          return null;
        };
        """
            .trimIndent()
}
