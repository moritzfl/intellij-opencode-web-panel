package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeTimelineEvidence
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

/** Match only live timeline controls. A displayed path or a call ID alone is not an owner. */
internal object OpenCodeSolidTimeline {
    @Language("JavaScript")
    private const val rows =
        """
        const toolOpenIconSelector = '[data-slot="opencode-intellij-open-file"]';
        const toolOpenRootSelector = '[data-component="edit-trigger"], [data-component="write-trigger"], ' +
          '[data-slot="apply-patch-trigger-content"], [data-slot="session-turn-diff-trigger"]';
        const pathFromToolRoot = root => {
          if (!root) return '';
          const names = root.querySelectorAll('[data-slot="message-part-title-filename"], [data-slot="apply-patch-filename"], ' +
            '[data-slot="session-turn-diff-filename"], [data-slot="file-counts-filename"]');
          const dirs = root.querySelectorAll('[data-slot="message-part-directory"], [data-slot="apply-patch-directory"], ' +
            '[data-slot="session-turn-diff-directory"], [data-slot="file-counts-directory"]');
          if (names.length !== 1 || dirs.length > 1) return '';
          const name = names[0].textContent;
          let dir = dirs[0]?.textContent || '';
          // Solid wraps only these directory slots in LRE/PDF. Preserve all literal
          // characters in filenames and in the unwrapped edit/write directory.
          if (dir && !dirs[0].matches('[data-slot="message-part-directory"]') &&
              dir.startsWith('\u202a') && dir.endsWith('\u202c')) dir = dir.slice(1, -1);
          if (!name || name.includes('/') || dir && !/[\\/]$/.test(dir)) return '';
          const path = dir + name;
          return path.includes('\0') ? '' : path;
        };
        const timelineTarget = (start, icon = null) => {
          const row = start?.closest?.('[data-timeline-row][data-message-id]');
          if (!row || !solidSessionID() || row.closest('[aria-hidden="true"], [inert]')) return null;
          const messageID = row.getAttribute('data-message-id');
          if (!messageId(messageID) || messageIdOf(start) !== messageID) return null;
          const kind = row.getAttribute('data-timeline-row');
          const control = (icon?.parentElement || start).closest(
            'button, [role="button"], a, input, textarea, select, [contenteditable="true"]');
          const trigger = control?.matches('[data-slot="accordion-trigger"], [data-slot="collapsible-trigger"]')
            ? control : null;
          if (control && !trigger) return null;
          // Keyboard activation and clicks on the trigger padding target the button
          // itself. They must resolve the same file as a click on its title.
          const roots = trigger?.querySelectorAll(toolOpenRootSelector);
          if (roots?.length > 1) return null;
          const root = roots?.[0] ?? start.closest('[data-component="file-counts"]');
          const filePath = pathFromToolRoot(root);
          const element = trigger || root;
          const base = { row, messageID, filePath, root, element, expanded: element?.getAttribute('aria-expanded') };
          if (root && !filePath) return null;
          if (icon && (!filePath || !root.contains(icon))) return null;
          if (kind === 'DiffSummary' || kind === 'TurnDiff') {
            const panel = start.closest('[data-slot="session-turn-diffs"], [data-slot="session-turn-diffs-group"]');
            if (!panel) return null;
            if (root) {
              if (!trigger?.matches('[data-slot="accordion-trigger"]') ||
                  !root.matches('[data-slot="session-turn-diff-trigger"], [data-slot="apply-patch-trigger-content"]') ||
                  (trigger.hasAttribute('data-key') && trigger.getAttribute('data-key') !== filePath)) return null;
              return { ...base, turn: true };
            }
            const counts = start.closest('[data-component="diff-changes"]');
            if (!counts || trigger || counts.closest('[data-slot="accordion-item"], [data-component="apply-patch-tool"]')) return null;
            return { ...base, element: counts, turn: true };
          }
          if (kind !== 'AssistantPart') return null;
          const group = start.closest('[data-component="collapsed-tool-group"]');
          if (group && trigger && trigger === group.querySelector(
              ':scope > [data-component="collapsible"] > [data-slot="collapsible-trigger"]') &&
              trigger.querySelector('[data-component="context-tool-group-trigger"]')) {
            const ids = group.getAttribute('data-timeline-part-ids');
            return ids && !icon ? { ...base, ids, group, summary: true } : null;
          }
          const wrapper = start.closest('[data-component="tool-part-wrapper"], [data-script-change="patch"], [data-component="file-counts"]');
          if (!wrapper || !row.contains(wrapper)) return null;
          const first = wrapper.getAttribute('data-timeline-part-id');
          const ids = wrapper.getAttribute('data-timeline-part-ids') ?? first;
          if (!ids || (first !== null && first !== ids && !ids.startsWith(first + ','))) return null;
          const outer = group?.getAttribute('data-timeline-part-ids');
          if (group && !outer) return null;
          if (trigger?.matches('[data-slot="accordion-trigger"]')) {
            if (!root?.matches('[data-slot="apply-patch-trigger-content"]') ||
                !trigger.closest('[data-scope="apply-patch"]')) return null;
          } else if (trigger) {
            const tool = trigger.closest('[data-component="edit-tool"], [data-component="write-tool"], [data-component="apply-patch-tool"]');
            if (!tool || !wrapper.contains(tool) || trigger !== tool.querySelector(
                ':scope > [data-component="collapsible"] > [data-slot="collapsible-trigger"]')) return null;
          } else if (!root?.matches('[data-component="file-counts"]')) return null;
          return { ...base, ids, first, wrapper, group, outer, summary: !filePath };
        };
        const sameTimeline = (a, b) => !!b && a.element.isConnected && [
          'row', 'element', 'root', 'messageID', 'filePath', 'expanded', 'turn', 'ids', 'first', 'wrapper', 'group', 'outer', 'summary',
        ].every(key => a[key] === b[key]);
        """

    @Language("JavaScript")
    private const val selection =
        """
        const turnTarget = (hit, messageID) => ({
          frontend: 'solid-turn', messageID, filePath: hit.filePath, partID: '',
        });
        const toolTarget = (hit, messageID, steps, directory) => {
          // IDs are comma-joined by Solid. A script file ID contains a literal path
          // (including any commas). Match whole known IDs and reject ambiguous parses.
          const ordered = ids => {
            const found = [];
            let offset = 0, last = -1;
            while (offset < ids.length) {
              const matches = steps.filter(step => ids.startsWith(step.key, offset) &&
                (offset + step.key.length === ids.length || ids[offset + step.key.length] === ','));
              if (matches.length !== 1) return null;
              const step = matches[0], index = steps.indexOf(step);
              if (index <= last || !step.key) return null;
              last = index;
              found.push(step);
              offset += step.key.length + 1;
            }
            return offset === ids.length + 1 ? found : null;
          };
          const selected = ordered(hit.ids);
          if (!selected?.length || hit.first && selected[0].key !== hit.first) return null;
          if (hit.outer) {
            const outer = ordered(hit.outer);
            if (!outer || selected.some(step => !outer.includes(step))) return null;
          }
          const owners = new Map(), scripts = new Map(), paths = new Set();
          for (const step of selected) {
            if (!step.change) continue;
            if (!step.paths?.length || step.paths.some(path => !displayedPath(path, directory))) return null;
            const { id, assistant, recorded } = step;
            if (!/^[\w.:|+=-]+$/.test(id) || !messageId(assistant) ||
                (owners.has(id) && owners.get(id) !== assistant)) return null;
            owners.set(id, assistant);
            if (recorded) scripts.set(id, recorded);
            for (const raw of step.paths) {
              const path = displayedPath(raw, directory);
              if (hit.filePath === raw || hit.filePath === path ||
                  (step.classic && raw !== path && hit.filePath === '/' + path)) paths.add(path);
            }
          }
          if (!owners.size) return hit.summary ? { native: true } : null;
          if (hit.filePath && paths.size !== 1) return null;
          return { frontend: hit.summary ? 'solid-summary' : 'solid', messageID,
            filePath: hit.filePath ? [...paths][0] : '', partID: [...owners.keys()].join(','),
            messageByPart: Object.fromEntries(owners),
            scriptFiles: scripts.size ? Object.fromEntries(scripts) : undefined };
        };
        """

    @Language("JavaScript")
    private const val classic =
        """
        const resolveTimeline = async (hit, current) => {
          const signal = AbortSignal.timeout(5000);
          const session = await readSolidSession({ sessionID: solidSessionID() }, signal);
          if (!session || !current()) return null;
          const replies = [];
          for await (const { info, parts } of classicHistory(session, signal, current)) {
            if (info.role === 'user') {
              if (info.id !== hit.messageID) { replies.length = 0; continue; }
              if (hit.turn) {
                const diffs = info.summary?.diffs;
                if (!Array.isArray(diffs) || !diffs.length ||
                    hit.filePath && diffs.filter(diff => diff?.file === hit.filePath).length !== 1) return null;
                return turnTarget(hit, info.id);
              }
              return toolTarget(hit, info.id, replies.reverse().flat(), session.directory);
            }
            if (hit.turn || info.parentID !== hit.messageID) continue;
            if (!Array.isArray(parts)) return null;
            const steps = [];
            for (const part of parts) {
              if (part.type !== 'tool') continue;
              if (part.messageID !== info.id || part.sessionID !== session.id || !/^prt_[\w-]+$/.test(part.id)) return null;
              const { input, metadata, status } = part.state;
              const paths = metadata?.files?.length
                ? metadata.files.map(f => f.relativePath ?? f.file ?? f.filePath)
                : [metadata?.filediff?.file ?? input?.filePath ?? input?.path ?? metadata?.filepath];
              steps.push({ key: part.id, id: part.id, assistant: info.id, classic: true, paths,
                change: fileTools.has(part.tool) && status === 'completed' });
            }
            replies.push(steps);
          }
        };
        """

    @Language("JavaScript")
    private val cli =
        """
        ${OpenCodeTimelineEvidence.history}
        ${OpenCodeTimelineEvidence.calls}
        const callPaths = ({ input, metadata }) => metadata?.files?.length
          ? metadata.files.map(f => f.file) : [metadata?.filediff?.file ?? input?.path ?? input?.filePath ?? metadata?.filepath];
        const assistantSteps = msg => {
          const steps = [];
          let text = 0, reasoning = 0;
          for (const part of msg.content) {
            if (part.type === 'reasoning') steps.push({ key: msg.id + ':reasoning:' + reasoning++ });
            if (part.type === 'text') steps.push({ key: msg.id + ':text:' + text++ });
            if (part.type !== 'tool') continue;
            const { id, name, state } = part;
            if (typeof id !== 'string' || !id || typeof name !== 'string' || !state ||
                (Object.hasOwn(part, 'messageID') && part.messageID !== msg.id) ||
                (Object.hasOwn(part, 'sessionID') && part.sessionID !== solidSessionID())) return null;
            const base = { id, assistant: msg.id };
            if (name !== 'execute') {
              const change = fileTools.has(name) && state.status === 'completed';
              steps.push({ ...base, key: id, change, paths: change ? callPaths(state) : [] });
              continue;
            }
            // Both renderers expose the exact file index and path. The newer renderer
            // can also flatten calls and append a separate error step to the group.
            const files = scriptChanges(state), recorded = recordedPaths(files);
            steps.push({ key: id });
            const calls = state.status !== 'pending' && Array.isArray(state.metadata?.toolCalls)
              ? collapsedCalls(state.metadata.toolCalls) : [];
            for (const [index, call] of calls.entries()) {
              const paths = fileTools.has(call.name) && call.status === 'completed' ? callPaths(call) : [];
              const change = recorded && paths.length && paths.every(path => recorded.includes(path));
              steps.push({ ...base, key: id + ':call:' + index, recorded, change, paths });
            }
            for (const [index, file] of files.entries()) {
              if (!validChange(file)) continue;
              steps.push({ ...base, key: id + ':file:' + index + ':' + file.file,
                recorded, change: !!recorded, paths: [file.file] });
            }
            if (state.status === 'error' || state.metadata?.error === true) steps.push({ key: id + ':error' });
          }
          return steps;
        };
        const resolveTimeline = async (hit, current) => {
          const signal = AbortSignal.timeout(5000), session = solidSessionID();
          const replies = [], files = new Set();
          let found = false, opener = '', idle = false, lastUser = true;
          const finish = async () => {
            if (!found || !messageId(opener) || !current()) return null;
            if (hit.turn) {
              if (!files.size || hit.filePath && !files.has(hit.filePath)) return null;
              return turnTarget(hit, opener);
            }
            const directory = await readSessionDirectory(session, signal);
            return directory && current() ? toolTarget(hit, opener, replies.reverse().flat(), directory) : null;
          };
          for await (const { data, complete } of messagePages(session, url => solidJson(url, signal), current)) {
            for (const msg of data) {
              if (msg.type === 'idle') {
                if (found) return finish();
                replies.length = 0;
                files.clear();
                idle = lastUser = true;
              } else if (msg.type === 'user') {
                if (!messageId(msg.id)) return null;
                if (found) {
                  opener = msg.id;
                  continue;
                }
                if (msg.id === hit.messageID) {
                  // TurnDiff follows the last delivered prompt, but its snapshot starts
                  // at the first user after idle. Each prompt owns only its own tool rows.
                  if (hit.turn && (!lastUser || !idle)) return null;
                  found = true;
                  opener = msg.id;
                } else {
                  lastUser = false;
                  replies.length = 0;
                }
              } else if (msg.type === 'assistant') {
                if (hit.turn) {
                  if (msg.snapshot?.files != null) {
                    if (!Array.isArray(msg.snapshot.files)) return null;
                    for (const path of msg.snapshot.files) {
                      if (typeof path !== 'string' || !path || path.includes('\0')) return null;
                      files.add(path);
                    }
                  }
                } else if (!found) {
                  if (!messageId(msg.id) || !Array.isArray(msg.content)) return null;
                  const steps = assistantSteps(msg);
                  if (!steps) return null;
                  replies.push(steps);
                }
              }
            }
            if (complete) {
              // Only histories with no idle markers at all treat every user as a new
              // turn. A running turn can already have received a steering prompt.
              if (!idle && found) opener = hit.messageID;
              return finish();
            }
          }
        };
        """

    fun buildScript(version: String?): String {
        val parsed = OpenCodeServerProtocol.parseOpenCodeVersion(version) ?: return rows
        return """
            $rows
            ${OpenCodeTimelineEvidence.files}
            $selection
            ${if (parsed.major == 1) classic else cli}
        """
            .trimIndent()
    }
}
