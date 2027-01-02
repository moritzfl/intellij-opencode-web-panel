package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeClipboardScripts
import org.intellij.lang.annotations.Language

internal object OpenCodeRuneClipboard : OpenCodeClipboardScripts() {
    override val composerTarget = OpenCodeRuneMirror.composer

    // Rune's URL can retain the startup directory across project and draft switches. Only the
    // active browser window owns this tab. The mirror exposes the selected tab in wide layouts.
    @Language("JavaScript")
    override fun draftDirectoryGuard(
        directory: String,
        projectRoot: String?,
        projectID: String?,
    ): String =
        """
        ${OpenCodeRuneStorage.SAME_WORKTREE_JS}
        const draftOwner = () => {
          try {
            // Rune debounces tabs and tabs.recent by up to 2 s (5 s on busy frames). During
            // that window even both records together can identify the previous project.
            if (performance.now() - activity.changed < 5250) return '';
            const keys = Object.keys(sessionStorage).filter(k => /^opencode\.tab_window_id\.[0-9a-f]{16}$/.test(k));
            if (!keys.length) return '';
            if (keys.length !== 1) return null;
            const id = sessionStorage.getItem(keys[0]);
            if (!/^browser\.[0-9a-f]{16}(?:\.[\w-]+)?$/.test(id) || id.split('.')[1] !== keys[0].split('.')[2]) return null;
            const key = 'opencode.window.' + id + '.dat:tabs';
            const recent = JSON.parse(localStorage.getItem(key + '.recent'))?.key;
            if (!recent?.startsWith('draft:')) return '';
            const draft = recent.slice(6);
            if (!draft) return null;
            const selected = [...document.querySelectorAll('[data-rune-a11y] [aria-selected="true"]')]
              .filter(n => n._a11yPath?.includes('/tab-strip-list/t-'));
            if (selected.length > 1 || (selected.length && !selected[0]._a11yPath.endsWith('/t-' + draft) &&
                !selected[0]._a11yPath.endsWith('/t-' + draft + '/pill'))) return null;
            const tabs = JSON.parse(localStorage.getItem(key) || '[]')
              .filter(t => t?.type === 'draft' && t.draftID === draft);
            if (!tabs.length) return '';
            const expected = '${escapeJavaScript(directory)}';
            const tab = tabs[0];
            if (tabs.length !== 1 || tab.server !== 'sidecar' || !sameWorktree(tab.directory, expected) ||
                (tab.worktree != null && !sameWorktree(tab.worktree, expected))) return null;
            // New worktree is a branch picker, even when tabs still records the source checkout.
            if ([...document.querySelectorAll('[data-rune-a11y] button[aria-expanded]')].some(b =>
                b._a11yPath?.endsWith('/draft-location/location/location-pickers/location-branch'))) return null;
            return draft;
          } catch (_) { return null; }
        };
        """
            .trimIndent()

    @Language("JavaScript")
    override val draftBusy =
        """
        runeDialog() || document.querySelector('[data-rune-a11y] #mentions[role="listbox"]') ||
        document.activeElement?.matches('input, textarea:not([enterkeyhint="send"]), [contenteditable="true"]')
        """
            .trimIndent()

    @Language("JavaScript")
    override val appendDraft =
        """
        const session = new URLSearchParams(location.search).get('session');
        const ownsPrompt = () => {
          if (!current()) return false;
          const path = area._a11yPath;
          if (!session) return path?.endsWith('/draft-composer/composer');
          const transcripts = document.querySelectorAll('[data-rune-a11y] [id^="scroll-ses_"]');
          return transcripts.length === 1 && transcripts[0].id === 'scroll-' + session &&
            path?.endsWith('/composer-dock/composer-body/composer') &&
            (!path.includes('/composer-dock-ses_') || path.includes('/composer-dock-' + session + '/'));
        };
        const shell = () => [...area.querySelectorAll('button')].some(b => b._a11yPath?.endsWith('/exit-shell'));
        if (!ownsPrompt()) return finish('retry');
        if (shell()) return finish('shell');
        // Rune mirrors a window around the caret. Moving to its right edge can reveal another
        // window. Advance until Rune itself reports a collapsed caret at the end, yielding on
        // long drafts. Never paste into the middle or rewrite the proxy's value.
        const atEnd = () => target.selectionStart === target.value.length && target.selectionEnd === target.value.length;
        for (let step = 0; !atEnd(); step++) {
          if (step === 128) return finish('caret');
          if (step && step % 4 === 0) {
            record('interrupted');
            await new Promise(requestAnimationFrame);
            if (!ownsPrompt() || shell() || draftOwner() !== owner) return finish('interrupted');
          }
          const end = target.value.length;
          target.setSelectionRange(end, end);
          target.dispatchEvent(new Event('select', {bubbles:true}));
        }
        if (!ownsPrompt() || shell()) return finish('interrupted');
        const original = target.value;
        // At the end Rune exposes at least 512 UTF-16 units (511 at a surrogate boundary),
        // optionally extended to a line break. Compare the entire visible suffix.
        const appended = value => {
          const expected = original + value;
          const actual = target.value;
          return atEnd() && (actual === expected || (actual.length >= 511 && expected.endsWith(actual)));
        };
        if (!reference) {
          const prefix = original && !original.endsWith('\n') ? '\n' : '';
          const value = prefix + text + (multiline ? '\n' : '');
          // Rune 2.7 stages large pastes as uploaded files. Insert IDE snippets as one
          // text edit and verify the composer before acknowledging the action.
          const inserted = current() && draftOwner() === owner &&
            document.execCommand('insertText', false, value) && appended(value);
          return finish(inserted ? 'accepted' : 'interrupted');
        }
        // Canvas text drops land at the pointer and do not create file attachments. Invoke the
        // native mention picker and activate only the unique row for this literal relative path.
        const append = value => paste(value) && appended(value);
        const path = text.slice(5);
        const query = path.split(/\s/, 1)[0];
        const prefix = original && !/\s$/.test(original) ? ' ' : '';
        if (!query) return finish(append(prefix + text + ' ') ? 'path' : 'interrupted');
        const addition = prefix + '@' + query;
        record('interrupted');
        if (!append(addition)) return finish('interrupted');
        const pending = target.value;
        const key = path.includes('/') ? '#!mention-file:' + path.replace(/%/g, '%25').replace(/\//g, '%2F') :
          'mention-file:' + path;
        let done = false;
        const stop = result => {
          if (done) return;
          done = true;
          clearTimeout(timeout);
          for (const type of events) window.removeEventListener(type, abort, true);
          finish(result);
        };
        const abort = () => stop('interrupted');
        const events = ['keydown', 'pointerdown', 'beforeinput', 'paste', 'blur', 'pagehide', 'popstate', 'hashchange'];
        const unchanged = () => ownsPrompt() && !shell() && target.value === pending && atEnd();
        const timeout = setTimeout(() => {
          if (!unchanged()) return abort();
          // A filtered or unindexed file can be missing. Leave its complete path visible.
          window.removeEventListener('paste', abort, true);
          stop(paste(path.slice(query.length) + '  ') && appended(prefix + '@' + path + '  ') ?
            'path' : 'interrupted');
        }, 1500);
        for (const type of events) window.addEventListener(type, abort, true);
        const choose = () => {
          if (done) return;
          if (!unchanged()) return abort();
          const rows = [...document.querySelectorAll('[data-rune-a11y] #mentions[role="listbox"] button[role="option"]')]
            .filter(row => row._a11yPath?.endsWith('/mentions/mentions-scroll/mentions-list/' + key) &&
              row.textContent === path && !row.disabled && row.getAttribute('aria-disabled') !== 'true');
          if (rows.length === 0) return requestAnimationFrame(choose);
          if (rows.length !== 1 || draftOwner() !== owner) return abort();
          rows[0].click();
          stop(ownsPrompt() && appended(prefix + '@' + path + ' ') ? 'accepted' : 'interrupted');
        };
        requestAnimationFrame(choose);
        """
            .trimIndent()
}
