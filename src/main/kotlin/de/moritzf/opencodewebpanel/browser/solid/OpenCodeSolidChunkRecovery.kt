package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.VISIT_MATCHING_ELEMENTS_JS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeChunkRecovery
import org.intellij.lang.annotations.Language

internal object OpenCodeSolidChunkRecovery : OpenCodeChunkRecovery() {
    @Language("JavaScript")
    override val assetMatcher =
        """
        const isAssetUrl = value => /\/_?assets\/[\w.-]+\.js(?:$|[?#]|:\d+)/i.test(value);
        """
            .trimIndent()

    // Solid catches rejected lazy imports and copies the engine text into a read-only field.
    // Editable inputs can contain the same text without indicating a failed page load.
    @Language("JavaScript")
    override val observeErrors =
        """
        $VISIT_MATCHING_ELEMENTS_JS
        const errorFieldSelector = 'textarea, input, [data-slot="input-input"]';
        const isReadOnlyField = el => el.readOnly === true || el.hasAttribute('readonly') || el.disabled === true;
        const scanErrorField = el => {
          if (notified || !el.isConnected || !isReadOnlyField(el)) return;
          const value = el.value || el.textContent || '';
          if (isChunkFailure(value)) notify(value);
        };
        const pendingFields = new WeakSet();
        const queueScan = el => {
          if (notified || !el.isConnected || !isReadOnlyField(el) || pendingFields.has(el)) return;
          pendingFields.add(el);
          // Kobalte can assign value later without emitting a mutation. Timers also run in
          // a hidden JCEF tool window. Retry only the newly rendered field.
          for (const delay of [0, 50, 250, 1000]) {
            setTimeout(() => {
              if (delay === 1000) pendingFields.delete(el);
              scanErrorField(el);
            }, delay);
          }
        };
        observer = new MutationObserver(mutations => {
          for (const mutation of mutations) {
            const target = mutation.target.nodeType === 1 ? mutation.target : mutation.target.parentElement;
            const field = target?.closest(errorFieldSelector);
            if (field) queueScan(field);
            mutation.addedNodes.forEach(node => visitMatchingElements(node, errorFieldSelector, queueScan));
          }
        });
        observer.observe(document, {
          childList: true, subtree: true, characterData: true,
          attributes: true, attributeFilter: ['readonly', 'disabled'],
        });
        document.addEventListener('visibilitychange', () => {
          if (!notified && !document.hidden) visitMatchingElements(document, errorFieldSelector, queueScan);
        });
        visitMatchingElements(document, errorFieldSelector, queueScan);
        """
            .trimIndent()
}
