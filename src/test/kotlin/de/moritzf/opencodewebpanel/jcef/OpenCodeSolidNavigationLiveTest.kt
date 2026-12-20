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
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import java.beans.PropertyChangeListener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JFrame
import javax.swing.JPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Real Solid Review gestures covering added-file diffs, empty-diff fallback, and native editors.
 */
class OpenCodeSolidNavigationLiveTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun untrackedReviewAndEmptyFallbackOpenNativeEditorsEndToEnd() {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val cli =
            System.getenv("OPENCODE_JCEF_EXECUTABLE")
                ?: checkNotNull(OpenCodeServerProtocol.detectExecutablePath())
        val version = OpenCodeExecutableProbes.openCode(cli).version
        assumeTrue(
            "Requires Solid CLI 2.x",
            version.orEmpty().startsWith("2.") && !OpenCodeServerProtocol.isRuneWebUi(version),
        )

        val root = temp.newFolder("solid-navigation").toPath().toRealPath()
        val workspace = Files.createDirectory(root.resolve("workspace"))
        Files.writeString(workspace.resolve("README.md"), "Solid navigation fixture\n")
        // Solid requests untracked=folders. Keep the parent tracked so both untracked files
        // have independent, addressable Changes rows even before any lazy folder fetch.
        Files.createDirectories(workspace.resolve("src"))
        Files.writeString(workspace.resolve("src/Tracked.kt"), "package fixture\n")
        fun git(vararg args: String) {
            val process = ProcessBuilder("git", *args).directory(workspace.toFile()).start()
            check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0)
        }
        git("init", "-q")
        git("add", "README.md", "src/Tracked.kt")
        git(
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.invalid",
            "commit",
            "-qm",
            "Fixture",
        )
        Files.writeString(workspace.resolve("src/Untracked.kt"), "new\n")
        Files.writeString(workspace.resolve("src/ZEmpty.kt"), "fallback\n")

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
                projects.newProject(
                    ide,
                    OpenProjectTask.build().withProjectName("Solid navigation"),
                ),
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
                val editorManager =
                    FileEditorManagerImpl(
                        project,
                        (project as ComponentManagerEx)
                            .getCoroutineScope()
                            .childScope("Solid navigation"),
                    )
                editors = editorManager
                project.replaceService(
                    FileEditorManager::class.java,
                    editorManager,
                    disposable.disposable,
                )
                controller.ensurePanel()
                frame =
                    JFrame("Solid navigation live").apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(1000, 750)
                        add(controller.toolWindowComponent)
                        isVisible = true
                    }
                editorFrame =
                    JFrame("Solid navigation editors").apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(1000, 750)
                        setLocation(1010, 0)
                        add(editorManager.component)
                        isVisible = true
                    }
            }
            OpenCodeJcefTestHelper.awaitCondition("dedicated Solid connection") {
                assertEquals(null, backend.startFailureDetail())
                backend.getConnection()?.version != null
            }
            val connection = checkNotNull(backend.getConnection())
            assertEquals(OpenCodeWireProtocol.V2_CLI, connection.wireProtocol)
            assertTrue(!OpenCodeServerProtocol.isRuneWebUi(connection.version))
            val panel = checkNotNull(controller.content())
            val browser =
                OpenCodeWebToolWindowContent::class
                    .java
                    .getDeclaredField("browser")
                    .apply { isAccessible = true }
                    .get(panel) as JBCefBrowser
            fun evaluate(script: String) = OpenCodeJcefTestHelper.evaluateString(browser, script)
            fun browserDiffDebug(): String {
                evaluate(
                    "(() => { const urls = performance.getEntriesByType('resource').map(entry => entry.name)" +
                        ".filter(name => name.includes('/api/vcs/diff')); window.__diffDebug = 'pending'; " +
                        "Promise.all(urls.map(url => fetch(url).then(async response => url + ' STATUS ' + " +
                        "response.status + ' ' + await response.text()))).then(results => { " +
                        "window.__diffDebug = results.join('\\n---\\n'); }).catch(error => { " +
                        "window.__diffDebug = String(error); }); return 'started'; })()",
                )
                OpenCodeJcefTestHelper.awaitCondition("browser diff debug", 20) {
                    evaluate("window.__diffDebug") != "pending"
                }
                return evaluate("window.__diffDebug")
            }

            OpenCodeJcefTestHelper.awaitCondition("initial Solid Home") {
                evaluate(
                    "!!document.querySelector('main') && document.body.innerText.length > 20",
                ) == "true"
            }
            Thread.sleep(1_500)
            OpenCodeJcefTestHelper.assertPanelContextMenuSuppressed(browser)
            val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
            val response =
                OpenCodeHttpTransport.httpPostJsonResponse(
                    connection.url + "/api/session",
                    auth,
                    JsonObject()
                        .apply {
                            addProperty("title", "Solid untracked added diff")
                            add(
                                "location",
                                JsonObject().apply {
                                    addProperty("directory", workspace.toString())
                                },
                            )
                        }
                        .toString(),
                    2000,
                    8000,
                    65536,
                )
            val session =
                JsonParser.parseString((response as OpenCodeProtocolResult.Success).value)
                    .asJsonObject
                    .getAsJsonObject("data")
            val sessionUrl =
                OpenCodeServerProtocol.buildServerSessionUrl(
                    connection.browserUrl,
                    session.get("id").asString,
                    connection.version,
                    workspace.toString(),
                )
            OpenCodeJcefTestHelper.loadSession(browser, connection.browserUrl, sessionUrl)
            OpenCodeJcefTestHelper.awaitCondition("Solid session Review toggle") {
                evaluate("!!document.querySelector('[data-slot=\"session-review-toggle\"]')") ==
                    "true"
            }

            val working =
                OpenCodeServerProtocol.fetchVcsDiffResult(
                    connection.url,
                    auth,
                    workspace.toString(),
                    "working",
                    wireProtocol = connection.wireProtocol,
                )
            assertTrue(
                "Unexpected working-diff failure: $working",
                working is OpenCodeProtocolResult.Success,
            )
            val addedFiles = (working as OpenCodeProtocolResult.Success).value
            val added = addedFiles.single { it.file == "src/Untracked.kt" }
            assertEquals("src/Untracked.kt", added.file)
            assertTrue("Missing added-file patch: $added", added.patch.orEmpty().contains("+new"))
            val fallback =
                checkNotNull(addedFiles.singleOrNull { it.file == "src/ZEmpty.kt" }) {
                    "Missing fallback file before proxying: $addedFiles"
                }
            assertTrue(
                "Missing fallback-file patch before proxying: $fallback",
                fallback.patch.orEmpty().contains("+fallback"),
            )

            val untrackedFile =
                checkNotNull(
                    LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(workspace.resolve("src/Untracked.kt")),
                )
            val previewProvider =
                object : FileEditorProvider, DumbAware {
                    override fun accept(project: Project, candidate: VirtualFile): Boolean =
                        candidate == untrackedFile || candidate.name == "ZEmpty.kt"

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
                val manager = FileEditorManager.getInstance(project)
                manager.openFile(untrackedFile, true)
                manager.setSelectedEditor(untrackedFile, previewProvider.editorTypeId)
                assertTrue(manager.getSelectedEditor(untrackedFile) is PreviewEditor)
            }

            val devTools = checkNotNull(browser.cefBrowser.devToolsClient)
            fun clickElement(expression: String, modifiers: Int) {
                var previousRect: String? = null
                var stableRect: String? = null
                OpenCodeJcefTestHelper.awaitCondition("Stable click target: $expression", 20) {
                    val current =
                        evaluate(
                            "JSON.stringify((() => { const element = $expression; " +
                                "if (!element) return null; const rect = element.getBoundingClientRect(); " +
                                "return { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 }; })())",
                        )
                    val stable = current != "null" && current == previousRect
                    previousRect = current
                    stableRect = current
                    stable
                }
                val point = JsonParser.parseString(checkNotNull(stableRect)).asJsonObject
                for (type in listOf("mousePressed", "mouseReleased")) {
                    val input =
                        JsonObject().apply {
                            addProperty("type", type)
                            addProperty("x", point.get("x").asDouble)
                            addProperty("y", point.get("y").asDouble)
                            addProperty("button", "left")
                            addProperty("buttons", if (type == "mousePressed") 1 else 0)
                            addProperty("pointerType", "mouse")
                            addProperty("clickCount", 1)
                            addProperty("modifiers", modifiers)
                        }
                    devTools
                        .executeDevToolsMethod("Input.dispatchMouseEvent", input.toString())
                        .get(5, TimeUnit.SECONDS)
                }
            }

            fun visibleElement(selector: String) =
                "(() => [...document.querySelectorAll('$selector')].find(element => { " +
                    "const rect = element.getBoundingClientRect(); const style = getComputedStyle(element); " +
                    "return rect.width > 0 && rect.height > 0 && rect.bottom > 0 && rect.right > 0 && " +
                    "rect.top < innerHeight && rect.left < innerWidth && style.display !== 'none' && " +
                    "style.visibility === 'visible' && style.opacity !== '0'; }) || null)()"
            val reviewToggle = "document.querySelector('[data-slot=\"session-review-toggle\"]')"
            val reviewSidebar = visibleElement("[data-slot=\"session-review-v2-sidebar\"]")
            val reviewMode =
                "(() => { const sidebar = $reviewSidebar; " +
                    "return sidebar?.querySelector('[data-component=\"select-v2\"]') || null; })()"
            val reviewAction =
                visibleElement(
                    "[role=\"tabpanel\"] button:has(use[href=\"#opencode-v2-icon-review\"])",
                )
            fun elementVisible(expression: String) =
                evaluate(
                    "(() => { const element = $expression; if (!element) return false; " +
                        "const rect = element.getBoundingClientRect(); const style = getComputedStyle(element); " +
                        "return rect.width > 0 && rect.height > 0 && rect.bottom > 0 && rect.right > 0 && " +
                        "rect.top < innerHeight && rect.left < innerWidth && style.display !== 'none' && " +
                        "style.visibility === 'visible' && style.opacity !== '0'; })()",
                ) == "true"
            fun reviewSidebarVisible() = elementVisible(reviewSidebar)
            fun reviewChangesReady() = elementVisible(reviewSidebar) && elementVisible(reviewMode)
            fun reviewActionReady() = elementVisible(reviewAction)
            fun ensureReviewSidebar() {
                if (reviewChangesReady()) return
                if (!reviewSidebarVisible()) {
                    if (evaluate("!!($reviewToggle)") == "true") {
                        clickElement(reviewToggle, 0)
                    } else {
                        app.invokeAndWait {
                            panel.dispatchOpenCodeCommand(
                                OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL,
                            )
                        }
                    }
                } else if (reviewActionReady()) {
                    // A different side-pane tab is visible. Switch tabs; never toggle the pane
                    // shut.
                    clickElement(reviewAction, 0)
                }
                OpenCodeJcefTestHelper.awaitCondition("Solid Review sidebar or action", 20) {
                    reviewChangesReady() || reviewActionReady()
                }
                if (!reviewChangesReady()) clickElement(reviewAction, 0)
                try {
                    OpenCodeJcefTestHelper.awaitCondition("Solid Review changes", 20) {
                        reviewChangesReady()
                    }
                } catch (error: Throwable) {
                    val state =
                        evaluate(
                            "JSON.stringify({url: location.href, text: document.body.innerText.slice(-2500), " +
                                "sidebar: !!($reviewSidebar), mode: !!($reviewMode), " +
                                "toggle: !!($reviewToggle), " +
                                "action: (() => { const element = $reviewAction; if (!element) return null; " +
                                "const rect = element.getBoundingClientRect(); return { width: rect.width, " +
                                "height: rect.height, html: element.outerHTML.slice(0, 800) }; })()})",
                        )
                    throw AssertionError("Solid Review changes missing: $state", error)
                }
            }
            fun reviewModeIsGit() =
                evaluate(
                    "!($reviewMode)?.getAttribute('data-key') || " +
                        "($reviewMode)?.getAttribute('data-key') === 'git'",
                ) == "true"
            fun ensureWorkingReviewMode() {
                if (reviewModeIsGit()) return
                clickElement(reviewMode, 0)
                val gitOption =
                    "document.querySelector('[data-slot=\"select-v2-listbox\"] [data-key=\"git\"]')"
                OpenCodeJcefTestHelper.awaitCondition("Solid Git review mode option", 20) {
                    evaluate("!!($gitOption)") == "true"
                }
                clickElement(gitOption, 0)
                OpenCodeJcefTestHelper.awaitCondition("Solid Git review mode", 20) {
                    reviewModeIsGit()
                }
            }
            ensureReviewSidebar()
            ensureWorkingReviewMode()
            fun pierreRow(path: String) =
                "($reviewSidebar)?.querySelector('file-tree-container')?.shadowRoot?.querySelector(" +
                    "'button[role=\"treeitem\"][data-item-path=\"$path\"]')"
            fun awaitPierreRow(path: String): String {
                val expression = pierreRow(path)
                try {
                    OpenCodeJcefTestHelper.awaitCondition("Pierre row $path", 20) {
                        elementVisible(expression)
                    }
                } catch (error: Throwable) {
                    val diagnostic =
                        evaluate(
                            "JSON.stringify({body: document.body.innerText.slice(-1500), " +
                                "mode: $reviewMode?.outerHTML?.slice(0, 1500), " +
                                "diffUrls: performance.getEntriesByType('resource').map(entry => entry.name).filter(name => name.includes('/api/vcs/diff')), " +
                                "rows: Array.from(document.querySelector('file-tree-container')?.shadowRoot?.querySelectorAll(" +
                                "'button[role=\"treeitem\"]') || []).map(element => ({ label: element.getAttribute('aria-label'), " +
                                "path: element.getAttribute('data-item-path'), expanded: element.getAttribute('aria-expanded') }))})",
                        )
                    val browserDiff = browserDiffDebug()
                    throw AssertionError(
                        "Pierre row not found: $path; $diagnostic; browserDiff=$browserDiff",
                        error,
                    )
                }
                return expression
            }
            fun expandPierreDirectory(name: String) {
                val expression = awaitPierreRow("$name/")
                if (evaluate("($expression)?.getAttribute('aria-expanded')") != "true") {
                    clickElement(expression, 1) // CDP Alt: native expansion.
                }
                OpenCodeJcefTestHelper.awaitCondition("Pierre directory $name expanded", 20) {
                    evaluate("($expression)?.getAttribute('aria-expanded')") == "true"
                }
            }
            expandPierreDirectory("src")
            val untrackedRow = awaitPierreRow("src/Untracked.kt")
            clickElement(untrackedRow, 1)

            val header = "document.querySelector('[data-slot=\"session-review-v2-file-name\"]')"
            try {
                OpenCodeJcefTestHelper.awaitCondition("untracked Solid preview header", 20) {
                    evaluate("!!($header) && $header.textContent.includes('Untracked.kt')") ==
                        "true"
                }
            } catch (error: Throwable) {
                val state =
                    evaluate(
                        "JSON.stringify({url: location.href, sidebar: !!document.querySelector(" +
                            "'[data-slot=\"session-review-v2-sidebar\"]'), text: document.body.innerText.slice(-3000), " +
                            "tree: document.querySelector('file-tree-container')?.shadowRoot?.innerHTML?.slice(0, 3000)})",
                    )
                throw AssertionError("Solid Review header missing: $state", error)
            }
            clickElement(header, 0)

            lateinit var diffFile: ChainDiffVirtualFile
            lateinit var diffEditor: DiffEditorViewerFileEditor
            OpenCodeJcefTestHelper.awaitCondition("untracked native diff editor", 20) {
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
            assertTrue(diffEditor.isValid)
            val request =
                diffFile.chain.requests.single().process(diffFile, EmptyProgressIndicator())
                    as SimpleDiffRequest
            assertEquals(
                listOf("", "new"),
                request.contents.map { (it as DocumentContent).document.text },
            )
            assertEquals(listOf("", "new"), diffEditor.embeddedEditors.map { it.document.text })

            EmptyDiffProxy(connection.url, workspace.toString()).use { proxy ->
                val previousProxy = proxy.installProxySelector()
                try {
                    val emptyFile =
                        checkNotNull(
                            LocalFileSystem.getInstance()
                                .refreshAndFindFileByNioFile(workspace.resolve("src/ZEmpty.kt")),
                        )
                    val emptyResult =
                        OpenCodeServerProtocol.fetchVcsDiffResult(
                            connection.url,
                            auth,
                            workspace.toString(),
                            "working",
                            wireProtocol = connection.wireProtocol,
                        )
                    assertTrue(
                        "Unexpected proxied diff failure: $emptyResult",
                        emptyResult is OpenCodeProtocolResult.Success,
                    )
                    assertTrue(
                        "Proxy did not return an empty diff: $emptyResult",
                        (emptyResult as OpenCodeProtocolResult.Success).value.isEmpty(),
                    )
                    app.invokeAndWait {
                        val manager = FileEditorManager.getInstance(project)
                        manager.openFile(emptyFile, true)
                        manager.setSelectedEditor(emptyFile, previewProvider.editorTypeId)
                        assertTrue(manager.getSelectedEditor(emptyFile) is PreviewEditor)
                    }
                    ensureReviewSidebar()
                    ensureWorkingReviewMode()
                    expandPierreDirectory("src")
                    val emptyRow =
                        try {
                            awaitPierreRow("src/ZEmpty.kt")
                        } catch (error: Throwable) {
                            val state =
                                evaluate(
                                    "JSON.stringify({url: location.href, text: document.body.innerText.slice(-3000), " +
                                        "tree: document.querySelector('file-tree-container')?.shadowRoot?.innerHTML?.slice(0, 5000)})",
                                )
                            throw AssertionError(
                                "Empty-diff row missing; jvmEmptyResponses=${proxy.jvmEmptyResponses.get()}; $state",
                                error,
                            )
                        }
                    val responsesBeforeClick = proxy.jvmEmptyResponses.get()
                    clickElement(emptyRow, 0)
                    lateinit var fallbackEditor: Editor
                    OpenCodeJcefTestHelper.awaitCondition("empty-diff fallback text editor", 20) {
                        var match: Editor? = null
                        app.invokeAndWait {
                            val editor =
                                (FileEditorManager.getInstance(project).getSelectedEditor(emptyFile)
                                        as? TextEditor)
                                    ?.editor
                            if (editor?.document?.text == "fallback\n") match = editor
                        }
                        val editor = match
                        if (editor != null) {
                            fallbackEditor = editor
                            true
                        } else {
                            false
                        }
                    }
                    var fallbackText = ""
                    app.invokeAndWait {
                        fallbackText = fallbackEditor.document.text
                        assertEquals("fallback\n", fallbackText)
                    }
                    assertTrue(
                        "Plugin JVM did not get the empty diff response",
                        proxy.jvmEmptyResponses.get() > responsesBeforeClick,
                    )
                    assertEquals(
                        "Pierre row also switched the native preview",
                        "true",
                        evaluate("$header.textContent.includes('Untracked.kt')"),
                    )
                    assertEquals(sessionUrl, browser.cefBrowser.url)
                    println(
                        "EMPTY_DIFF_PROOF jvmEmptyResponses=${proxy.jvmEmptyResponses.get()} " +
                            "editor=${fallbackText.replace("\n", "\\n")} " +
                            "origin=${browser.cefBrowser.url}",
                    )
                } finally {
                    ProxySelector.setDefault(previousProxy)
                }
            }

            // Exercise the page's actual tool wrapper and the JVM's assistant lookup. A
            // transcript import has no underlying Git snapshot to mask a wrong call ID.
            val edited = workspace.resolve("src/Main.kt")
            Files.writeString(edited, "new\n")
            val editedFile =
                checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(edited))
            val editedID = session.get("id").asString + "diff"
            val imported =
                OpenCodeHttpTransport.httpPostJsonResponse(
                    connection.url + "/api/experimental/session/import",
                    auth,
                    OpenCodeJcefTestHelper.editedSession(session, editedID),
                    2000,
                    8000,
                    65536,
                )
            assertTrue("Import failed: $imported", imported is OpenCodeProtocolResult.Success)
            val editedUrl =
                OpenCodeServerProtocol.buildServerSessionUrl(
                    connection.browserUrl,
                    editedID,
                    connection.version,
                    workspace.toString(),
                )
            OpenCodeJcefTestHelper.loadSession(browser, connection.browserUrl, editedUrl)
            val group =
                """[data-component="collapsed-tool-group"][data-timeline-part-ids="call_live_edit"]"""
            val trigger =
                visibleElement(
                    """$group > [data-component="collapsible"] > [data-slot="collapsible-trigger"]""",
                )
            OpenCodeJcefTestHelper.awaitCondition("Solid edit disclosure") {
                evaluate(
                    "!!window.__opencodeIntellijDiffNavInstalled && ($trigger)?.getAttribute('aria-expanded') === 'false'",
                ) == "true"
            }
            clickElement(trigger, 0)
            OpenCodeJcefTestHelper.awaitCondition("assistant edit opened in native diff viewer") {
                FileEditorManager.getInstance(project)
                    .selectedEditors
                    .filterIsInstance<DiffEditorViewerFileEditor>()
                    .any {
                        it.isValid &&
                            it.embeddedEditors.map { e -> e.document.text } == listOf("old", "new")
                    }
            }
            assertEquals("false", evaluate("($trigger)?.getAttribute('aria-expanded')"))
            clickElement(trigger, 1)
            val icon =
                visibleElement(
                    """$group [data-slot="opencode-intellij-open-file"][data-href="src/Main.kt"]""",
                )
            OpenCodeJcefTestHelper.awaitCondition("modified click expanded Solid edit") {
                evaluate("($trigger)?.getAttribute('aria-expanded') === 'true' && !!($icon)") ==
                    "true"
            }
            clickElement(icon, 0)
            OpenCodeJcefTestHelper.awaitCondition("Solid source icon opened the edited file") {
                var match = false
                app.invokeAndWait {
                    val manager = FileEditorManager.getInstance(project)
                    val editor = manager.getSelectedEditor(editedFile) as? TextEditor
                    match =
                        editor?.editor?.document?.text == "new\n" &&
                            editor in manager.selectedEditors
                }
                match
            }
            assertEquals(editedUrl, browser.cefBrowser.url)
            assertEquals("true", evaluate("($trigger)?.getAttribute('aria-expanded')"))
        } finally {
            app.invokeAndWait {
                frame?.dispose()
                editorFrame?.dispose()
                editors?.let(Disposer::dispose)
                projects.forceCloseProject(project)
            }
        }
    }

    /**
     * JVM-only forward proxy: the real browser origin stays unchanged; working diffs return empty.
     */
    private class EmptyDiffProxy(targetUrl: String, directory: String) : AutoCloseable {
        private val target = URI(targetUrl)
        private val emptyDiff =
            JsonObject()
                .apply {
                    add("location", JsonObject().apply { addProperty("directory", directory) })
                    add("data", JsonArray())
                }
                .toString()
                .toByteArray()
        private val executor = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val jvmEmptyResponses = AtomicInteger()

        init {
            server.executor = executor
            server.createContext("/", ::handle)
            server.start()
        }

        fun installProxySelector(): ProxySelector {
            val previous = ProxySelector.getDefault()
            val proxyAddress = InetSocketAddress("127.0.0.1", server.address.port)
            fun matches(uri: URI?) =
                uri != null &&
                    uri.scheme == "http" &&
                    uri.host == target.host &&
                    uri.port == target.port
            ProxySelector.setDefault(
                object : ProxySelector() {
                    override fun select(uri: URI): List<Proxy> =
                        if (matches(uri)) {
                            listOf(Proxy(Proxy.Type.HTTP, proxyAddress))
                        } else {
                            previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
                        }

                    override fun connectFailed(
                        uri: URI?,
                        address: SocketAddress?,
                        failure: IOException?,
                    ) {
                        if (!matches(uri)) previous?.connectFailed(uri, address, failure)
                    }
                },
            )
            return previous
        }

        private fun handle(exchange: HttpExchange) {
            val workingDiff =
                exchange.requestURI.path == "/api/vcs/diff" &&
                    exchange.requestURI.rawQuery?.split('&')?.contains("mode=working") == true
            if (workingDiff) {
                val body = emptyDiff
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { output ->
                    output.write(body)
                    output.flush()
                }
                jvmEmptyResponses.incrementAndGet()
                exchange.close()
                return
            }
            proxy(exchange)
        }

        private fun proxy(exchange: HttpExchange) {
            var connection: HttpURLConnection? = null
            try {
                val upstream =
                    if (exchange.requestURI.isAbsolute) {
                        exchange.requestURI
                    } else {
                        URI(target.toString() + exchange.requestURI.toString())
                    }
                check(upstream.host == target.host && upstream.port == target.port)
                connection = upstream.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
                connection.requestMethod = exchange.requestMethod
                connection.connectTimeout = 5_000
                connection.readTimeout =
                    if (exchange.requestURI.path.endsWith("/event")) 0 else 30_000
                exchange.requestHeaders.forEach { (name, values) ->
                    if (name.lowercase() !in REQUEST_HEADERS_TO_STRIP) {
                        values.forEach { connection.addRequestProperty(name, it) }
                    }
                }
                if (exchange.requestMethod != "GET" && exchange.requestMethod != "HEAD") {
                    val body = exchange.requestBody.readBytes()
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                }
                val status = connection.responseCode
                connection.headerFields.forEach { (name, values) ->
                    if (name != null && name.lowercase() !in RESPONSE_HEADERS_TO_STRIP) {
                        exchange.responseHeaders[name] = values
                    }
                }
                if (status == 204 || status == 304 || exchange.requestMethod == "HEAD") {
                    exchange.sendResponseHeaders(status, -1)
                } else {
                    exchange.sendResponseHeaders(status, 0)
                    val stream =
                        if (status >= 400) connection.errorStream else connection.inputStream
                    if (stream != null) {
                        stream.use { input ->
                            exchange.responseBody.use { output ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    output.write(buffer, 0, read)
                                    output.flush()
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Closing the exchange also terminates an SSE reader when its client disconnects.
            } finally {
                exchange.close()
                connection?.disconnect()
            }
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }

        private companion object {
            val REQUEST_HEADERS_TO_STRIP =
                setOf("host", "connection", "content-length", "transfer-encoding", "expect")
            val RESPONSE_HEADERS_TO_STRIP =
                setOf("connection", "content-length", "transfer-encoding", "keep-alive", "upgrade")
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
