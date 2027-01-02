package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.server.OpenCodeApiContract
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.Vector
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow
import org.cef.callback.CefCallback
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceHandlerAdapter
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefPostDataElement
import org.cef.network.CefRequest
import org.cef.network.CefResponse

/** One split-JCEF request. Keep credentials on the backend, away from the renderer and RD wire. */
internal class OpenCodeRemoteResourceHandler(
    private val outgoing: HttpRequest,
    private val current: () -> Boolean,
    private val events: OpenCodePageLifecycle.EventSubscription? = null,
) : CefResourceHandlerAdapter() {
    private val body = RemoteBody(events)
    private var exchange: CompletableFuture<HttpResponse<Flow.Publisher<List<ByteBuffer>>>>? = null

    override fun processRequest(request: CefRequest?, callback: CefCallback): Boolean {
        if (!current()) {
            body.cancel()
            return false
        }
        val pending = client.sendAsync(outgoing, HttpResponse.BodyHandlers.ofPublisher())
        exchange = pending
        pending.whenComplete { response, failure ->
            if (failure != null) {
                body.cancel()
                callback.cancel()
            } else {
                response.body().subscribe(body)
                if (current()) callback.Continue()
                else {
                    body.cancel()
                    callback.cancel()
                }
            }
        }
        return true
    }

    override fun getResponseHeaders(
        response: CefResponse,
        responseLength: IntRef,
        redirectUrl: StringRef,
    ) {
        val result = checkNotNull(exchange?.getNow(null))
        val headers = result.headers()
        response.status = result.statusCode()
        response.mimeType =
            headers.firstValue("content-type").orElse("").substringBefore(';').trim()
        response.setHeaderMap(
            headers.map().filterKeys { it !in hopByHop }.mapValues { it.value.joinToString(", ") },
        )
        responseLength.set(
            if (outgoing.method() == "HEAD" || response.status in setOf(204, 304)) 0
            else headers.firstValue("content-length").orElse("").toIntOrNull() ?: -1,
        )
        body.streamEvents =
            response.status == 200 &&
                responseLength.get() == -1 &&
                response.mimeType.equals("text/event-stream", true) &&
                headers
                    .firstValue("content-encoding")
                    .orElse("identity")
                    .equals("identity", true) &&
                outgoing.uri().rawPath in
                    setOf(OpenCodeApiContract.CLI_EVENT_PATH, OpenCodeApiContract.GLOBAL_EVENT_PATH)
        // Split JCEF does not forward onResourceResponse or onResourceLoadComplete.
        events?.response(response.status, response.mimeType)
    }

    override fun readResponse(
        dataOut: ByteArray,
        bytesToRead: Int,
        bytesRead: IntRef,
        callback: CefCallback,
    ): Boolean {
        if (!current()) body.cancel()
        return body.read(dataOut, bytesToRead, bytesRead, callback)
    }

    override fun cancel() {
        exchange?.cancel(true)
        body.cancel()
    }

    companion object {
        // HttpURLConnection cannot send PATCH. Never let a proxy or redirect receive the token.
        private val client by lazy {
            HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build()
        }
        private val hopByHop =
            setOf(
                "connection",
                "keep-alive",
                "transfer-encoding",
                "te",
                "trailer",
                "upgrade",
                "proxy-authenticate",
                "proxy-authorization",
            )
        private val replaced =
            setOf("authorization", "cookie", "host", "content-length", "expect", "accept-encoding")

        fun create(
            target: OpenCodeServerConnection,
            source: String?,
            request: CefRequest,
            mainPage: OpenCodePageLifecycle?,
            current: () -> Boolean,
        ): CefResourceHandler? {
            val revision = mainPage?.documentRevision
            val url = request.url ?: return null
            if (!OpenCodeServerProtocol.shouldSendBasicAuthHeader(target.browserUrl, url))
                return null
            val headers = mutableMapOf<String, String>()
            request.getHeaderMap(headers)
            val outgoing =
                buildRequest(target, url, request.method, headers, source) {
                    val data = request.postData ?: return@buildRequest null
                    // Split JCEF serializes the upload as a single byte element. Never open a
                    // frontend-supplied filename on the remote host.
                    val element = Vector<CefPostDataElement>().also(data::getElements).single()
                    require(element.type == CefPostDataElement.Type.PDE_TYPE_BYTES)
                    ByteArray(element.bytesCount).also {
                        require(element.getBytes(it.size, it) == it.size)
                    }
                }
            // Reject incomplete uploads here. Falling back to the default handler would send
            // the request without its payload.
            if (outgoing == null) return rejected
            // The bridge supplies no initiator and its header lookup is case-sensitive.
            // Use the validated main frame and the normalized outgoing headers instead.
            val events =
                if (
                    revision != null &&
                        outgoing.method() == "GET" &&
                        outgoing
                            .headers()
                            .firstValue("Accept")
                            .orElse("")
                            .equals("text/event-stream", true) &&
                        OpenCodeServerProtocol.isRuneWebUi(target.version) &&
                        OpenCodeServerProtocol.isOpenCodeServerPage(target.browserUrl, source) &&
                        url ==
                            OpenCodeServerProtocol.buildServerRootUrl(target.browserUrl) +
                                OpenCodeServerProtocol.eventPath(target.wireProtocol)
                ) {
                    mainPage.subscribing(revision, target.generation)
                } else null
            return OpenCodeRemoteResourceHandler(outgoing, current, events)
        }

        val rejected =
            object : CefResourceHandlerAdapter() {
                override fun processRequest(request: CefRequest?, callback: CefCallback?) = false
            }

        internal fun buildRequest(
            target: OpenCodeServerConnection,
            url: String,
            method: String,
            headers: Map<String, String>,
            source: String?,
            body: () -> ByteArray?,
        ): HttpRequest? =
            try {
                require(OpenCodeServerProtocol.isLoopbackServerUrl(target.url))
                require(OpenCodeServerProtocol.shouldSendBasicAuthHeader(target.browserUrl, url))
                require(
                    source.isNullOrEmpty() ||
                        source == "about:blank" ||
                        OpenCodeServerProtocol.isOpenCodeServerPage(target.browserUrl, source),
                )
                require(method in setOf("GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"))
                val uri = URI(url)
                require(uri.rawUserInfo == null)
                // Map Shared Service's *.localhost alias to the verified loopback endpoint.
                // URI.resolve would let a //path replace its authority.
                val endpoint =
                    target.url.trimEnd('/') + uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
                val builder = HttpRequest.newBuilder(URI(endpoint)).timeout(Duration.ofMinutes(2))
                for ((name, value) in headers) {
                    val key = name.lowercase()
                    if (key == "origin") {
                        // OpenCode checks Origin against Host for ticket requests. Translate
                        // the verified browser origin together with the physical authority.
                        require(value == OpenCodeServerProtocol.buildOrigin(target.browserUrl))
                        builder.header(name, OpenCodeServerProtocol.buildOrigin(target.url))
                    } else if (key !in hopByHop && key !in replaced) builder.header(name, value)
                }
                val bytes = body()
                // JetBrains drops unsupported file/multipart elements in the frontend.
                if (bytes == null)
                    require(
                        headers.none { (name, value) ->
                            name.equals("content-length", true) && value != "0" ||
                                name.equals("content-type", true) &&
                                    value.startsWith("multipart/", true)
                        },
                    )
                builder
                    .header(
                        "Authorization",
                        OpenCodeServerProtocol.buildBasicAuthHeader(target.password),
                    )
                    .header("Accept-Encoding", "identity")
                    .method(
                        method,
                        bytes?.let(HttpRequest.BodyPublishers::ofByteArray)
                            ?: HttpRequest.BodyPublishers.noBody(),
                    )
                    .build()
            } catch (_: Exception) {
                null
            }
    }
}

/**
 * The bridge locks the handler even during readResponse. Blocking there on an idle event stream
 * would prevent cancel from closing it. Request at most one HTTP batch at a time and resume the
 * bridge's pending read via its callback.
 */
private class RemoteBody(private val events: OpenCodePageLifecycle.EventSubscription?) :
    Flow.Subscriber<List<ByteBuffer>> {
    var streamEvents = false
    private var lineStart = true
    private var subscription: Flow.Subscription? = null
    private var buffers = emptyList<ByteBuffer>()
    private var waiting: CefCallback? = null
    private var finished = false

    @Synchronized
    override fun onSubscribe(subscription: Flow.Subscription) {
        if (finished) subscription.cancel()
        else {
            this.subscription = subscription
            if (waiting != null) subscription.request(1)
        }
    }

    @Synchronized
    override fun onNext(item: List<ByteBuffer>) {
        if (finished) return
        buffers = item
        val callback = waiting
        waiting = null
        callback?.Continue()
    }

    @Synchronized
    fun read(out: ByteArray, limit: Int, count: IntRef, callback: CefCallback): Boolean {
        var size = 0
        for (buffer in buffers) {
            val n = minOf(buffer.remaining(), limit - size)
            buffer.get(out, size, n)
            size += n
            if (size == limit) break
        }
        count.set(if (streamEvents) flushEvents(out, size, limit) else size)
        if (size > 0) return true
        if (finished) return false
        waiting = callback
        subscription?.request(1)
        return true
    }

    // The backend waits for a full packet (normally 16 KiB); the frontend treats short
    // packets as EOF. Flush through the last complete SSE event with an ignored comment.
    // Keep an incomplete tail, including any split UTF-8 bytes, for the next packet.
    private fun flushEvents(out: ByteArray, size: Int, limit: Int): Int {
        var boundary = 0
        for (i in 0 until size) {
            when (out[i].toInt()) {
                '\n'.code -> {
                    if (lineStart) boundary = i + 1
                    lineStart = true
                }
                '\r'.code -> Unit
                else -> lineStart = false
            }
        }
        if (size == limit || boundary == 0) return size
        // A short read has consumed every buffer in this HTTP batch.
        if (boundary < size) {
            buffers = listOf(ByteBuffer.wrap(out.copyOfRange(boundary, size)))
            lineStart = true
        }
        out.fill(' '.code.toByte(), boundary, limit)
        out[boundary] = ':'.code.toByte()
        out[limit - 1] = '\n'.code.toByte()
        return limit
    }

    @Synchronized
    override fun onComplete() {
        finished = true
        events?.closed()
        val callback = waiting
        waiting = null
        callback?.Continue()
    }

    override fun onError(throwable: Throwable) = cancel()

    @Synchronized
    fun cancel() {
        finished = true
        events?.closed()
        buffers = emptyList()
        subscription?.cancel()
        waiting?.cancel()
        waiting = null
    }
}
