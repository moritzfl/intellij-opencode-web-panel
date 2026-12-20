package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.SESSION_DIRECTORY_JS
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidScriptSupport.SESSION_ROUTE_JS
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

/** Shared session and history reads for Review, timeline rows and source buttons. */
internal object OpenCodeSolidSession {
    @Language("JavaScript")
    private val classicReads =
        """
        const readSolidSession = async ({ sessionID }, signal) => {
          const data = await solidJson('/session/' + sessionID, signal);
          if (data?.id !== sessionID || !absoluteDirectory(data.directory) ||
              Object.hasOwn(data, 'location') || Object.hasOwn(data, 'data')) return null;
          if (!solidSession() && location.pathname.split('/')[1] !== encodeServerKey(data.directory)) return null;
          return data;
        };
        // 1.x returns each page oldest first, and pages backwards via X-Next-Cursor.
        // A staged revert hides its user and every message after that user.
        const classicHistory = async function* (session, signal, current) {
          let boundary = session.revert?.messageID;
          if (session.revert != null && !messageId(boundary)) return;
          const params = new URLSearchParams({ directory: session.directory, limit: '${OpenCodeApiContract.MESSAGE_PAGE_LIMIT}' });
          const seen = new Set(), cursors = new Set();
          for (let page = 0; page < ${OpenCodeApiContract.MESSAGE_PAGE_MAX}; page++) {
            const response = await solidRead('/session/' + session.id + '/message?' + params, signal);
            const batch = await response.json();
            if (!current() || !Array.isArray(batch) || !batch.length) return;
            const before = response.headers.get('X-Next-Cursor');
            if (before !== null && (!before.trim() || cursors.has(before))) return;
            for (const entry of batch) {
              const info = entry?.info;
              if (info?.sessionID !== session.id || !messageId(info.id) || seen.has(info.id) ||
                  (info.role !== 'assistant' && info.role !== 'user')) return;
              seen.add(info.id);
            }
            for (let i = batch.length - 1; i >= 0; i--) {
              const { info } = batch[i];
              if (boundary) {
                if (boundary === info.id) {
                  if (info.role !== 'user') return;
                  boundary = null;
                }
                continue;
              }
              yield batch[i];
            }
            if (!before || !current()) return;
            cursors.add(before);
            params.set('before', before);
          }
        };
        """

    @Language("JavaScript")
    private val cliReads =
        """
        $SESSION_DIRECTORY_JS
        const readSolidSession = async (scope, signal) => ({
          directory: scope.directory || await readSessionDirectory(scope.sessionID, signal),
        });
        """

    fun buildScript(version: String?): String {
        val cli =
            OpenCodeServerProtocol.parseOpenCodeVersion(version)
                ?: return "$SESSION_ROUTE_JS\nconst solidSessionID = () => '';"
        val classic = cli.major == 1
        return """
            $SESSION_ROUTE_JS
            const solidSessionID = () => solidSession() || ($classic && !location.search &&
              /^\/[\w-]+\/session\/(ses_[\w-]+)\/?$/.exec(location.pathname)?.[1]);
            const messageId = id => typeof id === 'string' && /^msg_[\w-]+$/.test(id);
            const solidRead = async (url, signal) => {
              const response = await fetch(url, {
                signal, redirect: 'error', headers: { accept: 'application/json' },
              });
              if (!response.ok) throw new Error('Session request failed');
              return response;
            };
            const solidJson = async (url, signal) => (await solidRead(url, signal)).json();
            ${if (classic) classicReads else cliReads}
        """
            .trimIndent()
    }
}
