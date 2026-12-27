package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.serviceContainer.NonInjectable
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-wide map from canonical directory to browser origin. Dedicated and sandbox servers
 * own one process per workspace; shared origins borrow one external service.
 */
class OpenCodeServerBackendRegistry
@NonInjectable
internal constructor(
    private val service: OpenCodeSharedServiceConnection,
) : Disposable {
    constructor() : this(OpenCodeSharedServiceConnection())

    private val lock = Any()

    private data class Route(val selected: String, val directory: String)

    private val routes = WeakHashMap<Project, Route>()
    private val nativeBackends = linkedMapOf<String, SharedOpenCodeServerManager>()
    private val serviceBackends = linkedMapOf<String, OpenCodeSharedServiceBackend>()
    private val sbxBackends = linkedMapOf<String, SbxOpenCodeServerBackend>()
    private val detected = ConcurrentHashMap<String, CompletableFuture<Boolean>>()

    companion object {
        fun getInstance(): OpenCodeServerBackendRegistry {
            return ApplicationManager.getApplication()
                .getService(OpenCodeServerBackendRegistry::class.java)
        }
    }

    fun nativeBackend(): OpenCodeServerBackend {
        return backendForCanonicalDirectory(null)
    }

    /**
     * Simultaneous project opens share one probe. A newly selected installation gets a fresh check.
     */
    internal fun detectSharedService(executable: String): CompletableFuture<Boolean> =
        detected.computeIfAbsent(executable, service::detectSupport)

    internal fun hostSelectionApplied() {
        val settings = OpenCodeSettingsState.getInstance()
        val active = settings.executablePath().takeIf { settings.useSharedService == null }
        detected.keys.removeIf { it != active }
    }

    /** Lookups from actions and listeners never launch a process or wait for a probe. */
    internal fun usesSharedService(): Boolean {
        val settings = OpenCodeSettingsState.getInstance()
        return settings.useSharedService
            ?: (detected[settings.executablePath()]?.getNow(false) == true)
    }

    /**
     * Resolve before constructing a host panel or starting without one. Re-read settings on retry.
     */
    internal fun deferHostSelection(project: Project, retry: () -> Unit): Boolean {
        val settings = OpenCodeSettingsState.getInstance()
        if (settings.useSharedService != null || project.isDefault) return false
        val directory = directoryFor(project) ?: return false
        if (SbxLaunchSpec.usesSandbox(directory)) return false
        val choice = detectSharedService(settings.executablePath())
        if (choice.isDone) return false
        val app = ApplicationManager.getApplication()
        val modality = ModalityState.defaultModalityState()
        choice.thenRun { app.invokeLater({ if (!project.isDisposed) retry() }, modality) }
        return true
    }

    fun backendFor(project: Project?): OpenCodeServerBackend {
        if (project == null || project.isDisposed) return nativeBackend()
        return backendForCanonicalDirectory(directoryFor(project))
    }

    /** A link moving cannot silently redirect an open project or pin the next project to it. */
    internal fun directoryFor(project: Project): String? {
        val settings = OpenCodeProjectSettingsState.getInstance(project)
        while (!project.isDisposed) {
            val selected = settings.effectiveProjectDirectory(project.basePath) ?: return null
            val previous = synchronized(lock) { routes[project] }
            if (previous?.selected == selected) return previous.directory
            val directory =
                OpenCodeServerProtocol.canonicalOpenCodeDirectory(selected) ?: return null
            // A slow mount may outlive Apply. Use the winning route on the next pass.
            if (selected != settings.effectiveProjectDirectory(project.basePath)) continue
            synchronized(lock) {
                if (routes[project] === previous) {
                    routes[project] = Route(selected, directory)
                    return directory
                }
            }
        }
        return null
    }

    internal fun pinnedDirectory(project: Project, selected: String?): String? =
        synchronized(lock) { routes[project]?.takeIf { it.selected == selected }?.directory }

    /** Keep the physical folder verified by Apply through its asynchronous restart. */
    internal fun rememberSelection(project: Project, selected: String, directory: String) {
        synchronized(lock) { routes[project] = Route(selected, directory) }
    }

    fun backendForCanonicalDirectory(canonicalDirectory: String?): OpenCodeServerBackend {
        val directory = canonicalDirectory?.takeUnless { it.isBlank() }
        if (directory == null) {
            synchronized(lock) {
                return nativeBackends.getOrPut("") { SharedOpenCodeServerManager("") }
            }
        }
        return backendForDirectory(directory, SbxLaunchSpec.usesSandbox(directory))
    }

    /** A popup has already inspected the pinned root and YAML in this update session. */
    internal fun backendForMenu(workspace: OpenCodeHostPaths.Workspace): OpenCodeServerBackend =
        backendForDirectory(workspace.root.toString(), workspace.sandbox != null)

    private fun backendForDirectory(directory: String, sandbox: Boolean): OpenCodeServerBackend {
        val key = OpenCodeServerProtocol.directoryKey(directory)
        if (sandbox) {
            synchronized(lock) {
                return sbxBackends.getOrPut(key) { SbxOpenCodeServerBackend(directory) }
            }
        }
        synchronized(lock) {
            if (usesSharedService()) {
                return serviceBackends.getOrPut(key) {
                    OpenCodeSharedServiceBackend(directory, service)
                }
            }
            return nativeBackends.getOrPut(key) { SharedOpenCodeServerManager(directory) }
        }
    }

    fun backend(backendId: String): OpenCodeServerBackend? {
        synchronized(lock) {
            nativeBackends.values
                .firstOrNull { it.backendId == backendId }
                ?.let {
                    return it
                }
            return serviceBackends.values.firstOrNull { it.backendId == backendId }
                ?: sbxBackends.values.firstOrNull { it.backendId == backendId }
        }
    }

    /** Every backend created so far, in any lifecycle state. */
    fun backends(): List<OpenCodeServerBackend> =
        synchronized(lock) { nativeBackends.values + sbxBackends.values + serviceBackends.values }

    fun stopAllNativeBackends() {
        val backends = synchronized(lock) { nativeBackends.values.toList() }
        backends.forEach { it.stopServer() }
    }

    fun stopAllSbxBackends() {
        val backends = synchronized(lock) { sbxBackends.values.toList() }
        backends.forEach { it.stopServer() }
    }

    override fun dispose() {
        val natives: List<SharedOpenCodeServerManager>
        val sandboxes: List<SbxOpenCodeServerBackend>
        synchronized(lock) {
            routes.clear()
            natives = nativeBackends.values.toList().also { nativeBackends.clear() }
            serviceBackends.clear()
            sandboxes = sbxBackends.values.toList().also { sbxBackends.clear() }
        }
        service.dispose()
        natives.forEach { it.dispose() }
        sandboxes.forEach { it.dispose() }
    }
}
