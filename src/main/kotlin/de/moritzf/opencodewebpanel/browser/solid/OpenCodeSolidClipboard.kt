package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeClipboardScripts
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.intellij.lang.annotations.Language

internal object OpenCodeSolidClipboard : OpenCodeClipboardScripts() {
    @Language("JavaScript")
    override val composerTarget =
        """
        const resolveComposer = () => {
          const candidates = [...document.querySelectorAll(
            '[data-component="prompt-input"][contenteditable="true"], [data-component="composer-editor"][contenteditable="true"], [data-slot="composer-editor"][contenteditable="true"]'
          )].filter(element => element.isConnected && !element.closest('[inert], [aria-hidden="true"]') &&
            element.getClientRects().length && getComputedStyle(element).visibility === 'visible');
          const target = candidates.includes(document.activeElement) ? document.activeElement :
            candidates.length === 1 ? candidates[0] : null;
          return target && { target, dropTarget: target, area: target };
        };
        """
            .trimIndent()

    // Solid 2.x can save the old tab list if the lazy route takes longer than its 100 ms
    // persistence delay. Ask the router to preload it, without focusing or following a link.
    // A later IDE attempt rechecks Home, user activity and the empty tab list before clicking.
    @Language("JavaScript")
    private val preloadDraft =
        """
        if (!activity.draftAssets) {
          const selector = 'link[rel="modulepreload"], link[rel="stylesheet"]';
          const before = new Set(document.head.querySelectorAll(selector));
          const hint = document.createElement('a');
          hint.hidden = true;
          hint.href = location.origin + '/new-session';
          document.body.append(hint);
          try {
            // Solid Router also requires button === 0 on its focusin listener.
            hint.dispatchEvent(new MouseEvent('focusin', {bubbles:true}));
          } finally { hint.remove(); }
          const state = activity.draftAssets = {pending: 0};
          const settled = event => {
            event.target.removeEventListener('load', settled);
            event.target.removeEventListener('error', settled);
            if (event.type === 'error') state.failed = true;
            state.pending--;
          };
          for (const asset of document.head.querySelectorAll(selector)) {
            if (before.has(asset)) continue;
            state.pending++;
            asset.addEventListener('load', settled);
            asset.addEventListener('error', settled);
          }
        }
        if (activity.draftAssets.failed) return report('load-failed');
        if (activity.draftAssets.pending) return report('retry');
        """
            .trimIndent()

    @Language("JavaScript")
    override fun openDraftFromHome(protocol: OpenCodeWireProtocol): String =
        """
        if (location.pathname !== '/' || location.search || location.hash) return report('foreign');
        if (activity.opened === batchId || performance.now() - activity.changed < 350) return report('retry');
        const links = document.querySelectorAll('main [data-action="home-new-session"]');
        if (!links.length) return report('retry');
        const button = links[0];
        if (links.length !== 1 || resolveComposer() ||
            document.activeElement?.matches('input, textarea, select, [contenteditable="true"]'))
          return report('busy');
        if (!button.getClientRects().length || getComputedStyle(button).visibility !== 'visible' ||
            button.closest('[inert], [aria-hidden="true"], [aria-disabled="true"]') || button.disabled)
          return report('retry');
        try {
          const tabs = JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs') || '[]');
          if (!Array.isArray(tabs) || tabs.length || !window.navigation) return report('foreign');
        } catch (_) { return report('foreign'); }
        ${if (protocol == OpenCodeWireProtocol.V2_CLI) preloadDraft else ""}
        // The native action navigates asynchronously. Authorize only the first new tab, and
        // never click a second time if the route does not materialize.
        if (!fresh()) return report('retry');
        activity.opened = batchId;
        const opened = () => {
          if (location.href === route) return;
          const id = new URLSearchParams(location.search).get('draftId');
          // Solid can lazy-load the page after the click. Only waiting gets the longer deadline.
          finishOpen(Date.now() < deadline && location.pathname === '/new-session' && id && activity.last < startedAt ?
            'opened:' + id : 'foreign');
        };
        const finishOpen = result => {
          clearTimeout(timeout);
          window.navigation.removeEventListener('currententrychange', opened);
          report(result);
        };
        const timeout = setTimeout(() => finishOpen('interrupted'), deadline - Date.now());
        window.navigation.addEventListener('currententrychange', opened);
        button.click();
        """
            .trimIndent()

    // Solid can change projects without changing /new-session?draftId. The tab belongs to
    // this origin, and an explicit checkout choice takes precedence over the shared draft seed.
    @Language("JavaScript")
    override fun draftDirectoryGuard(
        directory: String,
        projectRoot: String?,
        projectID: String?,
    ): String =
        """
        ${OpenCodeSolidStorage.SAME_WORKTREE_JS}
        const draftOwner = () => {
          if (!/^\/new-session\/?$/.test(location.pathname)) return null;
          const ids = new URLSearchParams(location.search).getAll('draftId');
          if (ids.length !== 1 || !ids[0]) return null;
          const expected = '${escapeJavaScript(directory)}';
          const root = '${escapeJavaScript(projectRoot.orEmpty())}';
          const project = '${escapeJavaScript(projectID.orEmpty())}';
          try {
            // The project and checkout selectors can change without a route change. Solid
            // persists the tab about 100 ms later; the new-worktree default can also be implicit.
            if (performance.now() - activity.changed < 350) return '';
            if (document.querySelector('main button[aria-haspopup] use[href="#opencode-v2-icon-branch-out"],' +
                'main button[aria-haspopup="dialog"] use[href="#opencode-v2-icon-outline-worktree"],' +
                'main button[aria-haspopup="true"]:not([data-action]) use[href="#opencode-v2-icon-plus"]')) return null;
            const tabs = JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs') || '[]')
              .filter(t => t?.type === 'draft' && t.draftID === ids[0]);
            if (!tabs.length) return '';
            const tab = tabs[0];
            if (tabs.length !== 1 || tab.server !== location.origin ||
                !(sameWorktree(tab.directory, expected) || (root && sameWorktree(tab.directory, root))) ||
                (tab.worktree != null && !sameWorktree(tab.worktree, expected) &&
                  !(tab.worktree === 'main' && sameWorktree(expected, root)))) return null;
            if (tab.worktree == null && project && project !== 'global') {
              const saved = JSON.parse(localStorage.getItem('settings.v3'));
              const settings = (typeof saved === 'string' ? JSON.parse(saved) : saved)?.workspaces;
              if (settings?.defaultDestination === 'new' ||
                  (settings?.defaultDestination !== 'local' && settings?.lastUsed?.['local\u0000' + project] === 'workspace'))
                return null;
            }
            return tab.draftID;
          } catch (_) { return null; }
        };
        """
            .trimIndent()

    @Language("JavaScript")
    override val draftBusy =
        """
        [...document.querySelectorAll('[aria-modal="true"], [role="dialog"], [data-component="composer-suggestions"]')].some(dialog =>
          dialog.getClientRects().length && getComputedStyle(dialog).visibility === 'visible' &&
          !dialog.closest('[inert], [aria-hidden="true"]'))
        """
            .trimIndent()

    @Language("JavaScript")
    override val appendDraft =
        """
        const active = document.activeElement;
        if (active !== target && (active?.isContentEditable || active?.matches('input, textarea, select')))
          return finish('busy');
        const form = target.closest('form');
        // Legacy suggestion popovers have no role or slot. In 1.18 they precede the form's
        // wrapper; in 1.19 they sit between the hidden file input and the form itself.
        if (target.dataset.component === 'prompt-input') {
          const anchor = form?.matches('[data-component="prompt-input-v2"]') ? form : form?.parentElement;
          const popup = anchor?.previousElementSibling;
          if (popup?.matches('div') && popup.getClientRects().length) return finish('busy');
        }
        if (target.getAttribute('autocapitalize') === 'off' ||
            form?.querySelector('[data-action="composer-exit-shell"]')) return finish('shell');
        target.focus();
        if (!current() || draftOwner() !== owner) return finish('retry');
        const range = document.createRange();
        range.selectNodeContents(target);
        range.collapse(false);
        const selection = getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
        const existing = target.innerText.replace(/\u200b/g, '');
        if (!reference) {
          // Solid reserves the last trailing line break for the caret. A subsequent file mention
          // goes before it, so a fenced block needs a second break to close on its own line.
          const value = (existing && !existing.endsWith('\n') ? '\n' : '') + text + (multiline ? '\n\n' : '');
          if (target.dataset.component === 'prompt-input' && value.includes('\n')) {
            // 1.19's paste inserts a DIV per line, then miscounts their line breaks when adding
            // a mention. Use the same undoable, escaped text insertion as the 2.x composer.
            const literal = document.createElement('span');
            literal.textContent = value;
            return finish(document.execCommand('insertHTML', false, literal.innerHTML) ? 'accepted' : 'interrupted');
          }
          return finish(paste(value) ? 'accepted' : 'interrupted');
        }
        $dropEvent
        const space = existing && !/\s$/.test(existing) ? ' ' : '';
        // A pre-existing rich paste can make the client's text offset disagree with its DOM
        // range. Leave the literal path instead of risking replacement of unrelated draft text.
        if (target.querySelector('div, p') || (target.querySelector('br') && target.inputMode !== 'text'))
          return finish(paste(space + text + ' ') ? 'path' : 'interrupted');
        const mentions = () => target.querySelectorAll('[data-mention="file"], [data-type="file"]');
        const before = mentions().length;
        // Older Solid clients replace everything from the last '@' through the cursor on drop.
        // A trailing space keeps the marker from opening suggestions over the next file.
        // The 1.18 composer only replaces an active query, so it needs the bare marker.
        const marker = target.inputMode === 'text' ? '@' : '@ ';
        if (!paste(space + marker) || !current() || draftOwner() !== owner) return finish('interrupted');
        const transfer = new DataTransfer();
        transfer.setData('text/plain', text);
        if (!sendDrop(destination, transfer, current)) return finish('interrupted');
        const after = mentions();
        finish(after.length === before + 1 && after[before].dataset.path === text.slice(5) ? 'accepted' : 'interrupted');
        """
            .trimIndent()
}
