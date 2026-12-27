package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import com.sun.net.httpserver.HttpServer
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * A Location with separately mutable config and command registration, like a CLI during startup.
 */
internal class OpenCodeCommandTestServer(val directory: Path) : AutoCloseable {
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newFixedThreadPool(2)
    val requests = CopyOnWriteArrayList<String>()
    @Volatile var beforeGet: (String) -> Unit = {}
    @Volatile var registry: Map<String, String?> = mapOf("review" to null)
    @Volatile var config = JsonArray().apply { add(folder(directory.resolve(".opencode"))) }
    @Volatile var unavailable = false
    @Volatile var backendId = "native"
    @Volatile
    var connection =
        OpenCodeServerConnection(
            "http://127.0.0.1:${http.address.port}",
            "fixture",
            "2.6.7",
            OpenCodeWireProtocol.V2_CLI,
            1,
            0,
            locationDirectory = directory.toString(),
            projectID = "project",
        )
    val global = directory.resolve("fixture-config/opencode")

    init {
        http.executor = executor
        http.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                requests += path
                if (
                    it.requestMethod != "GET" ||
                        it.requestURI.rawQuery !=
                            OpenCodeApiContract.locationQuery(directory.toString()) ||
                        it.requestHeaders.getFirst("Authorization") !=
                            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
                ) {
                    it.sendResponseHeaders(400, -1)
                    return@use
                }
                beforeGet(path)
                if (unavailable) {
                    it.sendResponseHeaders(503, -1)
                    return@use
                }
                val response =
                    when (path) {
                        "/api/config" -> config
                        "/api/command" ->
                            JsonObject().apply {
                                add(
                                    "location",
                                    JsonObject().apply {
                                        addProperty("directory", directory.toString())
                                    },
                                )
                                add(
                                    "data",
                                    JsonArray().apply {
                                        registry.forEach { (name, description) ->
                                            add(
                                                JsonObject().apply {
                                                    addProperty("name", name)
                                                    if (description != null)
                                                        addProperty("description", description)
                                                },
                                            )
                                        }
                                    },
                                )
                            }
                        else -> error("Unexpected command discovery request: $path")
                    }
                val bytes = response.toString().toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        http.start()
    }

    fun folder(path: Path) =
        JsonObject().apply {
            addProperty("type", "directory")
            addProperty("path", path.toString())
        }

    fun withConfigMount(path: Path = global) =
        connection.copy(
            sandboxSharedConfig = path.toString(),
            sandboxMounts =
                listOf(
                    SbxCli.guestBindPath(path.toString()) to
                        SbxCli.posixPath(path.toRealPath().toString()),
                ),
        )

    fun document(path: Path?, name: String, text: String) =
        JsonObject().apply {
            addProperty("type", "document")
            path?.let { addProperty("path", it.toString()) }
            add(
                "info",
                JsonObject().apply {
                    addProperty("other", "private configuration")
                    add(
                        "commands",
                        JsonObject().apply {
                            add(name, JsonObject().apply { addProperty("template", text) })
                        },
                    )
                },
            )
        }

    fun sources(globalConfig: Path = global) =
        OpenCodeCommandSources(
            backendId,
            connection,
            directory,
            globalConfig = OpenCodeCommandConfig(globalConfig),
        )

    val backend =
        Proxy.newProxyInstance(
            OpenCodeServerBackend::class.java.classLoader,
            arrayOf(OpenCodeServerBackend::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getConnection" -> connection
                "getBackendId" -> backendId
                else -> error("Unexpected backend call: $method")
            }
        } as OpenCodeServerBackend

    fun runtime(project: Project) = OpenCodeProjectRuntime(project, { global }) { backend }

    override fun close() {
        http.stop(0)
        executor.shutdownNow()
    }
}
