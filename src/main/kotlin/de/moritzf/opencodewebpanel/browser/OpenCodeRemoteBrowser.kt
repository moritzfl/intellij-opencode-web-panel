package de.moritzf.opencodewebpanel.browser

import org.cef.browser.CefBrowser

// Remote Development's split browser (253–263) implements a subset of JCEF. Scope workarounds
// to that implementation without linking the optional Remote Development plugin or changing
// local, out-of-process JCEF, which also calls itself "remote".
internal fun CefBrowser?.isSplitBrowser(): Boolean =
    this?.javaClass?.name == "com.jetbrains.rdserver.cef.BackendCefBrowser"

// Only ordinary reload sends a command to the Remote Development frontend.
internal fun CefBrowser.reloadForRecovery() {
    if (isSplitBrowser()) reload() else reloadIgnoreCache()
}
