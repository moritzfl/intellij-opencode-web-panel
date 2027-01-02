package de.moritzf.opencodewebpanel.browser

import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefMessageRouter
import org.cef.callback.CefQueryCallback
import org.cef.handler.CefMessageRouterHandlerAdapter

/**
 * Split JCEF omits display callbacks and getURL returns the last backend navigation. A query
 * carries the current frontend frame. Use its URL; the page supplies only ordering information.
 * JBCefJSQuery discards the frame, so register this router directly before browser creation.
 */
internal class OpenCodeSplitAddress(
    private val browser: JBCefBrowser,
    private val changed: (document: Long, sequence: Long, url: String) -> Unit,
) : CefMessageRouterHandlerAdapter() {
    private val name = "ocwpAddress${System.identityHashCode(this)}"

    fun register() {
        try {
            val router =
                JBCefApp.getInstance()
                    .createMessageRouter(
                        CefMessageRouter.CefMessageRouterConfig(name, "${name}Cancel"),
                    )
            val client = browser.jbCefClient.cefClient
            Disposer.register(browser) {
                client.removeMessageRouter(router)
                router.dispose()
            }
            router.addHandler(this, true)
            client.addMessageRouter(router)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("Could not track the Remote Development conversation", e)
        }
    }

    override fun onQuery(
        browser: CefBrowser?,
        frame: CefFrame?,
        queryId: Long,
        request: String?,
        persistent: Boolean,
        callback: CefQueryCallback,
    ): Boolean {
        if (browser !== this.browser.cefBrowser || frame?.isMain != true || persistent) return false
        val url = frame.url ?: return false
        val document = request?.substringBefore(':')?.toLongOrNull() ?: return false
        val sequence = request.substringAfter(':', "").toLongOrNull() ?: return false
        changed(document, sequence, url)
        callback.success("")
        return true
    }

    fun observe(origin: String, document: Long) {
        val script =
            """
            (() => {
              const query = window.$name;
              if (window !== window.top || !window.navigation || typeof query !== 'function' ||
                  window.__ocwpAddressDocument === $document) return;
              window.__ocwpAddressDocument = $document;
              let sequence = 0;
              const report = () => query({request: '$document:' + ++sequence});
              window.navigation.addEventListener('currententrychange', event => {
                if (event.from.url !== location.href) report();
              });
              report();
            })();
            """
        browser.cefBrowser.executeJavaScript(
            OpenCodeDocumentStartInjector.guardForOrigin(script, origin),
            origin,
            0,
        )
    }
}
