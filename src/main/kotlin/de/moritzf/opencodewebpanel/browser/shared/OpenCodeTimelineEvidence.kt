package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import org.intellij.lang.annotations.Language

/** Wire facts shared by the two CLI 2.x renderers. Each frontend owns its row projection. */
internal object OpenCodeTimelineEvidence {
    @Language("JavaScript")
    val history =
        """
        // Even a short page can have a next cursor. Only the empty terminal page proves
        // the start of history; a steering prompt can be on any earlier page.
        const messagePages = async function* (session, read, current) {
          const root = '/api/session/' + encodeURIComponent(session) + '/message?';
          const params = new URLSearchParams({ limit: '${OpenCodeApiContract.MESSAGE_PAGE_LIMIT}' });
          const cursors = new Set(), messages = new Set();
          for (let page = 0; page < ${OpenCodeApiContract.MESSAGE_PAGE_MAX}; page++) {
            const json = await read(root + params);
            if (!current() || !Array.isArray(json?.data) || !json.cursor ||
                typeof json.cursor !== 'object' || Array.isArray(json.cursor)) return;
            const next = json.cursor.next;
            if (json.data.length ? typeof next !== 'string' || !next.trim() || cursors.has(next)
                : next != null) return;
            for (const msg of json.data) {
              if (typeof msg?.id !== 'string' || !msg.id || messages.has(msg.id) ||
                  (Object.hasOwn(msg, 'sessionID') && msg.sessionID !== session)) return;
              messages.add(msg.id);
            }
            yield { data: json.data, complete: !next };
            if (!next || !current()) return;
            cursors.add(next);
            params.set('cursor', next);
          }
        };
        """
            .trimIndent()

    @Language("JavaScript")
    val files =
        """
        const fileTools = new Set(['edit', 'write', 'patch', 'apply_patch', 'multiedit']);
        const validChange = f => typeof f?.file === 'string' && f.file.length > 0 &&
          (f.status === undefined || ['added', 'modified', 'deleted'].includes(f.status)) &&
          (f.patch === undefined || typeof f.patch === 'string') &&
          [f.additions, f.deletions].every(n => n === undefined || Number.isSafeInteger(n) && n >= 0);
        const patchCard = f => typeof f.patch === 'string' && f.status &&
          f.additions !== undefined && f.deletions !== undefined && (f.additions || f.deletions);
        const displayedPath = (file, directory) => {
          if (typeof file !== 'string' || !file || file.includes('\0')) return '';
          const windows = /^[A-Za-z]:/.test(directory) || directory.includes('\\');
          const normalize = value => windows
            ? value.replace(/\\/g, '/').replace(/^[A-Z]:/, drive => drive.toLowerCase()) : value;
          const prefix = normalize(directory).replace(/\/+$/, '') + '/';
          return normalize(file).startsWith(prefix) ? file.slice(prefix.length) : file;
        };
        // A foreground script reports changes as it makes them. Stopping or failing
        // the enclosing call does not roll back previously recorded files.
        const scriptChanges = state => {
          const meta = state?.metadata;
          if (!['completed', 'running', 'error'].includes(state?.status) ||
              meta?.jobID !== undefined || (state.status === 'completed' && meta?.background === true) ||
              !Array.isArray(meta?.files)) return [];
          return meta.files;
        };
        const recordedPaths = files => files.length && files.every(f =>
          validChange(f) && f.status && !f.file.includes('\0')) ? files.map(f => f.file) : null;
        """
            .trimIndent()

    @Language("JavaScript")
    val calls =
        """
        // A synthetic ":call:n" is a display key; only its parent execute ID exists on
        // the wire. The new timeline flattens at most ten distinct consecutive calls.
        const collapsedCalls = calls => {
          const result = [];
          for (const call of calls) {
            if (typeof call?.tool !== 'string' ||
                !['completed', 'error', 'running', 'interrupted'].includes(call.status)) continue;
            let name = call.tool, input = call.input && typeof call.input === 'object' &&
              !Array.isArray(call.input) ? call.input : {};
            if (name === 'Bun' && ['file', 'write'].includes(input.method)) {
              name = input.method === 'file' ? 'read' : 'write';
              input = { path: input.path };
            } else if (name === 'Bun' && ['Glob', 'glob'].includes(input.method)) {
              name = 'glob';
              input = { pattern: input.pattern ?? input.path };
            } else if (name === 'Bun' && typeof input.method === 'string' && input.method) name += '.' + input.method;
            else if (name === 'fetch') {
              name = 'webfetch';
              input = { url: input.url, method: input.method };
            } else if (name === 'agent') {
              name = 'subagent';
              const label = typeof input.label === 'string' && input.label.trim();
              const line = typeof input.prompt === 'string' && input.prompt.trim().split('\n')[0].trim();
              const description = label || (line && (line.length > 120 ? line.slice(0, 119) + '…' : line));
              if (description) input = { ...input, description };
            } else if (name === 'search' || name === 'llm') name = 'codemode_' + name;
            else if (name === 'bash') name = 'shell';
            else if (name === 'task') name = 'subagent';
            else if (name === 'apply_patch' || name === 'multiedit') name = 'patch';
            const metadata = ['Bun', 'fetch', 'search', 'agent', 'llm'].includes(call.tool) ? null : call.metadata;
            const key = JSON.stringify([name, input], (_, value) =>
              value && typeof value === 'object' && !Array.isArray(value)
                ? Object.fromEntries(Object.keys(value).sort().map(key => [key, value[key]])) : value);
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
        """
            .trimIndent()
}
