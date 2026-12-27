package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandOrigin
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.features.ApprovedCustomCommand
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandService
import de.moritzf.opencodewebpanel.features.OpenCodePromptTarget
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeSessionCommandTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun argumentsCannotIntroduceShellBlocksEvenWithTemplateConfirmation() =
        withServer { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            for (text in
                listOf(
                    "selected text\n!`echo example`",
                    "file:!`example`.md",
                    "!`unfinished",
                    "before\u0000after",
                    "x".repeat(OpenCodeSessionCommand.MAX_ARGUMENT_CHARS + 1),
                )) {
                assertEquals(
                    OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST,
                    sendReview(target, text, approval, store, shellConfirmed = true) { true },
                )
                assertEquals(
                    OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST,
                    OpenCodeSessionCommand.send(
                        target.sources(),
                        target.sessionID,
                        target.directory,
                        "review",
                        text,
                        stillCurrent = { true },
                        isApproved = { true },
                        verifySource = { null },
                        shellConfirmed = true,
                    ) { first, second ->
                        first == second
                    },
                )
            }
            assertEquals(emptyList<Request>(), requests)
            assertEquals(List(5) { "INVALID_REQUEST" }, store.audit.map { it.outcome })
        }

    @Test
    fun markdownShellNeedsConfirmationForEveryInvocation() = withServer { connection, requests ->
        val target = target(connection)
        Files.writeString(
            target.hostIdentity.resolve(".opencode/commands/review.md"),
            "Review !`git show $1`",
        )
        val approval = approval(target)
        val store = approved(approval)
        fun run(confirm: Boolean) =
            sendReview(target, "HEAD", approval, store, shellConfirmed = confirm) { true }
        assertEquals(OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST, run(false))
        assertEquals(emptyList<Request>(), requests)
        assertEquals(OpenCodeCustomCommandSendResult.Sent, run(true))
        assertEquals(OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST, run(false))
        assertEquals(1, requests.count { it.method == "POST" })
        assertEquals(
            OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST,
            OpenCodeSessionCommand.send(
                target.sources(),
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { true },
                isApproved = { true },
                verifySource = { null },
            ) { first, second ->
                first == second
            },
        )
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test
    fun jsonShellIsRecheckedFromTheEffectiveDefinitionBeforePosting() =
        withServer(jsonTemplate = { "Review !\$ARGUMENTS" }) { connection, requests ->
            val target = target(connection)
            val sources = target.sources()
            val command = checkNotNull(sources.read("review"))
            val approval = command.approval(target.hostIdentity.toString())!!
            val store = approved(approval)
            val selected = ApprovedCustomCommand(approval, "tools", command.origin)
            fun run(confirm: Boolean) =
                OpenCodeCustomCommandService.send(
                    target,
                    selected,
                    "`git status`",
                    store,
                    sources,
                    shellConfirmed = confirm,
                ) {
                    true
                }
            assertEquals(OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST, run(false))
            assertFalse(requests.any { it.method == "POST" })
            assertEquals(OpenCodeCustomCommandSendResult.Sent, run(true))
            assertEquals(1, requests.count { it.method == "POST" })
        }

    @Test
    fun approvedServiceRoundTripsRegisteredCommandOnce() = withServer { connection, requests ->
        val target = target(connection)
        val command = OpenCodeCustomCommandSource.read(target.hostIdentity.toString(), "review")!!
        val approval = command.approval(target.hostIdentity.toString())!!
        val store = OpenCodeCustomCommandApprovalStore().also { it.approve(approval) }

        assertEquals(
            OpenCodeCustomCommandSendResult.Sent,
            sendReview(target, "HEAD", approval, store) { true },
        )
        assertEquals(
            listOf(
                "/api/session/ses_review",
                "/api/command",
                "/api/config",
                "/api/session/ses_review",
                "/api/session/ses_review/command",
            ),
            requests.map { it.path },
        )
        assertEquals(requests[1].rawQuery, requests[2].rawQuery)
        assertEquals(1, requests.count { it.method == "POST" })
        assertEquals("review", requests.last().body?.get("name")?.asString)
        assertEquals("HEAD", requests.last().body?.get("text")?.asString)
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
            val arguments = "HEAD private-argument-marker"

            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED,
                sendReview(target, arguments, approval, store) { true },
            )
            store.approve(approval)
            Files.writeString(command.sourcePath, "Changed body $1")
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                sendReview(target, arguments, approval, store) { true },
            )
            assertEquals(emptyList<Request>(), requests)
            assertEquals(
                listOf("APPROVAL_REQUIRED", "SOURCE_CHANGED"),
                store.audit.map { it.outcome },
            )
            // Check every persisted field, including any added to the audit bean later.
            val xml = JDOMUtil.writeElement(XmlSerializer.serialize(store.state))
            assertTrue(xml.contains("APPROVAL_REQUIRED"))
            assertTrue(xml.contains("SOURCE_CHANGED"))
            assertFalse(xml.contains("private-argument-marker"))
            assertFalse(xml.contains(target.sessionID))
            assertFalse(xml.contains(target.hostIdentity.toString()))
            assertFalse(xml.contains(connection.url))
        }

    @Test
    fun serviceStopsForStaleTargetBeforeAnyNetwork() = withServer { connection, requests ->
        val target = target(connection)
        val approval = approval(target)
        val store = approved(approval)
        assertEquals(
            OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
            sendReview(target, "HEAD", approval, store) { false },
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
            sendReview(target, "HEAD", approval, store) { ++checks == 1 },
        )
        assertEquals(2, checks)
        assertEquals(emptyList<Request>(), requests)
        assertEquals(listOf("WORKSPACE_CHANGED"), store.audit.map { it.outcome })
    }

    @Test
    fun exactLocationCommandRegistryIsRequiredBeforePost() = withServer { connection, requests ->
        val target = target(connection)
        assertEquals(
            OpenCodeCustomCommandSendResult.Sent,
            OpenCodeSessionCommand.send(
                target.sources(),
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { true },
                isApproved = { true },
                verifySource = { null },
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
        assertEquals(listOf("GET", "GET", "GET", "GET", "POST"), requests.map { it.method })
    }

    @Test
    fun missingRegisteredCommandStopsBeforePost() =
        withServer(commandNames = emptyList()) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.NOT_DISCOVERED,
                sendReview(target, "HEAD", approval, store) { true },
            )
            assertEquals(listOf("GET", "GET"), requests.map { it.method })
            assertEquals(listOf("NOT_DISCOVERED"), store.audit.map { it.outcome })
        }

    @Test
    fun commandRegistryForAnotherLocationFailsClosedWithoutPost() =
        withServer(commandLocationDirectory = "/workspace/other") { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.COMMAND_CHECK_FAILED,
                OpenCodeSessionCommand.send(
                    target.sources(),
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                    isApproved = { true },
                    verifySource = { error("Unexpected source check") },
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
                OpenCodeCustomCommandSendResult.Failure.COMMAND_CHECK_FAILED,
                OpenCodeSessionCommand.send(
                    target.sources(),
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                    isApproved = { true },
                    verifySource = { error("Unexpected source check") },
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
                sendReview(target, "HEAD", approval, approved(approval)) { true },
            )
            assertEquals(listOf("GET", "GET", "GET", "GET", "POST"), requests.map { it.method })
            assertEquals(1, requests.count { it.method == "POST" })
        }

    @Test
    fun lostResponseDoesNotReplayCommand() =
        withServer(commandStatus = null) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val text = "first line\nÜberprüfung 🌳"
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED,
                sendReview(target, text, approval, approved(approval)) { true },
            )
            assertEquals(listOf("GET", "GET", "GET", "GET", "POST"), requests.map { it.method })
            assertEquals(text, requests.last().body?.get("text")?.asString)
        }

    @Test
    fun localEditsWhileFetchingRegistryStopTheCommand() {
        val source = temp.root.toPath().resolve(".opencode/commands/review.md")
        withServer(beforeRegistryReply = { Files.writeString(source, "New revision") }) {
            connection,
            requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                sendReview(target, "HEAD", approval, store) { true },
            )
            assertEquals(listOf("GET", "GET", "GET", "GET"), requests.map { it.method })
            assertEquals("SOURCE_CHANGED", store.audit.single().outcome)
        }
    }

    @Test
    fun revocationWhileFetchingRegistryStopsTheCommand() {
        val store = OpenCodeCustomCommandApprovalStore()
        val key = OpenCodeCustomCommandSource.locationKey(temp.root.path)!!
        withServer(beforeRegistryReply = { store.revoke(key, "review") }) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            store.approve(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED,
                sendReview(target, "HEAD", approval, store) { true },
            )
            assertEquals(listOf("GET", "GET"), requests.map { it.method })
            assertEquals("APPROVAL_REQUIRED", store.audit.single().outcome)
        }
    }

    @Test
    fun revocationWhileLoadingConfigStopsTheCommand() {
        val store = OpenCodeCustomCommandApprovalStore()
        val key = OpenCodeCustomCommandSource.locationKey(temp.root.path)!!
        withServer(beforeConfigReply = { store.revoke(key, "review") }) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            store.approve(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED,
                sendReview(target, "HEAD", approval, store) { true },
            )
            assertEquals(listOf("GET", "GET", "GET"), requests.map { it.method })
            assertEquals("APPROVAL_REQUIRED", store.audit.single().outcome)
        }
    }

    @Test
    fun confirmationCannotReopenARevokedGlobalRoot() {
        val root = temp.root.toPath().toRealPath()
        val global = Files.createDirectories(root.resolve("global/opencode/commands"))
        val origin =
            OpenCodeCommandOrigin(Files.writeString(global.resolve("review.md"), "Shared"), true)
        val approval =
            OpenCodeCustomCommandSource.readMarkdown("review", origin)!!.approval(root.toString())!!
        withServer { connection, requests ->
            val target = target(connection)
            val selected = ApprovedCustomCommand(approval, "tools", origin)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                OpenCodeCustomCommandService.send(
                    target,
                    selected,
                    "HEAD",
                    approved(approval),
                    target.sources(),
                ) {
                    true
                },
            )
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun newProjectOverrideBetweenRegistryAndConfigCannotUseGlobalApproval() {
        val root = temp.root.toPath().toRealPath()
        val global = Files.createDirectories(root.resolve("global/opencode/commands"))
        val origin =
            OpenCodeCommandOrigin(Files.writeString(global.resolve("review.md"), "Identical"), true)
        val command = OpenCodeCustomCommandSource.readMarkdown("review", origin)!!
        val approval = command.approval(root.toString())!!
        val projectFile = root.resolve(".opencode/commands/review.md")
        val store = approved(approval)
        withServer(
            globalConfig = global.parent,
            beforeConfigReply = { Files.writeString(projectFile, command.source) },
        ) { connection, requests ->
            val target = target(connection)
            Files.delete(projectFile)
            val selected = ApprovedCustomCommand(approval, "tools", origin)
            val sources =
                OpenCodeCommandSources(
                    target.backendId,
                    connection,
                    root,
                    globalConfig = OpenCodeCommandConfig(global.parent),
                )
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                OpenCodeCustomCommandService.send(target, selected, "HEAD", store, sources) {
                    true
                },
            )
            assertEquals(listOf("GET", "GET", "GET", "GET"), requests.map { it.method })
            assertEquals("SOURCE_CHANGED", store.audit.single().outcome)
        }
    }

    @Test
    fun aNewLiteralBackslashAliasDuringPreflightPreventsDispatch() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar != '\\')
        val root = temp.root.toPath().toRealPath()
        val folder = Files.createDirectories(root.resolve(".opencode/commands/team"))
        Files.writeString(folder.resolve("review.md"), "Reviewed")
        val name = "team/review"
        val command = checkNotNull(OpenCodeCustomCommandSource.read(root.toString(), name))
        val approval = checkNotNull(command.approval(root.toString()))
        val selected = ApprovedCustomCommand(approval, "tools", command.origin)
        withServer(
            commandNames = listOf(name),
            beforeConfigReply = {
                Files.writeString(folder.parent.resolve("team\\review.md"), "Other source")
            },
        ) { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                OpenCodeCustomCommandService.send(
                    target,
                    selected,
                    "HEAD",
                    approved(approval),
                    target.sources(),
                ) {
                    true
                },
            )
            assertEquals(listOf("GET", "GET", "GET", "GET"), requests.map { it.method })
        }
    }

    @Test
    fun configDefinitionCanRunOnceAndChangedTemplateNeedsAnotherReview() {
        var template = "Original"
        withServer(jsonTemplate = { template }) { connection, requests ->
            val target = target(connection)
            val sources = OpenCodeCommandSources(target.backendId, connection, target.hostIdentity)
            val command = checkNotNull(sources.read("review"))
            assertFalse(command.origin.markdown)
            val approval = command.approval(target.hostIdentity.toString())!!
            val selected = ApprovedCustomCommand(approval, "tools", command.origin)
            val store = approved(approval)
            fun run() =
                OpenCodeCustomCommandService.send(target, selected, "HEAD", store, sources) { true }
            assertEquals(OpenCodeCustomCommandSendResult.Sent, run())
            template = "New"
            assertEquals(OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED, run())
            assertEquals(1, requests.count { it.method == "POST" })
            assertEquals(listOf("SENT", "SOURCE_CHANGED"), store.audit.map { it.outcome })
        }
    }

    @Test
    fun placementIsCheckedBeforeDiscoveryAndAgainBeforeSending() {
        val metadata = temp.root.toPath().resolve(".opencode/commands/review.ocwp.json")
        withServer(
            beforeRegistryReply = { Files.writeString(metadata, """{"contexts":["tools"]}""") },
        ) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            Files.writeString(metadata, """{"contexts":["editor"]}""")
            fun send(context: String) =
                sendReview(target, "HEAD", approval, store, context) { true }
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
                send(OpenCodeCustomCommandContext.TOOLS),
            )
            assertEquals(emptyList<Request>(), requests)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
                send(OpenCodeCustomCommandContext.EDITOR),
            )
            assertEquals(listOf("GET", "GET", "GET", "GET"), requests.map { it.method })
            assertEquals(
                OpenCodeCustomCommandSendResult.Sent,
                send(OpenCodeCustomCommandContext.TOOLS),
            )
            assertEquals(1, requests.count { it.method == "POST" })
        }
    }

    @Test
    fun unsupportedServerIsReportedBeforeLookingUpCommands() = withServer { connection, requests ->
        val target = target(connection.copy(wireProtocol = OpenCodeWireProtocol.V1_18))
        val approval = approval(target)
        val store = approved(approval)
        assertEquals(
            OpenCodeCustomCommandSendResult.Failure.UNSUPPORTED_SERVER,
            sendReview(target, "HEAD", approval, store) { true },
        )
        assertEquals("UNSUPPORTED_SERVER", store.audit.single().outcome)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun duplicateNamesInRegistryAreAmbiguous() =
        withServer(commandNames = listOf("review", "review")) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.COMMAND_CHECK_FAILED,
                sendReview(target, "HEAD", approval, store) { true },
            )
            assertEquals("COMMAND_CHECK_FAILED", store.audit.single().outcome)
            assertEquals(listOf("GET", "GET"), requests.map { it.method })
        }

    @Test
    fun movingTheSessionDuringCommandDiscoveryStopsThePostEvenWithoutAnEvent() {
        var moved = false
        withServer(
            beforeConfigReply = { moved = true },
            sessionDirectory = { if (moved) "/workspace/other" else null },
        ) { connection, requests ->
            val target = target(connection)
            val approval = approval(target)
            val store = approved(approval)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SESSION_NOT_VERIFIED,
                sendReview(target, "HEAD", approval, store) { true },
            )
            assertEquals("SESSION_NOT_VERIFIED", store.audit.single().outcome)
            assertEquals(2, requests.count { it.path == "/api/session/ses_review" })
            assertFalse(requests.any { it.method == "POST" })
        }
    }

    @Test
    fun finalSessionReadCannotOutliveLocalApprovalSourceOrPlacement() {
        val folder = temp.root.toPath().resolve(".opencode/commands")
        val source = folder.resolve("review.md")
        val sidecar = folder.resolve("review.ocwp.json")
        val store = OpenCodeCustomCommandApprovalStore()
        val key = OpenCodeCustomCommandSource.locationKey(temp.root.path)!!
        fun check(expected: OpenCodeCustomCommandSendResult.Failure, change: () -> Unit) {
            var reads = 0
            withServer(
                sessionDirectory = {
                    if (++reads == 2) change()
                    null
                },
            ) { connection, requests ->
                val target = target(connection)
                Files.writeString(source, "Review $1")
                Files.deleteIfExists(sidecar)
                val approval = approval(target)
                store.approve(approval)
                assertEquals(expected, sendReview(target, "HEAD", approval, store) { true })
                assertFalse(requests.any { it.method == "POST" })
            }
        }
        check(OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED) {
            Files.writeString(source, "Changed")
        }
        check(OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED) {
            Files.writeString(sidecar, """{"hidden":true}""")
        }
        check(OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED) {
            store.revoke(key, "review")
        }
    }

    @Test
    fun transportRejectsStaleSessionWithoutPosting() =
        withServer(sessionDirectory = { "/workspace/other" }) { connection, requests ->
            val target = target(connection)
            assertEquals(
                OpenCodeCustomCommandSendResult.Failure.SESSION_NOT_VERIFIED,
                OpenCodeSessionCommand.send(
                    target.sources(),
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                    isApproved = { true },
                    verifySource = { error("Unexpected source check") },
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
            OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
            OpenCodeSessionCommand.send(
                target.sources(),
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { false },
                isApproved = { true },
                verifySource = { error("Unexpected source check") },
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
            OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
            OpenCodeSessionCommand.send(
                target.sources(),
                target.sessionID,
                target.directory,
                "review",
                "HEAD",
                stillCurrent = { ++checks == 1 },
                isApproved = { true },
                verifySource = { error("Unexpected source check") },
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
                OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED,
                OpenCodeSessionCommand.send(
                    target.sources(),
                    target.sessionID,
                    target.directory,
                    "review",
                    "HEAD",
                    stillCurrent = { true },
                    isApproved = { true },
                    verifySource = { null },
                ) { first, second ->
                    first == second
                },
            )
            assertEquals(listOf("GET", "GET", "GET", "GET", "POST"), requests.map { it.method })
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
            "native:workspace",
            connection,
            "ses_review",
            directory,
            directory.toString(),
        )
    }

    private fun OpenCodePromptTarget.sources() =
        OpenCodeCommandSources(backendId, connection, hostIdentity)

    private fun approval(target: OpenCodePromptTarget) =
        OpenCodeCustomCommandSource.read(target.hostIdentity.toString(), "review")!!.approval(
            target.hostIdentity.toString(),
        )!!

    private fun sendReview(
        target: OpenCodePromptTarget,
        arguments: String,
        approval: OpenCodeCustomCommandApproval,
        store: OpenCodeCustomCommandApprovalStore,
        context: String = OpenCodeCustomCommandContext.TOOLS,
        shellConfirmed: Boolean = false,
        stillCurrent: () -> Boolean,
    ): OpenCodeCustomCommandSendResult {
        val origin =
            OpenCodeCommandOrigin(
                target.hostIdentity.resolve(".opencode/commands/review.md"),
                false,
            )
        return OpenCodeCustomCommandService.send(
            target,
            ApprovedCustomCommand(approval, context, origin),
            arguments,
            store,
            target.sources(),
            shellConfirmed = shellConfirmed,
            stillCurrent = stillCurrent,
        )
    }

    private fun approved(
        approval: OpenCodeCustomCommandApproval,
    ) = OpenCodeCustomCommandApprovalStore().also { it.approve(approval) }

    private fun withServer(
        commandStatus: Int? = 204,
        sessionDirectory: () -> String? = { null },
        commandLocationDirectory: String? = null,
        commandNames: List<String> = listOf("review"),
        malformedCommandResponse: Boolean = false,
        beforeRegistryReply: () -> Unit = {},
        beforeConfigReply: () -> Unit = {},
        globalConfig: java.nio.file.Path? = null,
        jsonTemplate: (() -> String)? = null,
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
            if (path.endsWith("/api/config")) {
                beforeConfigReply()
                fun folder(path: String) =
                    JsonObject().apply {
                        addProperty("type", "directory")
                        addProperty("path", path)
                    }
                val config =
                    com.google.gson.JsonArray().apply {
                        if (globalConfig != null) add(folder(globalConfig.toString()))
                        val root = temp.root.toPath().toRealPath()
                        add(folder(root.resolve(".opencode").toString()))
                        if (jsonTemplate != null)
                            add(
                                JsonObject().apply {
                                    addProperty("type", "document")
                                    addProperty("path", root.resolve("opencode.jsonc").toString())
                                    add(
                                        "info",
                                        JsonObject().apply {
                                            add(
                                                "commands",
                                                JsonObject().apply {
                                                    add(
                                                        "review",
                                                        JsonObject().apply {
                                                            addProperty("template", jsonTemplate())
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                    }
                val bytes = config.toString().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            if (path.endsWith("/api/command")) {
                beforeRegistryReply()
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
                                                JsonObject().apply { addProperty("name", name) },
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
                if (commandStatus != null) exchange.sendResponseHeaders(commandStatus, -1)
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
                            addProperty("directory", sessionDirectory() ?: directory)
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
