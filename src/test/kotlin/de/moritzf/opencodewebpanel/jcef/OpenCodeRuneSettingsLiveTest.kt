package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.wm.impl.IdeGlassPaneImpl
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeAutoAcceptPermissionsAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real Rune canvas + production panel coverage for Settings and Auto-Accept barriers. */
class OpenCodeRuneSettingsLiveTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun settingsAndAutoAcceptStayBlockedUntilASuccessfulReload() {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val cli =
            System.getenv("OPENCODE_JCEF_EXECUTABLE")
                ?: checkNotNull(OpenCodeServerProtocol.detectExecutablePath())
        val version = OpenCodeExecutableProbes.openCode(cli).version
        assumeTrue("Requires Rune 2.6+", OpenCodeServerProtocol.isRuneWebUi(version))

        val root = temp.newFolder("rune-settings").toPath().toRealPath()
        val workspace = Files.createDirectory(root.resolve("workspace"))
        Files.writeString(workspace.resolve("README.md"), "Rune Settings fixture\n")
        fun git(vararg args: String) {
            val process = ProcessBuilder("git", *args).directory(workspace.toFile()).start()
            check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0)
        }
        git("init", "-q")
        git("add", "README.md")
        git(
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.invalid",
            "commit",
            "-qm",
            "Fixture",
        )

        val app = ApplicationManager.getApplication()
        app.replaceService(
            OpenCodeSettingsState::class.java,
            OpenCodeSettingsState().apply {
                useSharedService = false
                binaryMode = OpenCodeBinaryMode.CUSTOM.name
                binaryPath = isolatedLauncher(cli, root).toString()
                waitForIntellijMcpServer = false
                enableServerLogs = false
                notifyOpenCodeUpdates = false
                enableSystemNotifications = false
            },
            disposable.disposable,
        )
        val registry = OpenCodeServerBackendRegistry()
        app.replaceService(
            OpenCodeServerBackendRegistry::class.java,
            registry,
            disposable.disposable,
        )
        val projects = ProjectManagerEx.getInstanceEx()
        val ide = temp.newFolder("ide-project").toPath().toRealPath()
        val project =
            checkNotNull(
                projects.newProject(ide, OpenProjectTask.build().withProjectName("Rune Settings")),
            )
        project.putUserData(ProjectImpl.RUN_START_UP_ACTIVITIES, false)
        TrustedProjects.setProjectTrusted(project, true)
        OpenCodeProjectSettingsState.getInstance(project).apply {
            projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
            openCodeProjectDirectory = workspace.toString()
        }
        projects.openProject(ide, OpenProjectTask.build().withProject(project))
        val backend = registry.backendFor(project)
        val controller = OpenCodePanelController.getInstance(project)
        var frame: JFrame? = null
        try {
            app.invokeAndWait {
                controller.ensurePanel()
                frame =
                    JFrame("Rune Settings live").apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(1000, 750)
                        add(controller.toolWindowComponent)
                        isVisible = true
                    }
            }
            OpenCodeJcefTestHelper.awaitCondition("dedicated Rune connection") {
                assertEquals(null, backend.startFailureDetail())
                backend.getConnection()?.version != null
            }
            val connection = checkNotNull(backend.getConnection())
            assertTrue(OpenCodeServerProtocol.isRuneWebUi(connection.version))
            val panel = checkNotNull(controller.content())
            val browser =
                OpenCodeWebToolWindowContent::class
                    .java
                    .getDeclaredField("browser")
                    .apply { isAccessible = true }
                    .get(panel) as JBCefBrowser
            fun evaluate(script: String) = OpenCodeJcefTestHelper.evaluateString(browser, script)
            fun field(name: String): Any? =
                panel.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(panel)
            fun settingsOpen() =
                evaluate("new URLSearchParams(location.search).has('settings')") == "true"

            OpenCodeJcefTestHelper.awaitCondition("initial Rune Home") {
                evaluate(
                    "!!document.querySelector('canvas[data-rune-canvas]') && " +
                        "document.body.innerText.length > 20",
                ) == "true"
            }
            // The panel boots Home and finishes its open-project navigation before accepting a
            // test-selected session route. Loading earlier lets that initial navigation win.
            Thread.sleep(1_500)
            val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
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
                            addProperty("title", "Rune Settings live")
                            add(
                                "location",
                                JsonObject().apply {
                                    addProperty("directory", workspace.toString())
                                },
                            )
                        }
                        .toString(),
                )
            val sessionID = session.get("id").asString
            val projectID = session.get("projectID").asString
            val sessionUrl =
                OpenCodeServerProtocol.buildServerSessionUrl(
                    connection.browserUrl,
                    sessionID,
                    connection.version,
                    workspace.toString(),
                )
            app.invokeAndWait { browser.cefBrowser.loadURL(sessionUrl) }
            fun displayedSessionID(): Any? {
                val displayed = field("displayedSession") ?: return null
                return displayed.javaClass.getMethod("getDisplayedSessionID").invoke(displayed)
            }
            try {
                OpenCodeJcefTestHelper.awaitCondition(
                    "real Rune session and Auto-Accept reporter",
                ) {
                    evaluate(
                        "!!document.querySelector('canvas[data-rune-canvas]') && " +
                            "!!document.querySelector('section[id^=\"scroll-ses_\"]') && " +
                            "!!document.querySelector('#composer') && " +
                            "!!window.__opencodeIntellijAutoAcceptStateReport",
                    ) == "true" && field("nativeAutoAcceptSession") != null
                }
            } catch (error: Throwable) {
                val state =
                    evaluate(
                        "JSON.stringify({url: location.href, " +
                            "reporter: !!window.__opencodeIntellijAutoAcceptStateReport, " +
                            "text: document.body.innerText.slice(-1500), " +
                            "settings: localStorage.getItem('opencode.global.dat:settings.v3')})",
                    )
                throw AssertionError(
                    "Rune session verification failed; displayed=${displayedSessionID()}; " +
                        "verified=${field("nativeAutoAcceptSession")}; state=$state",
                )
            }

            val action = OpenCodeAutoAcceptPermissionsAction()
            fun eventFor(target: AnAction) =
                AnActionEvent.createEvent(
                    target,
                    SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project),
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
            fun permissionValue() =
                evaluate(
                    "String((() => { const permissions = JSON.parse(" +
                        "localStorage.getItem('opencode.global.dat:settings.v3') || '{}').permissions || {};" +
                        "return permissions.autoApproveProjects?.['local\\u0000$projectID'] ?? " +
                        "permissions.projects?.['local\\u0000$projectID'] ?? permissions.autoApprove; })())",
                )
            fun toggleAndAwait(expected: Boolean) {
                app.invokeAndWait { action.actionPerformed(eventFor(action)) }
                try {
                    OpenCodeJcefTestHelper.awaitCondition("Auto-Accept $expected") {
                        permissionValue() == expected.toString() && checked() == expected
                    }
                } catch (error: Throwable) {
                    val state =
                        evaluate(
                            "JSON.stringify({url: location.href, " +
                                "reporter: !!window.__opencodeIntellijAutoAcceptStateReport, " +
                                "text: document.body.innerText.slice(-1500), " +
                                "settings: localStorage.getItem('opencode.global.dat:settings.v3')})",
                        )
                    throw AssertionError(
                        "Auto-Accept $expected failed; verified=${field("nativeAutoAcceptSession")}; " +
                            "permission=${permissionValue()}; checked=${checked()}; state=$state",
                    )
                }
            }
            fun keyCount() = evaluate("window.__keyEvents?.length || 0").toInt()
            fun dispatch(command: OpenCodeBrowserCommand) = app.invokeAndWait {
                panel.dispatchOpenCodeCommand(command)
            }

            evaluate(
                "(() => { window.__keyEvents = []; " +
                    "document.addEventListener('keydown', event => window.__keyEvents.push({" +
                    "key: event.key, code: event.code, altKey: event.altKey, " +
                    "ctrlKey: event.ctrlKey, metaKey: event.metaKey }), true); return 'ok'; })()",
            )
            toggleAndAwait(true)
            toggleAndAwait(false)

            val initialKeys = keyCount()
            dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS)
            OpenCodeJcefTestHelper.awaitCondition("default Settings chord") {
                settingsOpen() && keyCount() > initialKeys
            }
            evaluate(
                "(() => { const key = 'opencode.global.dat:settings.v3';" +
                    "const settings = JSON.parse(localStorage.getItem(key) || '{}');" +
                    "settings.keybinds = { ...(settings.keybinds || {}), 'settings.open': 'alt+j' };" +
                    "localStorage.setItem(key, JSON.stringify(settings)); return 'ok'; })()",
            )

            val blockedKeys = keyCount()
            dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS)
            dispatch(OpenCodeBrowserCommand.FOCUS_INPUT)
            app.invokeAndWait { action.actionPerformed(eventFor(action)) }
            Thread.sleep(500)
            assertTrue("Settings route closed while barrier was active", settingsOpen())
            assertEquals("Synthetic dispatch escaped Settings", blockedKeys, keyCount())
            assertEquals("false", permissionValue())
            assertFalse("Auto-Accept preview escaped Settings", checked())

            val devTools =
                checkNotNull(browser.cefBrowser.devToolsClient) { "Rune DevTools is unavailable" }
            for (type in listOf("keyDown", "keyUp")) {
                devTools
                    .executeDevToolsMethod(
                        "Input.dispatchKeyEvent",
                        """{"type":"$type","key":"Escape","code":"Escape","windowsVirtualKeyCode":27,"nativeVirtualKeyCode":53}""",
                    )
                    .get(5, TimeUnit.SECONDS)
            }
            OpenCodeJcefTestHelper.awaitCondition("SPA Settings close") { !settingsOpen() }

            val closedKeys = keyCount()
            dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS)
            app.invokeAndWait { action.actionPerformed(eventFor(action)) }
            Thread.sleep(500)
            assertFalse("SPA close cleared the Settings barrier", settingsOpen())
            assertEquals("SPA close allowed synthetic dispatch", closedKeys, keyCount())
            assertEquals("false", permissionValue())
            assertFalse("SPA close allowed Auto-Accept preview", checked())

            val loaded = CountDownLatch(1)
            val loadHandler =
                object : CefLoadHandlerAdapter() {
                    override fun onLoadEnd(cef: CefBrowser?, frame: CefFrame?, status: Int) {
                        if (
                            frame?.isMain == true &&
                                status == 200 &&
                                frame.url.startsWith(connection.browserUrl)
                        ) {
                            loaded.countDown()
                        }
                    }
                }
            browser.jbCefClient.addLoadHandler(loadHandler, browser.cefBrowser)
            try {
                app.invokeAndWait { panel.reloadOpenCodePage() }
                OpenCodeJcefTestHelper.await(loaded, "full Rune reload")
            } finally {
                browser.jbCefClient.removeLoadHandler(loadHandler, browser.cefBrowser)
            }
            OpenCodeJcefTestHelper.awaitCondition("Rune composer after reload") {
                evaluate(
                    "!!document.querySelector('canvas[data-rune-canvas]') && " +
                        "!!document.querySelector('#composer') && " +
                        "!!window.__opencodeIntellijAutoAcceptStateReport",
                ) == "true"
            }
            evaluate(
                "(() => { window.__keyEvents = []; " +
                    "document.addEventListener('keydown', event => window.__keyEvents.push({" +
                    "key: event.key, code: event.code, altKey: event.altKey, " +
                    "ctrlKey: event.ctrlKey, metaKey: event.metaKey }), true); return 'ok'; })()",
            )
            toggleAndAwait(true)
            toggleAndAwait(false)

            val reloadedKeys = keyCount()
            dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS)
            OpenCodeJcefTestHelper.awaitCondition("persisted alt+j Settings chord") {
                settingsOpen() && keyCount() > reloadedKeys
            }
            val lastKey =
                evaluate("JSON.stringify(window.__keyEvents[window.__keyEvents.length - 1])")
            assertTrue("Remap did not produce alt+j: $lastKey", lastKey.contains("\"altKey\":true"))
            assertTrue("Remap produced the wrong key: $lastKey", lastKey.contains("\"key\":\"j\""))
        } finally {
            app.invokeAndWait {
                frame?.dispose()
                projects.forceCloseProject(project)
            }
        }
    }

    private fun isolatedLauncher(cli: String, root: Path): Path {
        val home = Files.createDirectories(root.resolve("home"))
        val config = Files.createDirectories(root.resolve("config"))
        val data = Files.createDirectories(root.resolve("data"))
        val cache = Files.createDirectories(root.resolve("cache"))
        val state = Files.createDirectories(root.resolve("state"))
        Files.createDirectories(config.resolve("opencode"))
        Files.writeString(config.resolve("opencode/opencode.json"), "{}")
        fun quote(value: Any) = "'" + value.toString().replace("'", "'\\''") + "'"
        val wrapper = root.resolve("run-opencode")
        Files.writeString(
            wrapper,
            """
            #!/bin/sh
            exec env -i PATH="${'$'}PATH" HOME=${quote(home)} OPENCODE_TEST_HOME=${quote(home)} \
            XDG_CONFIG_HOME=${quote(config)} XDG_DATA_HOME=${quote(data)} \
            XDG_CACHE_HOME=${quote(cache)} XDG_STATE_HOME=${quote(state)} \
            OPENCODE_SERVER_PASSWORD="${'$'}OPENCODE_SERVER_PASSWORD" OPENCODE_PASSWORD="${'$'}OPENCODE_PASSWORD" OPENCODE_DISABLE_PROJECT_CONFIG=1 \
            OPENCODE_DISABLE_MODELS_FETCH=1 OPENCODE_DISABLE_AUTOUPDATE=1 ${quote(cli)} "${'$'}@"
            """
                .trimIndent() + "\n",
        )
        assertTrue(wrapper.toFile().setExecutable(true))
        return wrapper
    }
}
