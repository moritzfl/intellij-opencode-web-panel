package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.ide.trustedProjects.TrustedProjectsListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.serviceContainer.NonInjectable
import com.intellij.ui.BadgeIconSupplier
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.components.BorderLayoutPanel
import de.moritzf.opencodewebpanel.features.OpenCodeAgentStatusState
import de.moritzf.opencodewebpanel.features.OpenCodeChatInputService
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandRequest
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptRequest
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptService
import de.moritzf.opencodewebpanel.features.OpenCodePromptTargetSnapshot
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import java.awt.Frame
import java.awt.event.HierarchyEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.SwingUtilities

internal interface OpenCodePanel : Disposable {
    val component: JComponent
    val preferredFocus: JComponent

    fun prepareBrowserForReplacement(): CompletableFuture<Unit>

    fun checkAndLoadContent()

    fun restartServer(expected: OpenCodeServerBackend? = null)

    fun dispatchChatBatch(delivery: OpenCodeChatInputService.Delivery): Boolean

    fun sendDirectPrompt(request: OpenCodeDirectPromptRequest): Boolean

    fun sendCustomCommand(request: OpenCodeCustomCommandRequest): Boolean = false

    fun captureDirectPromptTarget(panelGeneration: Long): OpenCodePromptTargetSnapshot? = null

    fun onHostChanged()
}

/** A cold draft can predate the panel. Trust changes must never create a browser or a service. */
internal class OpenCodeProjectTrustListener : TrustedProjectsListener {
    override fun onProjectUntrusted(project: Project) = update(project, false)

    override fun onProjectTrusted(project: Project) = update(project, true)

    private fun update(project: Project, trusted: Boolean) {
        if (project.isDisposed) return
        if (!trusted)
            project.getServiceIfCreated(OpenCodeChatInputService::class.java)?.discardPending()
        project
            .getServiceIfCreated(OpenCodePanelController::class.java)
            ?.content()
            ?.projectTrustChanged(trusted)
    }
}

/** Owns the browser independently of its Swing host. UI mutations run on the EDT. */
@Service(Service.Level.PROJECT)
internal class OpenCodePanelController
@NonInjectable
internal constructor(
    val project: Project,
    private val panelFactory: (OpenCodePanelController) -> OpenCodePanel,
) : Disposable {
    constructor(project: Project) : this(project, ::OpenCodeWebToolWindowContent)

    val component = BorderLayoutPanel()
    val toolWindowComponent = BorderLayoutPanel().apply { addToCenter(component) }
    internal var editorFile: OpenCodeEditorFile? = null
        private set

    private var editorShell: BorderLayoutPanel? = null
    var isInEditor: Boolean = false
        private set

    @Volatile private var panel: OpenCodePanel? = null
    @Volatile private var panelGeneration = 0L
    private var failureCard: OpenCodePanelFailureCard? = null
    private var pendingReplacement: OpenCodePanel? = null
    private var currentRendererTerminated = false
    private var lastBrowserRecoveryNanos: Long? = null
    private var toolWindow: ToolWindow? = null
    @Volatile private var disposed = false
    val isDisposed: Boolean
        get() = disposed || project.isDisposed

    init {
        OpenCodeProjectRuntime.getInstance(project).bindPanelRestart(this) { expected ->
            val current = panel
            if (isDisposed || current == null) false
            else {
                current.restartServer(expected)
                true
            }
        }
        project.messageBus
            .connect(this)
            .subscribe(
                ToolWindowManagerListener.TOPIC,
                object : ToolWindowManagerListener {
                    override fun toolWindowShown(window: ToolWindow) {
                        onToolWindowShown(window)
                    }
                },
            )
        component.addHierarchyListener { event ->
            if (
                event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L &&
                    component.isShowing
            ) {
                panel?.onHostChanged()
                content()?.onPanelShown()
            }
        }
        // One dispatcher for the project's lifetime. Constructing a replacement must not steal
        // delivery, and disposing its predecessor must not unregister the successor.
        OpenCodeChatInputService.getInstance(project).apply {
            setTargetProvider { content()?.captureDraftTarget(panelGeneration) }
            setDispatcher { delivery -> panel?.dispatchChatBatch(delivery) == true }
            setActivator { activate {} }
        }
        OpenCodeDirectPromptService.getInstance(project).apply {
            setHandler { request ->
                val current = panel
                if (current == null || request.target.panelGeneration != panelGeneration) {
                    false
                } else {
                    current.sendDirectPrompt(request)
                }
            }
            setCustomCommandHandler { request ->
                val current = panel
                if (current == null || request.target.panelGeneration != panelGeneration) {
                    false
                } else {
                    current.sendCustomCommand(request)
                }
            }
            setTargetProvider { panel?.captureDirectPromptTarget(panelGeneration) }
        }
    }

    fun content(): OpenCodeWebToolWindowContent? = panel as? OpenCodeWebToolWindowContent

    fun preferredFocus(): JComponent =
        panel?.preferredFocus ?: failureCard?.retryButton ?: component

    fun moveToEditor() {
        if (isDisposed) return
        if (isInEditor) {
            activate {}
            return
        }
        // Keep one file identity even after close: Reopen Closed Tab must borrow this same
        // panel, and FORBID_TAB_SPLIT must apply across every later open.
        val file = editorFile ?: OpenCodeEditorFile(this).also { editorFile = it }
        isInEditor = true
        try {
            val manager = FileEditorManager.getInstance(project)
            OpenFileDescriptor(project, file).navigateInEditor(project, true)
            if (manager.isFileOpen(file)) {
                toolWindow?.hide(null)
                focusPanel {}
            } else {
                moveToToolWindow()
            }
        } catch (e: ProcessCanceledException) {
            moveToToolWindow()
            throw e
        } catch (e: Throwable) {
            moveToToolWindow()
            LOG.warn("Could not open the OpenCode editor; keeping the tool window", e)
        }
    }

    fun moveToToolWindow() {
        if (isDisposed) return
        val file = editorFile
        isInEditor = false
        editorShell = null
        mountInToolWindow()
        if (file != null) FileEditorManager.getInstance(project).closeFile(file)
        activate {}
    }

    internal fun attachEditor(file: OpenCodeEditorFile, shell: BorderLayoutPanel) {
        if (isDisposed || editorFile !== file) return
        isInEditor = true
        editorShell = shell
        moveComponent(shell)
    }

    internal fun editorClosed(file: OpenCodeEditorFile, shell: BorderLayoutPanel) {
        if (isDisposed || editorFile !== file || !isInEditor) return
        if (editorShell === shell) {
            editorShell = null
            mountInToolWindow()
        }
        // Moving a singleton tab closes its old wrapper before opening the new one. Only a
        // final close changes placement; neither kind of close disposes the shared browser.
        ApplicationManager.getApplication().invokeLater {
            if (
                !isDisposed &&
                    editorFile === file &&
                    !FileEditorManager.getInstance(project).isFileOpen(file)
            ) {
                isInEditor = false
            }
        }
    }

    private fun mountInToolWindow() {
        if (component.parent === toolWindowComponent) return
        toolWindowComponent.removeAll()
        moveComponent(toolWindowComponent)
    }

    private fun moveComponent(target: BorderLayoutPanel) {
        if (component.parent === target) return
        val previous = component.parent
        previous?.remove(component)
        target.addToCenter(component)
        previous?.revalidate()
        previous?.repaint()
        target.revalidate()
        target.repaint()
        panel?.onHostChanged()
    }

    fun attachToolWindow(window: ToolWindow) {
        toolWindow = window
        ensurePanel()
    }

    /**
     * While the live panel is in the editor, the tool window has no content of its own. Clicking
     * its stripe icon must return to that editor instead of opening an empty side panel.
     */
    private fun onToolWindowShown(window: ToolWindow) {
        if (window !== toolWindow) return
        redirectToolWindowToEditor()
    }

    private fun redirectToolWindowToEditor() {
        if (isDisposed || !isInEditor || editorShell == null) return
        ApplicationManager.getApplication().invokeLater {
            if (isDisposed || !isInEditor || editorShell == null) return@invokeLater
            toolWindow?.hide(null)
            activate {}
        }
    }

    internal fun ensurePanel() {
        if (isDisposed || panel != null || component.componentCount > 0) return
        val registry = OpenCodeServerBackendRegistry.getInstance()
        if (
            registry.deferHostSelection(project) {
                if (!isDisposed) {
                    component.removeAll()
                    ensurePanel()
                }
            }
        ) {
            component.addToCenter(JBLabel("Checking OpenCode version…", JBLabel.CENTER))
            return
        }
        val created = createPanel()
        if (created == null) {
            showFailure()
            return
        }
        install(created)
        ApplicationManager.getApplication().invokeLater {
            if (!isDisposed && panel === created) created.checkAndLoadContent()
        }
    }

    fun isCurrent(candidate: OpenCodePanel): Boolean = panel === candidate

    /**
     * Re-read the installed panel on the EDT; a pending or disposed browser cannot publish state.
     */
    fun refreshPromptAvailability() {
        if (!isDisposed) OpenCodeDirectPromptService.getInstance(project).refreshAvailability()
    }

    fun isPanelInView(): Boolean =
        !isDisposed &&
            component.isShowing &&
            SwingUtilities.getWindowAncestor(component)?.isActive == true

    fun activate(action: () -> Unit) {
        if (isDisposed) return
        val file = editorFile.takeIf { isInEditor }
        if (file != null) {
            OpenFileDescriptor(project, file).navigateInEditor(project, true)
            focusPanel(action)
        } else {
            toolWindow?.activate({ focusPanel(action) }, true)
        }
    }

    private fun focusPanel(action: () -> Unit) {
        if (isDisposed) return
        val window = SwingUtilities.getWindowAncestor(component)
        if (window is Frame) window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
        window?.toFront()
        action()
        preferredFocus().requestFocusInWindow()
        panel?.onHostChanged()
    }

    fun updateHeading() {
        toolWindow?.takeUnless { it.isDisposed }?.let(::updateOpenCodeToolWindowHeading)
    }

    fun updateAgentStatus(state: String, icons: BadgeIconSupplier) {
        toolWindow
            ?.takeUnless { it.isDisposed }
            ?.setIcon(
                when (state) {
                    OpenCodeAgentStatusState.ATTENTION -> icons.warningIcon
                    OpenCodeAgentStatusState.BUSY -> icons.liveIndicatorIcon
                    else -> icons.originalIcon
                },
            )
    }

    /** Load failures, watchdog recreations and renderer exits share one limit across browsers. */
    fun beginBrowserRecovery(source: OpenCodePanel, nowNanos: Long = System.nanoTime()): Boolean {
        if (isDisposed || panel !== source || pendingReplacement != null) return false
        val last = lastBrowserRecoveryNanos
        if (last != null && nowNanos - last < TimeUnit.SECONDS.toNanos(10)) return false
        lastBrowserRecoveryNanos = nowNanos
        return true
    }

    fun resetBrowserRecovery() {
        lastBrowserRecoveryNanos = null
        OpenCodeRendererWatchdog.resetProcessRecreatesAfterStall()
    }

    fun rendererTerminated(source: OpenCodePanel) {
        if (isDisposed) return
        if (source === pendingReplacement) {
            discardReplacement(source)
            return
        }
        if (panel !== source || currentRendererTerminated) return
        currentRendererTerminated = true
        if (pendingReplacement != null) return
        if (beginBrowserRecovery(source)) replacePanel() else showFailure()
    }

    private fun discardReplacement(replacement: OpenCodePanel) {
        pendingReplacement = null
        Disposer.dispose(replacement)
        failureCard?.retryButton?.isEnabled = true
        // Keep a working predecessor. A dead one would leave the user with a blank panel.
        if (currentRendererTerminated) showFailure()
    }

    /** Keep the predecessor until Chromium acknowledges the successor (especially OOP JCEF). */
    fun replacePanel(load: Boolean = true) {
        if (isDisposed || pendingReplacement != null) return
        val registry = OpenCodeServerBackendRegistry.getInstance()
        val generation = panelGeneration
        if (
            registry.deferHostSelection(project) {
                if (panelGeneration == generation) replacePanel(load)
            }
        )
            return
        val backendId = registry.backendFor(project).backendId
        val replacement = createPanel()
        if (replacement == null) {
            if (currentRendererTerminated) showFailure()
            return
        }
        pendingReplacement = replacement
        failureCard?.retryButton?.isEnabled = false
        val readiness = runCatching {
            replacement.prepareBrowserForReplacement()
        }
            .getOrElse { CompletableFuture.failedFuture(it) }
        readiness.whenComplete { _, error ->
            ApplicationManager.getApplication().invokeLater {
                // Disposal can already have released this browser while its acknowledgement was in
                // flight.
                if (pendingReplacement !== replacement) return@invokeLater
                if (isDisposed || error != null) {
                    if (error != null) LOG.warn("JCEF replacement did not become ready", error)
                    discardReplacement(replacement)
                    return@invokeLater
                }
                pendingReplacement = null
                failureCard?.retryButton?.isEnabled = true
                if (
                    OpenCodeServerBackendRegistry.getInstance().backendFor(project).backendId !=
                        backendId
                ) {
                    Disposer.dispose(replacement)
                    replacePanel(load)
                    return@invokeLater
                }
                val previous = panel
                OpenCodeChatInputService.getInstance(project).requeueInFlight()
                install(replacement)
                previous?.let(Disposer::dispose)
                if (load) replacement.checkAndLoadContent()
            }
        }
    }

    fun showFailure() {
        if (isDisposed || pendingReplacement != null) return
        val previous = panel
        panelGeneration++
        panel = null
        currentRendererTerminated = false
        refreshPromptAvailability()
        OpenCodeChatInputService.getInstance(project).requeueInFlight()
        previous?.let(Disposer::dispose)
        component.removeAll()
        val generation = panelGeneration
        val card = OpenCodePanelFailureCard {
            if (isDisposed || generation != panelGeneration || pendingReplacement != null)
                return@OpenCodePanelFailureCard
            resetBrowserRecovery()
            replacePanel()
        }
        failureCard = card
        component.addToCenter(card.component)
        component.revalidate()
        component.repaint()
    }

    private fun createPanel(): OpenCodePanel? =
        try {
            panelFactory(this)
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Throwable) {
            LOG.warn("Could not create the OpenCode panel", e)
            null
        }

    private fun install(created: OpenCodePanel) {
        failureCard = null
        currentRendererTerminated = false
        panelGeneration++
        panel = created
        refreshPromptAvailability()
        component.removeAll()
        component.addToCenter(created.component)
        component.revalidate()
        component.repaint()
        updateHeading()
    }

    override fun dispose() {
        disposed = true
        panelGeneration++
        if (!project.isDisposed)
            editorFile?.let {
                project.getServiceIfCreated(FileEditorManager::class.java)?.closeFile(it)
            }
        editorFile = null
        isInEditor = false
        editorShell = null
        if (!project.isDisposed) {
            OpenCodeChatInputService.getInstance(project).apply {
                setDispatcher(null)
                setTargetProvider(null)
                setActivator(null)
            }
            OpenCodeDirectPromptService.getInstance(project).apply {
                setHandler(null)
                setCustomCommandHandler(null)
                setTargetProvider(null)
            }
        }
        pendingReplacement?.let(Disposer::dispose)
        pendingReplacement = null
        panel?.let(Disposer::dispose)
        panel = null
        failureCard = null
    }

    companion object {
        private val LOG = Logger.getInstance(OpenCodePanelController::class.java)

        fun getInstance(project: Project): OpenCodePanelController =
            project.getService(OpenCodePanelController::class.java)
    }
}
