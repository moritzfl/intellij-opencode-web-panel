package de.moritzf.opencodewebpanel.toolWindow

import org.cef.callback.CefMenuModel
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeBrowserContextMenuHandlerTest {

    @Test
    fun clearsTheEntireChromiumMenu() {
        val calls = mutableListOf<String>()
        val model =
            java.lang.reflect.Proxy.newProxyInstance(
                CefMenuModel::class.java.classLoader,
                arrayOf(CefMenuModel::class.java),
            ) { _, method, _ ->
                calls.add(method.name)
                true
            } as CefMenuModel
        OpenCodeBrowserContextMenuHandler.onBeforeContextMenu(null, null, null, model)
        assertEquals(listOf("clear"), calls)
    }

    @Test
    fun toleratesMissingMenuModel() {
        // JBCef dispatches to all registered handlers; a null model must never throw.
        OpenCodeBrowserContextMenuHandler.onBeforeContextMenu(null, null, null, null)
    }
}
