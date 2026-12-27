package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** Reproduce an owned CLI that answers health before the project's Location is available. */
internal fun startOpenCodeHealthFixture(
    directory: String,
    locationReady: (() -> Boolean)? = null,
    healthy: () -> Boolean = { true },
): HttpServer {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val location =
        JsonObject().apply {
            addProperty("directory", directory)
            add("project", JsonObject().apply { addProperty("id", "project") })
        }
    server.createContext("/") { exchange ->
        exchange.use {
            val body =
                when (exchange.requestURI.path) {
                    "/api/health" -> """{"healthy":${healthy()}}"""
                    "/global/health" ->
                        if (locationReady == null) """{"healthy":true}"""
                        else """{"healthy":true,"pid":42,"version":"2.6.7"}"""
                    "/api/location" ->
                        if (locationReady?.invoke() == true) location.toString()
                        else return@use exchange.sendResponseHeaders(503, -1)
                    else -> return@use exchange.sendResponseHeaders(404, -1)
                }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
    }
    server.start()
    return server
}
