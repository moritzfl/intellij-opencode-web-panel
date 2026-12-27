package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class OpenCodeDiffNavigationFallbackTest : HeavyPlatformTestCase() {
    fun testUnrenderablePatchOpensVerifiedFileAtApproximateLine() = checkFallback(sandbox = false)

    fun testFileAndDiffOpenTheSameMountedSourceInsteadOfTheShadowedFile() =
        checkFallback(sandbox = true)

    private fun checkFallback(sandbox: Boolean) {
        val content = createTestProjectStructure()
        val docs = createChildDirectory(content, if (sandbox) "mounted" else "docs")
        val file = createChildData(docs, "validation-limitations.md")
        if (sandbox) createChildData(createChildDirectory(content, "docs"), file.name)
        val text = (1..12).joinToString("\n") { "line $it" } + "\n"
        ApplicationManager.getApplication().runWriteAction { VfsUtil.saveText(file, text) }
        content.refresh(false, true)
        val workspace = content.path
        val response =
            """
            {"data":{
              "type":"assistant","id":"msg_assistant","sessionID":"ses_test",
              "content":[{
                "type":"tool","id":"call_1","name":"edit","sessionID":"ses_test","messageID":"msg_assistant",
                "state":{"status":"completed","metadata":{"files":[{
                  "file":"docs/validation-limitations.md","patch":"@@ -10,1 +10,1 @@",
                  "additions":1,"deletions":1,"status":"modified"
                }]}
              }}]
            }}
            """
                .trimIndent()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/session/ses_test/message/msg_assistant") { exchange ->
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val origin = "http://127.0.0.1:${server.address.port}"
            val connection =
                OpenCodeServerConnection(
                    url = origin,
                    password = "test",
                    version = "2.6.4",
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    generation = 1,
                    startedAtMillis = 0,
                    locationDirectory = workspace,
                    projectID = "project",
                    browserUrl = origin,
                    ownedHostDirectory = workspace,
                    sandboxMounts =
                        if (sandbox) listOf(workspace to workspace, "$workspace/docs" to docs.path)
                        else null,
                )
            val page =
                origin +
                    "/?directory=" +
                    URLEncoder.encode(workspace, StandardCharsets.UTF_8) +
                    "&session=ses_test"
            val requests =
                OpenCodeNavigationRequests(
                    currentUrl = { page },
                    currentConnection = { connection },
                    browserRevision = { 0 },
                    disposed = { false },
                    resolveSession = { _, id ->
                        OpenCodeSessionInfo(
                            title = "Fixture",
                            parentID = null,
                            id = id,
                            directory = workspace,
                            projectID = "project",
                        )
                    },
                )
            val navigation =
                OpenCodeDiffNavigation(
                    project,
                    requests,
                    backend(connection),
                    projectDirectory = { workspace },
                    serverDirectory = { workspace },
                )
            val payload =
                """
                {"messageID":"msg_turn","filePath":"docs/validation-limitations.md","partID":"call_1",
                 "vcsMode":"","frontend":"solid","messageByPart":{"call_1":"msg_assistant"}}
                """
                    .trimIndent()

            navigation.openDiff(payload)

            val editor = awaitEditor(file)
            assertEquals(text, editor.editor.document.text)
            assertEquals(9, editor.editor.caretModel.logicalPosition.line)
            if (sandbox) {
                FileEditorManager.getInstance(project).closeFile(file)
                OpenCodeIdeNavigation(
                        project,
                        requests,
                        backend(connection),
                        { error("Pending settings must not supply a workspace") },
                    )
                    .openFileLinkInIde(
                        OpenCodeServerProtocol.OpenFileLinkPayload(
                            "docs/${file.name}:10",
                            workspace,
                        ),
                    )
                assertEquals(text, awaitEditor(file).editor.document.text)
            }
        } finally {
            server.stop(0)
        }
    }

    private fun awaitEditor(file: VirtualFile): TextEditor {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            val editor =
                FileEditorManager.getInstance(project).getSelectedEditor(file) as? TextEditor
            if (editor != null && editor.editor.caretModel.logicalPosition.line == 9) return editor
            Thread.sleep(20)
        }
        throw AssertionError("Fallback editor did not open at line 10")
    }

    private fun backend(connection: OpenCodeServerConnection): OpenCodeServerBackend {
        val handler = InvocationHandler { _, method, _ ->
            when (method.name) {
                "getBackendId" ->
                    if (connection.sandboxMounts == null) OpenCodeServerBackend.NATIVE_ID
                    else "sbx:fixture"
                "getConnection" -> connection
                "getServerUrl" -> connection.url
                "getBrowserUrl" -> connection.browserUrl
                "getServerPassword" -> connection.password
                "getServerVersion" -> connection.version
                "getWireProtocol" -> connection.wireProtocol
                "getLifecycleState" -> OpenCodeServerLifecycleState.RUNNING
                "getServerGeneration" -> connection.generation
                "getServerGenerationStartedAtMillis" -> connection.startedAtMillis
                "getOwnsProcess",
                "ownsProcess" -> true
                else -> null
            }
        }
        return Proxy.newProxyInstance(
            OpenCodeServerBackend::class.java.classLoader,
            arrayOf(OpenCodeServerBackend::class.java),
            handler,
        ) as OpenCodeServerBackend
    }
}
