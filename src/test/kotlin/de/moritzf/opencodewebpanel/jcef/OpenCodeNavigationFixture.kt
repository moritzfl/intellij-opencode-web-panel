package de.moritzf.opencodewebpanel.jcef

import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.projectView.impl.ProjectViewToolWindowFactory
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.ComponentManagerEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.NavigatableFileEditor
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.RegisterToolWindowTask
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.impl.IdeGlassPaneImpl
import com.intellij.openapi.wm.impl.ToolWindowManagerImpl
import com.intellij.openapi.wm.impl.WindowInfoImpl
import com.intellij.platform.util.coroutines.childScope
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiManager
import com.intellij.testFramework.ProjectViewTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.toolWindow.ToolWindowPane
import com.intellij.ui.jcef.JBCefBrowser
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import java.awt.BorderLayout
import java.awt.Desktop
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.beans.PropertyChangeListener
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue

/**
 * Real editor tabs and a lazy Project View for standalone projects without IDE startup activities.
 */
internal class OpenCodeNavigationFixture(
    private val project: Project,
    private val workspace: Path,
    parent: Disposable,
    private val sameFrame: Boolean,
) {
    val controller = OpenCodePanelController.getInstance(project)
    private val fixtures = Disposer.newDisposable(parent)
    private val app = ApplicationManager.getApplication()
    private val scope = (project as ComponentManagerEx).getCoroutineScope()
    private var editorFrame: JFrame? = null
    private var panelFrame: JFrame? = null

    fun show() {
        // Some platform test containers supply a headless manager even with AWT enabled.
        val windows =
            ToolWindowManager.getInstance(project) as? ToolWindowManagerImpl
                ?: ToolWindowManagerImpl(project, scope.childScope("Navigation tool windows"))
                    .also { project.replaceService(ToolWindowManager::class.java, it, fixtures) }
        lateinit var pane: ToolWindowPane
        app.invokeAndWait {
            val module =
                WriteAction.computeAndWait<Module, RuntimeException> {
                    ModuleManager.getInstance(project)
                        .newModule(
                            Path.of(checkNotNull(project.basePath), "fixture.iml"),
                            "EMPTY_MODULE",
                        )
                }
            ModuleRootModificationUtil.addContentRoot(module, workspace.toString())
            val editors = FileEditorManagerImpl(project, scope.childScope("Navigation editors"))
            project.replaceService(FileEditorManager::class.java, editors, fixtures)
            Disposer.register(fixtures, editors)
            editorFrame =
                JFrame("${project.name} editors").apply {
                    glassPane = IdeGlassPaneImpl(rootPane)
                    setBounds(1010, 0, 1000, 750)
                    pane =
                        ToolWindowPane.create(this, checkNotNull(WindowInfoImpl().toolWindowPaneId))
                    pane.setDocumentComponent(editors.component)
                    add(pane)
                    isVisible = true
                }
        }
        runBlocking {
            windows.doInit(
                pane,
                project.messageBus.connect(fixtures),
                CompletableDeferred(Unit),
                null,
            )
        }
        app.invokeAndWait {
            windows.registerToolWindow(
                RegisterToolWindowTask(
                    id = ToolWindowId.PROJECT_VIEW,
                    anchor = ToolWindowAnchor.LEFT,
                    canCloseContent = false,
                    contentFactory = ProjectViewToolWindowFactory(),
                ),
            )
            controller.ensurePanel()
            if (sameFrame) {
                // Focus must move within the same IDE frame, from Chromium to the newly built tree.
                controller.toolWindowComponent.preferredSize = Dimension(1000, 750)
                checkNotNull(editorFrame).apply {
                    add(controller.toolWindowComponent, BorderLayout.EAST)
                    setBounds(0, 0, 1500, 800)
                    validate()
                }
            } else {
                panelFrame =
                    JFrame("${project.name} live").apply {
                        glassPane = IdeGlassPaneImpl(rootPane)
                        setSize(1000, 750)
                        add(controller.toolWindowComponent)
                        isVisible = true
                    }
            }
        }
    }

    fun bringToFront() {
        app.invokeAndWait {
            if (Desktop.isDesktopSupported()) {
                val desktop = Desktop.getDesktop()
                if (desktop.isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) {
                    desktop.requestForeground(true)
                }
            }
            checkNotNull(panelFrame ?: editorFrame).toFront()
        }
    }

    fun focusPanelBeforeFirstReveal(browser: JBCefBrowser) {
        check(sameFrame)
        val frame = checkNotNull(editorFrame)
        app.invokeAndWait {
            val view =
                checkNotNull(
                    ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.PROJECT_VIEW),
                )
            check(!view.isVisible && (view.contentManagerIfCreated?.contentCount ?: 0) == 0) {
                "Project View was already initialized"
            }
        }
        // AWT can report the old owner while the previous window is still deactivating.
        // Only acquire focus before the click. The reveal must move it to the tree on its own.
        var consecutive = 0
        var missed = 0
        OpenCodeJcefTestHelper.awaitCondition("OpenCode panel owns keyboard focus", 15) {
            var foreground = false
            app.invokeAndWait {
                val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager()
                val owner = focus.focusOwner
                foreground = frame.isActive && focus.focusedWindow === frame
                val ready =
                    foreground &&
                        owner != null &&
                        SwingUtilities.isDescendingFrom(owner, controller.toolWindowComponent)
                consecutive = if (ready) consecutive + 1 else 0
                if (foreground && !ready) browser.cefBrowser.uiComponent.requestFocusInWindow()
            }
            if (foreground) missed = 0 else if (missed++ % 10 == 0) bringToFront()
            consecutive >= 3
        }
    }

    fun assertDirectorySelected(relative: String) {
        val directory =
            checkNotNull(
                LocalFileSystem.getInstance()
                    .refreshAndFindFileByNioFile(workspace.resolve(relative)),
            )
        var selected = false
        var active = false
        var focused = false
        var focusOwnerClass = ""
        var focusTargetClass = ""
        try {
            OpenCodeJcefTestHelper.awaitCondition("Project View selects $relative", 15) {
                app.invokeAndWait {
                    val pane =
                        ProjectView.getInstance(project).currentProjectViewPane
                            ?: return@invokeAndWait
                    val psi =
                        PsiManager.getInstance(project).findDirectory(directory)
                            ?: return@invokeAndWait
                    val path = ProjectViewTestUtil.getVisiblePath(psi, pane) ?: return@invokeAndWait
                    selected = pane.selectionPaths.orEmpty().any { it == path }
                    val toolWindow =
                        ToolWindowManager.getInstance(project)
                            .getToolWindow(ToolWindowId.PROJECT_VIEW)
                    active = toolWindow?.isActive == true
                    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    val target = pane.componentToFocus
                    focusOwnerClass = owner?.javaClass?.name ?: "none"
                    focusTargetClass = target.javaClass.name
                    focused =
                        owner === target ||
                            (owner != null && SwingUtilities.isDescendingFrom(owner, target))
                }
                selected && (!sameFrame || active && focused)
            }
        } catch (error: AssertionError) {
            throw AssertionError(
                "Project View state for $relative: selected=$selected active=$active " +
                    "focused=$focused owner=$focusOwnerClass target=$focusTargetClass " +
                    "window=${KeyboardFocusManager.getCurrentKeyboardFocusManager().focusedWindow}",
                error,
            )
        }
    }

    fun dispose() {
        panelFrame?.dispose()
        editorFrame?.dispose()
        Disposer.dispose(fixtures)
    }

    class PreviewEditor(private val source: VirtualFile) :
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
}

/** Give navigation tests an isolated home, with only the requested model and project config. */
internal fun isolatedNavigationLauncher(
    cli: String,
    root: Path,
    configJson: String? = null,
    liveModel: String? = null,
    disableProjectConfig: Boolean = true,
): Path {
    val home = Files.createDirectories(root.resolve("home"))
    val config = Files.createDirectories(root.resolve("config"))
    val data = Files.createDirectories(root.resolve("data"))
    val cache = Files.createDirectories(root.resolve("cache"))
    val state = Files.createDirectories(root.resolve("state"))
    Files.createDirectories(config.resolve("opencode"))
    Files.writeString(config.resolve("opencode/opencode.json"), configJson ?: "{}")
    val fixtureModel = configJson != null && liveModel == null
    if (SystemInfo.isWindows) {
        check(liveModel == null) { "Live model navigation requires a POSIX host" }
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
                ${if (disableProjectConfig) "set \"OPENCODE_DISABLE_PROJECT_CONFIG=1\"" else ""}
                ${if (fixtureModel) "set \"FIXTURE_KEY=fixture-key\"" else ""}
                set "npm_config_offline=true"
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
    // Let env -S expand the allowlist internally. Shell expansion would expose credentials
    // in the arguments of env, even when the CLI receives them only via its environment.
    val inherited = buildList {
        add("PATH")
        add("OPENCODE_SERVER_PASSWORD")
        add("OPENCODE_PASSWORD")
        if (liveModel?.startsWith("mistral/") == true) add("MISTRAL_API_KEY")
    }
        .joinToString(" ") { "$it=\${$it}" }
    val options = buildList {
        if (disableProjectConfig) add("OPENCODE_DISABLE_PROJECT_CONFIG=1")
        if (fixtureModel) add("FIXTURE_KEY=fixture-key")
        if (liveModel == null) {
            add("OPENCODE_DISABLE_MODELS_FETCH=1")
            add("npm_config_offline=true")
        }
    }
        .joinToString(" ")
    val wrapper = root.resolve("run-opencode")
    Files.writeString(
        wrapper,
        """
            #!/bin/sh
            exec /usr/bin/env -i -S ${quote(inherited)} \
            HOME=${quote(home)} OPENCODE_TEST_HOME=${quote(home)} \
            XDG_CONFIG_HOME=${quote(config)} XDG_DATA_HOME=${quote(data)} \
            XDG_CACHE_HOME=${quote(cache)} XDG_STATE_HOME=${quote(state)} \
            OPENCODE_DISABLE_AUTOUPDATE=1 $options ${quote(cli)} "${'$'}@"
            """
            .trimIndent() + "\n",
    )
    assertTrue(wrapper.toFile().setExecutable(true))
    return wrapper
}
