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
          if (!match[1]) return runeRelativePath(match[3]);
          // Rune escapes just '%' and '/' when a path contains '/'. URI decoding any other
          // spelling would turn a malformed key into a different, apparently valid file.
          if (!match[3].includes('%2F') || /%(?!25|2F)/.test(match[3])) return '';
          return runeRelativePath(match[3].replace(/%(25|2F)/g, (_, code) => code === '25' ? '%' : '/'));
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
