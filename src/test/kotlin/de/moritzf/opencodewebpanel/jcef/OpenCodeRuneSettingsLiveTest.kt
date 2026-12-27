package de.moritzf.opencodewebpanel.jcef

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
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationFixture.PreviewEditor
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceConnection
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeAutoAcceptPermissionsAction
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.jetbrains.ide.BuiltInServerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun settingsAutoAcceptAndClickNavigationWorkEndToEnd() = runPanel(shared = false)

    @Test fun pairedServiceNavigationWorksOnTheProjectOrigin() = runPanel(shared = true)

    @Test
    fun directoryNavigationRevealsAndFocusesProjectView() =
        runPanel(shared = false, projectViewFocusOnly = true)

    private fun runPanel(shared: Boolean, projectViewFocusOnly: Boolean = false) {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val cli =
            System.getenv("OPENCODE_JCEF_EXECUTABLE")
                ?: checkNotNull(OpenCodeServerProtocol.detectExecutablePath())
        val version = OpenCodeExecutableProbes.openCode(cli).version
        assumeTrue("Requires Rune 2.6+", OpenCodeServerProtocol.isRuneWebUi(version))
        // Standalone test projects skip normal startup. Markdown editors load a JCEF preview.
        BuiltInServerManager.getInstance().waitForStart()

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
        Files.writeString(workspace.resolve("CHANGELOG.md"), "release notes\n")
        Files.writeString(workspace.resolve("Makefile"), "all:\n")
        Files.createDirectories(workspace.resolve("toolkit"))
        Files.writeString(workspace.resolve("toolkit/toolkit.sh"), "#!/bin/sh\n")
        val specialName = if (SystemInfo.isWindows) "100% #.md" else "100% #?:.md"
        Files.writeString(workspace.resolve(specialName), "literal\n")
        Files.writeString(workspace.resolve("motion.md"), "motion\n")

        val app = ApplicationManager.getApplication()
        app.replaceService(
            OpenCodeSettingsState::class.java,
            OpenCodeSettingsState().apply {
                useSharedService = shared
                binaryMode = OpenCodeBinaryMode.CUSTOM.name
                binaryPath = if (shared) cli else isolatedNavigationLauncher(cli, root).toString()
                waitForIntellijMcpServer = false
                enableServerLogs = false
                notifyOpenCodeUpdates = false
                enableSystemNotifications = false
            },
            disposable.disposable,
        )
        val registry =
            if (shared) {
                val config = root.resolve("config/opencode/service.json")
                Files.createDirectories(config.parent)
                val port = ServerSocket(0).use { it.localPort }
                Files.writeString(config, """{"port":$port}""")
                val discovery =
                    OpenCodeSharedServiceDiscovery(
                        root.resolve("state/opencode/service.json"),
                        config,
                        launch = { builder ->
                            val process = startIsolatedService(builder, root)
                            Disposer.register(disposable.disposable) {
                                terminateIsolatedService(process)
                            }
                            process
                        },
                    )
                OpenCodeServerBackendRegistry(OpenCodeSharedServiceConnection(discovery))
            } else OpenCodeServerBackendRegistry()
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
        val fixture =
            OpenCodeNavigationFixture(
                project,
                workspace,
                disposable.disposable,
                projectViewFocusOnly,
            )
        val controller = fixture.controller
        try {
            fixture.show()
            OpenCodeJcefTestHelper.awaitCondition("Rune connection (shared=$shared)") {
                assertEquals(null, backend.startFailureDetail())
                backend.getConnection()?.version != null
            }
            val connection = checkNotNull(backend.getConnection())
            assertTrue(OpenCodeServerProtocol.isRuneWebUi(connection.version))
            assertEquals(shared, connection.browserUrl.startsWith("http://ocwp-"))
            val panel = checkNotNull(controller.content())
            val browser = OpenCodeJcefTestHelper.awaitPanelBrowser(panel, connection.browserUrl)
            fun evaluate(script: String): String {
                check(controller.content() === panel && !browser.isDisposed) {
                    "Rune browser was replaced or disposed"
                }
                return OpenCodeJcefTestHelper.evaluateString(browser, script)
            }
            fun field(name: String): Any? =
                panel.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(panel)
            fun settingsOpen() =
                evaluate("new URLSearchParams(location.search).has('settings')") == "true"

            // A covered window never paints the Rune canvas and cannot own keyboard focus.
            fixture.bringToFront()
            var home = "no response"
            try {
                OpenCodeJcefTestHelper.awaitCondition("initial Rune Home") {
                    home =
                        evaluate(
                            """(() => {
                                if (!document.querySelector('canvas[data-rune-canvas]')) return 'no canvas';
                                if (!(document.body?.innerText.length > 20)) return 'no content';
                                return 'ready';
                            })()""",
                        )
                    home == "ready"
                }
            } catch (error: Throwable) {
                throw AssertionError(
                    "Rune Home missing; last=$home; replaced=${controller.content() !== panel}; " +
                        "connected=${backend.getConnection() != null}",
                    error,
                )
            }
            // The panel boots Home and finishes its open-project navigation before accepting a
            // test-selected session route. Loading earlier lets that initial navigation win.
            Thread.sleep(1_500)
            OpenCodeJcefTestHelper.assertPanelContextMenuSuppressed(browser)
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
            Files.createDirectories(workspace.resolve("src"))
            Files.writeString(workspace.resolve("src/Main.kt"), "new\n")
            post(
                "/api/experimental/session/import",
                OpenCodeJcefTestHelper.editedSession(session, diffSessionID),
            )
            // Rune can restore the session under a stale draft directory. Both roots have
            // addressable names, so resolving against the query would open a real wrong file.
            val routeDirectory =
                if (shared) {
                    Files.createDirectory(root.resolve("previous")).also { previous ->
                        Files.createDirectories(previous.resolve("src"))
                        Files.createDirectories(previous.resolve("toolkit"))
                        for (name in
                            listOf("CHANGELOG.md", "Makefile", "src/Main.kt", specialName)) {
                            Files.writeString(previous.resolve(name), "different workspace\n")
                        }
                    }
                } else workspace
            val sessionUrl =
                OpenCodeServerProtocol.buildServerSessionUrl(
                    connection.browserUrl,
                    diffSessionID,
                    connection.version,
                    routeDirectory.toString(),
                )
            fun loadSessionUrl() =
                OpenCodeJcefTestHelper.loadSession(browser, connection.browserUrl, sessionUrl)
            loadSessionUrl()
            fun displayedSessionID(): Any? {
                val displayed = field("displayedSession") ?: return null
                return displayed.javaClass.getMethod("getDisplayedSessionID").invoke(displayed)
            }
            var lastSessionState = "no response"
            try {
                OpenCodeJcefTestHelper.awaitCondition(
                    "real Rune session and Auto-Accept reporter",
                ) {
                    lastSessionState =
                        evaluate(
                            """(() => {
                                if (!document.querySelector('canvas[data-rune-canvas]')) return 'no canvas';
                                if (!document.getElementById('scroll-$diffSessionID')) return 'wrong or missing session';
                                if (!document.querySelector('#composer')) return 'no composer';
                                if (!window.__opencodeIntellijAutoAcceptStateReport) return 'no reporter';
                                return 'ready';
                            })()""",
                        )
                    // The page can install the reporter before the EDT receives its first value.
                    lastSessionState == "ready" &&
                        displayedSessionID() == diffSessionID &&
                        field("nativeAutoAcceptSession") != null &&
                        panel.autoAcceptUnavailableReason() == null
                }
            } catch (error: Throwable) {
                // A failed renderer cannot answer another JS query. Keep the original error and
                // the last completed probe, including whether the watchdog replaced the panel.
                throw AssertionError(
                    "Rune session verification failed; last=$lastSessionState; " +
                        "displayed=${displayedSessionID() == diffSessionID}; " +
                        "verified=${field("nativeAutoAcceptSession") != null}; " +
                        "reason=${panel.autoAcceptUnavailableReason()}; " +
                        "replaced=${controller.content() !== panel}",
                    error,
                )
            }

            val action = OpenCodeAutoAcceptPermissionsAction()
            assertEquals(null, panel.autoAcceptUnavailableReason())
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
                var permission = "no response"
                var selected: Boolean? = null
                try {
                    OpenCodeJcefTestHelper.awaitCondition("Auto-Accept $expected") {
                        permission = permissionValue()
                        selected = checked()
                        permission == expected.toString() && selected == expected
                    }
                } catch (error: Throwable) {
                    throw AssertionError(
                        "Auto-Accept $expected failed; verified=${field("nativeAutoAcceptSession") != null}; " +
                            "permission=$permission; checked=$selected; replaced=${controller.content() !== panel}",
                        error,
                    )
                }
            }
            fun keyCount() = evaluate("window.__keyEvents?.length || 0").toInt()
            fun dispatch(command: OpenCodeBrowserCommand) = app.invokeAndWait {
                panel.dispatchOpenCodeCommand(command)
            }
            fun devTools() =
                checkNotNull(browser.cefBrowser.devToolsClient) { "Rune DevTools is unavailable" }
            fun press(key: String, code: String, virtualKey: Int, modifiers: Int = 0) {
                for (type in listOf("keyDown", "keyUp")) {
                    val input =
                        JsonObject().apply {
                            addProperty("type", type)
                            addProperty("key", key)
                            addProperty("code", code)
                            addProperty("windowsVirtualKeyCode", virtualKey)
                            addProperty("modifiers", modifiers)
                            if (type == "keyDown" && key.length == 1) addProperty("text", key)
                            if (SystemInfo.isMac && key == "Escape")
                                addProperty("nativeVirtualKeyCode", 53)
                        }
                    devTools()
                        .executeDevToolsMethod("Input.dispatchKeyEvent", input.toString())
                        .get(5, TimeUnit.SECONDS)
                }
            }
            // JCEF 150 can echo the last character of a multi-character IME commit in Rune.
            fun typeLetters(text: String) {
                for (key in text) {
                    val code = if (key == ' ') "Space" else "Key${key.uppercaseChar()}"
                    press(key.toString(), code, key.uppercaseChar().code)
                }
            }

            if (!projectViewFocusOnly) {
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
                val paletteChord = if (SystemInfo.isMac) "alt+q" else "ctrl+alt+q"
                evaluate(
                    "(() => { const key = 'opencode.global.dat:settings.v3';" +
                        "const settings = JSON.parse(localStorage.getItem(key) || '{}');" +
                        "settings.keybinds = { ...(settings.keybinds || {}), 'settings.open': 'alt+j', " +
                        "'command.palette': '$paletteChord' };" +
                        "localStorage.setItem(key, JSON.stringify(settings)); return 'ok'; })()",
                )

                val blockedKeys = keyCount()
                assertFalse(panel.isCommandAvailable(OpenCodeBrowserCommand.NEW_SESSION))
                assertNotNull(panel.autoAcceptUnavailableReason())
                dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS)
                dispatch(OpenCodeBrowserCommand.FOCUS_INPUT)
                app.invokeAndWait { action.actionPerformed(eventFor(action)) }
                Thread.sleep(500)
                assertTrue("Settings route closed while barrier was active", settingsOpen())
                assertEquals("Synthetic dispatch escaped Settings", blockedKeys, keyCount())
                assertEquals("false", permissionValue())
                assertFalse("Auto-Accept preview escaped Settings", checked())

                press("Escape", "Escape", 27)
                OpenCodeJcefTestHelper.awaitCondition("SPA Settings close") { !settingsOpen() }

                val closedKeys = keyCount()
                assertFalse(panel.isCommandAvailable(OpenCodeBrowserCommand.NEW_SESSION))
                assertNotNull(panel.autoAcceptUnavailableReason())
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
                    ) == "true" && panel.autoAcceptUnavailableReason() == null
                }
                evaluate(
                    "(() => { window.__keyEvents = []; " +
                        "document.addEventListener('keydown', event => window.__keyEvents.push({" +
                        "key: event.key, code: event.code, altKey: event.altKey, " +
                        "ctrlKey: event.ctrlKey, metaKey: event.metaKey }), true); return 'ok'; })()",
                )
                toggleAndAwait(true)
                toggleAndAwait(false)

                assertTrue(panel.isCommandAvailable(OpenCodeBrowserCommand.NEW_SESSION))
                assertEquals(null, panel.autoAcceptUnavailableReason())
                app.invokeAndWait { browser.cefBrowser.uiComponent.requestFocus() }
                dispatch(OpenCodeBrowserCommand.FOCUS_INPUT)
                val prompt =
                    "document.activeElement?.matches('textarea[enterkeyhint=\"send\"]:not([inert])')"
                OpenCodeJcefTestHelper.awaitCondition("focused Rune prompt") {
                    evaluate("document.hasFocus() && $prompt") == "true"
                }
                typeLetters("draft")
                press("ArrowLeft", "ArrowLeft", 37, modifiers = 8)
                val selectedDraft =
                    "$prompt && document.activeElement.value === 'draft' && " +
                        "document.activeElement.selectionStart === 4 && document.activeElement.selectionEnd === 5"
                OpenCodeJcefTestHelper.awaitCondition("selected draft before the palette") {
                    evaluate(selectedDraft) == "true"
                }
                evaluate("!!(window.__originalForm = document.querySelector('#composer'))")
                dispatch(OpenCodeBrowserCommand.COMMAND_PALETTE)
                OpenCodeJcefTestHelper.awaitCondition("persisted $paletteChord command palette") {
                    evaluate("!!document.querySelector('#switcher[role=\"dialog\"]')") == "true"
                }
                press("Escape", "Escape", 27)
                OpenCodeJcefTestHelper.awaitCondition("closed palette") {
                    evaluate(
                        "!document.querySelector('#switcher') && !!document.querySelector('#composer')",
                    ) == "true"
                }
                if (
                    evaluate("window.__originalForm === document.querySelector('#composer')") !=
                        "true"
                ) {
                    // Early Rune unmounts the whole form in a picker. The old focus target is gone.
                    dispatch(OpenCodeBrowserCommand.FOCUS_INPUT)
                }
                OpenCodeJcefTestHelper.awaitCondition("selected draft after the palette") {
                    evaluate(selectedDraft) == "true"
                }
                typeLetters("y")
                OpenCodeJcefTestHelper.awaitCondition(
                    "typing replaces exactly the original selection",
                ) {
                    evaluate("$prompt && document.activeElement.value === 'drafy'") == "true"
                }
                val reloadedKeys = keyCount()
                dispatch(OpenCodeBrowserCommand.OPEN_SETTINGS)
                OpenCodeJcefTestHelper.awaitCondition("persisted alt+j Settings chord") {
                    settingsOpen() && keyCount() > reloadedKeys
                }
                val lastKey =
                    evaluate("JSON.stringify(window.__keyEvents[window.__keyEvents.length - 1])")
                assertTrue(
                    "Remap did not produce alt+j: $lastKey",
                    lastKey.contains("\"altKey\":true"),
                )
                assertTrue(
                    "Remap produced the wrong key: $lastKey",
                    lastKey.contains("\"code\":\"KeyJ\""),
                )
            }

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
                hover: Boolean = true,
            ) {
                check(controller.content() === panel)
                OpenCodeJcefTestHelper.clickElement(
                    browser,
                    expression,
                    modifiers,
                    releaseModifiers,
                    moveAway,
                    hover,
                )
            }

            fun fileRow(text: String) =
                "[...document.querySelectorAll('#files-tree-rows button[role=\"treeitem\"]')]" +
                    ".find(row => /(?:^|\\/)ft:([^/]+)$/.exec(row._a11yPath || '')?.[1] === '$text')"

            fun panelState(): String {
                if (controller.content() !== panel) return "panel replaced"
                return OpenCodeJcefTestHelper.diagnosticSnapshot(
                    browser,
                    "({ " +
                        "gesture:((g) => g && [g.x,g.y,g.identity,g.outcomes,g.cancelled,g.moved])" +
                        "(window.__opencodeIntellijRuneActivationState?.gesture), " +
                        "reads:performance.getEntriesByType('resource').filter(r=>r.name.includes('/fs/read/')).map(r=>[r.startTime,new URL(r.name).pathname])," +
                        "focus: document.activeElement?.tagName," +
                        "rows: [...document.querySelectorAll('#files-tree-rows button[role=\"treeitem\"], #switcher-scroll button, " +
                        "#scroll-$diffSessionID button[aria-expanded]')]" +
                        ".map(row => ({text: row.textContent, expanded: row.getAttribute('aria-expanded'), " +
                        "rect: row.getBoundingClientRect(), path: row._a11yPath?.split('/').pop()}))})",
                )
            }

            dispatch(OpenCodeBrowserCommand.OPEN_FILE)
            OpenCodeJcefTestHelper.awaitCondition("Rune file switcher") {
                evaluate("!!document.querySelector('#switcher[role=\"dialog\"]')") == "true"
            }
            typeLetters("open file")
            fun fileCommand(command: String) =
                "[...document.querySelectorAll('[data-rune-a11y] button')].find(" +
                    "button => /\\/(?:sw|palette-row)-command:file\\.$command$/.test(button._a11yPath))"
            // Both commands appear while the switcher is still ranking a partial query.
            OpenCodeJcefTestHelper.awaitCondition("final Rune file command ranking") {
                evaluate("(${fileCommand("open")})?.getAttribute('aria-selected')") == "true"
            }
            clickElement(fileCommand("browse"), 0)
            val notesRow = fileRow("notes.md")
            val toolkitRow = fileRow("toolkit")
            try {
                OpenCodeJcefTestHelper.awaitCondition("Rune file browser rows", 20) {
                    evaluate("!!($notesRow) && !!($toolkitRow)") == "true"
                }
            } catch (error: AssertionError) {
                throw AssertionError("${error.message}: ${panelState()}", error)
            }
            fun assertOpensInIde(name: String, expectedText: String) {
                val file =
                    checkNotNull(
                        LocalFileSystem.getInstance()
                            .refreshAndFindFileByNioFile(workspace.resolve(name)),
                    )
                try {
                    OpenCodeJcefTestHelper.awaitCondition(
                        "Rune $name opens the exact IDE editor",
                        20,
                    ) {
                        val selected =
                            (FileEditorManager.getInstance(project).getSelectedEditor(file)
                                    as? TextEditor)
                                ?.editor
                        selected?.document?.text == expectedText
                    }
                } catch (error: AssertionError) {
                    throw AssertionError("${error.message}: ${panelState()}", error)
                }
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

            // Rune mounts the mirror while the side panel is still sliding onto the canvas.
            Thread.sleep(500)
            if (!projectViewFocusOnly) {
                clickElement(notesRow, 0)
                assertOpensInIde("notes.md", "note\n")
                clickElement(fileRow(specialName), 0)
                assertOpensInIde(specialName, "literal\n")
                clickElement(fileRow("motion.md"), 0, moveAway = true)
                assertOpensInIde("motion.md", "motion\n")
            }

            if (projectViewFocusOnly) fixture.focusPanelBeforeFirstReveal(browser)
            clickElement(toolkitRow, 0)
            fixture.assertDirectorySelected("toolkit")
            if (projectViewFocusOnly) return
            assertEquals(
                "Plain directory click expanded or replaced the native tree: ${panelState()}",
                "false",
                evaluate("($toolkitRow)?.getAttribute('aria-expanded')"),
            )
            clickElement(toolkitRow, 1)
            OpenCodeJcefTestHelper.awaitCondition("Rune modified directory expansion") {
                evaluate("($toolkitRow)?.getAttribute('aria-expanded')") == "true"
            }
            // Rune paints inline paths on the canvas. Its mirror contains plain text here.
            // Use a physical CDP press without a preceding hover, as in an embedded IDE panel.
            clickElement(
                OpenCodeJcefTestHelper.runeMarkdownRange("CHANGELOG.md", "/t-msg_live_assistant-"),
                0,
                hover = false,
            )
            assertOpensInIde("CHANGELOG.md", "release notes\n")
            clickElement(
                "[...document.querySelectorAll('[data-rune-a11y] a[href=\"#\"]')]" +
                    ".find(a => a.textContent === 'Makefile')",
                0,
            )
            assertOpensInIde("Makefile", "all:\n")
            assertEquals(
                "0",
                evaluate(
                    "performance.getEntriesByType('resource').filter(e => " +
                        "/\\/api\\/fs\\/read\\/(CHANGELOG\\.md|Makefile|motion\\.md|notes\\.md)(\\?|$)/.test(e.name)).length",
                ),
            )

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

            val markdownLink =
                "document.querySelector('[data-rune-a11y] a[aria-description=\"src/Main.kt\"]')"
            clickElement(markdownLink, 0)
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

            clickElement(markdownLink, 1, releaseModifiers = 0)
            assertNativeTab("Main.kt")

            loadSessionUrl()
            fun editRow(suffix: String) =
                """[...document.querySelectorAll('#scroll-$diffSessionID button[aria-expanded]')]
                    .find(row => row._a11yPath?.replace(/\/#\d+\/trigger$/, '/#0/trigger').endsWith('$suffix'))"""
            val summaryRow = editRow("/timeline/c-call_live_edit/#0/trigger")
            val fileRow = editRow("/head/tool-call_live_edit")
            fun expanded(row: String) = evaluate("($row)?.getAttribute('aria-expanded')")
            try {
                OpenCodeJcefTestHelper.awaitCondition("collapsed edit in the restored session") {
                    expanded(summaryRow) == "false" &&
                        evaluate("!!document.querySelector('#composer')") == "true"
                }
                clickElement(summaryRow, 1)
                OpenCodeJcefTestHelper.awaitCondition("Rune expanded the edit after Alt+Click") {
                    expanded(summaryRow) == "true" && expanded(fileRow) == "false"
                }
                clickElement(fileRow, 0)
            } catch (error: AssertionError) {
                throw AssertionError("Rune edit navigation failed: ${panelState()}", error)
            }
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
            assertEquals("IDE diff also expanded the native row", "false", expanded(fileRow))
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
                fixture.dispose()
                projects.forceCloseProject(project)
            }
        }
    }
}
