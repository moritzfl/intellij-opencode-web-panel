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
    globalConfig: () -> Path = {
        System.getenv("OPENCODE_CONFIG_DIR")?.takeIf(String::isNotBlank)?.let {
            Path.of(it).toAbsolutePath().normalize()
        } ?: SbxOpencodeConfigOverlay.hostConfigDir()
    },
    private val backend: () -> OpenCodeServerBackend,
) : Disposable {
    constructor(
        project: Project,
    ) : this(
        project,
        backend = { OpenCodeServerBackendRegistry.getInstance().backendFor(project) },
    )

    val commands by lazy { OpenCodeCommandCatalog(project, this, globalConfig, backend) }

    private val panelRestart = AtomicReference<(() -> Boolean)?>(null)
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
    fun bindPanelRestart(owner: Disposable, handler: () -> Boolean) {
        panelRestart.set(handler)
        Disposer.register(owner) { panelRestart.compareAndSet(handler, null) }
    }

    fun restart() {
        if (project.isDisposed) return
        if (panelRestart.get()?.invoke() == true) return
        if (OpenCodeServerBackendRegistry.getInstance().deferHostSelection(project, ::restart))
            return
        backend()
            .restartServer(
                project,
                OpenCodeProjectSettingsState.getInstance(project)
                    .effectiveProjectDirectory(project.basePath),
                callbackActive = { !project.isDisposed },
                onStarted = {},
                onFailed = {},
            )
    }

    fun resetSandbox() {
        if (project.isDisposed) return
        val sandbox = backend() as? SbxOpenCodeServerBackend ?: return
        sandbox.resetSandbox(
            project,
            callbackActive = { !project.isDisposed },
            onStarted = {},
            onFailed = {},
        )
        restart()
    }

    companion object {
        fun getInstance(project: Project): OpenCodeProjectRuntime =
            project.getService(OpenCodeProjectRuntime::class.java)
    }
}
