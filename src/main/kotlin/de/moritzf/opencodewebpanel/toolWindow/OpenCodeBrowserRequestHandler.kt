package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.openapi.diagnostic.thisLogger
import de.moritzf.opencodewebpanel.browser.isSplitBrowser
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.features.OpenCodeIdeNavigation
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefAuthCallback
import org.cef.handler.CefRequestHandler.TerminationStatus
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import org.cef.network.CefURLRequest

internal class OpenCodeBrowserRequestHandler(
    private val serverManager: OpenCodeServerBackend,
    private val ideNavigation: OpenCodeIdeNavigation,
    private val page: OpenCodePageLifecycle,
    private val onRenderProcessCrash: () -> Unit = {},
) : CefRequestHandlerAdapter() {
    private val resourceRequestHandler =
        object : CefResourceRequestHandlerAdapter() {
            @Volatile private var splitOrigin: String? = null

            // The split bridge calls getResourceHandler directly with a read-only request.
            // It skips both onBeforeResourceLoad and the backend's auth challenge callback.
            override fun getResourceHandler(
                browser: CefBrowser?,
                frame: CefFrame?,
                request: CefRequest?,
            ): CefResourceHandler? {
                if (!browser.isSplitBrowser() || request == null) return null
                val target = serverManager.getConnection()
                if (target == null) {
                    // stopLoad is a no-op on the split backend. A parked document may still
                    // issue writes while its old port is available to another process.
                    return OpenCodeRemoteResourceHandler.rejected.takeIf {
                        OpenCodeServerProtocol.isOpenCodeServerPage(splitOrigin, request.url)
                    }
                }
                splitOrigin = target.browserUrl
                // During navigation the frame may still report the disconnected document or
                // the previous port. Only the exact document requested by this panel qualifies.
                val navigation =
                    frame?.isMain == true && request.method == "GET" && browser?.url == request.url
                return OpenCodeRemoteResourceHandler.create(
                    target,
                    if (navigation) null else frame?.url,
                    request,
                    page.takeIf { frame?.isMain == true },
                ) {
                    val live = serverManager.getConnection()
                    target.sameProcess(live) && live?.browserUrl == target.browserUrl
                }
            }

            override fun onBeforeResourceLoad(
                browser: CefBrowser?,
                frame: CefFrame?,
                request: CefRequest?,
            ): Boolean {
                val auth = serverManager.getBrowserAuth() ?: return false
                val requestUrl = request?.url ?: return false
                if (OpenCodeServerProtocol.shouldSendBasicAuthHeader(auth.url, requestUrl)) {
                    request.setHeaderByName(
                        "Authorization",
                        OpenCodeServerProtocol.buildBasicAuthHeader(auth.password),
                        true,
                    )
                }
                return false
            }
        }

    override fun onBeforeBrowse(
        browser: CefBrowser?,
        frame: CefFrame?,
        request: CefRequest?,
        userGesture: Boolean,
        isRedirect: Boolean,
    ): Boolean {
        val requestUrl = request?.url ?: return false
        if (OpenCodeServerProtocol.isOpenFileLinkRequest(requestUrl)) {
            // Only the embedded OpenCode page may drive IDE file navigation: after the user
            // deliberately navigated the panel elsewhere, foreign content must not be able to
            // open files in the IDE through the custom scheme.
            if (
                OpenCodeSettingsState.getInstance().openFileLinksInIde &&
                    OpenCodeServerProtocol.isOpenCodeServerPage(
                        serverManager.getBrowserUrl(),
                        browser?.url,
                    )
            ) {
                OpenCodeServerProtocol.openFileLinkHref(requestUrl)?.let { href ->
                    ideNavigation.openFileLinkInIde(
                        OpenCodeServerProtocol.OpenFileLinkPayload(
                            href,
                            OpenCodeServerProtocol.openFileLinkBase(requestUrl),
                        ),
                    )
                }
            }
            return true
        }
        // JVM-side counterpart of the injected external-link click handler: forms, redirects,
        // and scripted navigation never pass through DOM click listeners, so the main frame is
        // also kept on the OpenCode origin at the browser boundary. Same setting, same policy:
        // external http(s) targets open in the system browser instead of the panel.
        if (
            frame?.isMain == true &&
                OpenCodeSettingsState.getInstance().openExternalLinksInBrowser &&
                OpenCodeServerProtocol.externalHttpUrl(requestUrl, serverManager.getBrowserUrl()) !=
                    null
        ) {
            ideNavigation.openExternalLinkInBrowser(requestUrl)
            return true
        }
        return false
    }

    override fun getResourceRequestHandler(
        browser: CefBrowser?,
        frame: CefFrame?,
        request: CefRequest?,
        isNavigation: Boolean,
        isDownload: Boolean,
        requestInitiator: String?,
        disableDefaultHandling: BoolRef?,
    ): CefResourceRequestHandler {
        val revision = page.documentRevision
        val url = request?.url ?: return resourceRequestHandler
        if (
            isNavigation ||
                isDownload ||
                !url.endsWith(OpenCodeApiContract.CLI_EVENT_PATH) ||
                browser.isSplitBrowser()
        )
            return resourceRequestHandler
        val connection = serverManager.getConnection() ?: return resourceRequestHandler
        val origin = OpenCodeServerProtocol.buildServerRootUrl(connection.browserUrl)
        if (
            !OpenCodeServerProtocol.isRuneWebUi(connection.version) ||
                url != origin + OpenCodeServerProtocol.eventPath(connection.wireProtocol) ||
                requestInitiator != origin ||
                request.method != "GET" ||
                !request.getHeaderByName("Accept").equals("text/event-stream", ignoreCase = true) ||
                frame?.isMain != true
        )
            return resourceRequestHandler

        // Observe the page's actual response headers without reading its stream or changing fetch.
        val subscription =
            page.subscribing(revision, connection.generation) ?: return resourceRequestHandler
        return object : CefResourceRequestHandler by resourceRequestHandler {
            override fun onResourceResponse(
                browser: CefBrowser?,
                frame: CefFrame?,
                request: CefRequest?,
                response: CefResponse?,
            ): Boolean {
                if (request?.url == url && response != null)
                    subscription.response(response.status, response.mimeType)
                return false
            }

            override fun onResourceLoadComplete(
                browser: CefBrowser?,
                frame: CefFrame?,
                request: CefRequest?,
                response: CefResponse?,
                status: CefURLRequest.Status?,
                receivedContentLength: Long,
            ) {
                subscription.closed()
            }
        }
    }

    override fun getAuthCredentials(
        browser: CefBrowser?,
        originUrl: String?,
        isProxy: Boolean,
        host: String?,
        port: Int,
        realm: String?,
        scheme: String?,
        callback: CefAuthCallback?,
    ): Boolean {
        val auth = serverManager.getBrowserAuth()
        val reply =
            OpenCodeServerProtocol.replyToBasicAuthChallenge(
                isProxy,
                host,
                port,
                auth?.url,
                auth?.password,
                auth != null,
            )
        thisLogger()
            .info(
                "jcef auth challenge host=$host port=$port proxy=$isProxy url=${auth?.url} reply=$reply",
            )
        return when (reply) {
            OpenCodeServerProtocol.BasicAuthChallengeReply.IGNORE -> false
            OpenCodeServerProtocol.BasicAuthChallengeReply.CANCEL -> {
                callback?.cancel()
                true
            }
            OpenCodeServerProtocol.BasicAuthChallengeReply.CONTINUE -> {
                callback?.Continue(OpenCodeServerProtocol.BASIC_AUTH_USERNAME, auth?.password)
                callback != null
            }
        }
    }

    override fun onRenderProcessTerminated(
        browser: CefBrowser?,
        status: TerminationStatus?,
        errorCode: Int,
        errorMsg: String?,
    ) {
        // Invalidate queued load completions and prompt targets before returning to CEF.
        page.documentStarted()
        thisLogger().warn("OpenCode renderer terminated (status=$status, code=$errorCode)")
        onRenderProcessCrash()
    }
}
