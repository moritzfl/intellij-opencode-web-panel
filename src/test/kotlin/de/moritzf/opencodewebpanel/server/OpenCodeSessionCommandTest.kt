package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandService
import de.moritzf.opencodewebpanel.features.OpenCodePromptTarget
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeSessionCommandTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun approvedServiceRoundTripsRegisteredCommandOnce() = withServer { connection, requests ->
        val target = target(connection)
        val command = OpenCodeCustomCommandSource.read(target.hostIdentity.toString(), "review")!!
        val approval = command.approval(target.hostIdentity.toString())!!
        val store = OpenCodeCustomCommandApprovalStore().also { it.approve(approval) }

        assertEquals(
            OpenCodeCustomCommandSendResult.Sent,
            OpenCodeCustomCommandService.send(target, "review", "HEAD", approval, store) { true },
        )
        assertEquals(listOf("GET", "GET", "POST"), requests.map { it.method })
        assertEquals(1, requests.count { it.method == "POST" })
        assertEquals("review", requests[2].body?.get("name")?.asString)
        assertEquals("HEAD", requests[2].body?.get("text")?.asString)
        val audit = store.audit.single()
        assertEquals("SENT", audit.outcome)
        assertEquals(approval.fingerprint, audit.fingerprint)
        assertEquals("review", audit.name)
        assertEquals(64, audit.locationKey.length)
        assertEquals(0, audit.toString().count { it == '\n' })
    }

    @Test
    fun serviceEnforcesApprovalAndSourcePreflightWithoutNetwork() =
        withServer { connection, requests ->
            val target = target(connection)
            val command =
                OpenCodeCustomCommandSource.read(target.hostIdentity.toString(), "review")!!
            val approval = command.approval(target.hostIdentity.toString())!!
            val store = OpenCodeCustomCommandApprovalStore()
            val arguments = "HEAD [REDACTED:secret:fixture]"

            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED,
                OpenCodeCustomCommandService.send(target, "review", arguments, approval, store) {
                    true
                },
            )
            store.approve(approval)
            Files.writeString(command.sourcePath, "Changed body $1")
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                OpenCodeCustomCommandService.send(target, "review", arguments, approval, store) {
                    true
                },
            )
            assertEquals(emptyList<Request>(), requests)
            assertEquals(
                listOf("APPROVAL_REQUIRED", "SOURCE_CHANGED"),
                store.audit.map { it.outcome },
            )
            val redactedAudit =
                store.audit.joinToString("|") {
                    "${it.locationKey}:${it.name}:${it.fingerprint}:${it.outcome}:${it.timestampMillis}"
                }
            org.junit.Assert.assertFalse(redactedAudit.contains(arguments))
            org.junit.Assert.assertFalse(redactedAudit.contains(target.sessionID))
            org.junit.Assert.assertFalse(redactedAudit.contains(target.hostIdentity.toString()))
            org.junit.Assert.assertFalse(redactedAudit.contains(connection.url))
        }

    @Test
    fun serviceStopsForStaleTargetBeforeAnyNetwork() = withServer { connection, requests ->
        val target = target(connection)
        val approval = approval(target)
        val store = approved(approval)
        assertEquals(
            OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
            OpenCodeCustomCommandService.send(target, "review", "HEAD", approval, store) { false },
        )
        assertEquals(emptyList<Request>(), requests)
        assertEquals(listOf("WORKSPACE_CHANGED"), store.audit.map { it.outcome })
    }

    @Test
    fun serviceRejectsTargetThatChangesDuringPreflight() = withServer { connection, requests ->
        val target = target(connection)
        val approval = approval(target)
        val store = approved(approval)
        var checks = 0
        assertEquals(
            OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
            OpenCodeCustomCommandService.send(target, "review", "HEAD", approval, store) {
                ++checks == 1
            },
        )
        assertEquals(2, checks)
        assertEquals(emptyList<Request>(), requests)
        assertEquals(listOf("WORKSPACE_CHANGED"), store.audit.map { it.outcome })
    }

    @Test
    fun exactLocationCommandRegistryIsRequiredBeforePost() = withServer { connection, requests ->
        val target = target(connection)
        assertEquals(
            OpenCodeSessionCommandResult.Sent,
            OpenCodeSessionCommand.send(
                connection,
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { true },
            ) { first, second ->
                first == second
            },
        )
        val registry = requests.single { it.path.endsWith("/api/command") }
        assertEquals(
            "location%5Bdirectory%5D=" +
                java.net.URLEncoder.encode(target.directory, Charsets.UTF_8),
            registry.rawQuery,
        )
        assertEquals(listOf("GET", "GET", "POST"), requests.map { it.method })
    }

    @Test
    fun missingRegisteredCommandStopsBeforePost() =
        withServer(commandNames = emptyList()) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.NOT_DISCOVERED,
                OpenCodeCustomCommandService.send(target, "review", "HEAD", approval, store) {
                    true
                },
            )
            assertEquals(listOf("GET", "GET"), requests.map { it.method })
            assertEquals(listOf("NOT_DISCOVERED"), store.audit.map { it.outcome })
        }

    @Test
    fun commandRegistryForAnotherLocationFailsClosedWithoutPost() =
        withServer(commandLocationDirectory = "/workspace/other") { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED,
                OpenCodeSessionCommand.send(
                    connection,
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                ) { first, second ->
                    first == second
                },
            )
            assertEquals(listOf("GET", "GET"), requests.map { it.method })
        }

    @Test
    fun malformedCommandRegistryFailsClosedWithoutPost() =
        withServer(malformedCommandResponse = true) { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED,
                OpenCodeSessionCommand.send(
                    connection,
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                ) { first, second ->
                    first == second
                },
            )
            assertEquals(listOf("GET", "GET"), requests.map { it.method })
        }

    @Test
    fun serviceDoesNotRetryRejectedCommandPost() =
        withServer(commandStatus = 409) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED,
                OpenCodeCustomCommandService.send(
                    target,
                    "review",
                    "HEAD",
                    approval,
                    approved(approval),
                ) {
                    true
                },
            )
            assertEquals(listOf("GET", "GET", "POST"), requests.map { it.method })
            assertEquals(1, requests.count { it.method == "POST" })
        }

    @Test
    fun transportRejectsStaleSessionWithoutPosting() =
        withServer(sessionDirectory = "/workspace/other") { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeSessionCommandResult.Failure.SESSION_NOT_VERIFIED,
                OpenCodeSessionCommand.send(
                    connection,
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                ) { first, second ->
                    first == second
                },
            )
            assertEquals(listOf("GET"), requests.map { it.method })
        }

    @Test
    fun transportRejectsStaleCaptureWithoutGetOrPost() = withServer { connection, requests ->
        val target = target(connection)
        assertEquals(
            OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED,
            OpenCodeSessionCommand.send(
                connection,
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { false },
            ) { first, second ->
                first == second
            },
        )
        assertEquals(emptyList<Request>(), requests)
    }

    @Test
    fun transportRejectsTargetThatChangesAfterSessionRead() = withServer { connection, requests ->
        val target = target(connection)
        var checks = 0
        assertEquals(
            OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED,
            OpenCodeSessionCommand.send(
                connection,
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { ++checks == 1 },
            ) { first, second ->
                first == second
            },
        )
        assertEquals(listOf("GET"), requests.map { it.method })
        assertEquals(2, checks)
    }

    @Test
    fun transportMakesOneCommandPostAndDoesNotRetryFailure() =
        withServer(commandStatus = 409) { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeSessionCommandResult.Failure.PROMPT_NOT_CONFIRMED,
                OpenCodeSessionCommand.send(
                    connection,
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                ) { first, second ->
                    first == second
                },
            )
            assertEquals(listOf("GET", "GET", "POST"), requests.map { it.method })
            assertEquals(1, requests.count { it.method == "POST" })
        }

    private data class Request(
        val method: String,
        val body: JsonObject?,
        val path: String,
        val rawQuery: String?,
    )

    private fun target(connection: OpenCodeServerConnection): OpenCodePromptTarget {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        if (!Files.exists(commands.resolve("review.md"))) {
            Files.writeString(commands.resolve("review.md"), "Review $1")
        }
        return OpenCodePromptTarget(
            "native-workspace",
            connection,
            "ses_review",
            directory,
            directory.toString(),
            directory.toString(),
        )
    }

    private fun approval(target: OpenCodePromptTarget) =
        OpenCodeCustomCommandSource.read(target.hostIdentity.toString(), "review")!!.approval(
            target.hostIdentity.toString(),
        )!!

    private fun approved(
        approval: de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval,
    ) = OpenCodeCustomCommandApprovalStore().also { it.approve(approval) }

    private fun withServer(
        commandStatus: Int = 204,
        sessionDirectory: String? = null,
        commandLocationDirectory: String? = null,
        commandNames: List<String> = listOf("review"),
        malformedCommandResponse: Boolean = false,
        test: (OpenCodeServerConnection, List<Request>) -> Unit,
    ) {
        val directory = temp.root.toPath().toRealPath().toString()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<Request>()
        server.createContext("/") { exchange ->
            val text = exchange.requestBody.bufferedReader().use { it.readText() }
            val body = if (text.isBlank()) null else parseJsonObject(text)
            val path = exchange.requestURI.path
            requests +=
                Request(
                    exchange.requestMethod,
                    body,
                    path,
                    exchange.requestURI.rawQuery,
                )
            if (path.endsWith("/api/location/reload")) {
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
                return@createContext
            }
            if (path.endsWith("/api/command")) {
                val bytes =
                    if (malformedCommandResponse) "not-json".toByteArray()
                    else
                        JsonObject()
                            .apply {
                                add(
                                    "location",
                                    JsonObject().apply {
                                        addProperty(
                                            "directory",
                                            commandLocationDirectory ?: directory,
                                        )
                                    },
                                )
                                add(
                                    "data",
                                    com.google.gson.JsonArray().apply {
                                        commandNames.forEach { name ->
                                            add(
                                                JsonObject().apply {
                                                    addProperty("name", name)
                                                    addProperty("description", "fixture")
                                                },
                                            )
                                        }
                                    },
                                )
                            }
                            .toString()
                            .toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            if (exchange.requestMethod == "POST") {
                exchange.sendResponseHeaders(commandStatus, -1)
                exchange.close()
                return@createContext
            }
            val session =
                JsonObject().apply {
                    addProperty("id", "ses_review")
                    addProperty("projectID", "project")
                    add(
                        "location",
                        JsonObject().apply {
                            addProperty("directory", sessionDirectory ?: directory)
                        },
                    )
                }
            val bytes = JsonObject().apply { add("data", session) }.toString().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            test(
                OpenCodeServerConnection(
                    "http://127.0.0.1:${server.address.port}",
                    "pw",
                    "2.6.7",
                    OpenCodeWireProtocol.V2_CLI,
                    1L,
                    0L,
                    locationDirectory = directory,
                    projectID = "project",
                ),
                requests,
            )
        } finally {
            server.stop(0)
        }
    }
}
