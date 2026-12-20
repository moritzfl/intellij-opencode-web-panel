package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeChunkRecovery
import org.intellij.lang.annotations.Language

internal object OpenCodeRuneChunkRecovery : OpenCodeChunkRecovery() {
    @Language("JavaScript")
    override val assetMatcher =
        """
        const isAssetUrl = value => /\/snippets\/[\w./-]+\.js(?:$|[?#])/i.test(value) ||
          /\/[\w.-]+\.wasm(?:$|[?#])/i.test(value) ||
          /\/(?:app|boot|chunk-loader)\.js(?:$|[?#])/i.test(value);
        """
            .trimIndent()

    // boot.js catches module and Wasm failures, leaving only error.message in #status.
    // Stop observing before the accessibility mirror starts streaming application content.
    @Language("JavaScript")
    override val observeErrors =
        """
        const booted = () => window.__runeWasm || document.querySelector('canvas[data-rune-canvas]');
        if (booted()) return;
        const isRuneBootAssetUrl = value =>
          /(?:^|[^a-z0-9_.-])(?:app\.js|app_bg\.wasm|boot\.js|chunk-loader\.js)(?=$|[^a-z0-9_.\/-])/i.test(value);
        const isRuneBootFailure = text => isRuneBootAssetUrl(text) &&
          /failed to fetch|failed to load|instantiate|error loading|importing a module script failed|build version mismatch|webassembly\.compile/i.test(text);
        const scanRuneBootStatus = () => {
          if (booted()) { observer.disconnect(); return; }
          const status = document.querySelector('div#status[data-kind="error"]');
          if (!status || !document.querySelector('script#page[type="application/json"]')) return;
          const value = status.textContent.trim();
          // Chromium can reduce a failed fetch(app_bg.wasm) to just "Failed to fetch".
          const bareBootFailure = /^(?:typeerror:\s*)?failed to fetch$/i.test(value) ||
            /webassembly\.(?:compile|instantiate)(?:streaming)?\s*\(/i.test(value);
          if (isRuneBootFailure(value) || bareBootFailure) notify(value);
        };
        observer = new MutationObserver(scanRuneBootStatus);
        observer.observe(document, {
          childList: true, subtree: true, characterData: true,
          attributes: true, attributeFilter: ['data-kind', 'data-rune-canvas'],
        });
        scanRuneBootStatus();
        """
            .trimIndent()
}
