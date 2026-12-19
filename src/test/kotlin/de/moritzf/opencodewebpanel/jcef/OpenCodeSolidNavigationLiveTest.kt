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
import com.intellij.openapi.components.ComponentManagerEx
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.NavigatableFileEditor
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
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowContent
import java.beans.PropertyChangeListener
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import javax.swing.JPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real Solid Review gesture covering added-file diffs and native editor presentation. */
class OpenCodeSolidNavigationLiveTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun untrackedReviewOpensNativeDiffEndToEnd() {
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
        Files.createDirectories(workspace.resolve("src"))
        Files.writeString(workspace.resolve("src/Untracked.kt"), "new\n")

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

            OpenCodeJcefTestHelper.awaitCondition("initial Solid Home") {
                evaluate(
                    "!!document.querySelector('main') && document.body.innerText.length > 20",
                ) == "true"
            }
            Thread.sleep(1_500)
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
            app.invokeAndWait { browser.cefBrowser.loadURL(sessionUrl) }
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
            val added = (working as OpenCodeProtocolResult.Success).value.single()
            assertEquals("src/Untracked.kt", added.file)
            assertTrue("Missing added-file patch: $added", added.patch.orEmpty().contains("+new"))

            val untrackedFile =
                checkNotNull(
                    LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(workspace.resolve("src/Untracked.kt")),
                )
            val previewProvider =
                object : FileEditorProvider, DumbAware {
                    override fun accept(project: Project, candidate: VirtualFile): Boolean =
                        candidate == untrackedFile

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
                val rectJson =
                    evaluate(
                        "JSON.stringify((() => { const element = $expression; " +
                            "if (!element) return null; const rect = element.getBoundingClientRect(); " +
                            "return { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 }; })())",
                    )
                check(rectJson != "null") { "Missing click target: $expression" }
                val point = JsonParser.parseString(rectJson).asJsonObject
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

            val reviewToggle = "document.querySelector('[data-slot=\"session-review-toggle\"]')"
            if (evaluate("!!($reviewToggle)") == "true") {
                clickElement(reviewToggle, 0)
            } else {
                app.invokeAndWait {
                    panel.dispatchOpenCodeCommand(OpenCodeBrowserCommand.TOGGLE_REVIEW_PANEL)
                }
            }
            Thread.sleep(500)
            if (
                evaluate("!!document.querySelector('[data-slot=\"session-review-v2-sidebar\"]')") !=
                    "true"
            ) {
                val reviewAction =
                    "document.querySelector('[role=\"tabpanel\"] button:has(" +
                        "use[href=\"#opencode-v2-icon-review\"])')"
                if (evaluate("!!($reviewAction)") == "true") clickElement(reviewAction, 0)
            }
            fun pierreText(text: String) =
                "(() => { const root = document.querySelector('file-tree-container')?.shadowRoot; " +
                    "if (!root) return null; return [...root.querySelectorAll('*')].find(element => " +
                    "element.children.length === 0 && element.textContent === '$text') || null; })()"
            val sourceDirectory = pierreText("src")
            if (evaluate("!!($sourceDirectory)") == "true") clickElement(sourceDirectory, 0)
            val untrackedRow = pierreText("Untracked.kt")
            OpenCodeJcefTestHelper.awaitCondition("untracked Pierre file row", 20) {
                evaluate("!!($untrackedRow)") == "true"
            }
            clickElement(untrackedRow, 0)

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
            clickElement(header, 1)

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
