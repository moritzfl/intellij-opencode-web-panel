package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.editor.DiffEditorViewerFileEditor
import com.intellij.diff.requests.SimpleDiffRequest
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
import com.intellij.openapi.components.ComponentManagerEx
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.NavigatableFileEditor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.impl.IdeGlassPaneImpl
import com.intellij.platform.util.coroutines.childScope
import com.intellij.pom.Navigatable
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
import java.awt.Desktop
import java.awt.KeyboardFocusManager
import java.beans.PropertyChangeListener
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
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
    fun settingsAutoAcceptAndClickNavigationWorkEndToEnd() {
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
        Files.writeString(workspace.resolve("notes.md"), "note\n")
        Files.createDirectories(workspace.resolve("toolkit"))
        Files.writeString(workspace.resolve("toolkit/toolkit.sh"), "#!/bin/sh\n")
        val specialName = if (SystemInfo.isWindows) "100% #.md" else "100% #?:.md"
        Files.writeString(workspace.resolve(specialName), "literal\n")
        Files.writeString(workspace.resolve("motion.md"), "motion\n")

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
        var editorFrame: JFrame? = null
        var editors: FileEditorManagerImpl? = null
        try {
            app.invokeAndWait {
                // DiffManager hosts editor tabs in the real FileEditorManager. The application
                // rule's default manager has no editor component for this standalone project.
                val editorManager =
                    FileEditorManagerImpl(
                        project,
                        (project as ComponentManagerEx)
                            .getCoroutineScope()
                            .childScope("Rune Settings"),
                    )
                editors = editorManager
                project.replaceService(
                    FileEditorManager::class.java,
                    editorManager,
                    disposable.disposable,
                )
                controller.ensurePanel()
                frame =
                    JFrame("Rune Settings live").apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(1000, 750)
                        add(controller.toolWindowComponent)
                        isVisible = true
                    }
                editorFrame =
                    JFrame("Rune Settings editors").apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(1000, 750)
                        setLocation(1010, 0)
                        add(editorManager.component)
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
            val diffSessionID = sessionID + "diff"
            val importedAt = System.currentTimeMillis()
            fun timestamp(created: Long, completed: Long? = null) =
                JsonObject().apply {
                    addProperty("created", created)
                    if (completed != null) addProperty("completed", completed)
                }
            Files.createDirectories(workspace.resolve("src"))
            Files.writeString(workspace.resolve("src/Main.kt"), "new\n")
            val patch = "--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -1 +1 @@\n-old\n+new\n"
            post(
                "/api/experimental/session/import",
                JsonObject()
                    .apply {
                        add(
                            "info",
                            session.deepCopy().apply { addProperty("id", diffSessionID) },
                        )
                        add(
                            "messages",
                            JsonArray().apply {
                                add(
                                    JsonObject().apply {
                                        addProperty("id", "msg_live_user")
                                        addProperty("type", "user")
                                        addProperty("text", "Edit Main.kt")
                                        add("time", timestamp(importedAt))
                                    },
                                )
                                add(
                                    JsonObject().apply {
                                        addProperty("id", "msg_live_assistant")
                                        addProperty("type", "assistant")
                                        addProperty("agent", "build")
                                        add(
                                            "model",
                                            JsonObject().apply {
                                                addProperty("providerID", "test")
                                                addProperty("id", "test")
                                            },
                                        )
                                        addProperty("finish", "stop")
                                        add(
                                            "snapshot",
                                            JsonObject().apply {
                                                add(
                                                    "files",
                                                    JsonArray().apply { add("src/Main.kt") },
                                                )
                                            },
                                        )
                                        add("time", timestamp(importedAt + 1, importedAt + 2))
                                        add(
                                            "content",
                                            JsonArray().apply {
                                                add(
                                                    JsonObject().apply {
                                                        addProperty("type", "tool")
                                                        addProperty("id", "call_live_edit")
                                                        addProperty("name", "edit")
                                                        add(
                                                            "time",
                                                            timestamp(
                                                                importedAt + 1,
                                                                importedAt + 2,
                                                            ),
                                                        )
                                                        add(
                                                            "state",
                                                            JsonObject().apply {
                                                                addProperty("status", "completed")
                                                                add(
                                                                    "input",
                                                                    JsonObject().apply {
                                                                        addProperty(
                                                                            "path",
                                                                            "src/Main.kt",
                                                                        )
                                                                    },
                                                                )
                                                                add(
                                                                    "content",
                                                                    JsonArray().apply {
                                                                        add(
                                                                            JsonObject().apply {
                                                                                addProperty(
                                                                                    "type",
                                                                                    "text",
                                                                                )
                                                                                addProperty(
                                                                                    "text",
                                                                                    "Updated.",
                                                                                )
                                                                            },
                                                                        )
                                                                    },
                                                                )
                                                                add(
                                                                    "metadata",
                                                                    JsonObject().apply {
                                                                        add(
                                                                            "files",
                                                                            JsonArray().apply {
                                                                                add(
                                                                                    JsonObject()
                                                                                        .apply {
                                                                                            addProperty(
                                                                                                "file",
                                                                                                "src/Main.kt",
                                                                                            )
                                                                                            addProperty(
                                                                                                "relativePath",
                                                                                                "src/Main.kt",
                                                                                            )
                                                                                            addProperty(
                                                                                                "additions",
                                                                                                1,
                                                                                            )
                                                                                            addProperty(
                                                                                                "deletions",
                                                                                                1,
                                                                                            )
                                                                                            addProperty(
                                                                                                "status",
                                                                                                "modified",
                                                                                            )
                                                                                            addProperty(
                                                                                                "patch",
                                                                                                patch,
                                                                                            )
                                                                                        },
                                                                                )
                                                                            },
                                                                        )
                                                                    },
                                                                )
                                                            },
                                                        )
                                                    },
                                                )
                                                add(
                                                    JsonObject().apply {
                                                        addProperty("type", "text")
                                                        addProperty(
                                                            "text",
                                                            "Live diff response. [Main.kt](src/Main.kt)",
                                                        )
                                                    },
                                                )
                                            },
                                        )
                                    },
                                )
                                add(
                                    JsonObject().apply {
                                        addProperty("id", "msg_live_idle")
                                        addProperty("type", "idle")
                                        addProperty("outcome", "succeeded")
                                        add("time", timestamp(importedAt + 3))
                                    },
                                )
                            },
                        )
                    }
                    .toString(),
            )
            val sessionUrl =
                OpenCodeServerProtocol.buildServerSessionUrl(
                    connection.browserUrl,
                    diffSessionID,
                    connection.version,
                    workspace.toString(),
                )
            fun loadSessionUrl() {
                val loaded = CountDownLatch(1)
                val loadHandler =
                    object : CefLoadHandlerAdapter() {
                        override fun onLoadEnd(cef: CefBrowser?, frame: CefFrame?, status: Int) {
                            if (frame?.isMain != true || status != 200) return
                            // Query order can change during navigation. Compare the normalized
                            // session/directory route, never raw URL strings or the old document.
                            if (
                                OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                                    connection.browserUrl,
                                    frame.url,
                                    sessionUrl,
                                )
                            ) {
                                loaded.countDown()
                            }
                        }
                    }
                browser.jbCefClient.addLoadHandler(loadHandler, browser.cefBrowser)
                try {
                    app.invokeAndWait { browser.cefBrowser.loadURL(sessionUrl) }
                    OpenCodeJcefTestHelper.await(loaded, "Rune session main-frame load")
                } finally {
                    browser.jbCefClient.removeLoadHandler(loadHandler, browser.cefBrowser)
                }
            }
            loadSessionUrl()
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

            fun devTools() =
                checkNotNull(browser.cefBrowser.devToolsClient) { "Rune DevTools is unavailable" }
            for (type in listOf("keyDown", "keyUp")) {
                devTools()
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

            loadSessionUrl()
            OpenCodeJcefTestHelper.awaitCondition("live Markdown file link") {
                evaluate(
                    "!!document.querySelector('[data-rune-a11y] a[aria-description=\"src/Main.kt\"]')",
                ) == "true"
            }
            fun clickElement(
                expression: String,
                modifiers: Int,
                releaseModifiers: Int = modifiers,
                moveAway: Boolean = false,
            ): Boolean {
                repeat(3) {
                    try {
                        app.invokeAndWait {
                            if (SystemInfo.isMac && Desktop.isDesktopSupported()) {
                                Desktop.getDesktop().requestForeground(false)
                            }
                            frame?.toFront()
                        }
                        OpenCodeJcefTestHelper.awaitCondition("Rune browser window active", 5) {
                            frame?.isActive == true
                        }
                        app.invokeAndWait { browser.component.requestFocus() }
                        OpenCodeJcefTestHelper.awaitCondition("Rune browser component focused", 5) {
                            val owner =
                                KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                            owner != null &&
                                (owner == browser.component ||
                                    SwingUtilities.isDescendingFrom(owner, browser.component))
                        }
                        val rectJson =
                            evaluate(
                                "JSON.stringify((() => { const element = $expression; " +
                                    "if (!element) return null; const rect = element.getBoundingClientRect(); " +
                                    "return { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 }; })())",
                            )
                        check(rectJson != "null") { "Missing click target: $expression" }
                        val point = JsonParser.parseString(rectJson).asJsonObject
                        fun dispatch(type: String, at: JsonObject = point, buttons: Int? = null) {
                            val input =
                                JsonObject().apply {
                                    addProperty("type", type)
                                    addProperty("x", at.get("x").asDouble)
                                    addProperty("y", at.get("y").asDouble)
                                    addProperty(
                                        "button",
                                        if (type == "mouseMoved") "none" else "left",
                                    )
                                    addProperty(
                                        "buttons",
                                        buttons ?: if (type == "mousePressed") 1 else 0,
                                    )
                                    addProperty("pointerType", "mouse")
                                    addProperty("clickCount", if (type == "mouseMoved") 0 else 1)
                                    addProperty(
                                        "modifiers",
                                        if (type == "mouseReleased") releaseModifiers
                                        else modifiers,
                                    )
                                }
                            devTools()
                                .executeDevToolsMethod("Input.dispatchMouseEvent", input.toString())
                                .get(5, TimeUnit.SECONDS)
                        }
                        dispatch("mousePressed")
                        if (moveAway) {
                            val moved =
                                JsonObject().apply {
                                    addProperty("x", point.get("x").asDouble + 20)
                                    addProperty("y", point.get("y").asDouble)
                                }
                            dispatch("mouseMoved", moved, 1)
                            dispatch("mouseMoved", point, 1)
                        }
                        dispatch("mouseReleased")
                        return true
                    } catch (_: IllegalStateException) {
                        Thread.sleep(50)
                    }
                }
                return false
            }

            fun fileRow(text: String) =
                "[...document.querySelectorAll('#files-tree-rows button[role=\"treeitem\"]')]" +
                    ".find(row => row.textContent === '$text')"

            dispatch(OpenCodeBrowserCommand.OPEN_FILE)
            OpenCodeJcefTestHelper.awaitCondition("Rune file switcher") {
                evaluate(
                    "!![...document.querySelectorAll('[data-rune-a11y] button')].find(" +
                        "button => button._a11yPath?.endsWith('/switcher-input'))",
                ) == "true"
            }
            devTools()
                .executeDevToolsMethod("Input.insertText", """{"text":"open file"}""")
                .get(5, TimeUnit.SECONDS)
            val browseOption =
                "[...document.querySelectorAll('[data-rune-a11y] button')].find(" +
                    "button => button._a11yPath?.endsWith('/sw-command:file.browse'))"
            OpenCodeJcefTestHelper.awaitCondition("Rune file browser command") {
                evaluate("!!($browseOption)") == "true"
            }
            check(clickElement(browseOption, 0)) { "Rune file browser command disappeared" }
            val notesRow = fileRow("notes.md")
            val toolkitRow = fileRow("toolkit")
            OpenCodeJcefTestHelper.awaitCondition("Rune file browser rows") {
                evaluate("!!($notesRow) && !!($toolkitRow)") == "true"
            }
            Thread.sleep(500)

            check(clickElement(notesRow, 0)) { "Rune notes row disappeared before plain click" }
            val notesFile =
                checkNotNull(
                    LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(workspace.resolve("notes.md")),
                )
            lateinit var notesEditor: Editor
            OpenCodeJcefTestHelper.awaitCondition("Rune file row opens the IDE editor", 20) {
                val editor =
                    (FileEditorManager.getInstance(project).getSelectedEditor(notesFile)
                            as? TextEditor)
                        ?.editor
                if (editor?.document?.text == "note\n") {
                    notesEditor = editor
                    true
                } else {
                    false
                }
            }
            assertEquals("note\n", notesEditor.document.text)

            val specialRow = fileRow(specialName)
            OpenCodeJcefTestHelper.awaitCondition("Rune special-character row ready") {
                evaluate("!!($specialRow)") == "true"
            }
            check(clickElement(specialRow, 0)) { "Rune special-character row disappeared" }
            val specialFile =
                checkNotNull(
                    LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(workspace.resolve(specialName)),
                )
            lateinit var specialEditor: Editor
            OpenCodeJcefTestHelper.awaitCondition("Rune special-character file opens exactly", 20) {
                val editor =
                    (FileEditorManager.getInstance(project).getSelectedEditor(specialFile)
                            as? TextEditor)
                        ?.editor
                if (editor?.document?.text == "literal\n") {
                    specialEditor = editor
                    true
                } else {
                    false
                }
            }
            assertEquals("literal\n", specialEditor.document.text)

            fun assertOpensInIde(name: String, expectedText: String) {
                val file =
                    checkNotNull(
                        LocalFileSystem.getInstance()
                            .refreshAndFindFileByNioFile(workspace.resolve(name)),
                    )
                lateinit var editor: Editor
                OpenCodeJcefTestHelper.awaitCondition("Rune $name opens the exact IDE editor", 20) {
                    val selected =
                        (FileEditorManager.getInstance(project).getSelectedEditor(file)
                                as? TextEditor)
                            ?.editor
                    if (selected?.document?.text == expectedText) {
                        editor = selected
                        true
                    } else {
                        false
                    }
                }
                assertEquals(expectedText, editor.document.text)
                // Native Rune activation can trail the JVM callback; let any duplicate tab arrive.
                Thread.sleep(500)
                assertEquals(
                    "0",
                    evaluate(
                        "[...document.querySelectorAll('[data-rune-a11y] button[role=\"tab\"]')]" +
                            ".filter(element => element.textContent === '$name').length",
                    ),
                )
            }

            fun assertNativeTab(name: String) {
                OpenCodeJcefTestHelper.awaitCondition("Rune $name native tab", 20) {
                    evaluate(
                        "[...document.querySelectorAll('[data-rune-a11y] button[role=\"tab\"]')]" +
                            ".some(element => element.textContent === '$name')",
                    ) == "true"
                }
            }

            val motionRow = fileRow("motion.md")
            OpenCodeJcefTestHelper.awaitCondition("Rune pointer-motion row ready") {
                evaluate("!!($motionRow)") == "true"
            }
            check(clickElement(motionRow, 0, moveAway = true)) {
                "Rune pointer-motion row disappeared"
            }
            assertOpensInIde("motion.md", "motion\n")

            fun panelState() =
                evaluate(
                    "JSON.stringify({url: location.href, text: document.body.innerText.slice(-2500), " +
                        "rows: [...document.querySelectorAll('#files-tree-rows button[role=\"treeitem\"]')]" +
                        ".map(row => ({text: row.textContent, expanded: row.getAttribute('aria-expanded'), " +
                        "path: row._a11yPath}))})",
                )

            OpenCodeJcefTestHelper.awaitCondition("Rune toolkit row ready") {
                evaluate("!!($toolkitRow)") == "true"
            }
            check(clickElement(toolkitRow, 0)) {
                "Rune toolkit row disappeared before plain click; ${panelState()}"
            }
            assertTrue(
                "Plain directory click expanded the native tree",
                evaluate("($toolkitRow)?.getAttribute('aria-expanded')") != "true",
            )
            check(clickElement(toolkitRow, 1)) {
                "Rune toolkit row disappeared before modified click; ${panelState()}"
            }
            OpenCodeJcefTestHelper.awaitCondition("Rune modified directory expansion") {
                evaluate("($toolkitRow)?.getAttribute('aria-expanded')") == "true"
            }
            // This standalone project has no Project View tool window. Directory selection is
            // covered by OpenCodeIdeNavigationTest with a real Project View.
            app.invokeAndWait {
                frame?.toFront()
                browser.component.requestFocusInWindow()
            }

            val mainFile =
                checkNotNull(
                    LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(workspace.resolve("src/Main.kt")),
                )
            val previewProvider =
                object : FileEditorProvider, DumbAware {
                    override fun accept(project: Project, candidate: VirtualFile): Boolean =
                        candidate == mainFile

                    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
                        PreviewEditor(file)

                    override fun getEditorTypeId(): String = "ocwp-test-preview"

                    override fun getPolicy(): FileEditorPolicy =
                        FileEditorPolicy.PLACE_BEFORE_DEFAULT_EDITOR
                }
            app.invokeAndWait {
                FileEditorProvider.EP_FILE_EDITOR_PROVIDER.point.registerExtension(
                    previewProvider,
                    disposable.disposable,
                )
            }
            fun selectPreview(file: VirtualFile) {
                app.invokeAndWait {
                    val manager = FileEditorManager.getInstance(project)
                    manager.openFile(file, true)
                    manager.setSelectedEditor(file, previewProvider.editorTypeId)
                    assertTrue(manager.getSelectedEditor(file) is PreviewEditor)
                }
            }
            selectPreview(mainFile)

            check(
                clickElement(
                    "document.querySelector('[data-rune-a11y] a[aria-description=\"src/Main.kt\"]')",
                    0,
                ),
            ) {
                "Markdown file link disappeared before it could be clicked"
            }
            lateinit var sourceEditor: Editor
            OpenCodeJcefTestHelper.awaitCondition("source text editor", 20) {
                val editor =
                    (FileEditorManager.getInstance(project).getSelectedEditor(mainFile)
                            as? TextEditor)
                        ?.editor
                if (editor != null) {
                    sourceEditor = editor
                    true
                } else {
                    false
                }
            }
            assertEquals("new\n", sourceEditor.document.text)

            check(
                clickElement(
                    "document.querySelector('[data-rune-a11y] a[aria-description=\"src/Main.kt\"]')",
                    1,
                    releaseModifiers = 0,
                ),
            ) {
                "Rune modified Markdown link disappeared before early modifier release"
            }
            assertNativeTab("Main.kt")

            loadSessionUrl()
            val summaryRow =
                "[...document.querySelectorAll('[data-rune-a11y] button')].find(button => " +
                    "button.hasAttribute('aria-expanded') && button.textContent !== 'src/Main.kt' && " +
                    "button.textContent.endsWith('Main.kt') && " +
                    "button.getAttribute('aria-expanded') !== 'true')"
            val fileRow =
                "[...document.querySelectorAll('[data-rune-a11y] button')].find(button => " +
                    "button.textContent === 'src/Main.kt' && " +
                    "button.getAttribute('aria-expanded') !== 'true')"
            OpenCodeJcefTestHelper.awaitCondition("live edit summary") {
                evaluate("!!($summaryRow)") == "true"
            }
            var rowReady = false
            repeat(4) {
                if (rowReady) return@repeat
                if (!clickElement(summaryRow, 1)) return@repeat
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (System.nanoTime() < deadline && !rowReady) {
                    rowReady = evaluate("!!($fileRow)") == "true"
                    if (!rowReady) Thread.sleep(50)
                }
            }
            check(rowReady) {
                "Edit file row did not appear; buttons=" +
                    evaluate(
                        "JSON.stringify([...document.querySelectorAll('[data-rune-a11y] button')].map(button => " +
                            "({ text: button.textContent, expanded: button.getAttribute('aria-expanded') })))",
                    )
            }
            check(clickElement(fileRow, 0)) { "Edit file row disappeared before plain click" }
            lateinit var diffFile: ChainDiffVirtualFile
            lateinit var diffEditor: DiffEditorViewerFileEditor
            OpenCodeJcefTestHelper.awaitCondition("native diff editor", 20) {
                val manager = FileEditorManager.getInstance(project)
                val file = manager.openFiles.filterIsInstance<ChainDiffVirtualFile>().firstOrNull()
                val editor =
                    manager.selectedEditors
                        .filterIsInstance<DiffEditorViewerFileEditor>()
                        .firstOrNull { it.file == file }
                if (file != null && editor != null) {
                    diffFile = file
                    diffEditor = editor
                    true
                } else {
                    false
                }
            }
            assertEquals("true", evaluate("($fileRow)?.getAttribute('aria-expanded') !== 'true'"))
            assertTrue(diffEditor.isValid)

            val request =
                diffFile.chain.requests.single().process(diffFile, EmptyProgressIndicator())
                    as SimpleDiffRequest
            assertTrue(
                "Wrong diff title: ${request.title}",
                request.title.orEmpty().contains("Main.kt"),
            )
            val requestTexts = request.contents.map { (it as DocumentContent).document.text }
            assertEquals(listOf("old", "new"), requestTexts)
            val texts = diffEditor.embeddedEditors.map { it.document.text }
            assertEquals(listOf("old", "new"), texts)
        } finally {
            app.invokeAndWait {
                frame?.dispose()
                editorFrame?.dispose()
                editors?.let(Disposer::dispose)
                projects.forceCloseProject(project)
            }
        }
    }

    private class PreviewEditor(private val source: VirtualFile) :
        UserDataHolderBase(), NavigatableFileEditor {
        private val panel = JPanel()

        override fun getComponent() = panel

        override fun getPreferredFocusedComponent() = panel

        override fun getName(): String = "Preview"

        override fun getFile(): VirtualFile = source

        override fun canNavigateTo(navigatable: Navigatable): Boolean = true

        override fun navigateTo(navigatable: Navigatable) = Unit

        override fun setState(state: FileEditorState) = Unit

        override fun isModified(): Boolean = false

        override fun isValid(): Boolean = source.isValid

        override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

        override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

        override fun dispose() = Unit
    }

    private fun isolatedLauncher(cli: String, root: Path): Path {
        val home = Files.createDirectories(root.resolve("home"))
        val config = Files.createDirectories(root.resolve("config"))
        val data = Files.createDirectories(root.resolve("data"))
        val cache = Files.createDirectories(root.resolve("cache"))
        val state = Files.createDirectories(root.resolve("state"))
        Files.createDirectories(config.resolve("opencode"))
        Files.writeString(config.resolve("opencode/opencode.json"), "{}")
        if (SystemInfo.isWindows) {
            val appData = Files.createDirectories(root.resolve("appdata"))
            val localAppData = Files.createDirectories(root.resolve("local-appdata"))
            val cloudSdk = Files.createDirectories(root.resolve("gcloud"))
            val aws = Files.createDirectories(root.resolve("aws"))
            val azure = Files.createDirectories(root.resolve("azure"))
            val docker = Files.createDirectories(root.resolve("docker"))
            val temp = Files.createDirectories(root.resolve("temp"))
            fun envValue(value: Any) = value.toString().replace("%", "%%").replace("\"", "\"\"")
            fun command(value: Any) = "\"" + envValue(value) + "\""
            val wrapper = root.resolve("run-opencode.cmd")
            Files.writeString(
                wrapper,
                """
                @echo off
                chcp 65001 >nul
                setlocal
                for /f "delims==" %%A in ('set') do echo %%A| findstr /i /x /c:"PATH" /c:"PATHEXT" /c:"ComSpec" /c:"SystemRoot" /c:"SystemDrive" /c:"windir" /c:"OS" /c:"PROCESSOR_ARCHITECTURE" /c:"PROCESSOR_IDENTIFIER" /c:"PROCESSOR_LEVEL" /c:"PROCESSOR_REVISION" /c:"NUMBER_OF_PROCESSORS" /c:"HOMEDRIVE" /c:"HOMEPATH" /c:"PROGRAMDATA" /c:"ALLUSERSPROFILE" /c:"PUBLIC" /c:"PROGRAMFILES" /c:"PROGRAMFILES(X86)" /c:"COMMONPROGRAMFILES" /c:"COMMONPROGRAMFILES(X86)" /c:"OPENCODE_SERVER_PASSWORD" /c:"OPENCODE_PASSWORD" >nul || set "%%A="
                set "HOME=${envValue(home)}"
                set "USERPROFILE=${envValue(home)}"
                set "APPDATA=${envValue(appData)}"
                set "LOCALAPPDATA=${envValue(localAppData)}"
                set "TEMP=${envValue(temp)}"
                set "TMP=${envValue(temp)}"
                set "CLOUDSDK_CONFIG=${envValue(cloudSdk)}"
                set "GOOGLE_APPLICATION_CREDENTIALS=${envValue(cloudSdk.resolve("application_default_credentials.json"))}"
                set "AWS_CONFIG_FILE=${envValue(aws.resolve("config"))}"
                set "AWS_SHARED_CREDENTIALS_FILE=${envValue(aws.resolve("credentials"))}"
                set "AZURE_CONFIG_DIR=${envValue(azure)}"
                set "DOCKER_CONFIG=${envValue(docker)}"
                set "GIT_CONFIG_GLOBAL=${envValue(root.resolve("gitconfig"))}"
                set "GIT_CONFIG_NOSYSTEM=1"
                set "NPM_CONFIG_USERCONFIG=${envValue(root.resolve("npmrc"))}"
                set "KUBECONFIG=${envValue(root.resolve("kubeconfig"))}"
                set "OPENCODE_TEST_HOME=${envValue(home)}"
                set "XDG_CONFIG_HOME=${envValue(config)}"
                set "XDG_DATA_HOME=${envValue(data)}"
                set "XDG_CACHE_HOME=${envValue(cache)}"
                set "XDG_STATE_HOME=${envValue(state)}"
                set "OPENCODE_SERVER_PASSWORD=%OPENCODE_SERVER_PASSWORD%"
                set "OPENCODE_PASSWORD=%OPENCODE_PASSWORD%"
                set "OPENCODE_DISABLE_PROJECT_CONFIG=1"
                set "OPENCODE_DISABLE_MODELS_FETCH=1"
                set "OPENCODE_DISABLE_AUTOUPDATE=1"
                ${command(cli)} %*
                exit /b %ERRORLEVEL%
                """
                    .trimIndent()
                    .replace("\n", "\r\n"),
                StandardCharsets.UTF_8,
            )
            return wrapper
        }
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
