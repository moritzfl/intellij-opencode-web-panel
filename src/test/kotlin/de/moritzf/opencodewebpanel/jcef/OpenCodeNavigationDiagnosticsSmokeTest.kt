package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ide.browsers.BrowserLauncher
import com.intellij.ide.browsers.BrowserLauncherAppless
import com.intellij.ide.browsers.WebBrowser
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.JDOMUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.intellij.ui.UiInterceptors
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.util.xmlb.XmlSerializer
import de.moritzf.opencodewebpanel.browser.OpenCodeDocumentStartInjector
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.features.ApprovedCustomCommand
import de.moritzf.opencodewebpanel.features.OpenCodeChatInputService
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandService
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptService
import de.moritzf.opencodewebpanel.features.OpenCodeDisplayedSession
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationMissLog
import de.moritzf.opencodewebpanel.features.OpenCodePromptTargetSnapshot
import de.moritzf.opencodewebpanel.features.OpenCodeRunCustomCommandDialog
import de.moritzf.opencodewebpanel.features.OpenCodeSystemNotifications
import de.moritzf.opencodewebpanel.features.OpenCodeTraceLink
import de.moritzf.opencodewebpanel.features.openCodePopupActions
import de.moritzf.opencodewebpanel.features.openCodeTestEditor
import de.moritzf.opencodewebpanel.features.resolveOpenCodePromptTarget
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeCommandApi
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeNavigationAnalysis
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceConnection
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxExposure
import de.moritzf.opencodewebpanel.server.SbxExtraMount
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxOpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.SbxOpenCodeVersion
import de.moritzf.opencodewebpanel.server.SbxOpencodeConfigOverlay
import de.moritzf.opencodewebpanel.server.SbxProcessRunner
import de.moritzf.opencodewebpanel.server.SbxSandboxAction
import de.moritzf.opencodewebpanel.server.SbxSandboxRecordStore
import de.moritzf.opencodewebpanel.server.SbxSandboxTarget
import de.moritzf.opencodewebpanel.server.SharedOpenCodeServerManager
import de.moritzf.opencodewebpanel.server.objectMember
import de.moritzf.opencodewebpanel.server.stringMember
import de.moritzf.opencodewebpanel.settings.OpenCodeCommandReviewDialog
import de.moritzf.opencodewebpanel.settings.OpenCodeProjectSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.requestOpenCodeSandboxAction
import de.moritzf.opencodewebpanel.settings.submitOpenCodeSandboxAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeAutoAcceptScope
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeBrowserRequestHandler
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeNavigationMissesAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePageLifecycle
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeRestartServerAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import de.moritzf.opencodewebpanel.toolWindow.openCodeGearActions
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.MouseEvent
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JList
import javax.swing.JRadioButton
import javax.swing.JTextArea
import javax.swing.JTextField
import org.cef.handler.CefRequestHandler.TerminationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Full workflow with the shipped SPA, using a loopback fixture unless live inference is requested.
 */
class OpenCodeNavigationDiagnosticsSmokeTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
        private const val EXAMPLE_TRACE =
            "java.lang.IllegalStateException: example\n    at com.example.Main.run(Main.kt:42)"
    }

    private data class IdentifiedProcess(
        val handle: ProcessHandle,
        val startedAt: java.time.Instant,
    ) {
        fun isCurrent(): Boolean = runCatching {
            handle.isAlive && handle.info().startInstant().orElse(null) == startedAt
        }
            .getOrDefault(false)
    }

    private class IsolatedSharedService(
        val launcher: Process,
        val discovery: OpenCodeSharedServiceDiscovery,
    ) {
        @Volatile var endpoint: OpenCodeSharedServiceDiscovery.Endpoint? = null
        @Volatile var launcherIdentity: IdentifiedProcess? = null
        @Volatile var launcherCaptureComplete: Boolean = true
        val owners = ConcurrentLinkedQueue<IdentifiedProcess>()
        val descendants = ConcurrentLinkedQueue<IdentifiedProcess>()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun recordsOnlyOptedInMissesAndRunsOnePrivateSearchConversation() {
        smoke(sandbox = false)
    }

    @Test
    fun explainsSelectionInVerifiedPanelSession() {
        smoke(sandbox = false, withExplainSelection = true)
    }

    @Test
    fun verifiesPermissionScopeBeforeTogglingAutoAccept() {
        smoke(sandbox = false, withPermissions = true)
    }

    @Test
    fun reportsTurnOutcomesAndOpensTheNotifiedConversation() {
        smoke(sandbox = false, withTurnNotifications = true)
    }

    @Test
    fun reportsTurnOutcomesAndOpensTheNotifiedSharedConversation() {
        smoke(sandbox = false, sharedService = true, withTurnNotifications = true)
    }

    @Test
    fun resumesOnlyTheCrashedTurnInThePanelHistory() {
        smoke(sandbox = false, withRecovery = true)
    }

    @Test
    fun repeatedRendererCrashesOfferRetryWithoutRestartingTheServer() {
        smoke(sandbox = false, withRendererCrashes = true)
    }

    @Test
    fun addsSelectionAndFileToTheUnsentDraft() {
        smoke(sandbox = false, withDraft = true)
    }

    @Test
    fun addsSelectionAndFileToTheSharedServiceDraft() {
        smoke(sandbox = false, sharedService = true, withDraft = true)
    }

    @Test
    fun addsSelectionAndFileToTheDisposableSandboxDraft() {
        assumeTrue(
            "Opt in to a disposable sandbox with -PsbxJcef",
            System.getProperty("openCode.sbxJcefTests") == "true",
        )
        smoke(sandbox = true, withDraft = true)
    }

    @Test
    fun explainsStackTraceInVerifiedPanelSession() {
        smoke(sandbox = false, withExplainStackTrace = true)
    }

    @Test
    fun explainsInlineConsoleTraceInVerifiedPanelSession() {
        smoke(sandbox = false, withExplainStackTrace = true, inlineTrace = true)
    }

    @Test
    fun explainsInlineConsoleTraceInSharedServiceSession() {
        smoke(
            sandbox = false,
            sharedService = true,
            withExplainStackTrace = true,
            inlineTrace = true,
        )
    }

    @Test
    fun explainsSelectionInSharedServiceSession() {
        smoke(sandbox = false, sharedService = true, withExplainSelection = true)
    }

    @Test
    fun waitsForRuneEventSubscriptionBeforeOfferingTheConversation() {
        smoke(
            sandbox = false,
            sharedService = true,
            withExplainSelection = true,
            delayRuneEvents = true,
        )
    }

    @Test
    fun explainsStackTraceInSharedServiceSession() {
        smoke(sandbox = false, sharedService = true, withExplainStackTrace = true)
    }

    @Test
    fun executesApprovedProjectCommandAfterSafetyPreflight() {
        smoke(sandbox = false, withApprovedCommand = true)
    }

    @Test
    fun executesApprovedProjectCommandInSharedServiceSession() {
        smoke(sandbox = false, sharedService = true, withApprovedCommand = true)
    }

    @Test
    fun connectsDedicatedServerToIntellijMcp() {
        IntellijMcpTransportLiveTest().withMcpServer { status ->
            smoke(sandbox = false, intellijMcp = status, withExplainSelection = true)
        }
    }

    @Test
    fun connectsSharedServiceToIntellijMcp() {
        IntellijMcpTransportLiveTest().withMcpServer { status ->
            smoke(
                sandbox = false,
                sharedService = true,
                intellijMcp = status,
                withExplainSelection = true,
            )
        }
    }

    @Test
    fun explainsSelectionAndStackTraceWithStreamableMcpInDisposableDockerSandbox() {
        assumeTrue(
            "Opt in to a disposable sandbox with -PsbxJcef",
            System.getProperty("openCode.sbxJcefTests") == "true",
        )
        IntellijMcpTransportLiveTest().withMcpServer { status ->
            val endpoint = status.endpointFor(SbxOpenCodeVersion.V2)
            assumeTrue("Sandbox MCP requires Streamable HTTP", endpoint != null)
            assertEquals("/stream", endpoint!!.rawPath)
            smoke(
                sandbox = true,
                intellijMcp = status,
                withExplainSelection = true,
                withExplainStackTrace = true,
            )
        }
    }

    @Test
    fun executesApprovedProjectCommandInDisposableDockerSandbox() {
        assumeTrue(
            "Opt in to a disposable sandbox with -PsbxJcef",
            System.getProperty("openCode.sbxJcefTests") == "true",
        )
        smoke(sandbox = true, withApprovedCommand = true)
    }

    @Test
    fun executesApprovedGlobalCommandsFromReadOnlySandboxMount() {
        assumeTrue(
            "Opt in to a disposable sandbox with -PsbxJcef",
            System.getProperty("openCode.sbxJcefTests") == "true",
        )
        val home = Path.of(checkNotNull(System.getProperty("openCode.sbxFixtureHome")))
        val config = SbxOpencodeConfigOverlay.hostConfigDir()
        check(home.fileName.toString().startsWith("sbx-xdg-") && config == home.resolve("opencode"))
        // Never populate or mount an existing OpenCode directory.
        Files.createSymbolicLink(config, Files.createDirectory(home.resolve("mounted config")))
        smoke(sandbox = true, withApprovedCommand = true, sharedFixtureConfig = config)
    }

    @Test
    fun runsNavigationDiagnosticsInDisposableDockerSandbox() {
        assumeTrue(
            "Opt in to a disposable sandbox with -PsbxJcef",
            System.getProperty("openCode.sbxJcefTests") == "true",
        )
        smoke(sandbox = true)
    }

    @Test
    fun analyzesAPublicCheckoutWithARealModel() {
        val model = System.getenv("OPENCODE_NAVIGATION_LIVE_MODEL")
        assumeTrue(
            "Opt in with OPENCODE_NAVIGATION_LIVE_MODEL=provider/model",
            !model.isNullOrBlank(),
        )
        smoke(sandbox = false, liveModel = model)
    }

    private fun smoke(
        sandbox: Boolean,
        liveModel: String? = null,
        sharedService: Boolean = false,
        intellijMcp: IntellijMcpServerStartupStatus? = null,
        withExplainSelection: Boolean = false,
        withDraft: Boolean = false,
        withPermissions: Boolean = false,
        withTurnNotifications: Boolean = false,
        withRecovery: Boolean = false,
        withRendererCrashes: Boolean = false,
        withExplainStackTrace: Boolean = false,
        inlineTrace: Boolean = false,
        withApprovedCommand: Boolean = false,
        sharedFixtureConfig: Path? = null,
        delayRuneEvents: Boolean = false,
    ) {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val app = ApplicationManager.getApplication()
        val cli =
            if (sandbox) null
            else
                checkNotNull(
                    System.getenv("OPENCODE_JCEF_EXECUTABLE")
                        ?: OpenCodeServerProtocol.detectExecutablePath(),
                ) {
                    "Install OpenCode or set OPENCODE_JCEF_EXECUTABLE"
                }
        val version = cli?.let { checkNotNull(OpenCodeExecutableProbes.openCode(it).version) }
        val v2 = sandbox || version?.startsWith("2.") == true
        val legacyProvider = version?.startsWith("2.0.") == true
        if (liveModel != null) assertTrue("The live provider check uses OpenCode 2.x", v2)
        if (sharedService) {
            check(!sandbox && liveModel == null) {
                "Shared Service smoke is an isolated fixture-model host lane"
            }
            if (delayRuneEvents)
                assumeTrue("Requires Rune", OpenCodeServerProtocol.isRuneWebUi(version))
            assumeTrue(
                "Shared Service requires OpenCode 2.x from ${OpenCodeSharedServiceDiscovery.MINIMUM_VERSION}",
                OpenCodeSharedServiceDiscovery.supportsPairing(version),
            )
        }
        // The 261 MCP server builds unescaped file: URIs for both projectPath and every open
        // project. Keep spaces in the OpenCode workspace and in the IDE path on other builds.
        val ideName =
            if (intellijMcp != null && ApplicationInfo.getInstance().build.baselineVersion == 261)
                "ide-project"
            else "ide project"
        val ide = temp.newFolder(ideName).toPath().toRealPath()
        val root = temp.newFolder("opencode project").toPath().toRealPath()
        val workspace = root.resolve("app")
        val configuredDirectory = (if (sandbox) root else workspace).toString()
        val publicRepo =
            if (liveModel != null) "https://github.com/moritzfl/intellij-opencode-web-panel"
            else
                when (System.getenv("OPENCODE_NAVIGATION_PUBLIC_REPO_SMOKE")) {
                    "github" -> "https://github.com/moritzfl/intellij-opencode-web-panel"
                    "gitlab" -> "https://gitlab.com/gitlab-org/gitlab"
                    else -> null
                }
        if (liveModel != null) {
            val git = checkNotNull(OpenCodeServerProtocol.detectExecutablePath("git"))
            val clone =
                ProcessBuilder(git, "clone", "-q", "--depth", "1", "$publicRepo.git", "$workspace")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
            if (!clone.waitFor(60, TimeUnit.SECONDS)) {
                clone.destroyForcibly()
                error("Public checkout timed out")
            }
            assertEquals("Public checkout succeeded", 0, clone.exitValue())
        } else {
            Files.createDirectory(workspace)
        }
        if (publicRepo != null && liveModel == null) {
            val git = checkNotNull(OpenCodeServerProtocol.detectExecutablePath("git"))
            for (args in
                listOf(listOf("init", "-q"), listOf("remote", "add", "origin", publicRepo))) {
                val process = ProcessBuilder(listOf(git) + args).directory(root.toFile()).start()
                assertEquals(0, process.waitFor())
            }
        }
        val sbx =
            if (sandbox) checkNotNull(OpenCodeServerProtocol.detectExecutablePath("sbx")) else null
        val sandboxImage =
            System.getenv("OPENCODE_NAVIGATION_SBX_IMAGE")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.also {
                    check(sandbox) {
                        "OPENCODE_NAVIGATION_SBX_IMAGE requires a disposable sandbox lane"
                    }
                    check(SbxCli.openCodeImageProblem(it, SbxOpenCodeVersion.V2) == null) {
                        "Invalid OpenCode 2.x sandbox image"
                    }
                }
        val runtime =
            when {
                sandbox -> "Docker Sandbox"
                sharedService -> "Shared Service"
                else -> "Dedicated Server"
            }
        val guestPort = 41237
        val name = SbxCli.sandboxName(root.toString())
        val docs =
            if (sandbox && withDraft) {
                val host = temp.newFolder("mounted docs").toPath().toRealPath()
                Files.writeString(host.resolve("Mounted.txt"), "Mounted reference\n")
                Files.createSymbolicLink(root.resolve("linked docs"), host)
                // A basename search would find the wrong file.
                Files.writeString(workspace.resolve("Mounted.txt"), "Workspace file\n")
                SbxExtraMount(
                    SbxCli.posixPath(host.toString()),
                    "/home/agent/ocwp-docs",
                    readOnly = true,
                )
            } else null
        var ideTarget: String? = null
        val node = System.getenv("OPENCODE_NAVIGATION_SBX_NODE")
        val guestNode =
            if (sandbox && !node.isNullOrBlank()) {
                val binary = Files.copy(Path.of(node), workspace.resolve("fixture-node"))
                assertTrue(binary.toFile().setExecutable(true))
                "./fixture-node"
            } else "node"
        if (sbx != null) {
            if (withDraft) {
                val home = Path.of(checkNotNull(System.getProperty("openCode.sbxFixtureHome")))
                check(SbxCli.persistDataDir() == home.resolve("panel-data"))
                check(Files.notExists(Path.of(SbxCli.sandboxPersistDataHome(name))))
            }
            assertTrue(
                "fixture sandbox name must be new",
                sandboxInventory(sbx, root).none { it.name == name },
            )
            checkNotNull(
                SbxLaunchSpec.persist(
                    SbxLaunchSpec.defaults(root.toString())
                        .copy(
                            useSandbox = true,
                            openCodeVersion = SbxOpenCodeVersion.V2,
                            openCodeImage = sandboxImage,
                            workingDirectory = "./app",
                            extraMounts = listOfNotNull(docs?.copy(hostPath = "./linked docs")),
                            enableIntellijMcp = intellijMcp != null,
                            shareHostOpencodeConfig = sharedFixtureConfig != null,
                            protectSandboxFiles = false,
                            persistSandboxSessions = withDraft,
                        ),
                ),
            )
            Files.writeString(
                workspace.resolve("opencode.json"),
                modelConfig(v2 = true, port = guestPort),
            )
        }
        val reference =
            if (liveModel == null) "sample.Widget"
            else "de.moritzf.opencodewebpanel.server.OpenCodeStartupProgressTracker"
        val existingFile = if (liveModel == null) "src/Main.kt" else "README.md"
        val expectedMatch =
            if (liveModel == null) "src/Other.kt:2"
            else {
                val relative =
                    "src/main/kotlin/de/moritzf/opencodewebpanel/server/OpenCodeStartupProgress.kt"
                val index =
                    Files.readAllLines(workspace.resolve(relative)).indexOfFirst {
                        it.startsWith("internal class OpenCodeStartupProgressTracker(")
                    }
                check(index >= 0) {
                    "Update the live fixture to a declaration in the public checkout"
                }
                "$relative:${index + 1}"
            }
        val markdownSample = "Fixture text\n!`echo example`\n"
        val projectCommandName = "approved_command"
        val globalSample =
            "---\ndescription: Yes\n---\nGLOBAL COMMAND FIXTURE !`echo fixture-output`\n"
        var fixtureGlobal: Path? = null
        fun addGlobalCommands(config: Path) {
            if (!withApprovedCommand) return
            fixtureGlobal = config.toAbsolutePath().normalize()
            val commands = Files.createDirectories(config.resolve("commands"))
            Files.writeString(commands.resolve("$projectCommandName.md"), "Shadowed by the project")
            // Both lack a description. OpenCode skips the invalid project definition and keeps
            // the global one, but the registry cannot tell the IDE that it fell back.
            Files.writeString(commands.resolve("ambiguous.md"), "Global fallback")
            Files.writeString(
                workspace.resolve(".opencode/commands/ambiguous.md"),
                "---\nsubagent: yes\n---\nSkipped project definition",
            )
            // js-yaml reads this unquoted value as a sequence followed by another key.
            Files.writeString(
                commands.resolve("tagged.md"),
                "---\ndescription: '[Team] Review: code'\n---\nGlobal fallback",
            )
            Files.writeString(
                workspace.resolve(".opencode/commands/tagged.md"),
                "---\ndescription: [Team] Review: code\n---\nSkipped project definition",
            )
            Files.writeString(
                Files.createDirectories(commands.resolve("team")).resolve("global.md"),
                globalSample,
            )
            if (java.io.File.separatorChar != '\\') {
                Files.writeString(commands.resolve("team/other.md"), "Global")
                Files.writeString(
                    workspace.resolve(".opencode/commands/team\\other.md"),
                    "Project override with the same registered name",
                )
            }
            Files.writeString(
                commands.resolve("team/global.ocwp.json"),
                """{"contexts":["tools"]}""",
            )
            val sharedMcp =
                if (config == sharedFixtureConfig) {
                    // Disabled endpoints exercise the guest's own schema migration without traffic.
                    Files.writeString(config.resolve("fixture-header.txt"), "shared fixture")
                    Files.writeString(
                        workspace.resolve(".opencode/opencode.jsonc"),
                        """{"mcp":{"servers":{"custom":{"type":"remote","url":"https://example.invalid/project","disabled":true}}}}""",
                    )
                    Files.writeString(
                        config.resolve("opencode.json"),
                        """
                        {"mcp":{
                          "flat":{"type":"remote","url":"http://localhost:9001/mcp","enabled":false},
                          "custom":{"type":"remote","url":"http://localhost:9004/mcp","enabled":false,"headers":{"X-Old":"old"}},
                          "servers":{"docs":{"type":"remote","url":"http://localhost:9002/mcp","disabled":true,"headers":{"X-Old":"old"}}}
                        }}
                        """
                            .trimIndent(),
                    )
                    ""","mcp":{"servers":{"docs":{"type":"remote","url":"http://localhost:9003/mcp","disabled":true,"headers":{"X-New":"{file:./fixture-header.txt}"}}}}"""
                } else ""
            Files.writeString(
                config.resolve("opencode.jsonc"),
                """{"commands":{"from-config":{"template":"JSON COMMAND FIXTURE"}}$sharedMcp}""",
            )
        }
        if (liveModel == null) {
            Files.createDirectories(workspace.resolve("src"))
            Files.writeString(workspace.resolve("src/Main.kt"), "fun main() = Unit\n")
            Files.writeString(workspace.resolve("src/Other.kt"), "package sample\nclass Widget\n")
            if (withExplainSelection) {
                Files.writeString(workspace.resolve("README.md"), "```text\n$EXAMPLE_TRACE\n```\n")
                Files.writeString(workspace.resolve("failure.log"), "$EXAMPLE_TRACE\n")
            }
            if (withDraft)
                Files.writeString(workspace.resolve("src/100%20 #.kt"), "package sample\n")
            if (withApprovedCommand) {
                val commands = Files.createDirectories(workspace.resolve(".opencode/commands"))
                Files.writeString(
                    commands.resolve("$projectCommandName.md"),
                    "---\ndescription: approved fixture\n---\nCUSTOM COMMAND FIXTURE \$ARGUMENTS\n",
                )
                Files.writeString(
                    commands.resolve("$projectCommandName.ocwp.json"),
                    """{"contexts":["tools","editor-markdown","vcs-history"]}""",
                )
                Files.writeString(workspace.resolve("README.md"), markdownSample)
            }
        }

        // Only the IDE project has this file. The model learns its name from an MCP tool result.
        val mcpMarker =
            if (intellijMcp == null) null
            else {
                val folder = Files.createDirectory(ide.resolve("mcp-fixture"))
                Files.createTempFile(folder, "ocwp-ide-", ".txt").fileName.toString()
            }
        val modelScript = workspace.resolve("model.mjs")
        if (liveModel == null) {
            checkNotNull(javaClass.getResourceAsStream("/jcef/navigation-model.mjs")).use {
                Files.copy(it, modelScript, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val modelLog = temp.newFile("model.log").toPath()
        fun startModel(command: List<String>) =
            ProcessBuilder(if (mcpMarker == null) command else command + ide.toString())
                .apply {
                    // The local Node fixture needs no provider credentials or user Node options.
                    // sbx authenticates on the host and runs Node inside the disposable VM.
                    if (!sandbox) {
                        environment().keys.removeIf {
                            !it.equals("PATH", true) && !it.equals("SystemRoot", true)
                        }
                    }
                }
                .redirectErrorStream(true)
                .redirectOutput(modelLog.toFile())
                .start()
        fun modelPort(model: Process): Int {
            var port: Int? = null
            await("local model") {
                val output = Files.readString(modelLog)
                assertTrue("Local model exited before reporting its port", model.isAlive)
                port = Regex("fixture port=(\\d+)").find(output)?.groupValues?.get(1)?.toInt()
                port != null
            }
            return checkNotNull(port)
        }
        var model =
            if (sandbox || liveModel != null) null
            else startModel(listOf("node", modelScript.toString(), "0"))
        val sharedServices = ConcurrentLinkedQueue<IsolatedSharedService>()
        var sharedRegistry: OpenCodeServerBackendRegistry? = null
        var primaryFailure: Throwable? = null
        fun descendantHandles(process: Process): List<ProcessHandle>? = runCatching {
            process.toHandle().descendants().use { it.toList() }
        }
            .getOrNull()

        fun identify(handle: ProcessHandle): IdentifiedProcess? = runCatching {
            val startedAt = handle.info().startInstant().orElse(null) ?: return@runCatching null
            IdentifiedProcess(handle, startedAt).takeIf { it.isCurrent() }
        }
            .getOrNull()

        fun captureDescendants(
            fixture: IsolatedSharedService,
            additionalOwners: List<IdentifiedProcess> = emptyList(),
        ): Boolean {
            if (additionalOwners.any { !it.isCurrent() }) return false
            val owners = (fixture.owners + additionalOwners).filter { it.isCurrent() }
            val ownerCaptured = mutableListOf<IdentifiedProcess>()
            for (owner in owners) {
                val children =
                    runCatching { owner.handle.descendants().use { it.toList() } }.getOrNull()
                        ?: return false
                for (child in children) {
                    val identity = identify(child)
                    if (identity == null && child.isAlive) return false
                    identity?.let(ownerCaptured::add)
                }
            }
            if (owners.any { !it.isCurrent() }) return false
            fixture.descendants.addAll(ownerCaptured)

            val launcherIdentity = fixture.launcherIdentity
            if (launcherIdentity == null || !launcherIdentity.isCurrent()) {
                fixture.launcherCaptureComplete = false
                return true
            }
            val launcherCaptured = mutableListOf<IdentifiedProcess>()
            val launcherChildren = descendantHandles(fixture.launcher)
            if (launcherChildren == null) {
                fixture.launcherCaptureComplete = false
                return true
            }
            for (child in launcherChildren) {
                val identity = identify(child)
                if (identity == null && child.isAlive) {
                    fixture.launcherCaptureComplete = false
                    return true
                }
                identity?.let(launcherCaptured::add)
            }
            if (!launcherIdentity.isCurrent()) {
                fixture.launcherCaptureComplete = false
                return true
            }
            fixture.descendants.addAll(launcherCaptured)
            fixture.launcherCaptureComplete = true
            return true
        }

        fun sameEndpoint(
            first: OpenCodeSharedServiceDiscovery.Endpoint,
            second: OpenCodeSharedServiceDiscovery.Endpoint,
        ) =
            first.instance == second.instance &&
                first.pid == second.pid &&
                first.url == second.url &&
                first.version == second.version

        fun verifiedEndpoint(
            fixture: IsolatedSharedService,
        ): OpenCodeSharedServiceDiscovery.Endpoint? {
            val first =
                runCatching { fixture.discovery.discover(fixture.endpoint) }.getOrNull()
                    ?: return null
            val firstOwner =
                identify(ProcessHandle.of(first.pid).orElse(null) ?: return null) ?: return null
            val second =
                runCatching { fixture.discovery.discover(first) }.getOrNull() ?: return null
            if (!sameEndpoint(first, second)) return null
            val secondOwner =
                identify(ProcessHandle.of(second.pid).orElse(null) ?: return null) ?: return null
            if (firstOwner.startedAt != secondOwner.startedAt) return null
            if (!captureDescendants(fixture, listOf(firstOwner, secondOwner))) return null
            fixture.endpoint = second
            fixture.owners.add(secondOwner)
            return second
        }

        fun awaitExit(identity: IdentifiedProcess, deadlineNanos: Long) {
            if (!identity.isCurrent()) return
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining > 0) {
                runCatching { identity.handle.onExit().get(remaining, TimeUnit.NANOSECONDS) }
            }
        }

        fun destroyCaptured(
            fixture: IsolatedSharedService,
            captured: List<IdentifiedProcess>,
            destroyLauncher: Boolean,
        ) {
            fun launcherAlive() =
                destroyLauncher &&
                    fixture.launcher.isAlive &&
                    fixture.launcherIdentity?.isCurrent() == true
            captured
                .filter { it.isCurrent() }
                .forEach { identity -> runCatching { identity.handle.destroy() } }
            if (launcherAlive()) fixture.launcher.destroy()
            val gracefulDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            captured.forEach { awaitExit(it, gracefulDeadline) }
            if (launcherAlive()) {
                val remaining = gracefulDeadline - System.nanoTime()
                if (remaining > 0) {
                    runCatching { fixture.launcher.waitFor(remaining, TimeUnit.NANOSECONDS) }
                }
            }
            captured
                .filter { it.isCurrent() }
                .forEach { identity -> runCatching { identity.handle.destroyForcibly() } }
            if (launcherAlive()) fixture.launcher.destroyForcibly()
            val forceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            captured.forEach { awaitExit(it, forceDeadline) }
            if (launcherAlive()) {
                val remaining = forceDeadline - System.nanoTime()
                if (remaining > 0) {
                    runCatching { fixture.launcher.waitFor(remaining, TimeUnit.NANOSECONDS) }
                }
            }
        }
        try {
            if (sharedFixtureConfig != null) {
                check(sandbox && withApprovedCommand)
                addGlobalCommands(sharedFixtureConfig)
            }
            if (sandbox && (sharedFixtureConfig != null || intellijMcp != null || docs != null)) {
                val spec = checkNotNull(SbxLaunchSpec.load(root.toString()))
                val exposure = SbxExposure.of(spec, root.toString())
                if (intellijMcp != null) {
                    val endpoint = checkNotNull(intellijMcp.endpointFor(spec.openCodeVersion))
                    assertTrue(exposure.items.single().startsWith("IntelliJ MCP:"))
                    assertTrue(exposure.items.single().contains("localhost:${endpoint.port} "))
                    ideTarget = "localhost:${endpoint.port}"
                } else if (docs != null) {
                    assertEquals(
                        listOf("Host path mounted read-only: ${docs.hostPath}"),
                        exposure.items,
                    )
                } else {
                    val path =
                        SbxCli.posixPath(checkNotNull(sharedFixtureConfig).toRealPath().toString())
                    assertEquals(
                        listOf("Host OpenCode config shared read-only: $path"),
                        exposure.items,
                    )
                }
                SbxSandboxRecordStore.getInstance()
                    .acknowledgeExposure(root.toString(), exposure.fingerprint)
            }
            val settings =
                OpenCodeSettingsState().apply {
                    useSharedService = sharedService
                    if (sharedService) autoStartSharedService = false
                    if (cli != null) {
                        binaryMode = OpenCodeBinaryMode.CUSTOM.name
                        fun configureHost(directory: Path) {
                            intellijMcp?.configureFixtureHost(directory, checkNotNull(version))
                            addGlobalCommands(directory)
                        }
                        val config =
                            if (liveModel == null)
                                modelConfig(
                                    v2,
                                    modelPort(checkNotNull(model)),
                                    legacyProvider,
                                    withPermissions,
                                )
                            else liveModelConfig(liveModel)
                        if (sharedService) {
                            val serviceRoot =
                                temp.newFolder("isolated shared service").toPath().toRealPath()
                            val serviceConfig = serviceRoot.resolve("config/opencode/service.json")
                            val registration = serviceRoot.resolve("state/opencode/service.json")
                            Files.createDirectories(serviceConfig.parent)
                            Files.writeString(
                                serviceConfig,
                                """{"port":${ServerSocket(0).use { it.localPort }}}""",
                            )
                            Files.writeString(
                                serviceConfig.parent.resolve("opencode.json"),
                                config,
                            )
                            configureHost(serviceConfig.parent)
                            val discovery =
                                OpenCodeSharedServiceDiscovery(
                                    registration,
                                    serviceConfig,
                                    launch = {
                                        error("Fixture service must be started by the test")
                                    },
                                )
                            val launcher =
                                startIsolatedService(
                                    OpenCodeServerProtocol.sharedServiceProcessBuilder(cli),
                                    serviceRoot,
                                    mapOf("FIXTURE_KEY" to "fixture-key"),
                                    disableProjectConfig = !withApprovedCommand,
                                )
                            val fixture = IsolatedSharedService(launcher, discovery)
                            sharedServices.add(fixture)
                            fixture.launcherIdentity = identify(launcher.toHandle())
                            OpenCodeJcefTestHelper.awaitCondition(
                                "isolated Shared Service ready",
                                30,
                            ) {
                                verifiedEndpoint(fixture) != null
                            }
                            sharedRegistry =
                                OpenCodeServerBackendRegistry(
                                    OpenCodeSharedServiceConnection(discovery),
                                )
                            binaryPath = cli
                        } else {
                            val serverRoot = temp.newFolder("isolated server").toPath()
                            binaryPath =
                                isolatedNavigationLauncher(
                                        cli,
                                        serverRoot,
                                        config,
                                        liveModel,
                                        disableProjectConfig = !withApprovedCommand,
                                    )
                                    .toString()
                            configureHost(serverRoot.resolve("config/opencode"))
                        }
                    }
                    waitForIntellijMcpServer = intellijMcp != null
                    enableServerLogs = sandbox && withDraft
                    notifyOpenCodeUpdates = false
                    enableSystemNotifications = withPermissions || withTurnNotifications
                }
            app.replaceService(OpenCodeSettingsState::class.java, settings, disposable.disposable)
            sharedRegistry?.let {
                app.replaceService(
                    OpenCodeServerBackendRegistry::class.java,
                    it,
                    disposable.disposable,
                )
            }
            val contact = AtomicReference<String>()
            app.replaceService(
                BrowserLauncher::class.java,
                object : BrowserLauncherAppless() {
                    override fun open(url: String) {
                        contact.set(url)
                    }

                    override fun browse(url: String, browser: WebBrowser?, project: Project?) {
                        contact.set(url)
                    }
                },
                disposable.disposable,
            )
            val projects = ProjectManagerEx.getInstanceEx()
            val project =
                checkNotNull(
                    projects.newProject(
                        ide,
                        OpenProjectTask.build().withProjectName("Navigation smoke"),
                    ),
                )
            project.putUserData(ProjectImpl.RUN_START_UP_ACTIVITIES, false)
            TrustedProjects.setProjectTrusted(project, true)
            OpenCodeProjectSettingsState.getInstance(project).apply {
                projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
                openCodeProjectDirectory = configuredDirectory
            }
            projects.openProject(ide, OpenProjectTask.build().withProject(project))
            val backend = OpenCodeServerBackendRegistry.getInstance().backendFor(project)
            val projectFixtures = Disposer.newDisposable(disposable.disposable)
            val consoles = mutableListOf<ConsoleViewImpl>()
            fun fixtureConsole() =
                ConsoleViewImpl(project, true).also {
                    Disposer.register(projectFixtures, it)
                    consoles += it
                }
            fixtureGlobal
                ?.takeUnless { sandbox }
                ?.let { config ->
                    // The CLI runs with an isolated XDG_CONFIG_HOME. Never consult real user
                    // commands.
                    project.replaceService(
                        OpenCodeProjectRuntime::class.java,
                        OpenCodeProjectRuntime(project, { config }) { backend },
                        projectFixtures,
                    )
                }
            var frame: JFrame? = null
            try {
                val controller = OpenCodePanelController.getInstance(project)
                val draftWarnings = AtomicInteger()
                app.invokeAndWait {
                    if (withDraft) {
                        project.messageBus
                            .connect(projectFixtures)
                            .subscribe(
                                Notifications.TOPIC,
                                object : Notifications {
                                    override fun notify(notification: Notification) {
                                        if (notification.title == "Add to OpenCode Chat")
                                            draftWarnings.incrementAndGet()
                                    }
                                },
                            )
                        OpenCodeChatInputService.getInstance(project).prepareDraft(project) {
                            listOf("Initial unsent context")
                        }
                    }
                    controller.ensurePanel()
                    frame =
                        JFrame("Navigation diagnostics smoke").apply {
                            glassPane = com.intellij.openapi.wm.impl.IdeGlassPaneImpl(rootPane)
                            setSize(850, 650)
                            add(controller.toolWindowComponent)
                            isVisible = true
                        }
                }
                await("production OpenCode backend") {
                    assertEquals(null, backend.startFailureDetail())
                    backend.getConnection()?.version != null
                }
                val connection = checkNotNull(backend.getConnection())
                assertEquals(v2, connection.wireProtocol == OpenCodeWireProtocol.V2_CLI)
                if (!sharedService)
                    assertEquals(workspace.toString(), connection.ownedHostDirectory)
                val serverWorkspace =
                    if (sandbox) SbxCli.guestBindPath(workspace.toString())
                    else workspace.toString()
                if (v2)
                    assertTrue(
                        "The backend did not resolve the working directory at startup",
                        connection.locationDirectory == serverWorkspace,
                    )
                if (sbx != null) {
                    if (node.isNullOrBlank()) provisionGuestNode(sbx, name, root)
                    val guestModel =
                        startModel(
                            listOf(
                                sbx,
                                "exec",
                                "-w",
                                serverWorkspace,
                                name,
                                guestNode,
                                "model.mjs",
                                guestPort.toString(),
                            ),
                        )
                    model = guestModel
                    assertEquals(guestPort, modelPort(guestModel))
                }
                if (sharedFixtureConfig != null) {
                    val directory = URLEncoder.encode(serverWorkspace, StandardCharsets.UTF_8)
                    val entries =
                        api(connection, "/api/config?location[directory]=$directory").asJsonArray
                    fun effective(name: String): JsonObject =
                        entries
                            .mapNotNull {
                                it.asJsonObject
                                    .objectMember("info")
                                    ?.objectMember("mcp")
                                    ?.objectMember("servers")
                                    ?.objectMember(name)
                            }
                            .last()
                    val flat = effective("flat")
                    val docs = effective("docs")
                    assertEquals("http://host.docker.internal:9001/mcp", flat.stringMember("url"))
                    assertEquals("http://host.docker.internal:9003/mcp", docs.stringMember("url"))
                    assertTrue(flat.get("disabled").asBoolean && docs.get("disabled").asBoolean)
                    assertEquals(setOf("X-New"), docs.getAsJsonObject("headers").keySet())
                    val custom = effective("custom")
                    assertEquals("https://example.invalid/project", custom.stringMember("url"))
                    assertFalse(custom.has("headers"))
                    assertEquals(
                        "shared fixture",
                        docs.getAsJsonObject("headers").stringMember("X-New"),
                    )
                }
                if (intellijMcp != null) {
                    if (sandbox)
                        assertEquals(
                            1,
                            sandboxMcpRules(checkNotNull(sbx), root, name, checkNotNull(ideTarget))
                                .size,
                        )
                    val directory = URLEncoder.encode(serverWorkspace, StandardCharsets.UTF_8)
                    OpenCodeJcefTestHelper.awaitCondition(
                        "$runtime IntelliJ MCP connected after tools/list",
                        60,
                    ) {
                        if (!v2) {
                            val response = api(connection, "/mcp?directory=$directory").asJsonObject
                            return@awaitCondition response
                                .objectMember("idea")
                                ?.stringMember("status") == "connected"
                        }
                        val response =
                            api(connection, "/api/mcp?location[directory]=$directory").asJsonObject
                        val locationMatches =
                            response.getAsJsonObject("location")?.get("directory")?.asString ==
                                serverWorkspace
                        locationMatches &&
                            response.getAsJsonArray("data").any { element ->
                                val server = element.asJsonObject
                                server.get("name")?.asString == "idea" &&
                                    server.getAsJsonObject("status")?.get("status")?.asString ==
                                        "connected"
                            }
                    }
                    println(
                        "$runtime IntelliJ MCP connected after tools/list: OpenCode ${connection.version}, ${intellijMcp.endpoint?.rawPath}",
                    )
                }
                val content = checkNotNull(controller.content())
                fun field(name: String, panel: OpenCodeWebToolWindowContent = content) =
                    OpenCodeWebToolWindowContent::class
                        .java
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .get(panel)
                val browser =
                    OpenCodeJcefTestHelper.awaitPanelBrowser(content, connection.browserUrl)
                val lifecycle = field("pageLifecycle") as OpenCodePageLifecycle
                if (withRendererCrashes) {
                    // Deliver the native termination callback without killing a shared CEF process.
                    fun terminate(panel: OpenCodeWebToolWindowContent) {
                        val handler =
                            field("requestHandler", panel) as OpenCodeBrowserRequestHandler
                        val cef = (field("browser", panel) as JBCefBrowser).cefBrowser
                        handler.onRenderProcessTerminated(
                            cef,
                            TerminationStatus.TS_PROCESS_CRASHED,
                            1,
                            null,
                        )
                    }
                    val document = lifecycle.documentRevision
                    val prompt = lifecycle.promptRevision
                    terminate(content)
                    assertTrue(lifecycle.documentRevision > document)
                    assertTrue(lifecycle.promptRevision > prompt)
                    assertFalse(lifecycle.loadSucceeded)
                    await("automatic renderer replacement") {
                        controller.content()?.let { it !== content } == true
                    }
                    val successor = checkNotNull(controller.content())
                    terminate(successor)
                    await("second termination handled") { !controller.isCurrent(successor) }
                    app.invokeAndWait {
                        assertNull(
                            "Repeated renderer failure must stop automatic replacement",
                            controller.content(),
                        )
                        val retry = controller.preferredFocus() as JButton
                        assertEquals("Retry", retry.text)
                        retry.doClick(0)
                    }
                    await("manual renderer retry") { controller.content() != null }
                    val retried =
                        OpenCodeJcefTestHelper.awaitPanelBrowser(
                            checkNotNull(controller.content()),
                            connection.browserUrl,
                        )
                    await("working OpenCode page after Retry") {
                        js(
                            retried,
                            "document.readyState === 'complete' && !!window.__opencodeIntellijRendererHeartbeatInstalled",
                        ) == "true"
                    }
                    assertTrue(connection.sameProcess(backend.getConnection()))
                    return
                }
                if (withDraft) {
                    val chat = OpenCodeChatInputService.getInstance(project)
                    val snapshot =
                        """(() => {
                            const rune = document.querySelector('textarea[enterkeyhint=send]');
                            const solid = document.querySelector('main [contenteditable=true]');
                            const id = new URLSearchParams(location.search).get('draftId');
                            const tabs = id && JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs') || '[]');
                            return {home: !!document.querySelector('main [data-action=home-new-session]'),
                                draft: location.pathname === '/new-session' || !!rune,
                                composer: !!(rune || solid), focused: document.activeElement === (rune || solid),
                                tracked: !!window.__ocwpDraftActivity,
                                tabs: tabs?.length, matching: tabs?.filter(t => t.draftID === id).length,
                                result: window.__ocwpLastDraft?.result,
                                inserted: (rune?.value ?? solid?.textContent) === 'Initial unsent context'};
                        })()"""
                    try {
                        OpenCodeJcefTestHelper.awaitCondition("initial unsent project draft", 25) {
                            chat.queuedCount() == 0 && js(browser, "$snapshot.inserted") == "true"
                        }
                    } catch (error: AssertionError) {
                        throw AssertionError(
                            "${error.message}; queued=${chat.queuedCount()} warnings=$draftWarnings state=" +
                                OpenCodeJcefTestHelper.diagnosticSnapshot(browser, snapshot),
                            error,
                        )
                    }
                    assertNull(OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url))
                }
                val query =
                    "?directory=" + URLEncoder.encode(serverWorkspace, StandardCharsets.UTF_8)
                val base = if (v2) "/api/session" else "/session"
                fun createSession(
                    title: String,
                    directory: String,
                    parentID: String? = null,
                ): String {
                    val body =
                        JsonObject().apply {
                            addProperty("title", title)
                            if (parentID != null) addProperty("parentID", parentID)
                            else if (v2)
                                add(
                                    "location",
                                    JsonObject().apply { addProperty("directory", directory) },
                                )
                            if (liveModel != null) {
                                add(
                                    "permissions",
                                    JsonParser.parseString(
                                        """[{"action":"*","resource":"*","effect":"deny"}]""",
                                    ),
                                )
                            }
                        }
                    val path =
                        if (v2) base
                        else
                            "$base?directory=" +
                                URLEncoder.encode(directory, StandardCharsets.UTF_8)
                    val seed = api(connection, path, body)
                    val session =
                        checkNotNull(
                            OpenCodeSessionApi.parseSessionInfo(
                                seed.toString(),
                                connection.wireProtocol,
                            ),
                        )
                    assertEquals(directory, session.directory)
                    assertEquals(parentID, session.parentID)
                    return session.id
                }
                val turnNotifications =
                    if (withTurnNotifications) OpenCodeNotificationFixture(project, projectFixtures)
                    else null
                val originalId = createSession("Original conversation", serverWorkspace)
                val text =
                    if (docs != null) "Render navigation fixture with mounted docs"
                    else if (liveModel == null) "Render navigation fixture"
                    else
                        "Reply with the following Markdown, exactly as written, without fences or commentary:\n\n" +
                            "[Existing file]($existingFile) · [Logging off](src/DisabledMiss.kt) · " +
                            "[Missing file](src/MissingFile.kt)\n\nClass reference: `$reference`."
                val prompt =
                    if (v2) JsonObject().apply { addProperty("text", text) }
                    else
                        JsonParser.parseString("""{"parts":[{"type":"text","text":"$text"}]}""")
                            .asJsonObject
                api(
                    connection,
                    "$base/$originalId/" + if (v2) "prompt" else "prompt_async$query",
                    prompt,
                )
                var fixtureReply = ""
                try {
                    await("fixture model Markdown") {
                        val messages =
                            api(connection, "$base/$originalId/message" + if (v2) "" else query)
                        fixtureReply = assistantText(messages)
                        fixtureReply.contains("[Missing file](src/MissingFile.kt)")
                    }
                } catch (error: AssertionError) {
                    // A live provider's reply and tool results must stay out of test artifacts.
                    throw AssertionError(
                        "Missing fixture Markdown; reply length=${fixtureReply.length}, local model alive=${model?.isAlive}",
                        error,
                    )
                }
                if (mcpMarker != null) {
                    val invocation =
                        Files.readAllLines(modelLog).filter {
                            it.startsWith("MCP directory listing via ")
                        }
                    assertEquals("$runtime MCP directory listing count", 1, invocation.size)
                    assertTrue(
                        "$runtime MCP did not list the IDE-only file",
                        fixtureReply.contains("IDE tool result: $mcpMarker"),
                    )
                    val tool = invocation.single().substringAfter("via ")
                    assertTrue(
                        "Unexpected MCP fixture tool",
                        tool in setOf("execute", "idea_list_directory_tree"),
                    )
                    println("$runtime IntelliJ MCP listed the IDE-only file via $tool")
                }
                // The transcript can arrive before the notification worker finishes its checks.
                // Consume this first completion while the panel is still on Home.
                if (turnNotifications != null) {
                    val initial =
                        turnNotifications.nextTurn("Response ready", NotificationType.INFORMATION)
                    assertEquals("Original conversation", initial.content)
                }
                if (delayRuneEvents) holdRuneEvents(browser)
                fun openSession(id: String, server: OpenCodeServerConnection = connection) =
                    app.invokeAndWait {
                        OpenCodeWebToolWindowContent::class
                            .java
                            .getDeclaredMethod(
                                "loadProjectPageAt",
                                OpenCodeServerConnection::class.java,
                                String::class.java,
                            )
                            .apply { isAccessible = true }
                            .invoke(content, server, id)
                    }
                openSession(originalId)
                val conversationAction =
                    withExplainSelection ||
                        withExplainStackTrace ||
                        withApprovedCommand ||
                        withPermissions ||
                        withTurnNotifications ||
                        withRecovery ||
                        withDraft
                val runeUi = OpenCodeServerProtocol.isRuneWebUi(connection.version)
                val navigationReady =
                    if (runeUi)
                        "!!window.__opencodeIntellijRuneLinkHandlers?.file && !!window.__opencodeIntellijRuneLinkHandlers?.code"
                    else "!!window.__opencodeIntellijCodeNavInstalled"
                val documentReady =
                    when {
                        !conversationAction && runeUi ->
                            "$navigationReady && !!document.querySelector('[data-rune-a11y] a[aria-description=\"src/MissingFile.kt\"]')"
                        !conversationAction ->
                            "!!document.querySelector('[data-component=markdown] code') && $navigationReady"
                        runeUi ->
                            "!!document.getElementById('scroll-$originalId') && !!document.querySelector('#composer')"
                        else -> "!!document.querySelector('[data-component=markdown]')"
                    }
                fun onOriginalRoute() =
                    OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) == originalId
                fun browserSize(): String {
                    var size = ""
                    app.invokeAndWait {
                        fun java.awt.Component.dimensions() = "${width}x$height showing=$isShowing"
                        size =
                            "panel=${browser.component.dimensions()} " +
                                "cef=${browser.cefBrowser.uiComponent.dimensions()}"
                    }
                    return size
                }
                try {
                    await("live Markdown and navigation handlers") {
                        lifecycle.loadSucceeded &&
                            onOriginalRoute() &&
                            js(browser, documentReady) == "true"
                    }
                } catch (error: AssertionError) {
                    if (browser.isDisposed || error.cause != null) throw error
                    // Report structural signals only. The optional live provider can return private
                    // text.
                    val page =
                        OpenCodeJcefTestHelper.diagnosticSnapshot(
                            browser,
                            """({ready: document.readyState, visibility: document.visibilityState,
                                viewport: [innerWidth, innerHeight],
                                navigation: $navigationReady,
                                markdown: !!document.querySelector('[data-component=markdown]'),
                                code: !!document.querySelector('[data-component=markdown] code'),
                                transcript: !!document.getElementById('scroll-$originalId'),
                                composer: !!document.querySelector('#composer, main [contenteditable=true]'),
                                heartbeat: !!window.__opencodeIntellijRendererHeartbeatInstalled,
                                bridge: Object.getOwnPropertyNames(window).some(key => key.startsWith('cefQuery'))})""",
                        )
                    throw AssertionError(
                        "${error.message}; loaded=${lifecycle.loadSucceeded} route=${onOriginalRoute()} " +
                            "sameServer=${connection == backend.getConnection()} ${browserSize()} " +
                            "events=${lifecycle.receivesEvents(connection.generation)} page=$page",
                        error,
                    )
                }
                fun captureTarget(): OpenCodePromptTargetSnapshot? {
                    var target: OpenCodePromptTargetSnapshot? = null
                    app.invokeAndWait {
                        target = OpenCodeDirectPromptService.getInstance(project).captureTarget()
                    }
                    return target
                }
                fun currentTarget() = captureTarget()?.sessionID
                fun destination(): OpenCodeChatInputService.Destination? {
                    var result: OpenCodeChatInputService.Destination? = null
                    app.invokeAndWait {
                        result = OpenCodeChatInputService.getInstance(project).destination()
                    }
                    return result
                }
                fun traceConsole(): ConsoleViewImpl {
                    lateinit var console: ConsoleViewImpl
                    app.invokeAndWait {
                        console = fixtureConsole()
                        console.component
                        console.print("$EXAMPLE_TRACE\n", ConsoleViewContentType.ERROR_OUTPUT)
                        console.flushDeferredText()
                    }
                    return console
                }
                lateinit var waitingConsole: ConsoleViewImpl
                fun traceLinks(console: ConsoleViewImpl): Int {
                    var count = 0
                    app.invokeAndWait {
                        val editor = checkNotNull(console.editor)
                        count =
                            editor.inlayModel
                                .getAfterLineEndElementsInRange(
                                    0,
                                    editor.document.textLength,
                                    OpenCodeTraceLink::class.java,
                                )
                                .size
                    }
                    return count
                }
                if (delayRuneEvents) {
                    await("history visible before Rune subscribes") {
                        js(
                            browser,
                            "!!window.__releaseEvents && document.body.innerText.includes('Existing file')",
                        ) == "true"
                    }
                    assertEquals("false", js(browser, "navigator.onLine"))
                    assertNull(
                        "A fast reply could be lost before the event subscription",
                        currentTarget(),
                    )
                    waitingConsole = traceConsole()
                    js(browser, "void fetch('/api/event').then(r => { window.__probe = r; })")
                    await("unrelated fetch to the same URL") {
                        js(browser, "!!window.__probe") == "true"
                    }
                    assertNull("Only Rune's subscription counts", currentTarget())
                    assertEquals(0, traceLinks(waitingConsole))
                    js(browser, "void window.__probe.body.cancel()")
                    js(browser, "window.__releaseEvents()")
                }
                if (conversationAction) {
                    try {
                        await("original conversation ready for IDE actions") {
                            currentTarget() == originalId
                        }
                    } catch (error: AssertionError) {
                        val displayed = field("displayedSession") as OpenCodeDisplayedSession
                        var verified = false
                        app.invokeAndWait {
                            verified = displayed.acceptsPrompt(connection, originalId)
                        }
                        val route =
                            OpenCodeServerProtocol.promptSessionId(
                                connection,
                                browser.cefBrowser.url,
                            )
                        throw AssertionError(
                            "${error.message}; loaded=${lifecycle.loadSucceeded} " +
                                "sameServer=${connection == backend.getConnection()} " +
                                "events=${lifecycle.receivesEvents(connection.generation)} " +
                                "route=${route == originalId} displayed=${displayed.displayedSessionID == originalId} " +
                                "needsLookup=${displayed.needsLookup(originalId)} verified=$verified",
                            error,
                        )
                    }
                }
                if (delayRuneEvents) {
                    await("existing console gained its link after Rune subscribed") {
                        traceLinks(waitingConsole) == 1
                    }
                    // The initial route can be normalized after Rune starts receiving events.
                    // An IDE action captured during that interval still targets the same session.
                    val captured = checkNotNull(captureTarget())
                    val revision = lifecycle.browserRevision
                    js(
                        browser,
                        """(() => {
                            const url = new URL(location.href);
                            url.search = new URLSearchParams([...url.searchParams].reverse());
                            history.replaceState(history.state, '', url);
                        })()""",
                    )
                    await("Rune URL normalization callback") {
                        lifecycle.browserRevision > revision
                    }
                    val normalized = checkNotNull(captureTarget())
                    assertEquals(originalId, normalized.sessionID)
                    assertTrue(
                        "Reordering the same session parameters invalidated the action",
                        captured == normalized,
                    )
                    // A Location move can leave the URL unchanged. It must cancel existing
                    // captures immediately, including when a later read sees the same directory.
                    val publisher = app.messageBus.syncPublisher(OpenCodeGlobalEventListener.TOPIC)
                    publisher.sessionInvalidated(backend.backendId, "ses_unrelated")
                    assertTrue(
                        "An unrelated session cancelled the action",
                        normalized == captureTarget(),
                    )
                    app.invokeAndWait {
                        publisher.sessionInvalidated(backend.backendId, originalId)
                        assertNull(
                            "An invalidated session is unavailable until reverified",
                            OpenCodeDirectPromptService.getInstance(project).captureTarget(),
                        )
                    }
                    await("conversation verified again after invalidation") {
                        currentTarget() == originalId && traceLinks(waitingConsole) == 1
                    }
                    assertTrue("The previous capture stayed valid", normalized != captureTarget())
                    js(
                        browser,
                        "history.replaceState(history.state, '', location.href + '#preview')",
                    )
                    await("leaving the chat hid the console action") {
                        currentTarget() == null && traceLinks(waitingConsole) == 0
                    }
                    js(
                        browser,
                        "history.replaceState(history.state, '', location.href.split('#')[0])",
                    )
                    await("returning to the chat restored the console action") {
                        currentTarget() == originalId && traceLinks(waitingConsole) == 1
                    }
                }
                fun awaitRendered(action: String, reply: String) {
                    try {
                        await("$action response rendered in the production panel") {
                            js(
                                browser,
                                "[...document.querySelectorAll('[data-component=markdown], [data-rune-a11y]')]" +
                                    ".some(el => el.textContent.includes('$reply'))",
                            ) == "true"
                        }
                    } catch (error: AssertionError) {
                        throw AssertionError(
                            "${error.message}; ${browserSize()} current=${currentTarget() == originalId} page=" +
                                OpenCodeJcefTestHelper.diagnosticSnapshot(
                                    browser,
                                    "({visibility: document.visibilityState, viewport: [innerWidth, innerHeight], " +
                                        "focus: document.hasFocus(), " +
                                        "composer: !!document.querySelector('#composer'), " +
                                        "transcript: !!document.getElementById('scroll-$originalId'), " +
                                        "initialReply: document.body?.innerText.includes('Existing file')})",
                                ),
                            error,
                        )
                    }
                }
                val messagePath = "$base/$originalId/message" + if (v2) "" else query
                if (turnNotifications != null) {
                    check(!sandbox && liveModel == null)
                    val alerts = field("systemNotifications") as OpenCodeSystemNotifications
                    val rune = OpenCodeServerProtocol.isRuneWebUi(connection.version)
                    val fallback =
                        !rune &&
                            js(browser, "new Audio().canPlayType('audio/aac') === ''") == "true"
                    await("sound preferences from the panel's own document") {
                        val local = alerts.alertPreferences() ?: return@await false
                        (local.sounds != null) == fallback &&
                            (!fallback || !v2 || originalId in local.open)
                    }
                    val stopped = createSession("Stopped turn", serverWorkspace)
                    val other = createSession("Notification check", serverWorkspace)
                    fun submit(id: String, input: String) {
                        val payload =
                            if (v2) """{"text":"$input"}"""
                            else """{"parts":[{"type":"text","text":"$input"}]}"""
                        api(
                            connection,
                            "$base/$id/" + if (v2) "prompt" else "prompt_async$query",
                            JsonParser.parseString(payload).asJsonObject,
                        )
                    }
                    submit(stopped, "Hold recovery fixture")
                    await("streaming response before stop") {
                        Files.readString(modelLog).contains("holding recovery request")
                    }
                    api(
                        connection,
                        "$base/$stopped/" + if (v2) "interrupt" else "abort$query",
                        JsonObject(),
                    )
                    await("explicit interruption in history") {
                        api(connection, "$base/$stopped/message" + if (v2) "" else query)
                            .toString()
                            .contains(if (v2) "\"interrupted\"" else "MessageAbortedError")
                    }
                    fun cliAtLeast(minimum: String) =
                        v2 &&
                            checkNotNull(
                                OpenCodeServerProtocol.parseOpenCodeVersion(connection.version),
                            ) >= checkNotNull(OpenCodeServerProtocol.parseOpenCodeVersion(minimum))
                    if (cliAtLeast("2.3.0")) {
                        val server = if (rune) "'sidecar'" else "location.origin"
                        if (cliAtLeast("2.4.4"))
                            verifyServerVisibility(
                                browser,
                                alerts,
                                server,
                                stopped,
                                !rune && !sharedService,
                            )
                        js(
                            browser,
                            """(() => {
                          localStorage.setItem('opencode.global.dat:session.preferences', JSON.stringify({
                            muted: [$server + '\u0000$stopped'], hidden: []
                          }));
                          return true;
                        })()""",
                        )
                        await("only the chosen conversation is muted") {
                            alerts.alertPreferences()?.muted == setOf(stopped)
                        }
                        submit(stopped, "Render navigation fixture")
                        await("muted conversation received the reply") {
                            api(connection, "$base/$stopped/message")
                                .toString()
                                .contains("Existing file")
                        }
                        assertFalse(settings.localStorageSnapshot().contains(stopped))
                    }
                    // A subagent can wake its parent again. Keep it running until an unrelated
                    // conversation has delivered both alerts, proving the suppression is scoped.
                    val family =
                        if (cliAtLeast("2.2.1")) {
                            val parent = createSession("Waiting for a child", serverWorkspace)
                            val id = createSession("Running child", serverWorkspace, parent)
                            submit(id, "Hold recovery fixture")
                            fun running() =
                                api(connection, "$base/active").asJsonObject.getAsJsonObject("data")
                            await("running subagent") { running().has(id) }
                            if (sharedService) {
                                // Wait for the last write before moving the child to page two.
                                await("partial subagent reply") {
                                    api(connection, "$base/$id/message")
                                        .toString()
                                        .contains("Partial fixture reply")
                                }
                                repeat(50) {
                                    createSession("Newer child $it", serverWorkspace, parent)
                                }
                                val firstPage =
                                    api(connection, "$base$query&parentID=$parent&limit=50")
                                        .asJsonObject
                                val children = firstPage.getAsJsonArray("data")
                                assertEquals(50, children.size())
                                assertTrue(
                                    children.none { it.asJsonObject.stringMember("id") == id },
                                )
                                assertTrue(firstPage.getAsJsonObject("cursor").has("next"))
                            }
                            submit(parent, "Render navigation fixture")
                            await("idle parent with a running subagent") {
                                api(connection, "$base/$parent/message")
                                    .toString()
                                    .contains("Existing file") &&
                                    running().let { !it.has(parent) && it.has(id) }
                            }
                            parent to id
                        } else null
                    // Delivery is ordered. Any alert from Stop or a classic idle pair would
                    // precede the next genuine result and fail these assertions.
                    submit(other, "Reject notification fixture")
                    val failure =
                        turnNotifications.nextTurn("Session error", NotificationType.WARNING)
                    assertTrue(failure.content.startsWith("Notification check: "))
                    submit(other, "Render navigation fixture")
                    val ready =
                        turnNotifications.nextTurn("Response ready", NotificationType.INFORMATION)
                    assertEquals("Notification check", ready.content)
                    assertTrue("New work did not dismiss the previous error", failure.isExpired)
                    if (family != null) {
                        // Even cancellation sends a report to the parent and starts a second turn.
                        val (parent, child) = family
                        api(connection, "$base/$child/interrupt", JsonObject())
                        val resumed =
                            turnNotifications.nextTurn(
                                "Response ready",
                                NotificationType.INFORMATION,
                            )
                        assertEquals("Waiting for a child", resumed.content)
                        val messages = api(connection, "$base/$parent/message").asJsonObject
                        assertEquals(
                            2,
                            messages.getAsJsonArray("data").count {
                                it.asJsonObject.stringMember("type") == "assistant"
                            },
                        )
                    }
                    assertEquals(originalId, currentTarget())
                    turnNotifications.showInOpenCode(ready)
                    await("the notified conversation became the verified target") {
                        currentTarget() == other &&
                            js(
                                browser,
                                if (rune) "!!document.getElementById('scroll-$other')"
                                else documentReady,
                            ) == "true"
                    }
                    return
                }
                if (withPermissions) {
                    check(!sandbox && !sharedService && liveModel == null)
                    val before = checkNotNull(captureTarget()).promptRevision
                    val existing = traceConsole()
                    lateinit var openedInSafeMode: ConsoleViewImpl
                    await("Explain link in the trusted console") { traceLinks(existing) == 1 }
                    verifyPermissionToggle(
                        project,
                        content,
                        browser,
                        connection,
                        originalId,
                        query,
                    ) {
                        openedInSafeMode = traceConsole()
                        await("Safe Mode removed the existing Explain link") {
                            traceLinks(existing) == 0
                        }
                        assertEquals(0, traceLinks(openedInSafeMode))
                        assertNull(captureTarget())
                    }
                    await("both consoles follow the reverified conversation") {
                        currentTarget() == originalId &&
                            traceLinks(existing) == 1 &&
                            traceLinks(openedInSafeMode) == 1
                    }
                    assertTrue(
                        "A pre-revocation action is still valid",
                        before != checkNotNull(captureTarget()).promptRevision,
                    )
                    val notifications = OpenCodeNotificationFixture(project, projectFixtures)
                    val other =
                        if (v2) {
                            val body =
                                JsonObject().apply {
                                    add(
                                        "location",
                                        JsonObject().apply {
                                            addProperty("directory", serverWorkspace)
                                        },
                                    )
                                    add(
                                        "permissions",
                                        JsonParser.parseString(
                                            """[{"action":"fixture","resource":"*","effect":"ask"}]""",
                                        ),
                                    )
                                }
                            api(connection, base, body)
                                .asJsonObject
                                .getAsJsonObject("data")
                                .get("id")
                                .asString
                        } else createSession("Permission review", serverWorkspace)
                    if (v2) {
                        api(
                            connection,
                            "$base/$other/permission",
                            JsonParser.parseString(
                                    """{"action":"fixture","resources":["sample.txt"],"save":["sample.*"]}""",
                                )
                                .asJsonObject,
                        )
                    } else {
                        api(
                            connection,
                            "$base/$other/prompt_async$query",
                            JsonParser.parseString(
                                    """{"parts":[{"type":"text","text":"Read the permission fixture"}]}""",
                                )
                                .asJsonObject,
                        )
                    }
                    fun pendingPermission(): JsonObject? {
                        val requests =
                            if (v2)
                                api(
                                        connection,
                                        "/api/permission/request" +
                                            query.replace(
                                                "?directory=",
                                                "?location%5Bdirectory%5D=",
                                            ),
                                    )
                                    .asJsonObject
                                    .getAsJsonArray("data")
                            else api(connection, "/permission$query").asJsonArray
                        return requests
                            .singleOrNull { it.asJsonObject.stringMember("sessionID") == other }
                            ?.asJsonObject
                    }
                    await("pending permission in the other conversation") {
                        pendingPermission() != null
                    }
                    // In non-Git workspaces 1.x sends a path relative to the filesystem root.
                    val resource =
                        if (v2) "sample.txt"
                        else
                            checkNotNull(pendingPermission())
                                .getAsJsonArray("patterns")
                                .single()
                                .asString
                                .also { assertTrue(it.replace('\\', '/').endsWith("/src/Main.kt")) }
                    notifications.verifyTrustChanges(backend.backendId, serverWorkspace)
                    notifications.allowOnce(other, resource, if (v2) "sample.*" else null) {
                        pendingPermission() != null
                    }
                    assertEquals(
                        originalId,
                        OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url),
                    )
                    return
                }
                if (withRecovery) {
                    check(
                        !sandbox &&
                            !sharedService &&
                            liveModel == null &&
                            backend is SharedOpenCodeServerManager,
                    )
                    assertFalse(settings.autoContinueInterruptedSessions)
                    settings.autoContinueInterruptedSessions = true
                    val stopped = createSession("Stopped by user", serverWorkspace)
                    val restored =
                        recoverFixtureTurn(
                            backend,
                            connection,
                            base,
                            query,
                            stopped,
                            originalId,
                            modelLog,
                        )
                    // Reopen the exact conversation after the health restart. A second page load
                    // must not send another prompt, and the reply must be in the web client's
                    // store.
                    openSession(originalId, restored)
                    awaitRendered("Recovery", "Recovered fixture reply")
                    await("recovered conversation verified") { currentTarget() == originalId }
                    val messages = api(restored, messagePath)
                    assertEquals(1, userPrompts(messages).count { it == "Continue" })
                    val other = api(restored, "$base/$stopped/message" + if (v2) "" else query)
                    assertTrue(
                        "The other conversation changed",
                        userPrompts(other) == listOf("Hold recovery fixture"),
                    )
                    return
                }
                if (withDraft) {
                    fun messageCount(): Int {
                        val messages = api(connection, messagePath)
                        return if (v2) messages.asJsonObject.getAsJsonArray("data").size()
                        else messages.asJsonArray.size()
                    }
                    val before = messageCount()
                    if (OpenCodeServerProtocol.isRuneWebUi(connection.version)) {
                        app.invokeAndWait {
                            content.dispatchOpenCodeCommand(OpenCodeBrowserCommand.FOCUS_INPUT)
                        }
                    } else {
                        js(browser, "document.querySelector('main [contenteditable=true]').focus()")
                    }
                    await("focused composer before adding context") {
                        js(
                            browser,
                            "document.activeElement?.matches('textarea[enterkeyhint=send], main [contenteditable=true]')",
                        ) == "true"
                    }
                    assertEquals(
                        "true",
                        js(
                            browser,
                            "document.execCommand('insertText', false, 'Review @sample and keep this:')",
                        ),
                    )
                    await("original draft before adding context") {
                        js(
                            browser,
                            "(document.activeElement.value ?? document.activeElement.textContent) === 'Review @sample and keep this:'",
                        ) == "true"
                    }
                    assertEquals(
                        "true",
                        js(
                            browser,
                            """(() => {
                                const target = document.activeElement;
                                if (target.isContentEditable) {
                                  const node = target.firstChild;
                                  getSelection().setBaseAndExtent(node, 7, node, 14);
                                  return getSelection().toString() === '@sample';
                                }
                                target.setSelectionRange(7, 14);
                                target.dispatchEvent(new Event('select', {bubbles:true}));
                                document.dispatchEvent(new Event('selectionchange'));
                                return target.value.slice(target.selectionStart, target.selectionEnd) === '@sample';
                            })()""",
                        ),
                    )
                    addEditorDraft(project, workspace, browser, draftWarnings, projectFixtures)
                    assertEquals(originalId, currentTarget())
                    assertEquals("Adding context submitted the draft", before, messageCount())
                    assertEquals("Unexpected draft warnings", 0, draftWarnings.get())
                    // This is the same repository and browser, but another working directory.
                    // Even with the optional warning disabled, neither action can use this chat.
                    val nested = createSession("Nested conversation", "$serverWorkspace/src")
                    openSession(nested)
                    await("context actions unavailable in a nested working directory") {
                        lifecycle.loadSucceeded &&
                            OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) ==
                                nested &&
                            currentTarget() == null &&
                            destination() == OpenCodeChatInputService.Unavailable
                    }
                    openSession(originalId)
                    await("context actions restored in the original conversation") {
                        currentTarget() == originalId &&
                            (destination() as? OpenCodeChatInputService.Target)?.route?.sessionID ==
                                originalId
                    }
                    assertEquals(before, messageCount())
                    if (sbx != null) {
                        val sandboxBackend = backend as SbxOpenCodeServerBackend
                        val mounted = checkNotNull(docs)
                        checkMountedFile(project, browser, sbx, name, root, mounted)
                        val oldTarget = checkNotNull(captureTarget())
                        val oldRevision = lifecycle.documentRevision
                        val oldLog = checkNotNull(backend.getCurrentServerLogFile())
                        val port = ServerSocket(0).use { it.localPort }
                        val url = OpenCodeServerProtocol.publishedSandboxUrl(port)
                        applySandboxPort(project, port)
                        val remapped = connection.copy(url = url, browserUrl = url)
                        await("verified conversation after applying a live sandbox port") {
                            backend.getConnection() == remapped &&
                                lifecycle.documentRevision > oldRevision &&
                                lifecycle.loadSucceeded &&
                                OpenCodeServerProtocol.promptSessionId(
                                    remapped,
                                    browser.cefBrowser.url,
                                ) == originalId &&
                                currentTarget() == originalId &&
                                js(browser, documentReady) == "true"
                        }
                        assertEquals(oldLog, backend.getCurrentServerLogFile())
                        assertTrue(oldTarget != captureTarget())
                        assertEquals(url, backend.getBrowserAuth()?.url)
                        checkMountedFile(project, browser, sbx, name, root, mounted)
                        assertEquals(
                            before,
                            api(remapped, messagePath).asJsonObject.getAsJsonArray("data").size(),
                        )
                        await("only the new loopback binding on the disposable VM") {
                            val fixture = sandboxInventory(sbx, root).single { it.name == name }
                            SbxCli.publishedHostPorts(fixture.ports) == listOf(port)
                        }
                        // Auto can keep the live port. No second navigation or prompt invalidation.
                        val stable = checkNotNull(captureTarget())
                        applySandboxPort(project, null)
                        await("active sandbox using automatic port selection") {
                            sandboxBackend.managementTarget(project)?.let {
                                it.spec.hostPort == null && it.record.hostPort == null
                            } == true
                        }
                        assertEquals(stable, captureTarget())
                        val reviewed = checkNotNull(sandboxBackend.managementTarget(project))
                        assertEquals(root.toString(), reviewed.destination.directory)
                        assertEquals(name, reviewed.record.name)
                        assertEquals(true, sandboxBackend.diagnostics().persistActive)
                        val fixture = sandboxInventory(sbx, root).single { it.name == name }
                        check(reviewed.record.matches(fixture) && !reviewed.record.adopted)
                        val revision = lifecycle.documentRevision
                        verifyStaleResetRefusal(project, reviewed)
                        assertEquals(remapped, backend.getConnection())
                        assertEquals(originalId, currentTarget())
                        assertEquals(revision, lifecycle.documentRevision)
                        app.invokeAndWait {
                            requestOpenCodeSandboxAction(project, sandboxBackend) {
                                assertEquals(reviewed, it)
                                null
                            }
                            assertTrue(
                                "Cancel must leave the server running",
                                remapped == backend.getConnection(),
                            )
                            requestOpenCodeSandboxAction(project, sandboxBackend) {
                                check(it == reviewed)
                                SbxSandboxAction.RESET
                            }
                        }
                        OpenCodeJcefTestHelper.awaitCondition(
                            "replacement fixture VM and server",
                            120,
                        ) {
                            assertNull(sandboxBackend.startFailureMessage())
                            backend.getConnection()?.let {
                                it.generation > connection.generation && it.version != null
                            } == true
                        }
                        val restarted = checkNotNull(backend.getConnection())
                        assertEquals(workspace.toString(), restarted.ownedHostDirectory)
                        val replacement = sandboxInventory(sbx, root).single { it.name == name }
                        assertFalse(reviewed.record.matches(replacement))
                        val owner = SbxSandboxRecordStore.getInstance().recordFor(root.toString())
                        assertTrue(owner?.matches(replacement) == true)
                        assertEquals(true, sandboxBackend.diagnostics().persistActive)
                        val restored = api(restarted, messagePath)
                        assertEquals(before, restored.asJsonObject.getAsJsonArray("data").size())
                        assertTrue(
                            "Unexpected prompts after VM replacement",
                            userPrompts(restored) == listOf(text),
                        )
                        assertTrue(restored.toString().contains("MissingFile.kt"))
                        println("Sandbox conversation and reply survived VM replacement")
                        await("interactive panel after sandbox reset") {
                            lifecycle.documentRevision > revision &&
                                lifecycle.loadSucceeded &&
                                browser.cefBrowser.url
                                    .orEmpty()
                                    .startsWith("${restarted.browserUrl}/") &&
                                js(
                                    browser,
                                    "!!document.querySelector('textarea[enterkeyhint=send], main [contenteditable=true], main [data-action=home-new-session]')",
                                ) == "true"
                        }
                        assertEquals(restarted.generation, backend.getServerGeneration())
                        assertNull(currentTarget())
                        openSession(originalId, restarted)
                        await("restored original conversation after VM replacement") {
                            currentTarget() == originalId && js(browser, documentReady) == "true"
                        }
                        checkMountedFile(project, browser, sbx, name, root, mounted)
                        println(
                            "Read-only guest link opened the mounted IDE file after port change and VM replacement",
                        )
                    }
                    return
                }
                fun awaitExplanation(action: String, instruction: String, reply: String): String {
                    var prompt = ""
                    var replied = false
                    var originalRoute = false
                    val revision = lifecycle.promptRevision
                    try {
                        await("$action reached the original session") {
                            val messages = api(connection, messagePath)
                            prompt = directPromptText(messages, instruction)
                            replied = messages.toString().contains(reply)
                            originalRoute =
                                OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) ==
                                    originalId
                            prompt.isNotBlank() && replied && originalRoute
                        }
                    } catch (error: AssertionError) {
                        throw AssertionError(
                            "${error.message}; prompt=${prompt.isNotBlank()} reply=$replied " +
                                "route=$originalRoute target=${currentTarget() == originalId} " +
                                "changed=${revision != lifecycle.promptRevision} " +
                                "events=${lifecycle.receivesEvents(connection.generation)}",
                            error,
                        )
                    }
                    val messages = api(connection, messagePath).toString()
                    assertEquals(1, Regex.fromLiteral(instruction).findAll(messages).count())
                    val sessions = api(connection, base + if (v2) "" else query)
                    assertEquals(
                        1,
                        if (v2) sessions.asJsonObject.getAsJsonArray("data").size()
                        else sessions.asJsonArray.size(),
                    )
                    awaitRendered(action, reply)
                    return prompt
                }
                if (withApprovedCommand) {
                    val catalog = OpenCodeProjectRuntime.getInstance(project).commands
                    val sources = checkNotNull(catalog.current())
                    if (sandbox) {
                        assertEquals(
                            sharedFixtureConfig?.toString(),
                            connection.sandboxSharedConfig,
                        )
                        assertEquals(sharedFixtureConfig, sources.globalConfig?.path)
                        if (sharedFixtureConfig != null) {
                            val actual = sharedFixtureConfig.toRealPath()
                            assertEquals(actual, sources.globalConfig?.resolved)
                            val guest = SbxCli.guestBindPath(sharedFixtureConfig.toString())
                            val bind = "${SbxCli.posixPath(actual.toString())}:$guest:ro"
                            assertTrue(
                                bind in
                                    sandboxInventory(checkNotNull(sbx), root)
                                        .single { it.name == name }
                                        .workspaces,
                            )
                        }
                    }
                    val source =
                        checkNotNull(
                            OpenCodeCustomCommandSource.read(
                                workspace.toString(),
                                projectCommandName,
                            ),
                        )
                    val approval = checkNotNull(source.approval(workspace.toString()))
                    val approvalStore = OpenCodeCustomCommandApprovalStore.getInstance()
                    reviewFixtureCommand(project, projectCommandName, source.source, global = false)
                    assertTrue(approvalStore.isApproved(approval))
                    val selected = ApprovedCustomCommand(approval, "tools", source.origin)
                    val target =
                        checkNotNull(
                            resolveOpenCodePromptTarget(
                                backend.backendId,
                                connection,
                                originalId,
                                configuredDirectory,
                            ),
                        )
                    assertEquals(workspace, target.hostIdentity)
                    assertEquals(serverWorkspace, target.directory)
                    fun messages() = api(connection, messagePath).toString()
                    val before = messages()
                    fun assertHistoryUnchanged() =
                        assertTrue(
                            "Unexpected change to command fixture history",
                            before == messages(),
                        )
                    val sensitiveArguments = "HEAD private-argument-marker"
                    val actions = ActionManager.getInstance()
                    val toolsMenu = actions.getAction("ToolsMenu") as ActionGroup
                    val projectContext =
                        SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
                    fun toolsCommand() =
                        openCodePopupActions(toolsMenu, projectContext, ActionPlaces.MAIN_MENU)[
                            "RunCustomCommand"]
                    // OpenCode publishes names and descriptions, not prompt bodies. Make both
                    // revisions observable and let the catalog process each change before the
                    // IDE opens the parent menu and its submenu in separate update sessions.
                    fun awaitRevision(description: String, fingerprint: String) {
                        OpenCodeJcefTestHelper.awaitCondition("command catalog: $description", 15) {
                            catalog.forMenu(sources.key)[projectCommandName]?.fingerprint ==
                                fingerprint &&
                                OpenCodeCommandApi.registered(connection)
                                    ?.get(projectCommandName) == description
                        }
                    }
                    try {
                        Files.writeString(
                            source.sourcePath,
                            source.source.replace("approved fixture", "changed fixture") +
                                "\nCHANGED AFTER APPROVAL\n",
                        )
                        assertEquals(
                            OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED,
                            OpenCodeCustomCommandService.send(
                                target,
                                selected,
                                sensitiveArguments,
                                approvalStore,
                                sources,
                                stillCurrent = { true },
                            ),
                        )
                        val changed =
                            checkNotNull(sources.rereadMarkdown(projectCommandName, source.origin))
                        awaitRevision("changed fixture", changed.fingerprint)
                        app.invokeAndWait {
                            assertNull("Unapproved revision in Tools", toolsCommand())
                        }
                    } finally {
                        Files.writeString(source.sourcePath, source.source)
                    }
                    awaitRevision("approved fixture", approval.fingerprint)
                    assertHistoryUnchanged()

                    var preflightChecks = 0
                    assertEquals(
                        OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
                        OpenCodeCustomCommandService.send(
                            target,
                            selected,
                            sensitiveArguments,
                            approvalStore,
                            sources,
                            stillCurrent = { ++preflightChecks == 1 },
                        ),
                    )
                    assertEquals(2, preflightChecks)
                    assertHistoryUnchanged()

                    assertEquals(
                        OpenCodeCustomCommandSendResult.Failure.SESSION_NOT_VERIFIED,
                        OpenCodeSessionCommand.send(
                            sources,
                            "ses_missing_command_fixture",
                            target.directory,
                            projectCommandName,
                            sensitiveArguments,
                            stillCurrent = { true },
                            isApproved = { approvalStore.isApproved(approval) },
                            verifySource = { error("Unexpected source check") },
                        ) { first, second ->
                            first == second
                        },
                    )
                    assertHistoryUnchanged()

                    var transportChecks = 0
                    assertEquals(
                        OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
                        OpenCodeSessionCommand.send(
                            sources,
                            originalId,
                            target.directory,
                            projectCommandName,
                            sensitiveArguments,
                            stillCurrent = { ++transportChecks == 1 },
                            isApproved = { approvalStore.isApproved(approval) },
                            verifySource = { error("Unexpected source check") },
                        ) { first, second ->
                            first == second
                        },
                    )
                    assertEquals(2, transportChecks)
                    assertHistoryUnchanged()

                    VfsRootAccess.allowRootAccess(disposable.disposable, workspace.toString())
                    val workspaceRoot =
                        checkNotNull(
                            LocalFileSystem.getInstance()
                                .refreshAndFindFileByIoFile(workspace.toFile()),
                        )
                    val markdownFile =
                        checkNotNull(
                            LocalFileSystem.getInstance()
                                .refreshAndFindFileByIoFile(
                                    workspace.resolve("README.md").toFile(),
                                ),
                        )
                    // Wait for each real popup to become ready; never retry the action itself.
                    fun approvedAction(
                        place: String,
                        menu: () -> Map<String, () -> Unit>,
                    ): () -> Unit {
                        var result: (() -> Unit)? = null
                        await("approved command in $place after edit and restore") {
                            app.invokeAndWait {
                                if (toolsCommand() == null) return@invokeAndWait
                                val popup = menu()
                                val commands = popup.keys.filter { it.startsWith('/') }
                                if (commands.isEmpty()) return@invokeAndWait
                                assertEquals(listOf("/$projectCommandName…"), commands)
                                result = popup.getValue(commands.single())
                            }
                            result != null
                        }
                        return checkNotNull(result)
                    }
                    val cancelledArguments = AtomicReference<String>()
                    lateinit var markdown: Editor
                    app.invokeAndWait {
                        markdown = project.openCodeTestEditor(markdownFile, projectFixtures)
                        markdown.selectionModel.setSelection(0, markdown.document.textLength)
                    }
                    val editorCommand =
                        approvedAction(ActionPlaces.EDITOR_POPUP) {
                            markdown.openCodePopupActions()
                        }
                    app.invokeAndWait {
                        UiInterceptors.register(
                            object :
                                UiInterceptors.UiInterceptor<OpenCodeRunCustomCommandDialog>(
                                    OpenCodeRunCustomCommandDialog::class.java,
                                ) {
                                override fun doIntercept(dialog: OpenCodeRunCustomCommandDialog) {
                                    assertFalse(
                                        "Selected text contains a shell block",
                                        dialog.isOKActionEnabled,
                                    )
                                    cancelledArguments.set(dialog.arguments())
                                    dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                                }
                            },
                        )
                        editorCommand()
                    }
                    await("Markdown command confirmation") { cancelledArguments.get() != null }
                    assertEquals(markdownSample, cancelledArguments.get())
                    assertHistoryUnchanged()
                    val (commitSelectionKey, commitSelection) =
                        vcsSelection("abc123def456", workspaceRoot)
                    val vcsPlace = "Vcs.Log.ContextMenu"
                    val vcsContext =
                        SimpleDataContext.builder()
                            .add(CommonDataKeys.PROJECT, project)
                            .add(commitSelectionKey, commitSelection)
                            .build()
                    val commandAction =
                        approvedAction(vcsPlace) {
                            openCodePopupActions(
                                actions.getAction(vcsPlace) as ActionGroup,
                                vcsContext,
                                vcsPlace,
                            )
                        }
                    val commandArguments = AtomicReference<String>()
                    UiInterceptors.register(
                        object :
                            UiInterceptors.UiInterceptor<OpenCodeRunCustomCommandDialog>(
                                OpenCodeRunCustomCommandDialog::class.java,
                            ) {
                            override fun doIntercept(dialog: OpenCodeRunCustomCommandDialog) {
                                commandArguments.set(dialog.arguments())
                                (dialog.preferredFocusedComponent as JTextArea).text =
                                    "$sensitiveArguments\nsecond argument"
                                assertTrue(dialog.isOKActionEnabled)
                                dialog.close(DialogWrapper.OK_EXIT_CODE)
                            }
                        },
                    )
                    app.invokeAndWait { commandAction() }
                    await("approved custom command dialog opened") {
                        commandArguments.get() != null
                    }
                    assertEquals("abc123def456", commandArguments.get())
                    await("approved custom command replied in original conversation") {
                        messages().contains("Custom command completed") &&
                            OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) ==
                                originalId
                    }
                    assertEquals(1, Regex("Custom command completed").findAll(messages()).count())
                    awaitRendered("Custom command", "Custom command completed")

                    val saved = approvalStore.state
                    val audit = saved.audit.takeLast(3)
                    assertEquals(
                        listOf("SOURCE_CHANGED", "WORKSPACE_CHANGED", "SENT"),
                        audit.map { it.outcome },
                    )
                    val auditText = JDOMUtil.writeElement(XmlSerializer.serialize(saved))
                    assertTrue(auditText.contains(approval.fingerprint))
                    assertTrue(auditText.contains("SENT"))
                    assertFalse(auditText.contains("private-argument-marker"))
                    assertFalse(auditText.contains("second argument"))
                    assertFalse(auditText.contains(originalId))
                    assertFalse(auditText.contains(workspace.toString()))
                    assertFalse(auditText.contains("CUSTOM COMMAND FIXTURE"))
                    assertFalse(auditText.contains(connection.url))
                    assertTrue(audit.all { it.locationKey.length == 64 })
                    fun runGlobal(name: String, sourceText: String, count: Int, reply: String) {
                        reviewFixtureCommand(project, name, sourceText, global = true)
                        UiInterceptors.register(
                            object :
                                UiInterceptors.UiInterceptor<OpenCodeRunCustomCommandDialog>(
                                    OpenCodeRunCustomCommandDialog::class.java,
                                ) {
                                override fun doIntercept(dialog: OpenCodeRunCustomCommandDialog) {
                                    val chooser =
                                        dialog.preferredFocusedComponent as javax.swing.JComboBox<*>
                                    assertEquals(count, chooser.itemCount)
                                    chooser.selectedIndex =
                                        (0 until count).single { chooser.getItemAt(it) == "/$name" }
                                    assertEquals(name, dialog.selected()?.approval?.name)
                                    assertTrue(dialog.selected()!!.origin.global)
                                    if (name == "team/global") {
                                        val allow = dialogField(dialog, "allowShell") as JCheckBox
                                        assertTrue(allow.isVisible)
                                        assertFalse(dialog.isOKActionEnabled)
                                        allow.doClick()
                                        assertTrue(dialog.shellConfirmed())
                                    }
                                    assertTrue(dialog.isOKActionEnabled)
                                    dialog.close(DialogWrapper.OK_EXIT_CODE)
                                }
                            },
                        )
                        app.invokeAndWait { checkNotNull(toolsCommand()).invoke() }
                        await("/$name replied in the original conversation") {
                            messages().contains(reply) && currentTarget() == originalId
                        }
                        assertEquals(1, Regex.escape(reply).toRegex().findAll(messages()).count())
                        awaitRendered("/$name", reply)
                        assertEquals(name, approvalStore.audit.last().name)
                        assertEquals("SENT", approvalStore.audit.last().outcome)
                    }
                    if (fixtureGlobal != null) {
                        val registry = checkNotNull(OpenCodeCommandApi.registered(connection))
                        assertTrue("ambiguous" in registry)
                        assertNull(sources.read("ambiguous"))
                        assertEquals("[Team] Review: code", registry["tagged"])
                        assertNull(sources.read("tagged"))
                        if (java.io.File.separatorChar != '\\') {
                            assertTrue("team/other" in registry)
                            assertNull(sources.read("team/other"))
                        }
                        runGlobal("team/global", globalSample, 2, "Global command completed")
                        assertTrue(messages().contains("GLOBAL COMMAND FIXTURE fixture-output"))
                        val json = checkNotNull(sources.read("from-config"))
                        assertTrue(json.origin.global)
                        assertEquals(
                            """{"template":"JSON COMMAND FIXTURE"}""",
                            JsonParser.parseString(json.source).toString(),
                        )
                        runGlobal("from-config", json.source, 3, "Config command completed")
                    }
                    println(
                        "Approved custom command execution smoke passed: OpenCode ${connection.version}",
                    )
                    return
                }
                if (withExplainSelection) {
                    assertTrue("Explain Selection smoke uses the fixture model", liveModel == null)
                    val selectedCode = "fun main() = Unit"
                    explainFromEditor(project, workspace, selectedCode, projectFixtures)
                    val explainedPrompt =
                        awaitExplanation(
                            "Explain Selection",
                            "Explain the selected code",
                            "Selection explained: fun main() = Unit",
                        )
                    assertTrue(
                        "Selection missing from user prompt",
                        explainedPrompt.contains(selectedCode),
                    )
                    println("Explain Selection smoke passed: OpenCode ${connection.version}")
                    if (!withExplainStackTrace) return
                }
                if (withExplainStackTrace) {
                    assertTrue(
                        "Explain Stack Trace smoke uses the fixture model",
                        liveModel == null,
                    )
                    val trace =
                        """
                        Exception in thread "main" java.lang.IllegalStateException: failed for ${workspace}/src/Main.kt token=abc123
                            at com.example.Main.run(${workspace}/src/Main.kt:42)
                            at com.example.MainTest.rejects empty input (after trim)(MainTest.kt:17)
                        Caused by: java.io.IOException: Authorization${'\t'}: Bearer abc.def
                            at com.example.Main.main(Main.kt:10)
                            ... 2 common frames omitted
                        Caused by: java.net.ConnectException: connection refused
                            at com.example.Client.open(Client.java:23)
                        """
                            .trimIndent()
                    val console = fixtureConsole()
                    if (inlineTrace) {
                        clickInlineTrace(
                            checkNotNull(frame),
                            console,
                            trace
                                .substringAfter("\"main\" ")
                                .replace("failed for $workspace/src/Main.kt ", ""),
                        )
                    } else
                        app.invokeAndWait {
                            console.component
                            console.print(trace, ConsoleViewContentType.NORMAL_OUTPUT)
                            console.flushDeferredText()
                            val editor = checkNotNull(console.editor)
                            editor.selectionModel.setSelection(0, editor.document.textLength)
                            val popup = editor.openCodePopupActions()
                            assertEquals(setOf("ExplainStackTrace"), popup.keys)
                            popup.getValue("ExplainStackTrace").invoke()
                        }
                    val explainedPrompt =
                        awaitExplanation(
                            "Explain Stack Trace",
                            "Explain this JVM stack trace",
                            "Stack trace explained: Main.kt:42",
                        )
                    assertTrue(explainedPrompt.contains("Main.run(Main.kt:42)"))
                    assertTrue(
                        explainedPrompt.contains(
                            "MainTest.rejects empty input (after trim)(MainTest.kt:17)",
                        ),
                    )
                    assertTrue(explainedPrompt.contains("Main.main(Main.kt:10)"))
                    assertTrue(explainedPrompt.contains("... 2 common frames omitted"))
                    assertTrue(explainedPrompt.contains("connection refused"))
                    assertTrue(explainedPrompt.contains("Client.open(Client.java:23)"))
                    assertFalse(explainedPrompt.contains("Other.kt"))
                    assertFalse(explainedPrompt.contains("unrelated log"))
                    assertFalse(
                        "The stack trace included a project path",
                        explainedPrompt.contains(workspace.toString()),
                    )
                    assertFalse(
                        "The stack trace included a token",
                        explainedPrompt.contains("abc123"),
                    )
                    assertFalse(
                        "The stack trace included a bearer token",
                        explainedPrompt.contains("abc.def"),
                    )
                    // The 2.0.17 fixture has no archive option. Classic only accepts a timestamp.
                    if (
                        inlineTrace &&
                            (!v2 ||
                                checkNotNull(
                                        OpenCodeServerProtocol.parseOpenCodeVersion(
                                            connection.version,
                                        ),
                                    )
                                    .minor >= 5)
                    ) {
                        val captured = checkNotNull(captureTarget())
                        val path = "$base/$originalId" + if (v2) "" else query
                        setArchived(connection, path, true)
                        val rune = OpenCodeServerProtocol.isRuneWebUi(connection.version)
                        await("archiving removed the prompt target, draft and inline links") {
                            // Rune closes the tab on its own event stream. The JVM can revoke
                            // access first, while Chromium still shows the old conversation.
                            val closed =
                                OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) !=
                                    originalId
                            currentTarget() == null &&
                                traceLinks(console) == 0 &&
                                (closed ||
                                    (!rune &&
                                        destination() == OpenCodeChatInputService.Unavailable &&
                                        content.autoAcceptUnavailableReason() != null))
                        }
                        if (v2) {
                            setArchived(connection, path, false)
                            if (
                                OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) !=
                                    originalId
                            ) {
                                val previous = lifecycle.documentRevision
                                openSession(originalId)
                                OpenCodeJcefTestHelper.awaitCondition(
                                    "reopening the archived tab started a new document before watchdog recovery",
                                    timeoutSeconds = 15,
                                ) {
                                    lifecycle.documentRevision > previous
                                }
                            }
                            await("restored conversation regained its inline links") {
                                currentTarget() == originalId &&
                                    traceLinks(console) == 3 &&
                                    (destination() as? OpenCodeChatInputService.Target)
                                        ?.route
                                        ?.sessionID == originalId &&
                                    content.autoAcceptUnavailableReason() == null
                            }
                            assertTrue(
                                "An old capture survived archive and restore",
                                captured != captureTarget(),
                            )
                        }
                    }
                    println(
                        "Explain Stack Trace smoke passed: OpenCode ${connection.version}, inline=$inlineTrace",
                    )
                    return
                }
                val log = OpenCodeNavigationMissLog.getInstance(project)
                val action =
                    openCodeGearActions()
                        .getChildren(null)
                        .filterIsInstance<OpenCodeNavigationMissesAction>()
                        .single()
                val event =
                    AnActionEvent.createEvent(
                        action,
                        SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project),
                        null,
                        ActionPlaces.UNKNOWN,
                        ActionUiKind.NONE,
                        null,
                    )
                action.update(event)
                assertFalse(settings.logNavigationMisses)
                assertFalse(event.presentation.isVisible)
                fun clickMarkdown(tag: String, text: String) {
                    if (runeUi) {
                        OpenCodeJcefTestHelper.clickElement(
                            browser,
                            OpenCodeJcefTestHelper.runeMarkdownRange(text),
                            hover = tag == "a",
                        )
                    } else clickSolidMarkdown(browser, tag, text)
                }
                clickMarkdown("a", "Logging off")
                app.invokeAndWait {}
                assertTrue(log.snapshot().isEmpty())
                val logFile = checkNotNull(log.file)
                assertFalse(Files.exists(logFile))
                app.invokeAndWait {
                    val form = OpenCodeSettingsConfigurable()
                    try {
                        val component = checkNotNull(form.createComponent())
                        val optIn =
                            children(component).filterIsInstance<JCheckBox>().single {
                                it.text == "Log navigation misses locally"
                            }
                        assertFalse(optIn.isSelected)
                        optIn.doClick()
                        form.apply()
                    } finally {
                        form.disposeUIResources()
                    }
                }
                assertTrue(settings.logNavigationMisses)
                clickMarkdown("a", "Existing file")
                await("existing file opened in the IDE") {
                    var selected = false
                    app.invokeAndWait {
                        selected =
                            FileEditorManager.getInstance(project).selectedFiles.any {
                                it.toNioPath() == workspace.resolve(existingFile)
                            }
                    }
                    selected
                }
                clickMarkdown("a", "Missing file")
                await("unresolved file reaching the local log") { log.snapshot().size == 1 }
                clickMarkdown("code", reference)
                await("unresolved class reaching the local log") { log.snapshot().size == 2 }
                val diskLog = OpenCodeNavigationMissLog(logFile)
                assertTrue(Files.isRegularFile(logFile))
                assertTrue("Navigation log changed on disk", log.snapshot() == diskLog.snapshot())
                assertEquals(
                    listOf(reference, "src/MissingFile.kt"),
                    log.snapshot().map { it.reference },
                )
                for (miss in log.snapshot()) {
                    assertEquals(ide.toString(), miss.ideDirectory)
                    assertEquals(workspace.toString(), miss.openCodeDirectory)
                    assertEquals(runtime, miss.runtime)
                    assertEquals(connection.version, miss.openCodeVersion)
                    assertTrue(miss.operatingSystem.startsWith(System.getProperty("os.name")))
                    assertNull(miss.publicRepositoryUrl)
                }
                fun sessionCount(): Int {
                    val list = api(connection, base + if (v2) "" else query)
                    return if (v2) list.asJsonObject.getAsJsonArray("data").size()
                    else list.asJsonArray.size()
                }
                assertEquals(1, sessionCount())
                if (liveModel == null) {
                    assertFalse(Files.readString(modelLog).contains("analysis evidence="))
                }
                action.update(event)
                assertTrue(event.presentation.isEnabledAndVisible)
                fun useLog(interaction: (DialogWrapper) -> Unit) {
                    app.invokeAndWait {
                        var intercepted = false
                        UiInterceptors.register(
                            object :
                                UiInterceptors.UiInterceptor<DialogWrapper>(
                                    DialogWrapper::class.java,
                                ) {
                                override fun doIntercept(dialog: DialogWrapper) {
                                    assertEquals("OpenCode Navigation Misses", dialog.title)
                                    intercepted = true
                                    try {
                                        interaction(dialog)
                                    } finally {
                                        if (!dialog.isDisposed)
                                            dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                                    }
                                }
                            },
                        )
                        action.actionPerformed(event)
                        assertTrue("Navigation Misses dialog opened", intercepted)
                    }
                }
                useLog { dialog ->
                    val details = (dialogField(dialog, "details") as JTextArea).text
                    assertTrue(
                        "Missing reference, runtime or version in navigation details",
                        details.contains(reference) &&
                            details.contains(runtime) &&
                            details.contains(connection.version!!),
                    )
                    if (publicRepo != null) {
                        val button = dialogField(dialog, "addRepositoryButton") as JButton
                        assertEquals("Add Public Project Repository", button.text)
                        assertTrue(button.isEnabled)
                        button.doClick(0)
                        assertEquals(publicRepo, log.snapshot().first().publicRepositoryUrl)
                        assertFalse(button.isEnabled)
                        assertTrue(
                            (dialogField(dialog, "details") as JTextArea)
                                .text
                                .contains("Public project repository: $publicRepo"),
                        )
                    }
                    clickDialogAction(dialog, "Private Email Contact")
                    assertEquals("https://www.moritzf.de/contact", contact.get())
                    clickDialogAction(dialog, "Open Public GitHub Issue")
                    assertEquals(
                        "https://github.com/moritzfl/intellij-opencode-web-panel/issues/new",
                        contact.get(),
                    )
                    clickDialogAction(dialog, "Close")
                }
                assertEquals(1, sessionCount())
                if (!sandbox && liveModel == null) {
                    val miss = log.snapshot().first()
                    app.invokeAndWait {
                        // Hold the log while the worker is preparing to re-read the selected row.
                        // Regrant trust before it can check the workspace or create a conversation.
                        synchronized(log) {
                            content.analyzeNavigationMiss(miss)
                            assertEquals(true, field("startingNavigationAnalysis"))
                            try {
                                TrustedProjects.setProjectTrusted(project, false)
                                assertFalse(TrustedProjects.isProjectTrusted(project))
                            } finally {
                                TrustedProjects.setProjectTrusted(project, true)
                            }
                        }
                    }
                    await("Safe Mode cancelled the pending navigation analysis") {
                        var complete = false
                        app.invokeAndWait {
                            complete = field("startingNavigationAnalysis") == false
                        }
                        complete
                    }
                    assertEquals("Stale analysis created a conversation", 1, sessionCount())
                    try {
                        app.invokeAndWait { TrustedProjects.setProjectTrusted(project, false) }
                        useLog { dialog ->
                            assertFalse(dialogAction(dialog, "Run Analysis").isEnabled)
                            assertFalse(
                                (dialogField(dialog, "addRepositoryButton") as JButton).isEnabled,
                            )
                            assertTrue(dialogAction(dialog, "Clear Log").isEnabled)
                        }
                    } finally {
                        app.invokeAndWait { TrustedProjects.setProjectTrusted(project, true) }
                    }
                    await("original conversation after trust restoration") {
                        currentTarget() == originalId
                    }
                }
                useLog { dialog ->
                    val entries = dialogField(dialog, "misses") as JList<*>
                    assertEquals(2, entries.model.size)
                    clickDialogAction(dialog, "Run Analysis")
                }
                fun searchEvidence() =
                    Files.readAllLines(modelLog)
                        .filter { it.startsWith("analysis evidence=") }
                        .map { it.substringAfter('=').toBooleanStrictOrNull() }
                try {
                    OpenCodeJcefTestHelper.awaitCondition(
                        "report shown in production panel",
                        timeoutSeconds = if (liveModel == null) 60 else 120,
                    ) {
                        if (liveModel == null) {
                            val failure =
                                Files.readAllLines(modelLog).firstOrNull {
                                    it.startsWith("Diagnostic search failed:")
                                }
                            if (failure != null) {
                                if (failure.endsWith(": permissions"))
                                    fail("Unexpected search permissions")
                                fail(
                                    "No matching grep result. Check that ripgrep (rg) is on PATH for OpenCode 1.x.",
                                )
                            }
                        }
                        js(
                            browser,
                            "[...document.querySelectorAll('[data-component=markdown], [data-rune-a11y]')].some(" +
                                "el => el.textContent.includes('$expectedMatch')" +
                                (if (publicRepo == null) ""
                                else " && el.textContent.includes('$publicRepo')") +
                                ")",
                        ) == "true"
                    }
                } catch (error: AssertionError) {
                    if (liveModel != null) throw error
                    val routed = OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url)
                    val changed = routed != null && routed != originalId
                    val saved = runCatching {
                        if (!changed || backend.getConnection() != connection)
                            return@runCatching null
                        val history =
                            api(connection, "$base/$routed/message" + if (v2) "" else query)
                        assistantText(history).contains(expectedMatch)
                    }
                        .getOrNull()
                    val page =
                        OpenCodeJcefTestHelper.diagnosticSnapshot(
                            browser,
                            """({visibility: document.visibilityState,
                            transcript: !!document.getElementById('scroll-$routed'),
                            report: document.body?.innerText.includes('$expectedMatch')})""",
                        )
                    throw AssertionError(
                        "${error.message}; evidence=${searchEvidence()} saved=$saved " +
                            "newRoute=$changed loaded=${lifecycle.loadSucceeded} " +
                            "events=${lifecycle.receivesEvents(connection.generation)} page=$page",
                        error,
                    )
                }
                val analysisId =
                    checkNotNull(OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url))
                assertTrue(analysisId != originalId)
                assertEquals(2, sessionCount())
                val session = api(connection, "$base/$analysisId" + if (v2) "" else query)
                val info =
                    if (v2) session.asJsonObject.getAsJsonObject("data") else session.asJsonObject
                assertEquals(OpenCodeNavigationAnalysis.TITLE, info.get("title").asString)
                assertTrue(!info.has("share") || info.get("share").isJsonNull)
                val history = api(connection, "$base/$analysisId/message" + if (v2) "" else query)
                val messages = history.toString()
                assertTrue(
                    messages.contains(reference) &&
                        messages.contains(runtime) &&
                        messages.contains(checkNotNull(connection.version)),
                )
                assertFalse(
                    "Unselected log entry was included",
                    messages.contains("src/MissingFile.kt"),
                )
                if (publicRepo != null) assertTrue(messages.contains(publicRepo))
                if (liveModel == null) {
                    assertTrue("No saved report", assistantText(history).contains(expectedMatch))
                    assertEquals(
                        "Expected one grep followed by its matching result",
                        listOf(false, true),
                        searchEvidence(),
                    )
                } else {
                    verifyLiveReport(
                        connection,
                        analysisId,
                        liveModel,
                        expectedMatch,
                        checkNotNull(publicRepo),
                    )
                }
                if (!sandbox && !sharedService && liveModel == null) {
                    val startAction = OpenCodeRestartServerAction()
                    val startEvent =
                        AnActionEvent.createEvent(
                            startAction,
                            event.dataContext,
                            null,
                            ActionPlaces.UNKNOWN,
                            ActionUiKind.NONE,
                            null,
                        )
                    val stopped = CountDownLatch(1)
                    backend.stopServer { stopped.countDown() }
                    OpenCodeJcefTestHelper.await(stopped, "Stop")
                    useLog { dialog ->
                        val entries = dialogField(dialog, "misses") as JList<*>
                        assertEquals(2, entries.model.size)
                        assertFalse(dialogAction(dialog, "Run Analysis").isEnabled)
                        assertTrue(
                            entries.accessibleContext.accessibleDescription.contains("Connect"),
                        )
                        assertTrue(dialogAction(dialog, "Clear Log").isEnabled)
                        clickDialogAction(dialog, "Close")
                    }
                    startAction.update(startEvent)
                    assertEquals("Start OpenCode Server", startEvent.presentation.text)
                    val parkedDocument = lifecycle.documentRevision
                    app.invokeAndWait {
                        assertEquals("Start", (controller.preferredFocus() as JButton).text)
                        startAction.actionPerformed(startEvent)
                    }
                    await("Start reuses the parked browser and delivers an interactive page") {
                        val url = backend.getConnection()?.url ?: return@await false
                        assertTrue(controller.content() === content)
                        assertEquals("Start needed a watchdog retry", 0, lifecycle.retryCount)
                        lifecycle.loadSucceeded &&
                            lifecycle.documentRevision > parkedDocument &&
                            browser.cefBrowser.url.orEmpty().startsWith("$url/") &&
                            js(browser, navigationReady) == "true"
                    }
                    startAction.update(startEvent)
                    assertEquals("Restart OpenCode Server", startEvent.presentation.text)
                    app.invokeAndWait { OpenCodeProjectRuntime.getInstance(project).restart() }
                    await("Restart installs a fresh, interactive browser") {
                        val successor =
                            controller.content()?.takeUnless { it === content }
                                ?: return@await false
                        val url = backend.getConnection()?.url ?: return@await false
                        val next = field("browser", successor) as JBCefBrowser
                        assertTrue(next !== browser)
                        (field("pageLifecycle", successor) as OpenCodePageLifecycle)
                            .loadSucceeded &&
                            next.cefBrowser.url.orEmpty().startsWith("$url/") &&
                            js(next, navigationReady) == "true"
                    }
                    println("Dedicated Stop, Start and Restart verified")
                }
                useLog { dialog ->
                    assertTrue(dialogAction(dialog, "Run Analysis").isEnabled)
                    clickDialogAction(dialog, "Clear Log")
                    assertFalse(dialogAction(dialog, "Run Analysis").isEnabled)
                    assertFalse(dialogAction(dialog, "Clear Log").isEnabled)
                    val entries = dialogField(dialog, "misses") as JList<*>
                    assertEquals(0, entries.model.size)
                    assertEquals(
                        "Saved navigation misses",
                        entries.accessibleContext.accessibleName,
                    )
                    assertFalse(
                        entries.accessibleContext.accessibleDescription.startsWith("Select"),
                    )
                    clickDialogAction(dialog, "Close")
                }
                assertTrue(log.snapshot().isEmpty())
                assertFalse(Files.exists(logFile))
                println(
                    "Navigation diagnostics smoke passed: $runtime, OpenCode ${connection.version}",
                )
            } finally {
                val stopped = CountDownLatch(1)
                backend.stopServer { stopped.countDown() }
                try {
                    assertTrue("Fixture server stop", stopped.await(20, TimeUnit.SECONDS))
                } finally {
                    app.invokeAndWait {
                        try {
                            // JVM filters can request a project service after printing. Let
                            // native hyperlinks finish while the project is still alive.
                            consoles.forEach { it.getHyperlinks()?.waitForPendingFilters(10_000) }
                        } finally {
                            frame?.dispose()
                            Disposer.dispose(projectFixtures)
                            projects.forceCloseProject(project)
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val cleanupFailures = mutableListOf<String>()
            runCatching { sharedRegistry?.dispose() }
                .onFailure {
                    cleanupFailures += "Fixture registry disposal failed: ${it::class.simpleName}"
                }
            sharedServices.forEach { fixture ->
                val current = verifiedEndpoint(fixture)
                val descendantsCurrent = captureDescendants(fixture)
                if (current == null) {
                    cleanupFailures += "Current fixture service owner could not be verified"
                }
                if (!descendantsCurrent) {
                    cleanupFailures +=
                        "Fixture owner tree could not be captured; termination skipped"
                    return@forEach
                }
                val launcherCurrent = fixture.launcherIdentity?.isCurrent() == true
                if (
                    !fixture.launcherCaptureComplete ||
                        (fixture.launcher.isAlive && !launcherCurrent)
                ) {
                    cleanupFailures += "Fixture launcher cleanup incomplete"
                }
                val identified =
                    (fixture.owners + fixture.descendants)
                        .filter { it.isCurrent() }
                        .distinctBy { it.handle.pid() to it.startedAt }
                val conflictingPids =
                    identified.groupBy { it.handle.pid() }.filterValues { it.size > 1 }.keys
                if (conflictingPids.isNotEmpty()) {
                    cleanupFailures += "Conflicting fixture process identities; termination skipped"
                    return@forEach
                }
                val captured = identified
                val destroyLauncher = fixture.launcherCaptureComplete && launcherCurrent
                runCatching { destroyCaptured(fixture, captured, destroyLauncher) }
                    .onFailure {
                        cleanupFailures +=
                            "Fixture process termination failed: ${it::class.simpleName}"
                    }
                if (
                    (destroyLauncher && fixture.launcher.isAlive && launcherCurrent) ||
                        captured.any { it.isCurrent() }
                ) {
                    cleanupFailures += "Fixture service process survived cleanup"
                }
            }
            model?.let {
                it.destroy()
                if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly()
            }
            if (sbx != null) {
                if (sharedFixtureConfig != null || intellijMcp != null)
                    SbxSandboxRecordStore.getInstance().acknowledgeExposure(root.toString(), "")
                val owned = SbxSandboxRecordStore.getInstance().recordFor(root.toString())
                val existing = sandboxInventory(sbx, root).singleOrNull { it.name == name }
                if (existing != null) {
                    check(owned?.matches(existing) == true) {
                        "Refusing to remove a sandbox not owned by the fixture"
                    }
                    // Removing the VM also removes its rules. Verify Stop independently first.
                    ideTarget?.let { target ->
                        runCatching {
                            check(sandboxMcpRules(sbx, root, name, target).isEmpty())
                            println("Sandbox IntelliJ MCP network rule removed before VM deletion")
                        }
                            .onFailure {
                                cleanupFailures +=
                                    "Sandbox MCP rule cleanup failed before VM deletion"
                            }
                    }
                    val removed =
                        SbxProcessRunner.run(
                            SbxCli.buildRmForceCommand(sbx, name),
                            emptyMap(),
                            60_000,
                            root,
                        )
                    assertEquals("Remove disposable sandbox", 0, removed.exitCode)
                }
                SbxSandboxRecordStore.getInstance().remove(root.toString())
            }
            if (cleanupFailures.isNotEmpty()) {
                val cleanupFailure = AssertionError(cleanupFailures.joinToString("; "))
                val primary = primaryFailure
                if (primary != null) primary.addSuppressed(cleanupFailure) else throw cleanupFailure
            }
        }
    }

    private fun checkMountedFile(
        project: Project,
        browser: JBCefBrowser,
        sbx: String,
        name: String,
        root: Path,
        mount: SbxExtraMount,
    ) {
        val inventory = sandboxInventory(sbx, root).single { it.name == name }
        assertTrue("${mount.hostPath}:ro" in inventory.workspaces)
        assertFalse(inventory.workspaces.any { it.contains("linked docs") })
        val probe =
            SbxProcessRunner.run(
                listOf(sbx, "exec", name) +
                    SbxCli.guestScriptCommand(
                        """
                        set -eu
                        test -L "${'$'}1"
                        test "${'$'}(cat "${'$'}1/Mounted.txt")" = 'Mounted reference'
                        ! touch "${'$'}1/write-probe" 2>/dev/null
                        """
                            .trimIndent(),
                        listOf(mount.sandboxPath),
                    ),
                emptyMap(),
                30_000,
                root,
            )
        assertEquals("Verify read-only guest mount", 0, probe.exitCode)
        VfsRootAccess.allowRootAccess(disposable.disposable, mount.hostPath)
        val file =
            checkNotNull(
                LocalFileSystem.getInstance()
                    .refreshAndFindFileByNioFile(Path.of(mount.hostPath, "Mounted.txt")),
            )
        val app = ApplicationManager.getApplication()
        val editors = FileEditorManager.getInstance(project)
        app.invokeAndWait { assertFalse(editors.isFileOpen(file)) }
        OpenCodeJcefTestHelper.clickElement(
            browser,
            """document.querySelector('[data-rune-a11y] a[aria-description="${mount.sandboxPath}/Mounted.txt"], [data-component=markdown] a[href="${mount.sandboxPath}/Mounted.txt"]')""",
        )
        OpenCodeJcefTestHelper.awaitCondition("mounted file selected in the IDE", 20) {
            var selected = false
            app.invokeAndWait {
                selected =
                    file in editors.selectedFiles &&
                        editors.selectedTextEditor?.document?.text == "Mounted reference\n"
            }
            selected
        }
        app.invokeAndWait { editors.closeFile(file) }
    }

    private fun applySandboxPort(project: Project, port: Int?) {
        ApplicationManager.getApplication().invokeAndWait {
            val settings = OpenCodeProjectSettingsConfigurable(project)
            try {
                val panel = checkNotNull(settings.createComponent())
                assertFalse(settings.isModified)
                val label = if (port == null) "Auto select" else "Fixed port"
                children(panel)
                    .filterIsInstance<JRadioButton>()
                    .single { it.text == label }
                    .doClick()
                if (port != null) {
                    children(panel)
                        .filterIsInstance<JTextField>()
                        .single {
                            it.toolTipText == "Loopback port for this project's OpenCode server"
                        }
                        .text = port.toString()
                }
                assertTrue(settings.isModified)
                settings.apply()
                assertFalse(settings.isModified)
            } finally {
                settings.disposeUIResources()
            }
        }
    }

    /** Simulate an external edit between confirmation and worker validation on the live VM. */
    private fun verifyStaleResetRefusal(project: Project, reviewed: SbxSandboxTarget) {
        val app = ApplicationManager.getApplication()
        val backend = reviewed.backend
        val log = checkNotNull(backend.getCurrentServerLogFile())
        val yaml = SbxLaunchSpec.projectSpecPath(reviewed.destination.directory)
        val saved = Files.readString(yaml)
        val states = ConcurrentLinkedQueue<OpenCodeServerLifecycleState>()
        val warning = AtomicReference<Notification>()
        val listeners = Disposer.newDisposable()
        try {
            app.messageBus
                .connect(listeners)
                .subscribe(
                    OpenCodeServerLifecycleListener.TOPIC,
                    object : OpenCodeServerLifecycleListener {
                        override fun stateChanged(
                            state: OpenCodeServerLifecycleState,
                            backendId: String,
                        ) {
                            if (backendId == backend.backendId) states.add(state)
                        }
                    },
                )
            project.messageBus
                .connect(listeners)
                .subscribe(
                    Notifications.TOPIC,
                    object : Notifications {
                        override fun notify(notification: Notification) {
                            if (notification.title == "Sandbox reset skipped")
                                warning.set(notification)
                        }
                    },
                )
            Files.writeString(yaml, "$saved\n# Edited after confirmation\n")
            app.invokeAndWait {
                assertTrue(
                    submitOpenCodeSandboxAction(project, reviewed, SbxSandboxAction.RESET),
                )
            }
            await("explanation for skipped sandbox reset") { warning.get() != null }
            assertTrue(warning.get().content.contains("This Project"))
            assertEquals("Open project settings", warning.get().actions.single().templateText)
            assertTrue("Unexpected lifecycle events: $states", states.isEmpty())
            assertEquals(log, backend.getCurrentServerLogFile())
        } finally {
            Disposer.dispose(listeners)
            Files.writeString(yaml, saved)
        }
    }

    /** Select identical frames in documentation and a log, then send only the Kotlin selection. */
    private fun explainFromEditor(
        project: Project,
        workspace: Path,
        selectedCode: String,
        parent: Disposable,
    ) {
        VfsRootAccess.allowRootAccess(disposable.disposable, workspace.toString())
        val files =
            listOf("README.md", "failure.log", "src/Main.kt").map {
                checkNotNull(
                    LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(workspace.resolve(it)),
                )
            }
        ApplicationManager.getApplication().invokeAndWait {
            for (file in files) {
                val editor = project.openCodeTestEditor(file, parent)
                val selection = if (file.name == "Main.kt") selectedCode else EXAMPLE_TRACE
                val start = editor.document.text.indexOf(selection)
                assertTrue(file.name, start >= 0)
                editor.selectionModel.setSelection(start, start + selection.length)
                val popup = editor.openCodePopupActions()
                val explain =
                    if (file.name == "failure.log") "ExplainStackTrace" else "ExplainSelection"
                assertEquals(file.name, setOf("AddSelectionToChat", explain), popup.keys)
                if (file.name == "Main.kt") popup.getValue(explain).invoke()
            }
        }
    }

    private fun addEditorDraft(
        project: Project,
        workspace: Path,
        browser: JBCefBrowser,
        warnings: AtomicInteger,
        parent: Disposable,
    ) {
        VfsRootAccess.allowRootAccess(disposable.disposable, workspace.toString())
        fun source(name: String) =
            checkNotNull(
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(workspace.resolve(name)),
            )
        val main = source("src/Main.kt")
        val other = source("src/Other.kt")
        val spaced = source("src/100%20 #.kt")
        val chat = OpenCodeChatInputService.getInstance(project)
        var invokedAt = 0L
        ApplicationManager.getApplication().invokeAndWait {
            val editor = project.openCodeTestEditor(main, parent)
            editor.selectionModel.setSelection(0, "fun main() = Unit".length)
            val selection = editor.openCodePopupActions().getValue("AddSelectionToChat")
            // Project View owns its selection regardless of which editor is still active.
            val context =
                SimpleDataContext.builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.EDITOR, editor)
                    .add(CommonDataKeys.VIRTUAL_FILE, other)
                    .add(CommonDataKeys.VIRTUAL_FILE_ARRAY, arrayOf(other, spaced))
                    .build()
            val menu = ActionManager.getInstance().getAction("ProjectViewPopupMenu") as ActionGroup
            val files = openCodePopupActions(menu, context, ActionPlaces.PROJECT_VIEW_POPUP)
            assertEquals(setOf("AddFileToChat"), files.keys)
            invokedAt = System.currentTimeMillis()
            selection()
            files.getValue("AddFileToChat").invoke()
            editor.selectionModel.removeSelection()
        }
        val state =
            """(() => {
                const rune = document.querySelector('textarea[enterkeyhint="send"]:not([inert])');
                const solid = document.querySelector('main [contenteditable=true]');
                const text = rune?.value ?? solid?.innerText ?? '';
                const snippet = text.indexOf('fun main() = Unit');
                const file = text.indexOf('@src/Other.kt');
                const second = text.indexOf('@src/100%20 #.kt');
                const paths = solid && [...solid.querySelectorAll('[data-mention="file"], [data-type="file"]')]
                  .map(el => el.dataset.path);
                return {length: text.length, snippet, file, second, result: window.__ocwpLastDraft?.result,
                  activityAfterActionMs: window.__ocwpDraftActivity?.last - $invokedAt,
                  documentAfterActionMs: performance.timeOrigin - $invokedAt,
                  attached: window.__ocwpLastDraft?.result === 'accepted' && (!paths ||
                    JSON.stringify(paths) === JSON.stringify(['src/Other.kt', 'src/100%20 #.kt'])),
                  focused: document.activeElement === (rune || solid),
                  preserved: text.startsWith('Review @sample and keep this:\n'),
                  separated: /```\s*\n/.test(text.slice(0, file)),
                  location: text.includes('src/Main.kt lines 1:'),
                  once: snippet === text.lastIndexOf('fun main() = Unit') && file === text.lastIndexOf('@src/Other.kt') &&
                    second === text.lastIndexOf('@src/100%20 #.kt')};
            })()"""
        try {
            OpenCodeJcefTestHelper.awaitCondition(
                "Editor selection and project file in draft",
                15,
            ) {
                chat.queuedCount() == 0 &&
                    js(
                        browser,
                        "(({snippet, file, second, attached, location, once, focused, preserved, separated}) => " +
                            "snippet >= 0 && file > snippet && second > file && attached && location && once && focused && preserved && separated)($state)",
                    ) == "true"
            }
        } catch (error: AssertionError) {
            throw AssertionError(
                "${error.message}; queued=${chat.queuedCount()} warnings=$warnings state=" +
                    OpenCodeJcefTestHelper.diagnosticSnapshot(browser, state),
                error,
            )
        }
    }

    private fun reviewFixtureCommand(
        project: Project,
        name: String,
        source: String,
        global: Boolean,
    ) {
        val app = ApplicationManager.getApplication()
        lateinit var settings: OpenCodeProjectSettingsConfigurable
        app.invokeAndWait {
            settings = OpenCodeProjectSettingsConfigurable(project)
            settings.createComponent()
        }
        try {
            await("project command discovery") {
                var ready = false
                app.invokeAndWait { ready = settings.customCommands.refresh.isEnabled }
                ready
            }
            val displayed = AtomicReference<String>()
            app.invokeAndWait {
                val commands = settings.customCommands
                commands.names.setSelectedValue("/$name", true)
                assertEquals(commands.status.summary.text, "/$name", commands.names.selectedValue)
                assertFalse(commands.status.detail.text.contains("Offline"))
                assertTrue(
                    commands.status.detail.text.contains(if (global) "Global" else "Project"),
                )
                assertTrue(commands.review.isVisible)
                assertFalse(commands.revoke.isVisible)
                assertFalse(settings.isModified)
                UiInterceptors.register(
                    object :
                        UiInterceptors.UiInterceptor<OpenCodeCommandReviewDialog>(
                            OpenCodeCommandReviewDialog::class.java,
                        ) {
                        override fun doIntercept(dialog: OpenCodeCommandReviewDialog) {
                            displayed.set((dialog.preferredFocusedComponent as JTextArea).text)
                            dialog.close(DialogWrapper.OK_EXIT_CODE)
                        }
                    },
                )
                commands.review.doClick()
            }
            await("local command review") { displayed.get() != null }
            assertTrue("Unexpected command definition in review", source == displayed.get())
            app.invokeAndWait {
                assertTrue(settings.isModified)
                settings.apply()
                assertFalse(settings.isModified)
            }
        } finally {
            app.invokeAndWait { settings.disposeUIResources() }
        }
    }

    private fun clickInlineTrace(frame: JFrame, console: ConsoleViewImpl, trace: String) {
        val app = ApplicationManager.getApplication()
        val other = "java.lang.IllegalArgumentException: other\n    at app.Other.run(Other.kt:9)\n"
        val output = "unrelated log\n$other$trace\n$other"
        app.invokeAndWait {
            console.component.preferredSize = Dimension(820, 240)
            frame.add(console.component, BorderLayout.SOUTH)
            frame.validate()
            console.print(output, ConsoleViewContentType.ERROR_OUTPUT)
            console.flushDeferredText()
        }
        await("inline actions for three JVM exceptions") {
            var ready = false
            app.invokeAndWait {
                val editor = checkNotNull(console.editor)
                ready =
                    editor.inlayModel
                        .getAfterLineEndElementsInRange(
                            0,
                            editor.document.textLength,
                            OpenCodeTraceLink::class.java,
                        )
                        .size == 3
            }
            ready
        }
        app.invokeAndWait {
            val editor = checkNotNull(console.editor)
            val component = editor.contentComponent
            assertTrue(component.isShowing)
            assertTrue("The inlay changed the console text", output == editor.document.text)
            assertFalse(editor.selectionModel.hasSelection())
            val offset = editor.document.getLineEndOffset(3)
            val link =
                editor.inlayModel
                    .getAfterLineEndElementsInRange(offset, offset, OpenCodeTraceLink::class.java)
                    .single()
            val bounds = checkNotNull(link.bounds)
            val x = bounds.centerX.toInt()
            val y = bounds.centerY.toInt()
            assertTrue(
                "Inline link bounds $bounds, console ${component.visibleRect}",
                component.visibleRect.contains(x, y),
            )
            component.dispatchEvent(
                MouseEvent(
                    component,
                    MouseEvent.MOUSE_MOVED,
                    System.currentTimeMillis(),
                    0,
                    x,
                    y,
                    0,
                    false,
                ),
            )
            assertTrue(link.renderer.hovered)
            for (id in
                listOf(
                    MouseEvent.MOUSE_PRESSED,
                    MouseEvent.MOUSE_RELEASED,
                    MouseEvent.MOUSE_CLICKED,
                )) {
                val modifiers =
                    if (id == MouseEvent.MOUSE_PRESSED) MouseEvent.BUTTON1_DOWN_MASK else 0
                component.dispatchEvent(
                    MouseEvent(
                        component,
                        id,
                        System.currentTimeMillis(),
                        modifiers,
                        x,
                        y,
                        1,
                        false,
                        MouseEvent.BUTTON1,
                    ),
                )
            }
        }
    }

    private fun provisionGuestNode(sbx: String, name: String, root: Path) {
        fun nodeAvailable(): Boolean {
            val result =
                SbxProcessRunner.run(
                    listOf(sbx, "exec", name) + SbxCli.guestScriptCommand("command -v node"),
                    emptyMap(),
                    30_000,
                    root,
                )
            return result.exitCode == 0
        }

        if (nodeAvailable()) return
        val script =
            """
            if command -v apt-get >/dev/null 2>&1; then
              apt-get update && apt-get install -y nodejs
            elif command -v apk >/dev/null 2>&1; then
              apk add --no-cache nodejs
            elif command -v dnf >/dev/null 2>&1; then
              dnf install -y nodejs
            elif command -v yum >/dev/null 2>&1; then
              yum install -y nodejs
            else
              echo 'No supported package manager for Node.js' >&2
              exit 127
            fi
            command -v node
            """
                .trimIndent()
        val result =
            SbxProcessRunner.run(
                listOf(sbx, "exec", "-u", "root", name) + SbxCli.guestScriptCommand(script),
                emptyMap(),
                240_000,
                root,
            )
        assertEquals("Guest Node.js provisioning failed", 0, result.exitCode)
        check(nodeAvailable()) {
            "Guest Node.js is unavailable to the model user after provisioning"
        }
    }

    private fun sandboxInventory(sbx: String, root: Path) =
        SbxProcessRunner.run(SbxCli.buildLsCommand(sbx), emptyMap(), 30_000, root).let {
            assertEquals("Read sandbox inventory", 0, it.exitCode)
            SbxCli.parseLsJson(it.stdout)
        }

    private fun sandboxMcpRules(
        sbx: String,
        root: Path,
        name: String,
        target: String,
    ): List<String> {
        val result =
            SbxProcessRunner.run(SbxCli.buildPolicyLsCommand(sbx, name), emptyMap(), 30_000, root)
        assertEquals("Read disposable VM policy", 0, result.exitCode)
        return JsonParser.parseString(result.stdout)
            .asJsonObject
            .getAsJsonArray("rules")
            .map { it.asJsonObject }
            .filter { rule ->
                rule.get("scope")?.asString == "sandbox:$name" &&
                    rule.getAsJsonArray("resources")?.any { it.asString == target } == true
            }
            .map { it.get("id").asString }
    }

    private fun verifyServerVisibility(
        browser: JBCefBrowser,
        alerts: OpenCodeSystemNotifications,
        server: String,
        sessionID: String,
        usesLoopbackAliases: Boolean,
    ) {
        val key = "'opencode.global.dat:server'"
        val prefs = "'opencode.global.dat:session.preferences'"
        js(
            browser,
            "window.__originalAlertStorage = [$key, $prefs].map(key => localStorage.getItem(key))",
        )
        try {
            for (alternateHidden in listOf(false, true)) {
                js(
                    browser,
                    """(() => {
                      const alternate = new URL(location.origin);
                      alternate.hostname = alternate.hostname === 'localhost' ? '127.0.0.1' : 'localhost';
                      const alias = alternate.origin;
                      localStorage.setItem($prefs, JSON.stringify({
                        muted: [alias + '\u0000$sessionID'], hidden: []
                      }));
                      localStorage.setItem($key, JSON.stringify({
                        list: [{type:'http', http:{url:alias}}],
                        hidden: {[$server]:true, [alias]:$alternateHidden}
                      }));
                    })()""",
                )
                await("server visibility when alternate hidden=$alternateHidden") {
                    val local = alerts.alertPreferences() ?: return@await false
                    local.hidden == !alternateHidden &&
                        (sessionID in local.muted) == usesLoopbackAliases
                }
            }
        } finally {
            js(
                browser,
                """(() => {
                  [$key, $prefs].forEach((key, index) => {
                    const original = window.__originalAlertStorage[index];
                    if (original == null) localStorage.removeItem(key);
                    else localStorage.setItem(key, original);
                  });
                  delete window.__originalAlertStorage;
                })()""",
            )
        }
    }

    private fun verifyPermissionToggle(
        project: Project,
        panel: OpenCodeWebToolWindowContent,
        browser: JBCefBrowser,
        connection: OpenCodeServerConnection,
        sessionID: String,
        query: String,
        checkSafeMode: () -> Unit,
    ) {
        val app = ApplicationManager.getApplication()
        val native = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        val scope =
            when {
                !native -> OpenCodeAutoAcceptScope.CONVERSATION
                OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)!! <
                    OpenCodeServerProtocol.parseOpenCodeVersion("2.0.28")!! ->
                    OpenCodeAutoAcceptScope.GLOBAL
                else -> OpenCodeAutoAcceptScope.PROJECT
            }
        fun ready() = panel.autoAcceptUnavailableReason() == null
        await("verified permission scope") { ready() }
        assertEquals(scope, panel.autoAcceptScope())
        assertFalse(panel.isPermissionAutoAcceptEnabled())
        app.invokeAndWait { TrustedProjects.setProjectTrusted(project, false) }
        try {
            app.invokeAndWait {
                assertFalse(
                    "IDE still trusts the test project",
                    TrustedProjects.isProjectTrusted(project),
                )
                assertFalse(ready())
                panel.togglePermissionAutoAccept()
                assertFalse(panel.isPermissionAutoAcceptEnabled())
            }
            checkSafeMode()
        } finally {
            app.invokeAndWait { TrustedProjects.setProjectTrusted(project, true) }
        }
        fun pending() = api(connection, "/permission$query").asJsonArray
        if (!native) {
            api(
                connection,
                "/session/$sessionID/prompt_async$query",
                JsonParser.parseString(
                        """{"parts":[{"type":"text","text":"Read the permission fixture"}]}""",
                    )
                    .asJsonObject,
            )
            await("a real pending read in the displayed conversation") {
                pending().singleOrNull()?.asJsonObject?.stringMember("sessionID") == sessionID
            }
        }
        fun enabledInPage(): Boolean {
            val key =
                if (OpenCodeServerProtocol.isRuneWebUi(connection.version))
                    "opencode.global.dat:settings.v3"
                else "settings.v3"
            val field =
                if (scope == OpenCodeAutoAcceptScope.PROJECT) {
                    "p?.autoApproveProjects?.[k] ?? p?.projects?.[k]"
                } else "p?.autoApprove"
            return js(
                browser,
                "(() => { const p = JSON.parse(localStorage.getItem('$key'))?.permissions;" +
                    "const k = 'local\\u0000${connection.projectID}'; return ($field) === true; })()",
            ) == "true"
        }
        fun toggle(enabled: Boolean) {
            await("Auto-Accept available") { ready() }
            app.invokeAndWait {
                panel.togglePermissionAutoAccept()
                assertEquals(
                    "immediate menu update",
                    enabled,
                    panel.isPermissionAutoAcceptEnabled(),
                )
            }
            if (native)
                await("native permission change to $enabled") {
                    enabledInPage() == enabled &&
                        ready() &&
                        panel.isPermissionAutoAcceptEnabled() == enabled
                }
        }
        toggle(true)
        if (!native) {
            await("legacy permission answered") { pending().size() == 0 }
            await("approved read completed") {
                api(connection, "/session/$sessionID/message$query").asJsonArray.any { message ->
                    message.asJsonObject.getAsJsonArray("parts").any { part ->
                        val state = part.asJsonObject.objectMember("state")
                        state?.stringMember("status") == "completed" &&
                            state.stringMember("output")?.contains("fun main() = Unit") == true
                    }
                }
            }
        }
        toggle(false)
    }

    private fun modelConfig(
        v2: Boolean,
        port: Int,
        legacyProvider: Boolean = false,
        withPermissions: Boolean = false,
    ): String {
        val url = "http://127.0.0.1:$port/v1"
        val provider =
            if (v2 && !legacyProvider) {
                """"providers":{"fixture":{"name":"Fixture","env":["FIXTURE_KEY"],"package":"@opencode/ai/providers/openai-compatible","settings":{"baseURL":"$url","apiKey":"navigation-fixture"},"models":{"fixture-model":{"name":"Fixture","limit":{"context":100000,"output":2000},"capabilities":{"toolCall":true}}}}}"""
            } else {
                """"share":"disabled","provider":{"fixture":{"name":"Fixture","env":["FIXTURE_KEY"],"npm":"@ai-sdk/openai-compatible","options":{"baseURL":"$url"},"models":{"fixture-model":{"name":"Fixture","limit":{"context":100000,"output":2000},"tool_call":true}}}}"""
            }
        val permissions = if (!v2 && withPermissions) ""","permission":{"read":"ask"}""" else ""
        return """{"model":"fixture/fixture-model","enabled_providers":["fixture"],$provider$permissions}"""
    }

    private fun liveModelConfig(model: String): String =
        JsonObject()
            .apply {
                addProperty("model", model)
                add("enabled_providers", JsonArray().apply { add(model.substringBefore('/')) })
                addProperty("update", "disable")
            }
            .toString()

    private fun recoverFixtureTurn(
        backend: SharedOpenCodeServerManager,
        connection: OpenCodeServerConnection,
        base: String,
        query: String,
        stopped: String,
        interrupted: String,
        modelLog: Path,
    ): OpenCodeServerConnection {
        val cli = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        val prompt =
            JsonParser.parseString(
                    if (cli) """{"text":"Hold recovery fixture"}"""
                    else """{"parts":[{"type":"text","text":"Hold recovery fixture"}]}""",
                )
                .asJsonObject
        fun history(server: OpenCodeServerConnection, id: String) =
            api(server, "$base/$id/message" + if (cli) "" else query).toString()
        fun start(id: String, request: Int) {
            api(connection, "$base/$id/" + if (cli) "prompt" else "prompt_async$query", prompt)
            // Some releases persist only the user prompt until streaming finishes. Observe
            // the held provider response directly before interrupting the owning process.
            await("streaming fixture reply $request") {
                Files.readAllLines(modelLog).count { it == "holding recovery request" } ==
                    request && history(connection, id).contains("Hold recovery fixture")
            }
        }
        start(stopped, 1)
        api(connection, "$base/$stopped/" + if (cli) "interrupt" else "abort$query", JsonObject())
        await("explicit stop persisted") {
            history(connection, stopped)
                .contains(if (cli) "\"interrupted\"" else "MessageAbortedError")
        }
        start(interrupted, 2)
        val process = checkNotNull(backend.getServerProcess())
        check(connection == backend.getConnection() && process.isAlive)
        process.destroyForcibly()
        OpenCodeJcefTestHelper.awaitCondition("dedicated server health restart", 60) {
            (backend.getConnection()?.generation ?: 0L) > connection.generation
        }
        val restored = checkNotNull(backend.getConnection())
        OpenCodeJcefTestHelper.awaitCondition(
            "automatic continuation reached the panel history",
            30,
        ) {
            history(restored, interrupted).contains("Recovered fixture reply")
        }
        return restored
    }

    private fun directPromptText(messages: JsonElement, instruction: String): String =
        userPrompts(messages).firstOrNull { it.contains(instruction) }.orEmpty()

    private fun userPrompts(messages: JsonElement): List<String> {
        val entries =
            if (messages.isJsonArray) {
                messages.asJsonArray
            } else {
                messages.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: JsonArray()
            }
        return entries
            .map { it.asJsonObject }
            .filter { message ->
                val info = message.get("info")?.takeIf { it.isJsonObject }?.asJsonObject
                message.get("type")?.takeIf { it.isJsonPrimitive }?.asString == "user" ||
                    info?.get("role")?.takeIf { it.isJsonPrimitive }?.asString == "user"
            }
            .map(::messageText)
    }

    private fun messageText(message: JsonObject): String {
        fun arrayText(name: String): String? =
            message
                .get(name)
                ?.takeIf { it.isJsonArray }
                ?.asJsonArray
                ?.mapNotNull { part ->
                    part.asJsonObject.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                }
                ?.joinToString("\n")
                ?.takeIf { it.isNotBlank() }
        val direct = message.get("text")?.takeIf { it.isJsonPrimitive }?.asString
        return listOfNotNull(direct, arrayText("parts"), arrayText("content")).joinToString("\n")
    }

    private fun assistantParts(messages: JsonElement): List<JsonObject> {
        val classic = messages.isJsonArray
        val entries =
            if (classic) messages.asJsonArray else messages.asJsonObject.getAsJsonArray("data")
        return entries
            .map(JsonElement::getAsJsonObject)
            .filter {
                if (classic) it.getAsJsonObject("info").stringMember("role") == "assistant"
                else it.stringMember("type") == "assistant"
            }
            .flatMap {
                it.getAsJsonArray(if (classic) "parts" else "content")
                    .map(JsonElement::getAsJsonObject)
            }
    }

    private fun assistantText(messages: JsonElement): String =
        assistantParts(messages)
            .filter { it.get("type").asString == "text" }
            .joinToString("\n") { it.get("text").asString }

    private fun verifyLiveReport(
        connection: OpenCodeServerConnection,
        sessionId: String,
        model: String,
        expectedMatch: String,
        publicRepo: String,
    ) {
        var info: JsonObject? = null
        OpenCodeJcefTestHelper.awaitCondition(
            "real provider analysis completed",
            timeoutSeconds = 30,
        ) {
            info = api(connection, "/api/session/$sessionId").asJsonObject.getAsJsonObject("data")
            info?.get("outcome")?.asString == "succeeded"
        }
        val tokens = checkNotNull(info).getAsJsonObject("tokens")
        val input = tokens.get("input").asLong
        val cached = tokens.getAsJsonObject("cache").get("read").asLong
        val output = tokens.get("output").asLong
        assertTrue("No provider token usage", input + cached > 0 && output > 0)
        val messages = api(connection, "/api/session/$sessionId/message")
        val models =
            messages.asJsonObject
                .getAsJsonArray("data")
                .map(JsonElement::getAsJsonObject)
                .filter { it.get("type").asString == "assistant" }
                .map { it.getAsJsonObject("model") }
                .map { "${it.get("providerID").asString}/${it.get("id").asString}" }
                .toSet()
        assertTrue(
            "Unexpected model in the live report",
            models == setOf(model.substringBefore('#')),
        )
        val tools = assistantParts(messages).filter { it.get("type").asString == "tool" }
        assertTrue(
            "Expected successful workspace search",
            tools.any { it.getAsJsonObject("state").get("status").asString == "completed" },
        )
        assertTrue(
            "Unexpected tool in diagnostics",
            tools.all { it.get("name").asString in setOf("glob", "grep") },
        )
        val report = assistantText(messages)
        assertTrue("Missing source location in the live report", report.contains(expectedMatch))
        assertTrue("Missing repository in the live report", report.contains(publicRepo))
        println(
            "Live navigation report verified ($input input + $cached cached, $output output tokens)",
        )
    }

    /** Simulate a second client. The panel must learn about this change from its event stream. */
    private fun setArchived(connection: OpenCodeServerConnection, path: String, archived: Boolean) {
        val v2 = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        val body =
            if (v2) """{"archived":$archived}"""
            else """{"time":{"archived":${System.currentTimeMillis()}}}"""
        val request =
            HttpRequest.newBuilder(URI(connection.url + path))
                // 1.18.0 applies PATCH but hangs on the JDK client's h2c upgrade request.
                .version(HttpClient.Version.HTTP_1_1)
                .header(
                    "Authorization",
                    OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                )
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .build()
        HttpClient.newHttpClient().use { client ->
            val status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            assertTrue("PATCH ${path.substringBefore('?')} returned $status", status in 200..299)
        }
        val response = api(connection, path).asJsonObject
        val info = if (v2) response.getAsJsonObject("data") else response
        assertEquals(archived, info.getAsJsonObject("time").has("archived"))
    }

    private fun api(
        connection: OpenCodeServerConnection,
        path: String,
        body: JsonObject? = null,
    ): JsonElement {
        val url = connection.url + path
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        val result =
            if (body == null) OpenCodeHttpTransport.httpGetResult(url, auth, 5_000, 5_000)
            else
                OpenCodeHttpTransport.httpPostJsonResponse(
                    url,
                    auth,
                    body.toString(),
                    5_000,
                    5_000,
                    OpenCodeHttpTransport.MAX_HTTP_RESPONSE_CHARS,
                )
        return when (result) {
            is OpenCodeProtocolResult.Failure ->
                throw AssertionError("${path.substringBefore('?')} failed: $result")
            is OpenCodeProtocolResult.Success ->
                if (result.value.isBlank()) JsonObject() else JsonParser.parseString(result.value)
        }
    }

    private fun clickSolidMarkdown(browser: JBCefBrowser, tag: String, text: String) {
        val clicked =
            js(
                browser,
                """(() => {
                const target = [...document.querySelectorAll('[data-component=markdown] $tag')]
                    .find(el => el.textContent.trim() === '$text');
                return !!target && !target.dispatchEvent(new MouseEvent('click', {bubbles:true, cancelable:true}));
            })()""",
            )
        assertEquals("Production navigation handler intercepted '$text'", "true", clicked)
    }

    private fun children(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) for (child in component.components) yieldAll(children(child))
    }

    private fun dialogField(dialog: DialogWrapper, name: String): Any =
        dialog.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(dialog)

    @Suppress("UNCHECKED_CAST")
    private fun vcsSelection(hashValue: String, root: VirtualFile): Pair<DataKey<Any>, Any> {
        val keys = Class.forName("com.intellij.vcs.log.VcsLogDataKeys")
        val key = keys.getField("VCS_LOG_COMMIT_SELECTION").get(null) as DataKey<Any>
        val hashClass = Class.forName("com.intellij.vcs.log.Hash")
        val hash =
            Proxy.newProxyInstance(hashClass.classLoader, arrayOf(hashClass)) { proxy, method, args
                ->
                when (method.name) {
                    "asString" -> hashValue
                    "toShortString" -> hashValue.take(12)
                    "toString" -> hashValue
                    "hashCode" -> hashValue.hashCode()
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
        val commitClass = Class.forName("com.intellij.vcs.log.CommitId")
        val commit =
            commitClass.getConstructor(hashClass, VirtualFile::class.java).newInstance(hash, root)
        val selectionClass = Class.forName("com.intellij.vcs.log.VcsLogCommitSelection")
        val selection =
            Proxy.newProxyInstance(
                selectionClass.classLoader,
                arrayOf(selectionClass),
            ) { _, method, _ ->
                when (method.name) {
                    "getCommits" -> listOf(commit)
                    "getRows" -> intArrayOf(0)
                    "getIds" -> listOf(0)
                    "getCachedMetadata",
                    "getCachedFullDetails" -> emptyList<Any>()
                    "requestFullDetails" -> Unit
                    "toString" -> "fixture selection"
                    "hashCode" -> 1
                    "equals" -> false
                    else -> null
                }
            }
        return key to selection
    }

    private fun dialogAction(dialog: DialogWrapper, label: String): Action =
        listOf("createActions", "createLeftSideActions")
            .flatMap { method ->
                (dialog.javaClass
                        .getDeclaredMethod(method)
                        .apply { isAccessible = true }
                        .invoke(dialog) as Array<*>)
                    .filterIsInstance<Action>()
            }
            .single { it.getValue(Action.NAME) == label }

    private fun clickDialogAction(dialog: DialogWrapper, label: String) {
        val action = dialogAction(dialog, label)
        assertTrue("$label enabled", action.isEnabled)
        action.actionPerformed(ActionEvent(dialog, ActionEvent.ACTION_PERFORMED, label))
    }

    /** Simulate loopback-only connectivity and hold Rune's subscriptions, including retries. */
    private fun holdRuneEvents(browser: JBCefBrowser) {
        val source =
            """
            (() => {
              Object.defineProperty(navigator, 'onLine', { value: false });
              const fetch = window.fetch;
              let release;
              const gate = new Promise(resolve => { release = resolve; });
              window.fetch = async function(input, ...rest) {
                if (new URL(input.url || input, location.href).pathname === '/api/event' &&
                    new Headers(rest[0]?.headers ?? input.headers).get('accept') === 'text/event-stream') {
                  // A second offline wake can replace the first attempt while history loads.
                  // Leave the unrelated fetch probe free to complete.
                  window.__releaseEvents = () => { window.fetch = fetch; release(); };
                  await gate;
                }
                return fetch.call(this, input, ...rest);
              };
            })();
            """
                .trimIndent()
        val devTools = checkNotNull(browser.cefBrowser.devToolsClient)
        devTools.executeDevToolsMethod("Page.enable").get(5, TimeUnit.SECONDS)
        val response =
            devTools
                .executeDevToolsMethod(
                    OpenCodeDocumentStartInjector.ADD_METHOD,
                    OpenCodeDocumentStartInjector.sourcePayload(source),
                )
                .get(5, TimeUnit.SECONDS)
        checkNotNull(OpenCodeDocumentStartInjector.parseIdentifier(response))
    }

    private fun await(label: String, condition: () -> Boolean) =
        OpenCodeJcefTestHelper.awaitCondition(label, condition = condition)

    private fun js(browser: JBCefBrowser, expression: String): String =
        OpenCodeJcefTestHelper.evaluateString(browser, expression)
}
