package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.editor.DiffEditorViewerFileEditor
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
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
import de.moritzf.opencodewebpanel.features.OpenCodeDiffNavigation
import de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationFixture.PreviewEditor
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Real Solid Review gestures covering Project View, added-file diffs, fallback and native editors.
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
        Files.writeString(workspace.resolve("src/ZEmpty.kt"), "fallback\n")
        fun git(vararg args: String) {
            val process = ProcessBuilder("git", *args).directory(workspace.toFile()).start()
            check(process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0)
        }
        git("init", "-q")
        git("add", "README.md", "src/Tracked.kt", "src/ZEmpty.kt")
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
        Files.writeString(workspace.resolve("src/ZEmpty.kt"), "changed\n")

        val app = ApplicationManager.getApplication()
        app.replaceService(
            OpenCodeSettingsState::class.java,
            OpenCodeSettingsState().apply {
                useSharedService = false
                binaryMode = OpenCodeBinaryMode.CUSTOM.name
                binaryPath = isolatedNavigationLauncher(cli, root).toString()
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
        val fixture =
            OpenCodeNavigationFixture(project, workspace, disposable.disposable, sameFrame = true)
        val controller = fixture.controller
        try {
            fixture.show()
            OpenCodeJcefTestHelper.awaitCondition("dedicated Solid connection") {
                assertEquals(null, backend.startFailureDetail())
                backend.getConnection()?.version != null
            }
            val connection = checkNotNull(backend.getConnection())
            assertEquals(OpenCodeWireProtocol.V2_CLI, connection.wireProtocol)
            assertTrue(!OpenCodeServerProtocol.isRuneWebUi(connection.version))
            val panel = checkNotNull(controller.content())
            val browser = OpenCodeJcefTestHelper.awaitPanelBrowser(panel, connection.browserUrl)
            fun evaluate(script: String) = OpenCodeJcefTestHelper.evaluateString(browser, script)
            fun diagnostic(script: String) =
                OpenCodeJcefTestHelper.diagnosticSnapshot(browser, script)

            var home = "no response"
            try {
                OpenCodeJcefTestHelper.awaitCondition("initial Solid Home") {
                    home =
                        evaluate(
                            """(() => {
                                if (document.readyState !== 'complete') return 'loading';
                                if (!(document.body?.innerText.trim().length > 20)) return 'no content';
                                return document.body.innerText.includes('Disconnected') ? 'disconnected' : 'ready';
                            })()""",
                        )
                    home == "ready"
                }
            } catch (error: Throwable) {
                throw AssertionError(
                    "Solid Home missing; last=$home; replaced=${controller.content() !== panel}",
                    error,
                )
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
                    "Missing fallback file before refresh: $addedFiles"
                }
            assertTrue(
                "Missing fallback-file patch before refresh: $fallback",
                fallback.patch.orEmpty().contains("+changed"),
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
            }
            // Editor selection settles asynchronously under CI load; do not assert it inline.
            OpenCodeJcefTestHelper.awaitCondition("preview editor selected", 60) {
                var selected = false
                app.invokeAndWait {
                    selected =
                        FileEditorManager.getInstance(project).getSelectedEditor(untrackedFile) is
                            PreviewEditor
                }
                selected
            }

            fun clickElement(expression: String, modifiers: Int) =
                OpenCodeJcefTestHelper.clickElement(browser, expression, modifiers, hover = false)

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
                if (reviewActionReady()) {
                    // The installed IDE exposes the Review action before the side pane settles;
                    // clicking it directly is stable even when the panel toggle is also present.
                    clickElement(reviewAction, 0)
                } else if (!reviewSidebarVisible()) {
                    if (evaluate("!!($reviewToggle)") == "true") {
                        clickElement(reviewToggle, 0)
                    } else {
                        app.invokeAndWait {
                            panel.dispatchOpenCodeCommand(
                                OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL,
                            )
                        }
                    }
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
                        diagnostic(
                            "({sidebar: !!($reviewSidebar), mode: !!($reviewMode), " +
                                "toggle: !!($reviewToggle), " +
                                "action: (() => { const element = $reviewAction; if (!element) return null; " +
                                "return element.getBoundingClientRect().toJSON(); })()})",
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
                    val state =
                        diagnostic(
                            "({mode: ($reviewMode)?.getAttribute('data-key'), " +
                                "diffRequests: performance.getEntriesByType('resource')" +
                                ".filter(entry => entry.name.includes('/api/vcs/diff')).slice(-5)" +
                                ".map(entry => ({status: entry.responseStatus, size: entry.decodedBodySize})), " +
                                "rows: Array.from(document.querySelector('file-tree-container')?.shadowRoot?.querySelectorAll(" +
                                "'button[role=\"treeitem\"]') || []).slice(0, 12).map(element => ({" +
                                "path: element.getAttribute('data-item-path'), expanded: element.getAttribute('aria-expanded') }))})",
                        )
                    throw AssertionError("Pierre row not found: $path; $state", error)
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
            val directory = awaitPierreRow("src/")
            val expanded = evaluate("($directory)?.getAttribute('aria-expanded')")
            fixture.focusPanelBeforeFirstReveal(browser)
            clickElement(directory, 0)
            fixture.assertDirectorySelected("src")
            assertEquals(
                "Plain directory click also changed the native tree",
                expanded,
                evaluate("($directory)?.getAttribute('aria-expanded')"),
            )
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
                    diagnostic(
                        "({sidebar: !!($reviewSidebar), header: ($header)?.textContent, " +
                            "row: !!($untrackedRow), mode: ($reviewMode)?.getAttribute('data-key')})",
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

            val emptyPath = workspace.resolve("src/ZEmpty.kt")
            val emptyFile =
                checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(emptyPath))
            app.invokeAndWait {
                val manager = FileEditorManager.getInstance(project)
                manager.openFile(emptyFile, true)
                manager.setSelectedEditor(emptyFile, previewProvider.editorTypeId)
                assertTrue(manager.getSelectedEditor(emptyFile) is PreviewEditor)
            }
            ensureReviewSidebar()
            ensureWorkingReviewMode()
            expandPierreDirectory("src")
            val emptyRow = awaitPierreRow("src/ZEmpty.kt")

            // Keep the Review row mounted, then restore the tracked file so OpenCode's real
            // /api/vcs/diff response omits this path. No proxy or synthetic response is involved.
            Files.writeString(emptyPath, "fallback\n")
            checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(emptyPath))
            emptyFile.refresh(false, false)
            assertEquals(
                "fallback\n",
                String(emptyFile.contentsToByteArray(), StandardCharsets.UTF_8),
            )
            val naturalResult =
                OpenCodeServerProtocol.fetchVcsDiffResult(
                    connection.url,
                    auth,
                    workspace.toString(),
                    "working",
                    wireProtocol = connection.wireProtocol,
                )
            assertTrue(
                "Unexpected natural diff failure: $naturalResult",
                naturalResult is OpenCodeProtocolResult.Success,
            )
            val naturalDiffs = (naturalResult as OpenCodeProtocolResult.Success).value
            assertTrue(
                "OpenCode still returned a diff for restored file: $naturalDiffs",
                OpenCodeDiffNavigation.selectDiffs(
                        naturalDiffs,
                        "src/ZEmpty.kt",
                        directory = workspace.toString(),
                    )
                    ?.isEmpty() == true,
            )

            clickElement(emptyRow, 0)
            lateinit var fallbackEditor: Editor
            try {
                OpenCodeJcefTestHelper.awaitCondition(
                    "natural empty-diff fallback text editor",
                    20,
                ) {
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
            } catch (error: Throwable) {
                var selectedEditor = ""
                var documentText = ""
                app.invokeAndWait {
                    val selected =
                        FileEditorManager.getInstance(project).getSelectedEditor(emptyFile)
                    selectedEditor = selected?.javaClass?.name ?: "none"
                    documentText = (selected as? TextEditor)?.editor?.document?.text ?: ""
                }
                val state = diagnostic("({header:($header)?.textContent,row:!!($emptyRow)})")
                throw AssertionError(
                    "Natural empty-diff editor missing: selected=$selectedEditor text=${documentText.replace("\n", "\\n")}; $state",
                    error,
                )
            }
            var fallbackText = ""
            app.invokeAndWait {
                fallbackText = fallbackEditor.document.text
                assertEquals("fallback\n", fallbackText)
            }
            assertEquals(
                "Pierre row also switched the native preview",
                "true",
                evaluate("$header.textContent.includes('Untracked.kt')"),
            )
            assertEquals(sessionUrl, browser.cefBrowser.url)
            println(
                "NATURAL_EMPTY_DIFF_PROOF editor=${fallbackText.replace("\n", "\\n")} " +
                    "origin=${browser.cefBrowser.url}",
            )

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
                fixture.dispose()
                projects.forceCloseProject(project)
            }
        }
    }
}
