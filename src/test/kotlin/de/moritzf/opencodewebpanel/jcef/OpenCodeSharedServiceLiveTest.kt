package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.wm.impl.IdeGlassPaneImpl
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeRestartScope
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.features.OpenCodeChatInputService
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceConnection
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeAutoAcceptPermissionsAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import javax.swing.KeyStroke
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun startIsolatedService(
    builder: ProcessBuilder,
    root: Path,
    extraEnvironment: Map<String, String> = emptyMap(),
    disableProjectConfig: Boolean = true,
): Process =
    builder
        .directory(root.toFile())
        .apply {
            val env = environment()
            val keep = setOf("PATH", "SYSTEMROOT", "TMPDIR", "TEMP", "TMP", "PATHEXT", "COMSPEC")
            env.keys.removeIf { it.uppercase() !in keep }
            env.putAll(extraEnvironment)
            env["HOME"] = root.toString()
            env["USERPROFILE"] = root.toString()
            if (SystemInfo.isWindows) {
                env["APPDATA"] = Files.createDirectories(root.resolve("appdata")).toString()
                env["LOCALAPPDATA"] =
                    Files.createDirectories(root.resolve("local-appdata")).toString()
            }
            env["OPENCODE_TEST_HOME"] = root.toString()
            if (disableProjectConfig) env["OPENCODE_DISABLE_PROJECT_CONFIG"] = "1"
            else env.remove("OPENCODE_DISABLE_PROJECT_CONFIG")
            env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
            env["OPENCODE_DISABLE_MODELS_FETCH"] = "1"
            for (dir in listOf("state", "config", "cache", "data")) {
                env["XDG_${dir.uppercase()}_HOME"] = root.resolve(dir).toString()
            }
        }
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()

internal fun terminateIsolatedService(process: Process) {
    process.destroy()
    if (!process.waitFor(8, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
}

/** Opt-in. Use a foreground service in a private home; never run service stop against the host. */
class OpenCodeSharedServiceLiveTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun twoPanelsShareOneServiceAndRecoverFromExternalReplacement() {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val cli =
            System.getenv("OPENCODE_JCEF_EXECUTABLE")
                ?: checkNotNull(OpenCodeServerProtocol.detectExecutablePath())
        val minimum = OpenCodeSharedServiceDiscovery.MINIMUM_VERSION
        assumeTrue(
            "Requires OpenCode 2.x from $minimum",
            OpenCodeSharedServiceDiscovery.supportsPairing(
                OpenCodeExecutableProbes.openCode(cli).version,
            ),
        )
        val root = temp.root.toPath().toRealPath()
        var port = ServerSocket(0).use { it.localPort }
        val config = root.resolve("config/opencode/service.json")
        val registration = root.resolve("state/opencode/service.json")
        Files.createDirectories(config.parent)
        Files.writeString(config, """{"port":$port}""")
        val launched = ConcurrentLinkedQueue<Process>()
        fun launch(builder: ProcessBuilder = ProcessBuilder(cli, "serve", "--service")) =
            startIsolatedService(builder, root).also(launched::add)
        fun terminate(process: Process) = terminateIsolatedService(process)
        val app = ApplicationManager.getApplication()
        val registry =
            OpenCodeServerBackendRegistry(
                OpenCodeSharedServiceConnection(
                    // Exercise the production command, isolating only the home and environment.
                    OpenCodeSharedServiceDiscovery(registration, config, launch = ::launch),
                ),
            )
        app.replaceService(
            OpenCodeServerBackendRegistry::class.java,
            registry,
            disposable.disposable,
        )
        app.replaceService(
            OpenCodeSettingsState::class.java,
            OpenCodeSettingsState().apply {
                binaryMode = OpenCodeBinaryMode.CUSTOM.name
                binaryPath = cli
                waitForIntellijMcpServer = false
                notifyOpenCodeUpdates = false
            },
            disposable.disposable,
        )
        val projects = ProjectManagerEx.getInstanceEx()
        val frames = mutableMapOf<Project, JFrame>()
        val events = ConcurrentLinkedQueue<OpenCodeGlobalEvent>()
        app.messageBus
            .connect(disposable.disposable)
            .subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                object : OpenCodeGlobalEventListener {
                    override fun eventReceived(event: OpenCodeGlobalEvent) {
                        events.add(event)
                    }
                },
            )
        val draftWarnings = ConcurrentLinkedQueue<String>()
        fun open(name: String, location: String? = null): Project {
            val dir = Files.createDirectory(root.resolve(name))
            if (name == "beta") {
                // A real project ID is required for the native project-scoped permission toggle.
                fun git(vararg args: String) {
                    val process = ProcessBuilder("git", *args).directory(dir.toFile()).start()
                    check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0)
                }
                git("init", "-q")
                git(
                    "-c",
                    "user.name=Test",
                    "-c",
                    "user.email=test@example.invalid",
                    "commit",
                    "-qm",
                    "Fixture",
                    "--allow-empty",
                )
            }
            val project =
                checkNotNull(
                    projects.newProject(dir, OpenProjectTask.build().withProjectName(name)),
                )
            project.putUserData(ProjectImpl.RUN_START_UP_ACTIVITIES, false)
            TrustedProjects.setProjectTrusted(project, true)
            if (location != null) {
                OpenCodeProjectSettingsState.getInstance(project).apply {
                    projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
                    openCodeProjectDirectory = location
                }
            }
            projects.openProject(dir, OpenProjectTask.build().withProject(project))
            val controller = OpenCodePanelController.getInstance(project)
            app.invokeAndWait {
                if (name == "alpha") {
                    project.messageBus
                        .connect(disposable.disposable)
                        .subscribe(
                            Notifications.TOPIC,
                            object : Notifications {
                                override fun notify(notification: Notification) {
                                    if (notification.title == "Add to OpenCode Chat")
                                        draftWarnings += notification.content
                                }
                            },
                        )
                    OpenCodeChatInputService.getInstance(project).prepareDraft(project) {
                        listOf("unsent context from IDE")
                    }
                }
                controller.ensurePanel()
                frames[project] =
                    JFrame(name).apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(850, 650)
                        add(controller.toolWindowComponent)
                        isVisible = true
                    }
            }
            return project
        }
        fun close(project: Project) = app.invokeAndWait {
            frames.remove(project)?.dispose()
            projects.forceCloseProject(project)
        }
        fun browser(project: Project): JBCefBrowser {
            val content = checkNotNull(OpenCodePanelController.getInstance(project).content())
            return OpenCodeWebToolWindowContent::class
                .java
                .getDeclaredField("browser")
                .apply { isAccessible = true }
                .get(content) as JBCefBrowser
        }
        fun evaluate(project: Project, js: String) =
            OpenCodeJcefTestHelper.evaluateString(browser(project), js)
        fun connected(project: Project): OpenCodeSharedServiceBackend {
            OpenCodeJcefTestHelper.awaitCondition("shared connection in ${project.name}") {
                val backend = registry.backendFor(project) as? OpenCodeSharedServiceBackend
                assertNull(
                    "Shared connection in ${project.name}; launches=${launched.size}, " +
                        "last exit=${launched.lastOrNull()?.takeUnless { it.isAlive }?.exitValue()}, " +
                        "registered=${Files.isRegularFile(registration)}",
                    backend?.startFailureMessage(),
                )
                backend?.getConnection() != null
            }
            return registry.backendFor(project) as OpenCodeSharedServiceBackend
        }
        try {
            val alpha = open("alpha")
            val beta = open("beta")
            val a = connected(alpha)
            val b = connected(beta)
            var process = launched.single()
            val rune = OpenCodeServerProtocol.isRuneWebUi(b.getServerVersion())
            val composer =
                if (rune)
                    "!!document.querySelector('canvas[data-rune-canvas]') && !!document.querySelector('#composer')"
                else "!!document.querySelector('main [contenteditable=true]')"
            assertEquals("http://127.0.0.1:$port", a.getServerUrl())
            fun awaitProjectDraft(project: Project) {
                val backend = registry.backendFor(project)
                OpenCodeJcefTestHelper.awaitCondition("authenticated draft in ${project.name}") {
                    assertNull(backend.startFailureMessage())
                    val url = browser(project).cefBrowser.url.orEmpty()
                    val draft =
                        if (rune)
                            url.startsWith("${backend.getBrowserUrl()}/?") &&
                                OpenCodeServerProtocol.routeDirectoryFromUrl(url) ==
                                    project.basePath &&
                                OpenCodeServerProtocol.sessionIdFromUrl(url) == null
                        else url.startsWith("${backend.getBrowserUrl()}/new-session")
                    backend.getConnection() != null &&
                        draft &&
                        evaluate(project, composer) == "true"
                }
                assertEquals(
                    project.basePath,
                    evaluate(
                        project,
                        if (rune) "new URLSearchParams(location.search).get('directory')"
                        else
                            "JSON.parse(localStorage.getItem('opencode.window.browser.dat:tabs'))[0].directory",
                    ),
                )
            }
            fun awaitDisconnected(project: Project) {
                OpenCodeJcefTestHelper.awaitCondition("web client unloaded in ${project.name}") {
                    browser(project)
                        .cefBrowser
                        .url
                        .orEmpty()
                        .startsWith("data:text/html,Disconnected")
                }
            }
            awaitProjectDraft(alpha)
            awaitProjectDraft(beta)
            val chat = OpenCodeChatInputService.getInstance(alpha)
            if (rune) {
                // On a slow startup the Wasm client can normalize the project URL after the IDE
                // has offered context but before the active tab has been persisted.
                app.invokeAndWait { chat.dispatchPending() }
                evaluate(alpha, "history.replaceState(history.state, '', location.href)")
            }
            val draftText =
                "document.querySelector('textarea[enterkeyhint=send]')?.value ?? " +
                    "document.querySelector('main [contenteditable=true]')?.textContent"
            try {
                OpenCodeJcefTestHelper.awaitCondition("queued context in the first project draft") {
                    assertNull("Unexpected draft warning", draftWarnings.peek())
                    chat.queuedCount() == 0 &&
                        evaluate(alpha, draftText) == "unsent context from IDE"
                }
            } catch (error: AssertionError) {
                val state =
                    OpenCodeJcefTestHelper.diagnosticSnapshot(
                        browser(alpha),
                        """({
                            result: window.__ocwpLastDraft?.result,
                            activity: window.__ocwpDraftActivity?.last,
                            focused: document.hasFocus(), active: document.activeElement?.tagName,
                            composer: document.querySelector('#composer')?._a11yPath,
                            length: ($draftText)?.length,
                            owners: Object.keys(sessionStorage).filter(k => k.startsWith('opencode.tab_window_id.')).length
                        })""",
                    )
                throw AssertionError(
                    "Draft delivery: queued=${chat.queuedCount()}, warnings=$draftWarnings, state=$state",
                    error,
                )
            }
            assertNotEquals("unsent context from IDE", evaluate(beta, draftText))
            assertNotEquals(a.getBrowserUrl(), b.getBrowserUrl())
            val connection = checkNotNull(b.getConnection())
            assertEquals(connection.url, a.getServerUrl())
            assertTrue(connection.password == a.getServerPassword())
            val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
            // Suspend only the isolated foreground fixture. A busy service can miss multiple
            // health probes while the loaded page and its unsent draft are still usable.
            if (Files.isExecutable(Path.of("/bin/kill"))) {
                val owner =
                    JsonParser.parseString(Files.readString(registration))
                        .asJsonObject
                        .get("pid")
                        .asLong
                assertEquals("Fixture must own its service process", process.pid(), owner)
                fun signal(name: String) {
                    check(process.isAlive)
                    check(
                        ProcessBuilder("/bin/kill", "-$name", process.pid().toString())
                            .start()
                            .waitFor() == 0,
                    )
                }
                val before = checkNotNull(a.getConnection())
                val verified = CountDownLatch(1)
                val panel = checkNotNull(OpenCodePanelController.getInstance(beta).content())
                app.invokeAndWait {
                    panel.dispatchOpenCodeCommand(OpenCodeBrowserCommand.FOCUS_INPUT)
                }
                OpenCodeJcefTestHelper.awaitCondition("focused draft before the service stalls") {
                    evaluate(
                        beta,
                        if (rune) "document.activeElement?.matches('textarea')"
                        else "document.activeElement?.isContentEditable",
                    ) == "true"
                }
                assertEquals(
                    "true",
                    evaluate(
                        beta,
                        "(window.__draft = document.activeElement, document.execCommand('insertText', false, 'unsent draft'))",
                    ),
                )
                fun assertDraft() {
                    assertEquals(
                        "unsent draft",
                        evaluate(beta, "window.__draft?.value ?? window.__draft?.textContent"),
                    )
                    assertEquals("true", evaluate(beta, "window.__draft?.isConnected"))
                }
                assertDraft()
                try {
                    signal("STOP")
                    b.verifyServerNow { verified.countDown() }
                    OpenCodeJcefTestHelper.awaitCondition("two missed health probes", 30) {
                        assertNull(b.startFailureMessage())
                        a.state.retrying && b.state.retrying
                    }
                    assertEquals(1L, verified.count)
                    assertDraft()
                } finally {
                    signal("CONT")
                }
                OpenCodeJcefTestHelper.await(verified, "automatic recovery after a busy service")
                assertTrue(!a.state.retrying && !b.state.retrying)
                assertTrue(before === a.getConnection() && connection === b.getConnection())
                assertDraft()
                assertEquals(1, launched.size)
            }
            fun post(path: String, body: String): JsonObject {
                val response =
                    OpenCodeHttpTransport.httpPostJsonResponse(
                        connection.url + path,
                        auth,
                        body,
                        2000,
                        8000,
                        65536,
                    )
                return JsonParser.parseString((response as OpenCodeProtocolResult.Success).value)
                    .asJsonObject
                    .getAsJsonObject("data")
            }
            val session =
                post(
                        "/api/session",
                        JsonObject()
                            .apply {
                                add(
                                    "location",
                                    JsonObject().apply { addProperty("directory", beta.basePath) },
                                )
                                add(
                                    "permissions",
                                    JsonParser.parseString(
                                        """[{"action":"fixture","resource":"*","effect":"ask"}]""",
                                    ),
                                )
                            }
                            .toString(),
                    )
                    .get("id")
                    .asString
            val path = "/api/session/$session/form"
            val id =
                post(path, """{"title":"Test form","fields":[{"type":"string","key":"sample"}]}""")
                    .get("id")
                    .asString
            OpenCodeJcefTestHelper.awaitCondition("form delivered to beta") {
                events.any {
                    it.backendId == b.backendId &&
                        it.type == "question.asked" &&
                        it.properties.toString().contains(id)
                }
            }
            assertTrue(
                events.none {
                    it.backendId == a.backendId && it.properties.toString().contains(id)
                },
            )
            val alphaPermissions = OpenCodeNotificationFixture(alpha, disposable.disposable)
            val betaPermissions = OpenCodeNotificationFixture(beta, disposable.disposable)
            assertTrue(
                OpenCodeHttpTransport.httpPostJson(
                    connection.url + "$path/$id/reply",
                    auth,
                    """{"answer":{"sample":"done"}}""",
                    2000,
                    5000,
                ),
            )
            val permission =
                post(
                    "/api/session/$session/permission",
                    """{"action":"fixture","resources":["sample.txt"]}""",
                )
            assertEquals("ask", permission.get("effect").asString)
            val requestID = permission.get("id").asString
            OpenCodeJcefTestHelper.awaitCondition("one permission request in beta") {
                events.any {
                    it.type == "permission.asked" && it.properties.toString().contains(requestID)
                }
            }
            betaPermissions.verifyActionSettings()
            betaPermissions.verifyTrustChanges(b.backendId, checkNotNull(beta.basePath), alpha)
            alphaPermissions.assertNoOtherRequests()
            close(alpha)
            assertNull(a.getConnection())
            assertTrue(process.isAlive)
            // Another IDE project can point at the same OpenCode Location. It must take over a
            // pending review if the original panel loses trust, without duplicating notifications.
            val originalDraft = evaluate(beta, draftText)
            val sibling = open("sibling", checkNotNull(beta.basePath))
            val siblingPermissions = OpenCodeNotificationFixture(sibling, disposable.disposable)
            assertTrue(connected(sibling) === b)
            // Solid leaves a new window on Home when this origin already has a draft.
            val solidHome = "!!document.querySelector('main [data-action=home-new-session]')"
            OpenCodeJcefTestHelper.awaitCondition("verified panel for the same Location") {
                b.verified(sibling) &&
                    OpenCodeServerProtocol.isOpenCodeServerPage(
                        connection.browserUrl,
                        browser(sibling).cefBrowser.url,
                    ) &&
                    evaluate(sibling, if (rune) composer else solidHome) == "true"
            }
            val siblingReview = betaPermissions.verifySharedReview(siblingPermissions)
            close(sibling)
            assertTrue(siblingReview.isExpired)
            assertTrue(b.verified(beta))
            assertEquals(connection, b.getConnection())
            assertEquals(originalDraft, evaluate(beta, draftText))
            betaPermissions.allowOnce(session, "sample.txt", pattern = null) {
                val pending =
                    OpenCodeServerProtocol.fetchPendingRequestsResult(
                        connection.url,
                        auth,
                        OpenCodeServerProtocol.PERMISSION_LIST_PATH,
                        checkNotNull(beta.basePath),
                        wireProtocol = connection.wireProtocol,
                    ) as OpenCodeProtocolResult.Success
                pending.value.any { it.id == requestID }
            }
            OpenCodeJcefTestHelper.awaitCondition("permission reply in beta") {
                events.any {
                    it.type == "permission.replied" && it.properties.toString().contains(requestID)
                }
            }
            assertEquals(
                listOf(b.backendId),
                events
                    .filter {
                        it.type == "permission.asked" &&
                            it.properties.toString().contains(requestID)
                    }
                    .map { it.backendId },
            )
            if (
                OpenCodeServerProtocol.parseOpenCodeVersion(connection.version)!! >=
                    OpenCodeServerProtocol.parseOpenCodeVersion("2.5.0")!!
            ) {
                val panel = checkNotNull(OpenCodePanelController.getInstance(beta).content())
                val url =
                    OpenCodeServerProtocol.buildServerSessionUrl(
                        connection.browserUrl,
                        session,
                        connection.version,
                        beta.basePath,
                    )
                val client = browser(beta)
                val action = OpenCodeAutoAcceptPermissionsAction()
                fun eventFor(target: AnAction) =
                    AnActionEvent.createEvent(
                        target,
                        SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, beta),
                        null,
                        ActionPlaces.UNKNOWN,
                        ActionUiKind.NONE,
                        null,
                    )
                fun checked(): Boolean {
                    val event = eventFor(action)
                    action.update(event)
                    return Toggleable.isSelected(event.presentation)
                }
                fun enabled() = eventFor(action).also { action.update(it) }.presentation.isEnabled
                assertTrue("draft must not toggle the global default", !enabled())
                if (rune) {
                    OpenCodeJcefTestHelper.loadSession(client, connection.browserUrl, url)
                } else {
                    // Solid can navigate from the draft without loading a new document.
                    evaluate(
                        beta,
                        "(history.pushState({}, '', '$url'), window.dispatchEvent(new PopStateEvent('popstate')))",
                    )
                }
                OpenCodeJcefTestHelper.awaitCondition("verified project session") {
                    enabled() &&
                        evaluate(
                            beta,
                            "$composer && !!window.__opencodeIntellijAutoAcceptStateReport",
                        ) == "true"
                }
                // Simulate losing the verified scope while the SPA stays on the same route.
                app.invokeAndWait {
                    panel.javaClass
                        .getDeclaredMethod("clearDisplayedSession")
                        .apply { isAccessible = true }
                        .invoke(panel)
                    assertTrue(!enabled())
                }
                OpenCodeJcefTestHelper.awaitCondition("gear menu recovers missing session scope") {
                    enabled()
                }
                val keymap = KeymapManager.getInstance().activeKeymap
                val shortcut = KeyboardShortcut(KeyStroke.getKeyStroke("ctrl alt shift F11"), null)
                val focus = OpenCodeBrowserCommand.FOCUS_INPUT.intellijActionID
                evaluate(beta, "document.activeElement?.blur()")
                app.invokeAndWait {
                    assertTrue(keymap.getActionIdList(shortcut).isEmpty())
                    keymap.addShortcut(focus, shortcut)
                    try {
                        val local =
                            ActionUtil.getActions(client.component).single {
                                shortcut in it.shortcutSet.shortcuts
                            }
                        local.actionPerformed(eventFor(local))
                    } finally {
                        keymap.removeShortcut(focus, shortcut)
                    }
                }
                OpenCodeJcefTestHelper.awaitCondition("newly assigned Focus Chat Input shortcut") {
                    evaluate(
                        beta,
                        if (rune) "document.activeElement?.matches('textarea')"
                        else "document.activeElement?.isContentEditable",
                    ) == "true"
                }
                val settingsKey = if (rune) "opencode.global.dat:settings.v3" else "settings.v3"
                fun approved() =
                    evaluate(
                        beta,
                        "(() => { const p = JSON.parse(localStorage.getItem('$settingsKey'))?.permissions;" +
                            "const key = 'local\\u0000${connection.projectID}';" +
                            "return (p?.autoApproveProjects?.[key] ?? p?.projects?.[key]) === true; })()",
                    ) == "true"
                assertTrue(!checked())
                app.invokeAndWait {
                    action.actionPerformed(eventFor(action))
                    assertTrue("menu update before JCEF callback", checked())
                }
                OpenCodeJcefTestHelper.awaitCondition("project auto-accept enabled in OpenCode") {
                    approved()
                }
                assertTrue("first gear update reflects the page", checked())
                // A modal can swallow the key. An unconfirmed check mark must revert to the
                // saved state even when the browser sends no settings change at all.
                evaluate(
                    beta,
                    "window.addEventListener('keydown', e => e.stopImmediatePropagation(), {capture:true, once:true})",
                )
                app.invokeAndWait {
                    panel.togglePermissionAutoAccept()
                    assertTrue(!checked())
                }
                OpenCodeJcefTestHelper.awaitCondition("ignored shortcut restores the saved state") {
                    checked()
                }
                fun move(directory: String) {
                    assertTrue(
                        OpenCodeHttpTransport.httpPostJson(
                            "${connection.url}/api/session/$session/move",
                            auth,
                            JsonObject().apply { addProperty("directory", directory) }.toString(),
                            2000,
                            8000,
                        ),
                    )
                }
                OpenCodeSettingsState.getInstance().warnForeignSession = true
                move(root.resolve("alpha").toString())
                OpenCodeJcefTestHelper.awaitCondition("foreign border without a route change") {
                    panel.component.border != null && !enabled() && !checked()
                }
                move(checkNotNull(beta.basePath))
                OpenCodeJcefTestHelper.awaitCondition("home project and checkbox restored") {
                    panel.component.border == null && enabled() && checked()
                }
                assertTrue(
                    OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                        connection.browserUrl,
                        client.cefBrowser.url,
                        url,
                    ),
                )
                app.invokeAndWait {
                    panel.togglePermissionAutoAccept()
                    assertTrue("shortcut updates the menu immediately", !checked())
                }
                OpenCodeJcefTestHelper.awaitCondition(
                    "project auto-accept disabled from shortcut",
                ) {
                    !checked() && !approved()
                }
            }
            fun expectReload(description: String, action: () -> Unit) {
                // A new connection can be published while the old document is still alive.
                // Evaluating JS during navigation can target a disappearing execution context.
                val client = browser(beta)
                val loaded = CountDownLatch(1)
                val handler =
                    object : CefLoadHandlerAdapter() {
                        override fun onLoadEnd(cef: CefBrowser?, frame: CefFrame?, status: Int) {
                            if (
                                frame?.isMain == true &&
                                    status == 200 &&
                                    frame.url.startsWith("${b.getBrowserUrl()}/")
                            )
                                loaded.countDown()
                        }
                    }
                client.jbCefClient.addLoadHandler(handler, client.cefBrowser)
                try {
                    action()
                    try {
                        OpenCodeJcefTestHelper.await(loaded, description)
                    } catch (error: AssertionError) {
                        val current = browser(beta)
                        throw AssertionError(
                            "${error.message}; state=${b.getLifecycleState()}, " +
                                "sameBrowser=${current === client}, " +
                                "onService=${OpenCodeServerProtocol.isOpenCodeServerPage(b.getBrowserUrl(), current.cefBrowser.url)}",
                            error,
                        )
                    }
                    OpenCodeJcefTestHelper.awaitCondition("usable panel after $description") {
                        evaluate(
                            beta,
                            if (rune) composer
                            else
                                "!!document.querySelector('main [contenteditable=true], [data-component=home-session-search]')",
                        ) == "true"
                    }
                } finally {
                    client.jbCefClient.removeLoadHandler(handler, client.cefBrowser)
                }
            }
            expectReload("external restart") {
                terminate(process)
                process = launch()
            }
            assertTrue(b.getConnection()?.let { !it.sameProcess(connection) } == true)
            expectReload("explicit Reconnect") {
                app.invokeAndWait { OpenCodeProjectRuntime.getInstance(beta).restart() }
            }
            assertTrue(process.isAlive)
            val oldOrigin = b.getBrowserUrl()
            expectReload("service moved to another port") {
                port = ServerSocket(0).use { it.localPort }
                terminate(process)
                Files.writeString(config, """{"port":$port}""")
                process = launch()
            }
            assertNotEquals(oldOrigin, b.getBrowserUrl())
            assertEquals("http://127.0.0.1:$port", b.getServerUrl())
            b.stopServer()
            assertNull(b.getConnection())
            awaitDisconnected(beta)
            app.invokeAndWait {
                frames.getValue(beta).isVisible = false
                frames.getValue(beta).isVisible = true
                OpenCodePanelController.getInstance(beta).content()!!.reloadOpenCodePage()
                assertEquals(OpenCodeServerLifecycleState.STOPPED, b.getLifecycleState())
            }
            assertTrue(process.isAlive)
            // Apply publishes an empty set for stopped panels. Replace the browser without
            // launching either runtime, then explicitly connect the new panel.
            for (shared in listOf(false, true)) {
                val oldBrowser = browser(beta)
                app.invokeAndWait {
                    OpenCodeSettingsState.getInstance().useSharedService = shared
                    app.messageBus
                        .syncPublisher(OpenCodeSettingsListener.TOPIC)
                        .serverRestartRequested(OpenCodeRestartScope.NATIVE, emptySet())
                }
                OpenCodeJcefTestHelper.awaitCondition("stopped panel runtime switch") {
                    browser(beta) !== oldBrowser
                }
                assertEquals(
                    OpenCodeServerLifecycleState.STOPPED,
                    registry.backendFor(beta).getLifecycleState(),
                )
            }
            expectReload("explicit Connect") {
                app.invokeAndWait { OpenCodeProjectRuntime.getInstance(beta).restart() }
            }
            close(beta)
            assertNull(b.getConnection())
            assertTrue(process.isAlive)
            assertEquals(3, launched.size)

            // A hard shutdown leaves the last boot's registration behind.
            process.destroyForcibly().waitFor()
            assertTrue(Files.exists(registration))
            val gamma = open("gamma")
            val g = connected(gamma)
            assertEquals("http://127.0.0.1:$port", g.getServerUrl())
            assertEquals(4, launched.size)
            // The JVM connection can precede Solid's first write to the tab store. Establish
            // a real draft before stopping the service so reconnect always has a saved tab.
            awaitProjectDraft(gamma)
            val savedDraft = if (rune) null else evaluate(gamma, "location.href")
            app.invokeAndWait { frames.getValue(gamma).isVisible = false }
            terminate(launched.last())
            g.verifyServerNow {}
            OpenCodeJcefTestHelper.awaitCondition("health check does not start the service") {
                g.canStartService
            }
            val rechecked = CountDownLatch(1)
            g.restartServer(gamma, gamma.basePath, onStarted = {}, onFailed = rechecked::countDown)
            OpenCodeJcefTestHelper.await(rechecked, "Reconnect stays read-only")
            awaitDisconnected(gamma)
            assertEquals(4, launched.size)
            app.invokeAndWait { frames.getValue(gamma).isVisible = true }
            OpenCodeJcefTestHelper.awaitCondition("reopening the panel starts the service") {
                g.getConnection() != null
            }
            if (savedDraft != null) {
                // Solid opens Home when tabs exist. Reopen the original draft through its tab.
                OpenCodeJcefTestHelper.awaitCondition("Solid Home after reconnect") {
                    browser(gamma).cefBrowser.url == "${g.getBrowserUrl()}/" &&
                        evaluate(gamma, solidHome) == "true"
                }
                OpenCodeJcefTestHelper.clickElement(
                    browser(gamma),
                    """[...document.querySelectorAll('[data-slot=tab-link]')].find(a => a.href === ${JsonPrimitive(savedDraft)})""",
                )
            }
            awaitProjectDraft(gamma)
            if (savedDraft != null) assertEquals(savedDraft, evaluate(gamma, "location.href"))
            assertEquals(5, launched.size)
            close(gamma)
            val cold = launched.last()
            assertTrue(cold.isAlive)

            // Opt-out still attaches to an existing service. A missing one offers manual start.
            OpenCodeSettingsState.getInstance().autoStartSharedService = false
            val delta = open("delta")
            val d = connected(delta)
            // A published JVM connection can precede even the first browser request. Exercise
            // loss of a running web client and its unload before disposing the project.
            awaitProjectDraft(delta)
            assertEquals(5, launched.size)
            terminate(cold)
            OpenCodeJcefTestHelper.awaitCondition("passive checks offer manual start") {
                d.canStartService
            }
            awaitDisconnected(delta)
            close(delta)
            val epsilon = open("epsilon")
            val e = registry.backendFor(epsilon) as OpenCodeSharedServiceBackend
            OpenCodeJcefTestHelper.awaitCondition("opted out of starting the service") {
                e.canStartService
            }
            assertEquals(5, launched.size)
            app.invokeAndWait { e.startService(epsilon) }
            connected(epsilon)
            awaitProjectDraft(epsilon)
            assertEquals(6, launched.size)
            close(epsilon)
            registry.dispose()
            assertTrue(launched.last().isAlive)
        } finally {
            frames.keys.toList().forEach(::close)
            launched.filter(Process::isAlive).forEach(::terminate)
        }
    }
}
