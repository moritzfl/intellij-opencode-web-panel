package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.browsers.BrowserLauncher
import com.intellij.ide.browsers.BrowserLauncherAppless
import com.intellij.ide.browsers.WebBrowser
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.intellij.ui.UiInterceptors
import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationMissLog
import de.moritzf.opencodewebpanel.server.OpenCodeNavigationAnalysis
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxOpenCodeVersion
import de.moritzf.opencodewebpanel.server.SbxProcessRunner
import de.moritzf.opencodewebpanel.server.SbxSandboxRecordStore
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsConfigurable
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeNavigationMissesAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePageLifecycle
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeRestartServerAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import de.moritzf.opencodewebpanel.toolWindow.openCodeGearActions
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JList
import javax.swing.JTextArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun recordsOnlyOptedInMissesAndRunsOnePrivateSearchConversation() {
        smoke(sandbox = false)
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

    private fun smoke(sandbox: Boolean, liveModel: String? = null) {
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
        val v2 =
            if (cli == null) true
            else
                Regex("""(?:^|\s)[vV]?2\.\d+\.\d+\b""")
                    .containsMatchIn(
                        ProcessBuilder(cli, "--version").start().inputStream.bufferedReader().use {
                            it.readText()
                        },
                    )
        if (liveModel != null) assertTrue("The live provider check uses OpenCode 2.x", v2)
        val ide = temp.newFolder("ide project").toPath().toRealPath()
        val root = temp.newFolder("opencode project").toPath().toRealPath()
        val workspace = root.resolve("app")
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
                    .inheritIO()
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
        val runtime = if (sandbox) "Docker Sandbox" else "Dedicated Server"
        val guestPort = 41237
        val name = SbxCli.sandboxName(root.toString())
        val node = System.getenv("OPENCODE_NAVIGATION_SBX_NODE")
        val guestNode =
            if (sandbox && !node.isNullOrBlank()) {
                val binary = Files.copy(Path.of(node), workspace.resolve("fixture-node"))
                assertTrue(binary.toFile().setExecutable(true))
                "./fixture-node"
            } else "node"
        if (sbx != null) {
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
                            workingDirectory = "./app",
                            enableIntellijMcp = false,
                            protectSandboxFiles = false,
                            persistSandboxSessions = false,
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
        if (liveModel == null) {
            Files.createDirectories(workspace.resolve("src"))
            Files.writeString(workspace.resolve("src/Main.kt"), "fun main() = Unit\n")
            Files.writeString(workspace.resolve("src/Other.kt"), "package sample\nclass Widget\n")
        }

        val modelScript = workspace.resolve("model.mjs")
        if (liveModel == null) {
            checkNotNull(javaClass.getResourceAsStream("/jcef/navigation-model.mjs")).use {
                Files.copy(it, modelScript, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val modelLog = temp.newFile("model.log").toPath()
        fun startModel(command: List<String>) =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(modelLog.toFile())
                .start()
        fun modelPort(model: Process): Int {
            var port: Int? = null
            await("local model") {
                val output = Files.readString(modelLog)
                assertTrue(output, model.isAlive)
                port = Regex("fixture port=(\\d+)").find(output)?.groupValues?.get(1)?.toInt()
                port != null
            }
            return checkNotNull(port)
        }
        var model =
            if (sandbox || liveModel != null) null
            else startModel(listOf("node", modelScript.toString()))
        try {
            val settings =
                OpenCodeSettingsState().apply {
                    useSharedService = false
                    if (cli != null) {
                        binaryMode = OpenCodeBinaryMode.CUSTOM.name
                        val config =
                            if (liveModel == null) modelConfig(v2, modelPort(checkNotNull(model)))
                            else liveModelConfig(liveModel)
                        binaryPath = isolatedLauncher(cli, config, liveModel != null).toString()
                    }
                    waitForIntellijMcpServer = false
                    enableServerLogs = false
                    notifyOpenCodeUpdates = false
                    enableSystemNotifications = false
                }
            app.replaceService(OpenCodeSettingsState::class.java, settings, disposable.disposable)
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
                openCodeProjectDirectory = (if (sandbox) root else workspace).toString()
            }
            projects.openProject(ide, OpenProjectTask.build().withProject(project))
            val backend = OpenCodeServerBackendRegistry.getInstance().backendFor(project)
            var frame: JFrame? = null
            try {
                val controller = OpenCodePanelController.getInstance(project)
                app.invokeAndWait {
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
                val serverWorkspace =
                    if (sandbox) SbxCli.guestBindPath(workspace.toString())
                    else workspace.toString()
                if (sbx != null) {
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
                val content = checkNotNull(controller.content())
                fun field(name: String, panel: OpenCodeWebToolWindowContent = content) =
                    OpenCodeWebToolWindowContent::class
                        .java
                        .getDeclaredField(name)
                        .apply { isAccessible = true }
                        .get(panel)
                val browser = field("browser") as JBCefBrowser
                val lifecycle = field("pageLifecycle") as OpenCodePageLifecycle
                await("the panel's initial OpenCode document") {
                    browser.cefBrowser.url.orEmpty().startsWith("${connection.url}/") &&
                        lifecycle.loadSucceeded
                }
                val query =
                    "?directory=" + URLEncoder.encode(serverWorkspace, StandardCharsets.UTF_8)
                val base = if (v2) "/api/session" else "/session"
                val seed =
                    api(
                        connection,
                        base + if (v2) "" else query,
                        JsonObject().apply {
                            addProperty("title", "Original conversation")
                            if (v2)
                                add(
                                    "location",
                                    JsonObject().apply {
                                        addProperty("directory", serverWorkspace)
                                    },
                                )
                            if (liveModel != null) {
                                add(
                                    "permissions",
                                    JsonParser.parseString(
                                        """[{"action":"*","resource":"*","effect":"deny"}]""",
                                    ),
                                )
                            }
                        },
                    )
                val originalId =
                    (if (v2) seed.asJsonObject.getAsJsonObject("data") else seed.asJsonObject)
                        .get("id")
                        .asString
                val text =
                    if (liveModel == null) "Render navigation fixture"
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
                await("fixture model Markdown") {
                    val messages =
                        api(connection, "$base/$originalId/message" + if (v2) "" else query)
                    if (liveModel == null) messages.toString().contains("MissingFile.kt")
                    else assistantText(messages).contains("[Missing file](src/MissingFile.kt)")
                }
                app.invokeAndWait {
                    OpenCodeWebToolWindowContent::class
                        .java
                        .getDeclaredMethod(
                            "loadProjectPageAt",
                            OpenCodeServerConnection::class.java,
                            String::class.java,
                        )
                        .apply { isAccessible = true }
                        .invoke(content, connection, originalId)
                }
                await("live Markdown and navigation handlers") {
                    lifecycle.loadSucceeded &&
                        OpenCodeServerProtocol.sessionIdFromUrl(browser.cefBrowser.url) ==
                            originalId &&
                        js(
                            browser,
                            "!!document.querySelector('[data-component=markdown] code') && !!window.__opencodeIntellijCodeNavInstalled",
                        ) == "true"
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
                clickMarkdown(browser, "a", "Logging off")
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
                clickMarkdown(browser, "a", "Existing file")
                clickMarkdown(browser, "a", "Missing file")
                await("unresolved file reaching the local log") { log.snapshot().size == 1 }
                clickMarkdown(browser, "code", reference)
                await("unresolved class reaching the local log") { log.snapshot().size == 2 }
                val diskLog = OpenCodeNavigationMissLog(logFile)
                assertTrue(Files.isRegularFile(logFile))
                assertEquals(log.snapshot(), diskLog.snapshot())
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
                    assertFalse(Files.readString(modelLog).contains("analysis tools="))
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
                        details,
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
                useLog { dialog ->
                    val entries = dialogField(dialog, "misses") as JList<*>
                    assertEquals(2, entries.model.size)
                    clickDialogAction(dialog, "Run Analysis")
                }
                OpenCodeJcefTestHelper.awaitCondition(
                    "report shown in production panel",
                    timeoutSeconds = if (liveModel == null) 60 else 120,
                ) {
                    js(
                        browser,
                        "[...document.querySelectorAll('[data-component=markdown]')].some(" +
                            "el => el.textContent.includes('$expectedMatch')" +
                            (if (publicRepo == null) ""
                            else " && el.textContent.includes('$publicRepo')") +
                            ")",
                    ) == "true"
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
                val messages =
                    api(connection, "$base/$analysisId/message" + if (v2) "" else query).toString()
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
                    assertTrue(Files.readString(modelLog).contains("evidence=true"))
                } else {
                    verifyLiveReport(
                        connection,
                        analysisId,
                        liveModel,
                        expectedMatch,
                        checkNotNull(publicRepo),
                    )
                }
                useLog { dialog ->
                    clickDialogAction(dialog, "Clear Log")
                    assertFalse(dialogAction(dialog, "Run Analysis").isEnabled)
                    clickDialogAction(dialog, "Close")
                }
                assertTrue(log.snapshot().isEmpty())
                assertFalse(Files.exists(logFile))
                if (!sandbox && liveModel == null) {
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
                    startAction.update(startEvent)
                    assertEquals("Start OpenCode Server", startEvent.presentation.text)
                    app.invokeAndWait {
                        assertEquals("Start", (controller.preferredFocus() as JButton).text)
                        startAction.actionPerformed(startEvent)
                    }
                    await("Start reuses the parked browser and delivers an interactive page") {
                        val url = backend.getConnection()?.url ?: return@await false
                        assertTrue(controller.content() === content)
                        lifecycle.loadSucceeded &&
                            browser.cefBrowser.url.orEmpty().startsWith("$url/") &&
                            js(browser, "!!window.__opencodeIntellijCodeNavInstalled") == "true"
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
                            js(next, "!!window.__opencodeIntellijCodeNavInstalled") == "true"
                    }
                    println("Dedicated Stop, Start and Restart verified")
                }
                println(
                    "Navigation diagnostics smoke passed: $runtime, OpenCode ${connection.version}",
                )
            } finally {
                val stopped = CountDownLatch(1)
                backend.stopServer { stopped.countDown() }
                assertTrue("Fixture server stop", stopped.await(20, TimeUnit.SECONDS))
                app.invokeAndWait {
                    frame?.dispose()
                    projects.forceCloseProject(project)
                }
            }
        } finally {
            model?.let {
                it.destroy()
                if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly()
            }
            if (sbx != null) {
                val owned = SbxSandboxRecordStore.getInstance().recordFor(root.toString())
                val existing = sandboxInventory(sbx, root).singleOrNull { it.name == name }
                if (existing != null) {
                    check(owned?.matches(existing) == true) {
                        "Refusing to remove a sandbox not owned by the fixture"
                    }
                    val removed =
                        SbxProcessRunner.run(
                            SbxCli.buildRmForceCommand(sbx, name),
                            emptyMap(),
                            60_000,
                            root,
                        )
                    assertEquals(removed.output, 0, removed.exitCode)
                }
                SbxSandboxRecordStore.getInstance().remove(root.toString())
            }
        }
    }

    private fun sandboxInventory(sbx: String, root: Path) =
        SbxProcessRunner.run(SbxCli.buildLsCommand(sbx), emptyMap(), 30_000, root).let {
            assertEquals(it.output, 0, it.exitCode)
            SbxCli.parseLsJson(it.stdout)
        }

    private fun modelConfig(v2: Boolean, port: Int): String {
        val url = "http://127.0.0.1:$port/v1"
        val provider =
            if (v2) {
                """"providers":{"fixture":{"name":"Fixture","env":["FIXTURE_KEY"],"package":"@opencode/ai/providers/openai-compatible","settings":{"baseURL":"$url","apiKey":"navigation-fixture"},"models":{"fixture-model":{"name":"Fixture","limit":{"context":100000,"output":2000},"capabilities":{"toolCall":true}}}}}"""
            } else {
                """"share":"disabled","provider":{"fixture":{"name":"Fixture","env":["FIXTURE_KEY"],"npm":"@ai-sdk/openai-compatible","options":{"baseURL":"$url"},"models":{"fixture-model":{"name":"Fixture","limit":{"context":100000,"output":2000},"tool_call":true}}}}"""
            }
        return """{"model":"fixture/fixture-model","enabled_providers":["fixture"],$provider}"""
    }

    private fun liveModelConfig(model: String): String =
        JsonObject()
            .apply {
                addProperty("model", model)
                add("enabled_providers", JsonArray().apply { add(model.substringBefore('/')) })
                addProperty("update", "disable")
            }
            .toString()

    private fun assistantParts(messages: JsonElement): List<JsonObject> =
        messages.asJsonObject
            .getAsJsonArray("data")
            .map(JsonElement::getAsJsonObject)
            .filter { it.get("type").asString == "assistant" }
            .flatMap { it.getAsJsonArray("content").map(JsonElement::getAsJsonObject) }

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
        assertTrue("No provider token usage: $tokens", input + cached > 0 && output > 0)
        val messages = api(connection, "/api/session/$sessionId/message")
        val models =
            messages.asJsonObject
                .getAsJsonArray("data")
                .map(JsonElement::getAsJsonObject)
                .filter { it.get("type").asString == "assistant" }
                .map { it.getAsJsonObject("model") }
                .map { "${it.get("providerID").asString}/${it.get("id").asString}" }
                .toSet()
        assertEquals(setOf(model.substringBefore('#')), models)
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
        assertTrue(report, report.contains(expectedMatch) && report.contains(publicRepo))
        println(
            "Live navigation report ($model, $input input + $cached cached, $output output tokens):\n$report",
        )
    }

    private fun isolatedLauncher(cli: String, configJson: String, live: Boolean): Path {
        val root = temp.newFolder("isolated server").toPath()
        val env =
            listOf("HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME")
                .associateWith { Files.createDirectories(root.resolve(it)) }
        val config =
            Files.createDirectories(env.getValue("XDG_CONFIG_HOME").resolve("opencode"))
                .resolve("opencode.json")
        Files.writeString(config, configJson)
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        val assignments =
            env.entries.joinToString(" ") { (key, value) -> "$key=${quote(value.toString())}" }
        val providerEnv =
            if (live) {
                // Forward only an explicitly supplied key, never the host configuration or auth DB.
                """ MISTRAL_API_KEY="${'$'}{MISTRAL_API_KEY:-}" """
            } else " OPENCODE_DISABLE_MODELS_FETCH=1 "
        val wrapper = root.resolve("run-opencode")
        Files.writeString(
            wrapper,
            """
            #!/bin/sh
            exec env -i PATH="${'$'}PATH" $assignments OPENCODE_TEST_HOME=${quote(env.getValue("HOME").toString())} OPENCODE_SERVER_PASSWORD="${'$'}OPENCODE_SERVER_PASSWORD" OPENCODE_DISABLE_PROJECT_CONFIG=1 OPENCODE_DISABLE_MODELS_FETCH=1 OPENCODE_DISABLE_AUTOUPDATE=1 FIXTURE_KEY=local-fixture ${quote(cli)} "${'$'}@"
            """
                .trimIndent()
                .replace(" OPENCODE_DISABLE_MODELS_FETCH=1 ", providerEnv) + "\n",
        )
        assertTrue(wrapper.toFile().setExecutable(true))
        return wrapper
    }

    private fun api(
        connection: OpenCodeServerConnection,
        path: String,
        body: JsonObject? = null,
    ): com.google.gson.JsonElement {
        val http = URI(connection.url + path).toURL().openConnection() as HttpURLConnection
        return try {
            http.connectTimeout = 5_000
            http.readTimeout = 5_000
            http.setRequestProperty(
                "Authorization",
                OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
            )
            if (body != null) {
                http.requestMethod = "POST"
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/json")
                http.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status = http.responseCode
            assertTrue("$path returned $status", status in 200..299)
            val response = http.inputStream.bufferedReader().use { it.readText() }
            if (response.isBlank()) JsonObject() else JsonParser.parseString(response)
        } finally {
            http.disconnect()
        }
    }

    private fun clickMarkdown(browser: JBCefBrowser, tag: String, text: String) {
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

    private fun await(label: String, condition: () -> Boolean) =
        OpenCodeJcefTestHelper.awaitCondition(label, condition = condition)

    private fun js(browser: JBCefBrowser, expression: String): String =
        OpenCodeJcefTestHelper.evaluateString(browser, expression)
}
