package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeClipboardScripts
import org.intellij.lang.annotations.Language

internal object OpenCodeRuneClipboard : OpenCodeClipboardScripts() {
    @Language("JavaScript")
    override val composerTarget =
        """
        const resolveComposer = (activate = false) => {
          const dropTarget = document.querySelector('canvas[data-rune-canvas]');
          const forms = document.querySelectorAll('[data-rune-a11y] #composer[role="form"]');
          if (!dropTarget || forms.length !== 1 ||
              document.querySelector('[data-rune-a11y] [role="dialog"], [aria-modal="true"]')) return null;
          const area = forms[0];
          const rect = area.getBoundingClientRect();
          if (!rect.width || !rect.height || area.closest('[inert], [aria-hidden="true"]')) return null;
          // The same DOM textarea can serve the composer, a palette and unrelated dialogs.
          // Rune assigns the send hint only while the prompt owns this proxy.
          const prompt = () => document.querySelector('textarea[enterkeyhint="send"]:not([inert])');
          let target = prompt();
          if (!target) {
            if (![dropTarget, document.body, document.documentElement].includes(document.activeElement)) return null;
            if (activate) {
              // An IDE selection needs a paste destination even after a click in the transcript.
              // Native mirror activation installs the real prompt proxy synchronously on 2.6.
              const editors = [...area.querySelectorAll('#editor-scroll [role]')]
                .filter(el => el._a11yPath?.endsWith('/prompt-clip/prompt'));
              if (editors.length !== 1) return null;
              editors[0].click();
              target = prompt();
              if (!target || !area.isConnected) return null;
            }
          }
          if (target && document.activeElement !== target) return null;
          return { target, dropTarget, area };
        };
        """
            .trimIndent()
}
