package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeClipboardScripts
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
}
