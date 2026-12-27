package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.serviceContainer.NonInjectable
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** Project commands shared by settings and panel actions, including projects without a browser. */
@Service(Service.Level.PROJECT)
internal class OpenCodeProjectRuntime
@NonInjectable
internal constructor(
    private val project: Project,
    globalConfig: () -> Path = OpenCodeHostPaths::globalConfigDir,
    private val resolveBackend: (OpenCodeHostPaths.Workspace?) -> OpenCodeServerBackend,
) : Disposable {
    constructor(
        project: Project,
    ) : this(
        project,
        resolveBackend = { menu ->
            val registry = OpenCodeServerBackendRegistry.getInstance()
            if (menu == null) registry.backendFor(project) else registry.backendForMenu(menu)
        },
    )

    private fun backend() = resolveBackend(null)

    val commands by lazy { OpenCodeCommandCatalog(project, this, globalConfig, resolveBackend) }

    private val panelRestart = AtomicReference<((OpenCodeServerBackend?) -> Boolean)?>(null)
    private var serviceBinding: OpenCodeSharedServiceBackend? = null

    /** Browser replacement must not detach a project that still uses the service. */
    @Synchronized
    fun bindService(target: OpenCodeSharedServiceBackend) {
        if (serviceBinding === target) return
        serviceBinding?.release(project)
        serviceBinding = target
    }

    @Synchronized
    override fun dispose() {
        serviceBinding?.release(project)
        serviceBinding = null
    }

    /** The stable panel owner binds once; its handler chooses the currently installed browser. */
    fun bindPanelRestart(owner: Disposable, handler: (OpenCodeServerBackend?) -> Boolean) {
        panelRestart.set(handler)
        Disposer.register(owner) { panelRestart.compareAndSet(handler, null) }
    }

    fun restart(expected: OpenCodeServerBackend? = null) {
        if (project.isDisposed || (expected != null && backend() !== expected)) return
        if (panelRestart.get()?.invoke(expected) == true) return
        if (
            OpenCodeServerBackendRegistry.getInstance().deferHostSelection(project) {
                restart(expected)
            }
        )
            return
        (expected ?: backend()).restartServer(
            project,
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath),
            callbackActive = { !project.isDisposed },
            onStarted = {},
            onFailed = {},
        )
    }

    fun performSandboxAction(
        target: SbxSandboxTarget,
        action: SbxSandboxAction,
        backendChanged: Boolean = false,
        onRefused: () -> Unit,
    ): Boolean {
        if (project.isDisposed || backend() !== target.backend) return false
        if (!target.backend.performSandboxAction(project, target, action, onRefused)) return false
        // The current panel observes the whole attempt, including early failures. Only a
        // directory/runtime switch needs a new browser. Never queue a second Start after Reset.
        if (backendChanged) panelRestart.get()?.invoke(target.backend)
        return true
    }

    companion object {
        fun getInstance(project: Project): OpenCodeProjectRuntime =
            project.getService(OpenCodeProjectRuntime::class.java)
    }
}
