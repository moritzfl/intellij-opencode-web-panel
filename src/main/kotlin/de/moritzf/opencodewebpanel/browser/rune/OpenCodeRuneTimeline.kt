package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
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
          // A stack can contain both script changes and ordinary edits. Each has a separate
          // run. Validate every key against the corresponding step before resolving its path.
          const card = /^(.+)\/files-([\w.:|+=-]+)\/run-([\w.:|+=-]+)\/(.+)$/.exec(parent);
          if (!card) return null;
          const [, prefix, stack, run, body] = card;
          const grouped = /^(c-[\w.:|+=-]+)\/#0\/steps-box\/tail-clip\/steps\/rows\/files-([\w.:|+=-]+)\/content$/.exec(prefix);
          if (grouped ? grouped[2] !== stack : !/^p-[\w.:|+=-]+$/.test(prefix)) return null;
          const script = /^change-([\w.:|+=-]+)\/patch-([\w.:|+=-]+)\/tm-\2$/.exec(body);
          if (!script && body !== 'tm-' + run) return null;
          return { ...base, kind: 'file', group: grouped?.[1] || prefix, stack, run,
            block: script?.[1], patch: script?.[2], head, path: label };
        };
        ${OpenCodeRuneStorage.settingsReader}
        ${OpenCodeRuneToolSteps.script}
        // Rune always places answers separately. Provider phases take priority; unlabeled
        // prose before the last tool is commentary. A settled run must keep a final answer
        // even when it ends with a tool and every text part would otherwise be commentary.
        const commentaryParts = history => {
          const commentary = new Set();
          let texts = [], tool = 0;
          const finish = settled => {
            let answer = false;
            for (const [part, before] of texts) {
              if (part.phase === 'commentary' || (part.phase !== 'final_answer' && before < tool)) {
                commentary.add(part);
              } else answer = true;
            }
            if (settled && !answer && texts.length) commentary.delete(texts.at(-1)[0]);
            texts = [];
          };
          for (const msg of history) {
            if (msg.notice) continue;
            if (msg.type !== 'assistant') { finish(msg.outcome !== 'interrupted'); continue; }
            for (const part of msg.content) {
              if (part.type === 'tool') tool++;
              if (part.type === 'text' && part.visible) texts.push([part, tool]);
            }
          }
          finish(false);
          return commentary;
        };
        // Match the native row by the first step of its group and the first call of each
        // consecutive run of edits. Read, error and reasoning steps can all split file runs.
        const timelineOwner = (history, complete, hit, settings) => {
          const detail = settings.timelineDetail || {};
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
          const commentary = placement('commentary') === 'separate' ? null : commentaryParts(history);
          const place = (id, category, change = null, seedOnly = false, shellID = null) => {
            const mode = placement(category);
            if (mode === 'hidden') return;
            const separate = mode === 'separate';
            if (separate && !change) { if (!seedOnly) group = null; return; }
            if (!group || group.separate !== separate) {
              const key = (separate ? 'p-' : 'c-') + (change?.groupID || id);
              group = { messageID, separate, changes: new Map(), scripts: new Map(), runs: new Map(), run: null };
              if (key === hit.group) {
                if (owner) conflicts.add(key);
                owner = group;
              }
            }
            if (seedOnly) return;
            group.thoughtOnly = category === 'thinking' && group.thoughtOnly !== false;
            if (shellID) (group.shells ||= new Set()).add(shellID);
            if (!change) { group.run = null; return; }
            if (!group.run || group.run.script !== !!change.file) {
              group.run = { stack: group.run?.stack ?? id, script: !!change.file, steps: [] };
              if (group.runs.has(id)) conflicts.add(hit.group);
              group.runs.set(id, group.run);
            }
            group.run.steps.push(change);
            if (change.source) {
              group.changes.set(change.source, change.assistant);
              if (change.recorded) group.scripts.set(change.source, change.recorded);
            }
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
            if (hit.kind === 'turn') continue;
            if (msg.notice) {
              const { category, skip, required, shellID } = msg.notice;
              if (skip || (!required && placement(category) === 'hidden')) continue;
              if (category === 'notices' && placement(category) === 'grouped') {
                if (group?.thoughtOnly) group = null;
                place(msg.id, category);
              } else if (shellID && group?.shells?.has(shellID)) {
                group.run = null;
              } else group = null;
              continue;
            }
            if (msg.type !== 'assistant') { group = null; continue; }
            let thoughts = 0, texts = 0;
            for (const part of msg.content) {
              if (part.type === 'reasoning') {
                place(msg.id + '-' + thoughts++, 'thinking', null, !part.visible);
                continue;
              }
              if (part.type === 'text') {
                const id = msg.id + '-t' + texts++;
                if (!part.visible) continue;
                if (commentary?.has(part)) place(id, 'commentary');
                else group = null;
                continue;
              }
              if (part.type !== 'tool') { group = null; continue; }
              if (seen.has(part.id)) conflicts.add(part.id);
              seen.add(part.id);
              for (const step of part.steps) {
                const { id, name, status } = step;
                if (name === 'todowrite' || step.skip || step.seedOnly &&
                    ['question', 'request_secret', 'subagent', 'task'].includes(name)) continue;
                if (name === 'subagent' || name === 'task') {
                  if (placement('subagents') !== 'hidden') group = null;
                  continue;
                }
                if (name === 'question' && ['pending', 'running'].includes(status)) continue;
                if (name === 'question' || name === 'request_secret' || name === 'wait' ||
                    (step.failedBackground && placement('shell') !== 'hidden')) {
                  group = null;
                  continue;
                }
                const edit = fileTools.has(name);
                const category = edit ? 'edit' : ['shell', 'bash', 'execute'].includes(name) ? 'shell' : 'tools';
                // Pending direct calls occupy their stack. Recorded script changes are
                // independent steps, even if the script itself never completed.
                const fileStep = edit && (step.file || ['completed', 'running', 'pending'].includes(status));
                place(fileStep ? id : step.groupID || id, category, fileStep ? step : null, step.seedOnly, step.shellID);
              }
            }
          }
          if (!owner || !/^msg_[\w-]+$/.test(owner.messageID) ||
              conflicts.has(hit.group) || conflicts.has(hit.group?.slice(2))) return null;
          if (owner.changes && [...owner.changes].some(([id, assistant]) => typeof id !== 'string' ||
              !/^[\w.:|+=-]+$/.test(id) || conflicts.has(id) || !/^msg_[\w-]+$/.test(assistant))) return null;
          return owner;
        };
        const displayedPath = (file, directory) => {
          if (typeof file !== 'string' || !file || file.includes('\0')) return '';
          const windows = /^[A-Za-z]:/.test(directory) || directory.includes('\\');
          const normalize = value => windows
            ? value.replace(/\\/g, '/').replace(/^[A-Z]:/, drive => drive.toLowerCase()) : value;
          const prefix = normalize(directory).replace(/\/+$/, '') + '/';
          return normalize(file).startsWith(prefix) ? file.slice(prefix.length) : file;
        };
        const timelineFileParts = (hit, run, directory) => {
          if (!run || run.stack !== hit.stack || run.script !== !!hit.block || !directory) return null;
          if (run.script) {
            const patch = run.steps.findIndex(step => step.id === hit.patch);
            const index = run.steps.findIndex(step => 'tool-' + step.id === hit.head);
            // A visible execute/output separates file runs. Flattened calls next to one
            // another share a card, keyed by its first change and first expandable file.
            if (run.steps[0].id !== hit.block || patch < 0 || index < patch) return null;
            const step = run.steps[index];
            if (run.steps.slice(0, patch).some(item => !item.countOnly) ||
                run.steps.slice(patch, index).some(item => item.file === step.file) ||
                displayedPath(step.file, directory) !== hit.path) return null;
            // Rune combines repeated writes to one path into a single disclosure.
            return [...new Set(run.steps.slice(index).filter(item => item.file === step.file).map(item => item.source))];
          }
          // Rune folds identical raw paths into one item. The first item owned by each
          // call has a tool key; additional items use the run's first ID and item ordinal.
          const paths = new Map(), owners = new Set();
          let latest = '';
          for (const part of run.steps) {
            for (const file of part.paths) {
              const path = displayedPath(file, directory);
              if (!path) return null;
              if (!paths.has(file)) {
                const key = owners.has(part.id) ? 'file-' + hit.run + '-' + paths.size : 'tool-' + part.id;
                paths.set(file, { key, path });
                owners.add(part.id);
              }
              if (path === hit.path) {
                latest = !part.recorded || part.recorded.some(f => displayedPath(f, directory) === path)
                  ? part.source : null;
              }
            }
          }
          // A relative row and its absolute alias can name the same file. Choose the most
          // recent change only inside the validated run, never from another card or turn.
          return latest && [...paths.values()].some(row => row.key === hit.head && row.path === hit.path) ? [latest] : null;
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
          const messages = new Set();
          const settings = readRuneSettings();
          let directory, full;
          const sessionDirectory = async () => {
            if (directory) return directory;
            const { data } = await read(root);
            if (!current() || data?.id !== session || !data.location?.directory) return '';
            return directory = data.location.directory;
          };
          const params = new URLSearchParams({ limit: '${OpenCodeApiContract.MESSAGE_PAGE_LIMIT}' });
          for (let page = 0; page < ${OpenCodeApiContract.MESSAGE_PAGE_MAX}; page++) {
            const json = await read(root + '/message?' + params);
            // Rune gets a next cursor even on a short page. Only the empty terminal page
            // proves the start of history; a steering prompt can be on any earlier page.
            if (!current() || !Array.isArray(json.data) || !json.cursor ||
                typeof json.cursor !== 'object' || Array.isArray(json.cursor)) return null;
            const next = json.cursor.next;
            if (json.data.length ? typeof next !== 'string' || !next.trim() || cursors.has(next)
                : next != null) return null;
            for (const msg of json.data) {
              if (typeof msg?.id !== 'string' || !msg.id || messages.has(msg.id)) return null;
              messages.add(msg.id);
            }
            if (hit.kind !== 'turn' && full === undefined && json.data.some(msg => msg.type === 'assistant' &&
                msg.content?.some(part => part.type === 'tool' && part.name === 'execute'))) {
              const location = await sessionDirectory();
              if (!location) return null;
              const flags = await read('/api/experimental/flag?' + new URLSearchParams({ 'location[directory]': location }));
              if (!current() || flags.location?.directory !== location ||
                  typeof flags.data?.full_codemode !== 'boolean') return null;
              full = flags.data.full_codemode;
            }
            const batch = json.data.map(msg => ({ id: msg.id, type: msg.type, outcome: msg.outcome,
              notice: hit.kind !== 'turn' && timelineNotice(msg),
              content: hit.kind !== 'turn' && msg.type === 'assistant'
                ? timelineParts(msg, full, settings.newCodeModeTimeline !== false) : [] }));
            history.unshift(...batch.reverse());
            // Until the start of history or an earlier idle, the first visible user could
            // be a steering prompt. A page without either cannot establish a new owner.
            const owner = (!next || batch.some(msg => msg.type === 'idle')) &&
              timelineOwner(history, !next, hit, settings);
            if (owner) {
              const { messageID } = owner;
              if (hit.kind === 'turn') return { messageID, partID: '', frontend: 'rune-turn' };
              const summary = hit.kind === 'summary';
              const parts = summary ? [...owner.changes.keys()]
                : timelineFileParts(hit, owner.runs.get(hit.run), await sessionDirectory());
              if (!parts?.length) return summary ? { native: true } : null;
              if (!parts.every(id => owner.changes.has(id))) return null;
              // Recheck the ordered raw paths in the JVM. A running script may have
              // appended another change between this lookup and the assistant read.
              const scripts = parts.filter(id => owner.scripts.has(id));
              return { messageID, partID: parts.join(','), frontend: summary ? 'rune-summary' : 'rune',
                messageByPart: Object.fromEntries(parts.map(id => [id, owner.changes.get(id)])),
                scriptFiles: scripts.length ? Object.fromEntries(scripts.map(id => [id, owner.scripts.get(id)])) : undefined };
            }
            if (!next) break;
            cursors.add(next);
            params.set('cursor', next);
          }
          return null;
        };
        """
            .trimIndent()
}
