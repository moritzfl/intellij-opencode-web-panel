package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeLayoutScripts
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.intellij.lang.annotations.Language

internal object OpenCodeRuneFrontend : OpenCodeFrontend {
    override val storage = OpenCodeRuneStorage
    override val shortcuts = OpenCodeRuneShortcutScripts
    override val clipboard = OpenCodeRuneClipboard
    override val chunkRecovery = OpenCodeRuneChunkRecovery

    // Rune owns its canvas layout and session hover preview.
    override val layout: OpenCodeLayoutScripts? = null

    override fun buildBootScript(
        serverUrl: String,
        isLinux: Boolean,
        sharedService: Boolean,
    ): String? {
        if (!isLinux && !sharedService) return null
        val origin = escapeJavaScript(OpenCodeServerProtocol.buildOrigin(serverUrl))
        return buildString {
            if (isLinux) appendLine(skipWarmUp(origin))
            if (sharedService) append(resumeLocalEvents(origin))
        }
    }

    /**
     * Rune's optional Wasm warm-up can crash Linux JCEF before first paint (opencode#72150).
     * boot.js handles failed worker construction. The service worker can serve warm.js without a
     * JCEF request, and early Rune versions have no warm=0 option. Keep the route untouched.
     */
    private fun skipWarmUp(origin: String): String {
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window !== window.top || location.origin !== '$origin' || location.pathname !== '/' ||
                  document.readyState === 'complete' || typeof window.Worker !== 'function' ||
                  window.__ocwpRuneWarmGuard) return;
              const worker = window.Worker;
              const guarded = new Proxy(worker, {
                construct(target, args, newTarget) {
                  const [url, options] = args;
                  if (window.__ocwpRuneWarmGuard === guarded && url instanceof URL &&
                      url.origin === location.origin && url.pathname === '/warm.js' && options?.name === 'warm') {
                    throw new DOMException('Rune warm-up unavailable', 'NotSupportedError');
                  }
                  return Reflect.construct(target, args, newTarget);
                }
              });
              window.Worker = guarded;
              window.__ocwpRuneWarmGuard = guarded;
              window.addEventListener('load', () => {
                if (window.Worker === guarded) window.Worker = worker;
                delete window.__ocwpRuneWarmGuard;
              }, { once: true });
            })();
            """
        return script.trimIndent()
    }

    /**
     * Rune recognizes literal loopback but parks its event stream on a project's .localhost
     * subdomain when Chromium reports no network. Wake Rune after it parks. Leave navigator, fetch
     * and the JCEF subscription check intact.
     */
    private fun resumeLocalEvents(origin: String): String {
        @Language("JavaScript")
        val script =
            """
            (() => {
              const local = () => location.origin === '$origin' && location.pathname === '/' &&
                !new URLSearchParams(location.search).has('server');
              if (window !== window.top || !local() || window.__ocwpRuneLoopback) return;
              const loopback = window.__ocwpRuneLoopback = {};
              const start = () => {
                let pending;
                const resume = () => {
                  if (pending || navigator.onLine !== false || !local()) return;
                  pending = window.setTimeout(() => {
                    pending = undefined;
                    if (navigator.onLine === false && local()) window.dispatchEvent(new Event('online'));
                  }, 0);
                };
                window.addEventListener('offline', resume);
                window.addEventListener('pageshow', resume);
                document.addEventListener('resume', resume);
                document.addEventListener('visibilitychange', () => { if (!document.hidden) resume(); });
                // Match Rune's network changes. RTT/downlink updates alone leave a live stream open.
                const network = navigator.connection;
                if (network?.addEventListener) {
                  const snapshot = () => [navigator.onLine, network.type, network.effectiveType].join();
                  let previous = snapshot();
                  network.addEventListener('change', () => {
                    const next = snapshot();
                    if (next === previous) return;
                    previous = next;
                    resume();
                  });
                }
                loopback.resume = resume;
                resume();
              };
              if (document.querySelector('[data-rune-a11y]')) start();
              else document.addEventListener('runepresent', start, { once: true });
            })();
            """
        return script.trimIndent()
    }

    // Rune can paint before its project list arrives and attach its stream listeners later.
    // A retry only wakes this document's offline client, after the boot guard has run.
    override val resumeSharedEventsScript = "window.__ocwpRuneLoopback?.resume?.();"

    // Rune omits the model in narrow panels and offers no web entry point to add it natively.
    override fun buildResponseModelLabelScript(enabled: Boolean): String? = null

    override fun buildFileLinkHandlerScript(
        projectBasePath: String?,
        enabled: Boolean,
        openFileCallback: String?,
        version: String?,
    ): String? {
        if (!enabled || projectBasePath.isNullOrBlank() || openFileCallback == null) return null
        return OpenCodeRuneLinkScripts.buildFileLinkHandlerScript(openFileCallback)
    }

    override fun buildExternalLinkHandlerScript(
        enabled: Boolean,
        openExternalCallback: String?,
    ): String? {
        if (!enabled || openExternalCallback == null) return null
        return OpenCodeRuneLinkScripts.buildExternalLinkHandlerScript(openExternalCallback)
    }

    override fun buildCodeNavigationScript(enabled: Boolean, openCodeCallback: String?): String? {
        if (!enabled || openCodeCallback == null) return null
        return OpenCodeRuneCodeReferences.buildScript(openCodeCallback)
    }

    override fun buildDiffNavigationScript(
        enabled: Boolean,
        openDiffCallback: String?,
        version: String?,
    ): String? {
        if (!enabled || openDiffCallback == null) return null
        return OpenCodeRuneNavigationScripts.buildDiffNavigationScript(
            openDiffCallback,
            groupsWaitCalls = OpenCodeServerProtocol.runeGroupsWaitCalls(version),
        )
    }
}
