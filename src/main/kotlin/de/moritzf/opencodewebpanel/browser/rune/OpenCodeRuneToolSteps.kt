package de.moritzf.opencodewebpanel.browser.rune

import org.intellij.lang.annotations.Language

/** Project actual calls onto Rune's direct, flattened and script-generated file rows. */
internal object OpenCodeRuneToolSteps {
    @Language("JavaScript")
    val script =
        """
        const fileTools = new Set(['edit', 'write', 'patch', 'apply_patch', 'multiedit']);
        const validChange = f => typeof f?.file === 'string' && f.file.length > 0 &&
          (f.status === undefined || ['added', 'modified', 'deleted'].includes(f.status)) &&
          (f.patch === undefined || typeof f.patch === 'string') &&
          [f.additions, f.deletions].every(n => n === undefined || Number.isSafeInteger(n) && n >= 0);
        const patchCard = f => typeof f.patch === 'string' && f.status &&
          f.additions !== undefined && f.deletions !== undefined && (f.additions || f.deletions);
        // A wait that merely reports job status never occupies a step. Only a claimed
        // result or failure splits the file stack. These are the wire tool's messages,
        // independent of the language in which Rune renders them.
        const waitHasResult = state => {
          if (state?.status !== 'completed') return false;
          const output = (state.content || []).filter(p => p.type === 'text').map(p => p.text).join('\n')
            .replace(/\x1b\[[\d;]*m/g, '').trim();
          const text = output.replace(/^Wait ended early because a user message arrived\.\s*/, '');
          if (!text || text === 'undefined' || text === 'No background jobs are currently running.') return false;
          const trailing = text.lastIndexOf('\n\nStill running:\n');
          const jobs = trailing < 0 ? text : text.slice(0, trailing);
          if (jobs.startsWith('Wait timed out after ') && jobs.endsWith(' with no jobs finished.')) return false;
          if (jobs.startsWith('Still running:\n') && jobs.split('\n').slice(1).every(s => s.startsWith('- '))) return false;
          return !jobs.startsWith('Job ') || jobs.split('\n\nJob ').some(s =>
            s.includes('\n') || !s.endsWith('): its result arrives as a <background-result> message.'));
        };
        const shellFailed = meta => meta?.timeout === true || Number.isInteger(meta?.exit) && meta.exit !== 0;
        const stoppedCall = state => state?.status === 'error' &&
          (state.error?.message === 'Command cancelled' || /abort|interrupt/i.test(state.error?.message || ''));
        const timelineNotice = msg => {
          if (msg.type === 'system') return { category: 'notices' };
          if (msg.type !== 'synthetic') return null;
          const meta = msg.metadata || {};
          const required = meta.state === 'error';
          const description = msg.description?.trim();
          if (meta.source === 'subagent') return { category: 'subagents', required };
          if (meta.source === 'shell') {
            const failed = required || meta.state === 'completed' && shellFailed(meta);
            return { category: 'shell', required: failed, shellID: !required && meta.shellID,
              skip: !failed && !description && !msg.text?.trimStart().startsWith('<') };
          }
          if (description || meta.jobID || meta.source === 'codemode' || meta.notice === 'restart') {
            return { category: 'notices', required };
          }
          // A synthetic prompt without a visible notice contributes no row. Legacy
          // background reports without metadata cannot prove a launch identity.
          return msg.text?.trimStart().startsWith('<') ? null : { skip: true };
        };
        const changedPaths = ({ metadata, input }) => {
          if (Array.isArray(metadata?.files) && metadata.files.length) {
            // Only changed patch cards get ordinals. Count-only and unchanged files must not
            // shift the index onto an adjacent patch.
            return metadata.files.filter(f => validChange(f) && patchCard(f)).map(f => f.file);
          }
          return [input?.filePath ?? input?.path ?? metadata?.filediff?.file ?? metadata?.filepath];
        };
        // The New timeline flattens at most ten distinct consecutive calls. A synthetic
        // ":call:n" is a display key; only its parent execute ID exists on the wire.
        const collapsedCalls = calls => {
          const result = [];
          for (const call of calls) {
            if (typeof call?.tool !== 'string' ||
                !['completed', 'error', 'running', 'interrupted'].includes(call.status)) continue;
            let name = call.tool, input = call.input ?? {};
            if (name === 'Bun' && ['file', 'write'].includes(input.method)) {
              name = input.method === 'file' ? 'read' : 'write';
              input = { path: input.path };
            } else if (name === 'Bun' && ['Glob', 'glob'].includes(input.method)) {
              name = 'glob';
              input = { pattern: input.pattern ?? input.path };
            } else if (name === 'Bun' && typeof input.method === 'string') name += '.' + input.method;
            else if (name === 'fetch') {
              name = 'webfetch';
              input = { url: input.url, method: input.method };
            } else if (name === 'agent') name = 'subagent';
            else if (name === 'search' || name === 'llm') name = 'codemode_' + name;
            else if (name === 'bash') name = 'shell';
            else if (name === 'task') name = 'subagent';
            else if (name === 'apply_patch' || name === 'multiedit') name = 'patch';
            const metadata = ['Bun', 'fetch', 'search', 'agent', 'llm'].includes(call.tool) ? null : call.metadata;
            const key = JSON.stringify([name, input]);
            const last = result.at(-1);
            if (last?.key === key) {
              if (last.status !== 'running' && call.status !== 'interrupted') last.status = call.status;
              if (metadata) last.metadata = metadata;
            } else {
              if (result.length === 10) return [];
              result.push({ key, name, input, status: call.status, metadata });
            }
          }
          return result;
        };
        const toolSteps = (msg, part, full, flatten) => {
          const { id, name, state } = part;
          if (name !== 'execute') return [{ id, name, state, source: id }];
          const meta = state?.metadata;
          const completed = state?.status === 'completed';
          const files = Array.isArray(meta?.files) ? meta.files : [];
          const foreground = ['completed', 'running', 'error'].includes(state?.status) &&
            meta?.jobID === undefined && !(completed && meta?.background === true);
          const script = full && foreground && files.some(validChange);
          // Keep the entire wire list even when the flag is off and the row belongs to an
          // inner edit. A background launch, partial record or malformed path cannot own it.
          const recorded = foreground && files.length && files.every(f =>
            validChange(f) && f.status && !f.file.includes('\0')) ? files.map(f => f.file) : null;
          const calls = (!full || flatten) && state?.status !== 'pending' && Array.isArray(meta?.toolCalls)
            ? collapsedCalls(meta.toolCalls) : [];
          const steps = [];
          if (!calls.length) steps.push({ id, name, state });
          for (const [index, call] of calls.entries()) {
            if (script && fileTools.has(call.name) && call.status !== 'error') continue;
            // When the flag is off, a flattened edit can still occupy a row. Its diff must
            // also exist in the enclosing call's metadata for the IDE to retrieve it.
            steps.push({ id: id + ':call:' + index, name: call.name, state: call,
              source: recorded ? id : null, recorded });
          }
          if (calls.length && !stoppedCall(state) && (state.status === 'error' || meta.error === true)) {
            // Rune inserts the error before the flattened calls. Its group retains the
            // first visible call's key, or uses the error itself if all calls folded away.
            steps.unshift({ id: id + ':error', groupID: steps[0]?.id, name, state: { status: 'error' } });
          }
          if (script) {
            for (const [index, file] of files.entries()) {
              if (!validChange(file)) continue;
              const stem = msg.id + '-' + id;
              steps.push({ id: stem + '-file-' + index, groupID: stem + '-f' + index,
                name: 'patch', state, file, source: recorded ? id : null, recorded });
            }
          }
          return steps;
        };
        // History pages may contain large tool outputs or attachments. Keep only the keys,
        // paths and placement facts needed after we find the preceding turn boundary.
        const timelineParts = (msg, full, flatten) => msg.content.map(part => {
          const { type, id } = part;
          if (type !== 'tool') return { type, visible: !!part.text?.trim(), phase: part.native?.phase };
          const steps = toolSteps(msg, part, full, flatten).map(step => {
            const { id, name, state, groupID, file } = step;
            const status = state?.status;
            // A foreground script reports changes as it makes them. Stopping or failing
            // the enclosing call does not roll back previously recorded files.
            const source = file || status === 'completed' ? step.source : null;
            const paths = !file && fileTools.has(name) && state ? changedPaths(state) : [];
            const stopped = stoppedCall(state);
            const background = (name === 'shell' || name === 'bash') && state?.input?.background === true;
            const meta = state?.metadata;
            return { id, name, status, source, paths, groupID, assistant: msg.id, file: file?.file,
              recorded: step.recorded, countOnly: file?.status === 'deleted' && !patchCard(file),
              skip: name === 'wait' && (stopped || status !== 'error' && !waitHasResult(state)),
              seedOnly: stopped && !file && !Object.keys(state.input || {}).length,
              shellID: background && meta?.shellID,
              failedBackground: background && !stopped &&
                (status === 'error' || status === 'completed' && shellFailed(meta)) };
          });
          return { type, id, steps };
        });
        """
            .trimIndent()
}
