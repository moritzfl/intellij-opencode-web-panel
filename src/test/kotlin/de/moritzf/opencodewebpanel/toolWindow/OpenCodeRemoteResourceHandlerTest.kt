package de.moritzf.opencodewebpanel.toolWindow

import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.cef.callback.CefCallback
import org.cef.handler.CefLoadHandler
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefResponse
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenCodeRemoteResourceHandlerTest {
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val origin = "http://127.0.0.1:${http.address.port}"
    private val alias = "http://ocwp-abcd.localhost:${http.address.port}"
    private val target =
        OpenCodeServerConnection(origin, "fixture", "2.7.0", OpenCodeWireProtocol.V2_CLI, 1, 0)
    private val requests = CopyOnWriteArrayList<String>()
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val binary = ByteArray(150_003) { it.toByte() }
    private val firstEvent = "data: greeting\r\n\r\n"
    private val secondEvent = "data: 中文\ndata: second line\n\n"

    @Before
    fun start() {
        http.createContext("/") { exchange ->
            exchange.use {
                requests += "${it.requestMethod} ${it.requestURI}"
                val headers = it.requestHeaders
                val data = it.requestBody.readBytes()
                if (
                    headers["Authorization"] !=
                        listOf(OpenCodeServerProtocol.buildBasicAuthHeader(target.password)) ||
                        headers.getFirst("Host") != origin.removePrefix("http://") ||
                        (it.requestMethod != "GET" && headers["Origin"] != listOf(origin)) ||
                        headers.getFirst("Accept-Encoding") != "identity" ||
                        headers.containsKey("Proxy-Authorization") ||
                        headers.containsKey("Cookie")
                ) {
                    it.sendResponseHeaders(400, -1)
                    return@use
                }
                it.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                when (it.requestURI.path) {
                    "/redirect" -> {
                        it.responseHeaders.add("Location", "$origin/other")
                        it.sendResponseHeaders(307, -1)
                    }
                    "/deny" -> {
                        val error = """{"_tag":"UnauthorizedError"}""".toByteArray()
                        it.sendResponseHeaders(401, error.size.toLong())
                        it.responseBody.write(error)
                    }
                    "/wait" -> {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        it.sendResponseHeaders(204, -1)
                    }
                    "/api/event",
                    "/global/event" -> {
                        it.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
                        it.sendResponseHeaders(200, 0)
                        val second = secondEvent.toByteArray()
                        // Split the next frame mid-character. A packet containing the greeting
                        // must reach the frontend while the rest of the response is stalled.
                        val split = if (it.requestURI.path == "/api/event") 7 else 0
                        it.responseBody.write(firstEvent.toByteArray() + second.copyOf(split))
                        it.responseBody.flush()
                        release.await(10, TimeUnit.SECONDS)
                        it.responseBody.write(second, split, second.size - split)
                    }
                    "/binary" -> {
                        it.responseHeaders.set("Content-Type", "application/wasm")
                        it.sendResponseHeaders(200, 0)
                        it.responseBody.write(binary)
                    }
                    else -> {
                        it.responseHeaders.add(
                            "X-Example",
                            headers.getFirst("X-OpenCode-Capabilities") ?: "none",
                        )
                        it.sendResponseHeaders(200, data.size.toLong())
                        it.responseBody.write(data)
                    }
                }
            }
        }
        http.start()
    }

    @After
    fun stop() {
        release.countDown()
        http.stop(0)
    }

    @Test
    fun sharedOriginUsesPhysicalLoopbackAndPreservesLocationAndPayload() {
        val connection = target.copy(browserUrl = alias)
        val path = "/api/session/ses_1?location%5Bdirectory%5D=%2Ftmp%2Fa+b%2523%26%3F"
        val headers =
            mapOf(
                "Origin" to alias,
                "Content-Type" to "application/json",
                "X-OpenCode-Capabilities" to "experimental-media-uri",
                "authorization" to "obsolete",
                "HOST" to "other.invalid",
                "Content-Length" to "4",
                "Proxy-Authorization" to "obsolete",
                "Cookie" to "other",
                "Accept-Encoding" to "gzip",
            )
        val bytes = """{"title":"中文 → 100%"}""".toByteArray()
        for (method in listOf("POST", "PATCH", "PUT", "DELETE")) {
            val resource = handler(path, connection, method, headers, bytes)
            val response = resource.open()
            assertEquals(200, response.status)
            assertEquals("application/json", response.mimeType)
            assertEquals("experimental-media-uri", response.headers["x-example"])
            assertEquals(bytes.size, response.length.get())
            assertArrayEquals(bytes, resource.bytes(7))
            resource.cancel()
        }
        assertEquals(listOf("POST", "PATCH", "PUT", "DELETE").map { "$it $path" }, requests)
    }

    @Test
    fun rejectsForeignTargetsFramesAndIncompleteWritesBeforeSending() {
        fun denied(
            url: String = "$origin/api/project",
            source: String? = origin,
            headers: Map<String, String> = emptyMap(),
            connection: OpenCodeServerConnection = target,
            method: String = "GET",
        ) {
            assertNull(
                OpenCodeRemoteResourceHandler.buildRequest(
                    connection,
                    url,
                    method,
                    headers,
                    source,
                ) {
                    null
                },
            )
        }
        denied(alias)
        denied(origin.replace("127.0.0.1", "localhost"))
        denied(origin.replace("http:", "https:"))
        denied("$origin.evil.invalid/")
        denied(origin.replace("127", "user@127"))
        denied("http://127.0.0.1:1/")
        denied("https://example.invalid/")
        denied(source = "https://example.invalid/")
        denied(headers = mapOf("origin" to "null"))
        denied(headers = mapOf("Origin" to "$origin/extra"))
        denied(headers = mapOf("Origin" to origin.replace("127", "user@127")))
        denied(headers = mapOf("oRiGiN" to alias))
        denied(connection = target.copy(url = "http://192.0.2.1:4096"))
        denied(connection = target.copy(browserUrl = alias))
        denied(method = "TRACE")
        denied(
            method = "POST",
            headers = mapOf("Content-Type" to "multipart/form-data; boundary=a"),
        )
        denied(method = "PATCH", headers = mapOf("Content-Length" to "10"))
        val request =
            OpenCodeRemoteResourceHandler.buildRequest(
                target,
                "$origin//other.invalid/path?q=1#fragment",
                "GET",
                emptyMap(),
                "about:blank",
            ) {
                null
            }
        assertEquals("$origin//other.invalid/path?q=1", request?.uri().toString())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun returnsCompleteAuthenticationErrorAndDoesNotFollowRedirects() {
        val denied = handler("/deny")
        assertEquals(401, denied.open().status)
        assertEquals("""{"_tag":"UnauthorizedError"}""", denied.bytes(3).decodeToString())
        val redirect = handler("/redirect")
        assertEquals(307, redirect.open().status)
        assertEquals(0, redirect.bytes(16).size)
        assertEquals(listOf("GET /deny", "GET /redirect"), requests)
    }

    @Test
    fun streamsChunkedAssetsAcrossSmallReadsWithoutAlteringBytes() {
        val resource = handler("/binary")
        val response = resource.open()
        assertEquals("application/wasm", response.mimeType)
        assertEquals(-1, response.length.get())
        assertFalse("transfer-encoding" in response.headers)
        assertArrayEquals(binary, resource.bytes(1021))
    }

    @Test
    fun deliversSmallEventsBeforeEofAndPreservesSplitUtf8AndMultilineData() {
        val page = OpenCodePageLifecycle()
        val resource = handler("/api/event", events = page.subscribing(0, target.generation))
        assertFalse(page.receivesEvents(target.generation))
        assertEquals(200, resource.open().status)
        assertTrue(page.receivesEvents(target.generation))
        assertFalse(page.receivesEvents(target.generation + 1))
        val packet = resource.packet(16 * 1024)
        assertTrue(packet.startsWith(firstEvent + ":"))
        assertEquals("", packet.substring(firstEvent.length + 1).trim())
        release.countDown()
        val rest = resource.bytes(1024).decodeToString()
        assertEquals(secondEvent, rest.substringBefore("\n\n:") + "\n\n")
        assertFalse(page.receivesEvents(target.generation))
    }

    @Test
    fun classicEventsCanEndOneByteBeforeThePacketBoundary() {
        val resource = handler("/global/event")
        resource.open()
        assertEquals(firstEvent + "\n", resource.packet(firstEvent.length + 1))
        release.countDown()
        val rest = resource.bytes(5).decodeToString()
        assertTrue(rest.startsWith(secondEvent))
    }

    @Test
    fun cancellationReleasesPendingReadAndCannotDisconnectANewerStream() {
        val page = OpenCodePageLifecycle()
        val resource = handler("/api/event", events = page.subscribing(0, target.generation))
        resource.open()
        resource.packet(1024)
        assertTrue(resource.packet(7).startsWith("data: "))
        val count = IntRef()
        val buffer = ByteArray(1024)
        val waiting = Callback()
        assertTrue(resource.readResponse(buffer, buffer.size, count, waiting))
        assertEquals(0, count.get())
        val newer = requireNotNull(page.subscribing(0, target.generation))
        newer.response(200, "text/event-stream")
        resource.cancel()
        assertFalse(waiting.await())
        assertTrue(page.receivesEvents(target.generation))
    }

    @Test
    fun cancelledOrSupersededRequestsCannotDeliverLateHeaders() {
        assertFalse(handler("/stale") { false }.processRequest(null, Callback()))
        val current = AtomicBoolean(true)
        val pending = handler("/wait") { current.get() }
        val callback = Callback()
        assertTrue(pending.processRequest(null, callback))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        current.set(false)
        release.countDown()
        assertFalse(callback.await())
        assertEquals(listOf("GET /wait"), requests)
    }

    @Test
    fun cancellationBeforeHeadersCompletesThePendingCallback() {
        val pending = handler("/wait")
        val callback = Callback()
        assertTrue(pending.processRequest(null, callback))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        pending.cancel()
        assertFalse(callback.await())
    }

    private fun handler(
        path: String,
        connection: OpenCodeServerConnection = target,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        data: ByteArray? = null,
        events: OpenCodePageLifecycle.EventSubscription? = null,
        current: () -> Boolean = { true },
    ): OpenCodeRemoteResourceHandler {
        val url = connection.browserUrl
        val outgoing =
            OpenCodeRemoteResourceHandler.buildRequest(
                connection,
                url + path,
                method,
                headers,
                url,
            ) {
                data
            }
        return OpenCodeRemoteResourceHandler(requireNotNull(outgoing), current, events)
    }

    private fun OpenCodeRemoteResourceHandler.open(): Response {
        val callback = Callback()
        assertTrue(processRequest(null, callback))
        assertTrue(callback.await())
        return Response().also { getResponseHeaders(it, it.length, StringRef()) }
    }

    private fun OpenCodeRemoteResourceHandler.bytes(chunk: Int): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(chunk)
        while (true) {
            val count = IntRef()
            val callback = Callback()
            if (!readResponse(buffer, chunk, count, callback)) break
            if (count.get() == 0) assertTrue(callback.await())
            else result.write(buffer, 0, count.get())
        }
        return result.toByteArray()
    }

    private fun OpenCodeRemoteResourceHandler.packet(size: Int): String {
        val result = ByteArrayOutputStream()
        while (result.size() < size) {
            val buffer = ByteArray(size - result.size())
            val count = IntRef()
            val callback = Callback()
            assertTrue(readResponse(buffer, buffer.size, count, callback))
            if (count.get() == 0) assertTrue(callback.await())
            else result.write(buffer, 0, count.get())
        }
        return result.toByteArray().decodeToString()
    }

    private class Callback : CefCallback {
        private val result = CompletableFuture<Boolean>()

        override fun Continue() {
            result.complete(true)
        }

        override fun cancel() {
            result.complete(false)
        }

        fun await() = result.get(5, TimeUnit.SECONDS)
    }

    private class Response : CefResponse() {
        val length = IntRef()
        val headers = mutableMapOf<String, String>()
        private var code = 0
        private var type = ""

        override fun getStatus() = code

        override fun setStatus(status: Int) {
            code = status
        }

        override fun getMimeType() = type

        override fun setMimeType(mimeType: String) {
            type = mimeType
        }

        override fun setHeaderMap(headerMap: Map<String, String>) = headers.putAll(headerMap)

        override fun getHeaderMap(headerMap: MutableMap<String, String>) = headerMap.putAll(headers)

        override fun getHeaderByName(name: String) = headers[name]

        override fun setHeaderByName(name: String, value: String, overwrite: Boolean) =
            error("unused")

        override fun isReadOnly() = false

        override fun dispose() = Unit

        override fun getStatusText() = ""

        override fun setStatusText(text: String) = Unit

        override fun getError(): CefLoadHandler.ErrorCode? = null

        override fun setError(error: CefLoadHandler.ErrorCode?) = Unit
    }
}
