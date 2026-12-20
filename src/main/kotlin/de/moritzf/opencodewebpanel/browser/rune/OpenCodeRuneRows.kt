package de.moritzf.opencodewebpanel.browser.rune

import org.intellij.lang.annotations.Language

/** Path keys shared by Rune's file, directory and diff handlers. */
internal object OpenCodeRuneRows {
    /** Rune keys are literal except for the escaped `#!` segment used for paths containing `/`. */
    @Language("JavaScript")
    val RUNE_ROW_PATH_JS =
        """
        const runeRelativePath = (path) =>
          path.includes('\0') || path.split('/').some(part => !part || part === '.' || part === '..') ? '' : path;
        const runeRowPath = (row, kind) => {
          const match = /(?:^|\/)(#!)?(ft|ff|sw-file|palette-row-file|rt|rf):([^/]+)$/.exec(row?._a11yPath || '');
          if (!match || (match[2] === 'palette-row-file' ? 'sw-file' : match[2]) !== kind) return '';
          try {
            const path = match[1] ? decodeURIComponent(match[3]) : match[3];
            return runeRelativePath(path);
          } catch (_) {
            return '';
          }
        };
        // The narrow Changes list uses its own reversible escaping. Decode in one pass so
        // a literal "~1", percent escape, or colon cannot turn into a different filename.
        const runeNarrowPath = (row, kind) => {
          const key = row?._a11yPath || '';
          const match = /\/narrow-review-scroll-(ses_[\w-]+)\/narrow-review-list\/nr:([hs]):([^/:]+):[mt](\/open-file)?$/.exec(key);
          if (!match || match[2] !== kind || !!match[4] !== (kind === 's') ||
              /~(?![012])/.test(match[3])) return '';
          const sessions = new URLSearchParams(location.search).getAll('session');
          if (sessions.length !== 1 || sessions[0] !== match[1]) return '';
          const path = runeRelativePath(match[3].replace(/~([012])/g, (_, i) => '~/:'.charAt(Number(i))));
          return kind === 'h' && row.textContent !== path ? '' : path;
        };
        """
            .trimIndent()
}
