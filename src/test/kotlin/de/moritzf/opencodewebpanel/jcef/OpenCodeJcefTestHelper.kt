package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePageLifecycle
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import java.awt.BorderLayout
import java.awt.GraphicsEnvironment
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefContextMenuParams
import org.cef.callback.CefMenuModel
import org.cef.handler.CefContextMenuHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.junit.Assert
import org.junit.Assume

/**
 * Headful JCEF helpers, aligned with JetBrains' `JBCefTestHelper`
 * (`platform/platform-tests/.../JBCefTestHelper.java`).
 *
 * Official tests wait up to 60s for first CEF init (TeamCity overlap with downloads). Opt in with
 * `./gradlew test -Pjcef` so `check` stays headless.
 */
internal object OpenCodeJcefTestHelper {
    const val WAIT_BROWSER_SECONDS = 60L

    /** One real assistant-owned edit for the Solid and Rune navigation tests. */
    fun editedSession(session: JsonObject, sessionID: String): String {
        val now = System.currentTimeMillis()
        val messages =
            JsonParser.parseString(
                """
            [
              {"id":"msg_live_user","type":"user","text":"Edit Main.kt","time":{"created":$now}},
              {"id":"msg_live_assistant","type":"assistant","agent":"build","finish":"stop",
               "model":{"providerID":"test","id":"test"},"snapshot":{"files":["src/Main.kt"]},
               "time":{"created":${now + 1},"completed":${now + 2}},
               "content":[
                 {"type":"tool","id":"call_live_edit","name":"edit",
                  "time":{"created":${now + 1},"completed":${now + 2}},
                  "state":{"status":"completed","input":{"path":"src/Main.kt"},
                   "content":[{"type":"text","text":"Updated."}],
                   "metadata":{"files":[
                     {"file":"src/Main.kt","relativePath":"src/Main.kt","additions":1,"deletions":1,
                      "status":"modified","patch":"--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1 +1 @@\n-old\n+new\n"}
                   ]}}},
                 {"type":"text","text":"Live diff response. [Main.kt](src/Main.kt)\n\nRead `CHANGELOG.md` before continuing.\n\nSee [Makefile](Makefile).\n\nBrowse `toolkit/` here."}
               ]},
              {"id":"msg_live_idle","type":"idle","outcome":"succeeded","time":{"created":${now + 3}}}
            ]
            """
                    .trimIndent(),
            )
        return JsonObject()
            .apply {
                // Without an explicit Location the service imports into its own working directory.
                add("location", session.getAsJsonObject("location"))
                add("info", session.deepCopy().apply { addProperty("id", sessionID) })
                add("messages", messages)
            }
            .toString()
    }

    fun assumeHarnessEnabled() {
        val enabled = System.getProperty("openCode.jcefTests") == "true"
        Assume.assumeTrue("JCEF harness is opt-in: rtk ./gradlew test -Pjcef", enabled)
        Assert.assertFalse("JCEF needs a display", GraphicsEnvironment.isHeadless())
        Assert.assertTrue("JCEF is not supported in this runtime", JBCefApp.isSupported())
    }

    fun showAndWaitForBrowser(browser: JBCefBrowserBase, frameTitle: String, parent: Disposable) {
        val latch = CountDownLatch(1)
        val handler =
            object : CefLifeSpanHandlerAdapter() {
                override fun onAfterCreated(cefBrowser: CefBrowser?) {
                    latch.countDown()
                }
            }
        browser.jbCefClient.addLifeSpanHandler(handler, browser.cefBrowser)
        try {
            invokeAndWaitForLatch(latch, "waiting for native browser creation") {
                show(browser, frameTitle, parent)
                browser.cefBrowser.createImmediately()
            }
        } finally {
            browser.jbCefClient.removeLifeSpanHandler(handler, browser.cefBrowser)
        }
    }

    /** A connection can be published before Chromium has even created the bootstrap document. */
    fun awaitPanelBrowser(panel: OpenCodeWebToolWindowContent, origin: String): JBCefBrowser {
        fun field(name: String) =
            panel.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(panel)
        val browser = field("browser") as JBCefBrowser
        val lifecycle = field("pageLifecycle") as OpenCodePageLifecycle
        awaitCondition("the panel's initial OpenCode document") {
            check(!browser.isDisposed) { "Panel browser was replaced or disposed during startup" }
            lifecycle.loadSucceeded && browser.cefBrowser.url.orEmpty().startsWith("$origin/")
        }
        return browser
    }

    /** Wait for the new main frame before evaluating anything in the session. */
    fun loadSession(browser: JBCefBrowserBase, origin: String, url: String) {
        val loaded = CountDownLatch(1)
        val handler =
            object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(cef: CefBrowser?, frame: CefFrame?, status: Int) {
                    if (frame?.isMain != true || status != 200) return
                    if (OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, frame.url, url)) {
                        loaded.countDown()
                    }
                }
            }
        browser.jbCefClient.addLoadHandler(handler, browser.cefBrowser)
        try {
            invokeAndWaitForLatch(loaded, "session main-frame load") {
                browser.cefBrowser.loadURL(url)
            }
        } finally {
            browser.jbCefClient.removeLoadHandler(handler, browser.cefBrowser)
        }
    }

    fun invokeAndWaitForLoad(browser: JBCefBrowserBase, expectedUrl: String, runnable: Runnable) {
        val latch = CountDownLatch(1)
        browser.jbCefClient.addLoadHandler(
            object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    httpStatusCode: Int,
                ) {
                    if (frame?.isMain != true || cefBrowser == null) return
                    if (frame.url != expectedUrl) return
                    browser.jbCefClient.removeLoadHandler(this, cefBrowser)
                    latch.countDown()
                }
            },
            browser.cefBrowser,
        )
        invokeAndWaitForLatch(latch, "waiting onLoadEnd", runnable)
    }

    fun invokeAndWaitForLatch(latch: CountDownLatch, description: String, runnable: Runnable) {
        UIUtil.invokeLaterIfNeeded(runnable)
        await(latch, description)
    }

    fun await(latch: CountDownLatch, description: String) {
        if (!latch.await(WAIT_BROWSER_SECONDS, TimeUnit.SECONDS)) {
            Assert.fail("$description timed out after ${WAIT_BROWSER_SECONDS}s")
        }
    }

    fun awaitCondition(
        description: String,
        timeoutSeconds: Long = WAIT_BROWSER_SECONDS,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!condition()) {
            if (System.nanoTime() >= deadline)
                Assert.fail("$description timed out after ${timeoutSeconds}s")
            Thread.sleep(100)
        }
    }

    fun show(browser: JBCefBrowserBase, frameTitle: String, parent: Disposable) {
        val frame = JFrame(frameTitle)
        frame.setSize(640, 480)
        frame.setLocationRelativeTo(null)
        frame.add(browser.component, BorderLayout.CENTER)
        frame.isVisible = true
        Disposer.register(parent) { UIUtil.invokeLaterIfNeeded { frame.dispose() } }
    }

    fun createBrowser(parent: Disposable): JBCefBrowser {
        val browser = JBCefBrowser()
        Disposer.register(parent, browser)
        return browser
    }

    /** Locate inline text in an assistant Markdown paragraph on Rune's accessibility mirror. */
    fun runeMarkdownRange(text: String, message: String = "") =
        """(() => {
            const needle = ${JsonPrimitive(text)};
            for (const p of document.querySelectorAll('[data-rune-a11y] p')) {
              if (!p._a11yPath?.includes('-markdown/') || !p._a11yPath.includes(${JsonPrimitive(message)})) continue;
              const walker = document.createTreeWalker(p, NodeFilter.SHOW_TEXT);
              while (walker.nextNode()) {
                const node = walker.currentNode;
                const start = node.data.indexOf(needle);
                if (start < 0) continue;
                const range = document.createRange();
                range.setStart(node, start);
                range.setEnd(node, start + needle.length);
                return range;
              }
            }
            return null;
        })()"""

    /** A single physical click in this browser, even after Swing has taken keyboard focus. */
    fun clickElement(
        browser: JBCefBrowserBase,
        expression: String,
        modifiers: Int = 0,
        releaseModifiers: Int = modifiers,
        moveAway: Boolean = false,
        hover: Boolean = true,
    ) {
        var previous = ""
        awaitCondition("Stable click target: $expression", 20) {
            val rect =
                evaluateString(
                    browser,
                    """JSON.stringify((() => {
                        const target = $expression;
                        if (!target) return null;
                        const rect = target.getBoundingClientRect();
                        if (!rect.width || !rect.height) return null;
                        const x = rect.left + rect.width / 2, y = rect.top + rect.height / 2;
                        if (x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) return null;
                        for (let node = target.startContainer?.parentElement || target; node; node = node.parentElement) {
                          const style = getComputedStyle(node);
                          if (node.inert || node.getAttribute('aria-hidden') === 'true' ||
                              style.visibility !== 'visible' || style.opacity === '0') return null;
                          if (style.overflow === 'visible') continue;
                          const box = node.getBoundingClientRect();
                          if (x < box.left || x > box.right || y < box.top || y > box.bottom) return null;
                        }
                        // Rune's mirror can reuse coordinates while replacing a row or unfolding
                        // its children. The canvas must own the press at the settled location.
                        if (target.closest?.('[data-rune-a11y]') && target.matches('button')) {
                          if (!document.elementFromPoint(x, y)?.matches('canvas[data-rune-canvas]')) return null;
                          return { x, y, width: rect.width, height: rect.height, path: target._a11yPath,
                            expanded: target.getAttribute('aria-expanded') };
                        }
                        return { x, y };
                    })())""",
                )
            val settled = rect != "null" && rect == previous
            previous = rect
            settled
        }
        val point = JsonParser.parseString(previous).asJsonObject
        val devTools = checkNotNull(browser.cefBrowser.devToolsClient)
        fun dispatch(type: String, offset: Int = 0, buttons: Int = 0) {
            val input =
                JsonObject().apply {
                    addProperty("type", type)
                    addProperty("x", point.get("x").asDouble + offset)
                    addProperty("y", point.get("y").asDouble)
                    addProperty("button", if (type == "mouseMoved") "none" else "left")
                    addProperty("buttons", buttons)
                    addProperty("pointerType", "mouse")
                    addProperty("clickCount", if (type == "mouseMoved") 0 else 1)
                    addProperty(
                        "modifiers",
                        if (type == "mouseReleased") releaseModifiers else modifiers,
                    )
                }
            devTools
                .executeDevToolsMethod("Input.dispatchMouseEvent", input.toString())
                .get(5, TimeUnit.SECONDS)
        }
        if (hover) dispatch("mouseMoved")
        dispatch("mousePressed", buttons = 1)
        if (moveAway) {
            dispatch("mouseMoved", offset = 20, buttons = 1)
            Thread.sleep(250)
            dispatch("mouseMoved", buttons = 1)
        }
        dispatch("mouseReleased")
    }

    /** Observe the real CEF menu after the panel handler. The page must still get the event. */
    fun assertPanelContextMenuSuppressed(browser: JBCefBrowser) {
        val devTools = checkNotNull(browser.cefBrowser.devToolsClient)
        for (editable in listOf(false, true)) {
            val menu = CompletableFuture<Pair<Boolean?, Int?>>()
            val observer =
                object : CefContextMenuHandlerAdapter() {
                    override fun onBeforeContextMenu(
                        browser: CefBrowser?,
                        frame: CefFrame?,
                        params: CefContextMenuParams?,
                        model: CefMenuModel?,
                    ) {
                        menu.complete(params?.isEditable to model?.count)
                    }
                }
            browser.jbCefClient.addContextMenuHandler(observer, browser.cefBrowser)
            try {
                val target = if (editable) "textarea" else "div"
                Assert.assertEquals(
                    "true",
                    evaluateString(
                        browser,
                        """(() => {
                    const node = document.createElement('$target');
                    node.id = 'ocwp-menu-test';
                    node.style.cssText = 'position:fixed;inset:0 auto auto 0;width:100px;height:80px;z-index:2147483647';
                    node.oncontextmenu = event => { node.dataset.received = String(event.isTrusted); };
                    document.body.append(node);
                    return document.elementFromPoint(40, 30) === node;
                })()""",
                    ),
                )
                for (type in listOf("mousePressed", "mouseReleased")) {
                    devTools
                        .executeDevToolsMethod(
                            "Input.dispatchMouseEvent",
                            """{"type":"$type","x":40,"y":30,"button":"right","buttons":${if (type == "mousePressed") 2 else 0},"clickCount":1}""",
                        )
                        .get(5, TimeUnit.SECONDS)
                }
                Assert.assertEquals(editable to 0, menu.get(5, TimeUnit.SECONDS))
                Assert.assertEquals(
                    "true",
                    evaluateString(
                        browser,
                        "document.getElementById('ocwp-menu-test').dataset.received",
                    ),
                )
            } finally {
                browser.jbCefClient.removeContextMenuHandler(observer, browser.cefBrowser)
                evaluateString(browser, "document.getElementById('ocwp-menu-test')?.remove()")
            }
        }
    }

    // Keep diagnostics read-only and bounded. Never repeat an expression that timed out.
    fun diagnosticSnapshot(browser: JBCefBrowserBase, expression: String): String {
        if (browser.isDisposed) return "browser disposed"
        return runCatching { evaluate(browser, expression, 1).toString().take(2000) }
            .getOrElse { "DevTools unavailable: ${(it.cause ?: it).javaClass.simpleName}" }
    }

    /**
     * Use Chromium's request-specific result. A console prefix can match page logs and requires
     * changing display handlers while JCEF is delivering callbacks on another thread.
     */
    fun evaluateString(browser: JBCefBrowserBase, expression: String): String {
        check(!browser.isDisposed) { "Cannot evaluate a disposed browser" }
        return try {
            evaluate(browser, "String($expression)", WAIT_BROWSER_SECONDS).asString
        } catch (error: Exception) {
            val state =
                diagnosticSnapshot(
                    browser,
                    """({
                    ready: document.readyState, visible: document.visibilityState,
                    focused: document.hasFocus(), composer: !!document.querySelector('#composer'),
                    heartbeat: !!window.__opencodeIntellijRendererHeartbeatInstalled,
                    bridge: Object.getOwnPropertyNames(window).some(key => key.startsWith('cefQuery'))
                })""",
                )
            throw AssertionError("JCEF evaluation failed; page=$state", error)
        }
    }

    private fun evaluate(
        browser: JBCefBrowserBase,
        expression: String,
        timeoutSeconds: Long,
    ): JsonElement {
        val client = checkNotNull(browser.cefBrowser.devToolsClient) { "DevTools unavailable" }
        val params =
            JsonObject().apply {
                addProperty("expression", expression)
                addProperty("returnByValue", true)
                addProperty("silent", true)
            }
        val response =
            client
                .executeDevToolsMethod("Runtime.evaluate", params.toString())
                .get(timeoutSeconds, TimeUnit.SECONDS)
        val result = JsonParser.parseString(response).asJsonObject
        result.getAsJsonObject("exceptionDetails")?.let { details ->
            val type = details.getAsJsonObject("exception")?.get("className")?.asString ?: "Error"
            throw AssertionError(
                "JavaScript $type at ${details["lineNumber"]}:${details["columnNumber"]}",
            )
        }
        return checkNotNull(result.getAsJsonObject("result").get("value")) {
            "DevTools did not return a value"
        }
    }
}
