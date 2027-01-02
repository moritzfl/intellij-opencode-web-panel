package de.moritzf.opencodewebpanel.browser

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.ui.jcef.JBCefBrowser
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.cef.browser.CefBrowser
import org.cef.browser.CefDevToolsClient
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter

/**
 * Registers a script with Chromium's `Page.addScriptToEvaluateOnNewDocument` so it runs
 * synchronously in every new document *before* any page script. `CefBrowser.executeJavaScript` from
 * `onLoadStart` is queued to the renderer and can lose the race with the SPA bundle; that race is
 * what lets OpenCode capture the unwrapped `fetch` and freeze the composer.
 *
 * Falls back silently: callers still inject from `onLoadStart`.
 */
internal class OpenCodeDocumentStartInjector(
    private val browser: JBCefBrowser,
    private val client: () -> CefDevToolsClient? = {
        runCatching { browser.cefBrowser.devToolsClient }.getOrNull()
    },
) {
    private val lock = Any()
    private val documentReady = CompletableFuture<Unit>()
    private var bootstrapStarted = false
    private var requestedGeneration = 0L
    private var operationTail = CompletableFuture.completedFuture(Unit)
    private var installedIdentifier: String? = null
    private var installedSource: String? = null
    private var requestedDark: Boolean? = null
    private var colorSchemeUpdate = CompletableFuture.completedFuture(true)

    init {
        browser.jbCefClient.addLoadHandler(
            object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    httpStatusCode: Int,
                ) {
                    if (frame?.isMain == true) {
                        documentReady.complete(Unit)
                    }
                }
            },
            browser.cefBrowser,
        )
        // Split JCEF has no backend DevTools target. Skip the about:blank bootstrap and
        // immediately use the onLoadStart fallback.
        if (browser.cefBrowser.isSplitBrowser() || hasDocument(browser.cefBrowser))
            documentReady.complete(Unit)
    }

    fun installAndWait(script: String, timeoutMillis: Long = 3_000): Boolean {
        return runCatching { installAsync(script).get(timeoutMillis, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
    }

    fun installAsync(
        script: String,
        bypassServiceWorker: Boolean = false,
    ): CompletableFuture<Boolean> {
        return try {
            val source = script.trim()
            val generation = synchronized(lock) { ++requestedGeneration }
            ensureBootstrapDocument()
            documentReady.thenCompose {
                val devTools =
                    client() ?: return@thenCompose CompletableFuture.completedFuture(false)
                synchronized(lock) {
                    val predecessor = operationTail.handle { _, _ -> }
                    val ready =
                        if (bypassServiceWorker) predecessor.thenCompose { bypassWorker(devTools) }
                        else predecessor
                    val operation = ready.thenCompose {
                        replaceScript(devTools, source, generation)
                    }
                    operationTail = operation.handle { _, _ -> }
                    operation
                }
            }
        } catch (e: Exception) {
            thisLogger().info("Could not prepare OpenCode document-start scripts: ${e.message}")
            CompletableFuture.completedFuture(false)
        }
    }

    fun hasInstalledScript(): Boolean = synchronized(lock) { installedIdentifier != null }

    // Worker fetches lack the browser-scoped JCEF auth handler on a returning service origin.
    // A missing CDP method must not block installation of the project seed.
    private fun bypassWorker(devTools: CefDevToolsClient): CompletableFuture<Unit> =
        try {
            devTools
                .executeDevToolsMethod("Network.setBypassServiceWorker", """{"bypass":true}""")
                .orTimeout(1, TimeUnit.SECONDS)
                .handle { _, error ->
                    if (error != null)
                        thisLogger().debug("Could not bypass OpenCode service worker", error)
                    Unit
                }
        } catch (e: Exception) {
            thisLogger().debug("Could not bypass OpenCode service worker", e)
            CompletableFuture.completedFuture(Unit)
        }

    /** Let the page's System theme follow Chromium's real media query; null restores the OS. */
    fun setColorScheme(dark: Boolean?): CompletableFuture<Boolean> =
        synchronized(lock) {
            // Coalesce identical updates, but allow a retry after the target was unavailable.
            if (requestedDark == dark && colorSchemeUpdate.getNow(true)) return colorSchemeUpdate
            requestedDark = dark
            // Serialize the requests, including clearing an override still waiting for the target.
            colorSchemeUpdate = colorSchemeUpdate.thenCompose {
                documentReady.thenCompose { emulateColorScheme(dark) }
            }
            colorSchemeUpdate
        }

    private fun emulateColorScheme(dark: Boolean?): CompletableFuture<Boolean> {
        val features =
            if (dark == null) "[]"
            else {
                val value = if (dark) "dark" else "light"
                """[{"name":"prefers-color-scheme","value":"$value"}]"""
            }
        return try {
            val devTools = client() ?: return CompletableFuture.completedFuture(false)
            devTools
                .executeDevToolsMethod("Emulation.setEmulatedMedia", """{"features":$features}""")
                .orTimeout(1, TimeUnit.SECONDS)
                .handle { _, error ->
                    if (error != null)
                        thisLogger().debug("Could not emulate OpenCode color scheme", error)
                    error == null
                }
        } catch (e: Exception) {
            thisLogger().debug("Could not emulate OpenCode color scheme", e)
            CompletableFuture.completedFuture(false)
        }
    }

    private fun hasDocument(cefBrowser: CefBrowser?): Boolean {
        return safeCefBoolean { cefBrowser?.hasDocument() == true }
    }

    /** A newly-created empty JCEF browser has no renderer/DevTools target yet. */
    private fun ensureBootstrapDocument() {
        if (documentReady.isDone) return
        val shouldLoad =
            synchronized(lock) {
                if (documentReady.isDone || bootstrapStarted) {
                    false
                } else if (hasDocument(browser.cefBrowser)) {
                    documentReady.complete(Unit)
                    false
                } else {
                    bootstrapStarted = true
                    true
                }
            }
        if (!shouldLoad) return
        val loaded = runCatching { browser.loadURL("about:blank") }.isSuccess
        if (!loaded) {
            thisLogger().info("Could not bootstrap OpenCode document-start page")
            documentReady.complete(Unit)
        }
    }

    private fun replaceScript(
        devTools: CefDevToolsClient,
        source: String,
        generation: Long,
    ): CompletableFuture<Boolean> {
        val previous =
            synchronized(lock) {
                if (generation != requestedGeneration)
                    return CompletableFuture.completedFuture(false)
                if (installedIdentifier != null && installedSource == source) {
                    return CompletableFuture.completedFuture(true)
                }
                installedIdentifier
            }
        val removed =
            if (previous.isNullOrBlank()) {
                CompletableFuture.completedFuture(true)
            } else {
                removeScript(devTools, previous)
            }
        return removed.thenCompose { removalSucceeded ->
            if (!removalSucceeded) return@thenCompose CompletableFuture.completedFuture(false)
            if (previous != null) {
                synchronized(lock) {
                    if (installedIdentifier == previous) {
                        installedIdentifier = null
                        installedSource = null
                    }
                }
            }
            if (!isCurrent(generation)) return@thenCompose CompletableFuture.completedFuture(false)
            if (source.isEmpty()) return@thenCompose CompletableFuture.completedFuture(true)
            try {
                devTools
                    .executeDevToolsMethod("Page.enable")
                    .thenCompose {
                        devTools.executeDevToolsMethod(ADD_METHOD, sourcePayload(source))
                    }
                    .thenCompose { response ->
                        val identifier =
                            parseIdentifier(response)
                                ?: return@thenCompose CompletableFuture.completedFuture(false)
                        val accepted =
                            synchronized(lock) {
                                if (generation != requestedGeneration) {
                                    false
                                } else {
                                    installedIdentifier = identifier
                                    installedSource = source
                                    true
                                }
                            }
                        if (accepted) {
                            CompletableFuture.completedFuture(true)
                        } else {
                            removeScript(devTools, identifier).thenApply { removedStale ->
                                if (!removedStale) {
                                    synchronized(lock) {
                                        if (installedIdentifier == null) {
                                            installedIdentifier = identifier
                                            installedSource = source
                                        }
                                    }
                                }
                                false
                            }
                        }
                    }
                    .exceptionally { error ->
                        thisLogger()
                            .info(
                                "Could not register OpenCode document-start script via DevTools: ${error.message}",
                            )
                        false
                    }
            } catch (e: Exception) {
                thisLogger().info("Could not register OpenCode document-start script: ${e.message}")
                CompletableFuture.completedFuture(false)
            }
        }
    }

    private fun isCurrent(generation: Long): Boolean =
        synchronized(lock) { generation == requestedGeneration }

    private fun removeScript(
        devTools: CefDevToolsClient,
        identifier: String,
    ): CompletableFuture<Boolean> {
        return try {
            devTools.executeDevToolsMethod(REMOVE_METHOD, identifierPayload(identifier)).handle {
                _,
                error ->
                if (error != null) {
                    thisLogger()
                        .info(
                            "Could not replace OpenCode document-start script via DevTools: ${error.message}",
                        )
                    false
                } else {
                    true
                }
            }
        } catch (e: Exception) {
            thisLogger().info("Could not replace OpenCode document-start script: ${e.message}")
            CompletableFuture.completedFuture(false)
        }
    }

    companion object {
        const val ADD_METHOD = "Page.addScriptToEvaluateOnNewDocument"
        const val REMOVE_METHOD = "Page.removeScriptToEvaluateOnNewDocument"

        fun sourcePayload(script: String): String {
            return com.google.gson.JsonObject().apply { addProperty("source", script) }.toString()
        }

        fun identifierPayload(identifier: String): String {
            return com.google.gson
                .JsonObject()
                .apply { addProperty("identifier", identifier) }
                .toString()
        }

        fun guardForOrigin(script: String, origin: String): String {
            val source = script.trim()
            if (source.isEmpty()) return ""
            val originLiteral = JsonPrimitive(origin.trimEnd('/')).toString()
            return """
                (() => {
                  if (location.origin !== $originLiteral) return;
                  $source
                })();
            """
                .trimIndent()
        }

        /**
         * `RemoteBrowser.hasDocument()` can unbox a null RPC result into NPE. Treat that as "not
         * yet".
         */
        fun safeCefBoolean(query: () -> Boolean): Boolean {
            return runCatching { query() }.getOrDefault(false)
        }

        /**
         * True when a failed document-start replace must not navigate: the live OpenCode document
         * already has a script, and a new one could not be installed. Never keep about:blank / an
         * empty Restart browser — that is how Restart left the Opening strip.
         */
        fun shouldKeepCurrentPage(
            installed: Boolean,
            hasInstalledScript: Boolean,
            currentPageIsOpenCode: Boolean,
        ): Boolean = !installed && hasInstalledScript && currentPageIsOpenCode

        fun parseIdentifier(response: String?): String? {
            val text = response?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val root =
                runCatching { JsonParser.parseString(text) }
                    .getOrNull()
                    ?.takeIf { it.isJsonObject }
                    ?.asJsonObject ?: return null
            val identifier =
                root.get("identifier")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: root
                        .get("result")
                        ?.takeIf { it.isJsonObject }
                        ?.asJsonObject
                        ?.get("identifier")
                        ?.takeIf { it.isJsonPrimitive }
                        ?.asString
            return identifier?.takeIf { it.isNotBlank() }
        }
    }
}
