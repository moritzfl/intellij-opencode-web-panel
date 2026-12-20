package de.moritzf.opencodewebpanel.toolWindow

import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefContextMenuParams
import org.cef.callback.CefMenuModel
import org.cef.handler.CefContextMenuHandlerAdapter

/** Clear Chromium's menu at the browser boundary so OpenCode still receives right-clicks. */
internal object OpenCodeBrowserContextMenuHandler : CefContextMenuHandlerAdapter() {
    override fun onBeforeContextMenu(
        browser: CefBrowser?,
        frame: CefFrame?,
        params: CefContextMenuParams?,
        model: CefMenuModel?,
    ) {
        model?.clear()
    }
}
