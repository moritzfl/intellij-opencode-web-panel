package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend.State
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery.Endpoint
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery.Failure
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Serial discovery and health checks for every attached Location. No service shutdown operation.
 */
internal class OpenCodeSharedServiceConnection(
    private val discovery: OpenCodeSharedServiceDiscovery = OpenCodeSharedServiceDiscovery(),
) : Disposable {
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "OpenCode shared service").apply { isDaemon = true }
    }

    private class Binding {
        val projects = mutableSetOf<Project>()
        val callbacks = mutableListOf<OpenCodeStartCallback>()
        var start: Start? = null
    }

    enum class Start {
        PANEL,
        MANUAL,
    }

    private val bindings = mutableMapOf<OpenCodeSharedServiceBackend, Binding>()
    private var health: ScheduledFuture<*>? = null
    private var endpoint: Endpoint? = null
    private var reader: OpenCodeGlobalEventStream? = null
    private var disposed = false

    fun detectSupport(executable: String): CompletableFuture<Boolean> =
        CompletableFuture.supplyAsync(
            { runCatching { discovery.supportsAutomaticSharing(executable) }.getOrDefault(false) },
            worker,
        )

    @Synchronized
    fun attach(
        backend: OpenCodeSharedServiceBackend,
        project: Project,
        callback: OpenCodeStartCallback?,
        reconnect: Boolean,
        start: Start?,
    ) {
        if (disposed || project.isDisposed) return
        val binding = bindings.getOrPut(backend) { Binding() }
        binding.projects.add(project)
        callback?.let(binding.callbacks::add)
        val state = backend.state
        if (!reconnect && state.connection != null) {
            complete(backend, binding)
            return
        }
        val pending =
            state.lifecycle == OpenCodeServerLifecycleState.STARTING ||
                state.lifecycle == OpenCodeServerLifecycleState.RESTARTING
        if (!pending) {
            transition(
                backend,
                State(
                    if (reconnect) state.lifecycle.manualStartState(shared = true)
                    else OpenCodeServerLifecycleState.STARTING,
                    state.generation + 1,
                ),
            )
        }
        if (start != null) requestStart(binding, start)
        else if (!pending) {
            val attempt = backend.state
            worker.execute { if (backend.state === attempt) refresh() }
        }
        if (health == null)
            health = worker.scheduleWithFixedDelay({ refresh() }, 8, 8, TimeUnit.SECONDS)
    }

    /**
     * Reopening a hidden panel can beat the next health check. Keep its live document if healthy.
     */
    @Synchronized
    fun panelShown(backend: OpenCodeSharedServiceBackend) {
        val binding = bindings[backend] ?: return // Includes an explicit Disconnect.
        if (backend.getConnection() != null || backend.canStartService)
            requestStart(binding, Start.PANEL)
    }

    private fun requestStart(binding: Binding, start: Start) {
        if (binding.start != null) {
            if (start == Start.MANUAL) binding.start = start
            return
        }
        binding.start = start
        worker.execute {
            // Another panel may already have completed this request, or closed during its probe.
            if (synchronized(this) { binding.start != null && binding in bindings.values })
                refresh(allowStart = true)
        }
    }

    @Synchronized
    private fun requestedExecutable(): String? {
        val settings = OpenCodeSettingsState.getInstance()
        val requested =
            bindings.values.any { binding ->
                binding.start != null &&
                    (binding.start == Start.MANUAL || settings.autoStartSharedService) &&
                    binding.projects.any { !it.isDisposed }
            }
        return if (requested) settings.executablePath() else null
    }

    @Synchronized
    fun verify(backend: OpenCodeSharedServiceBackend, active: () -> Boolean, healthy: () -> Unit) {
        val before = backend.getConnection() ?: return
        worker.execute {
            refresh()
            ApplicationManager.getApplication().invokeLater {
                if (active() && before.sameProcess(backend.getConnection())) healthy()
            }
        }
    }

    @Synchronized
    fun detach(backend: OpenCodeSharedServiceBackend, project: Project? = null) {
        val binding = bindings[backend] ?: return
        if (project != null && (!binding.projects.remove(project) || binding.projects.isNotEmpty()))
            return
        bindings.remove(backend)
        transition(backend, State(generation = backend.state.generation + 1))
        complete(backend, binding)
        if (bindings.isEmpty()) disconnect()
    }

    private fun disconnect() {
        health?.cancel(false)
        health = null
        reader?.stop()
        reader = null
        endpoint = null
    }

    @Synchronized
    override fun dispose() {
        disposed = true
        bindings.keys.forEach { it.state = State() }
        bindings.clear()
        disconnect()
        worker.shutdownNow()
    }

    @Synchronized
    private fun current(backend: OpenCodeSharedServiceBackend, binding: Binding) =
        bindings[backend] === binding

    private fun refresh(allowStart: Boolean = false) {
        val previous =
            synchronized(this) {
                if (bindings.isEmpty()) return
                endpoint
            }
        val found =
            try {
                discovery.discover(previous, if (allowStart) ::requestedExecutable else null)
            } catch (e: Exception) {
                val failure =
                    e as? Failure ?: Failure("Could not read the OpenCode service registration.")
                synchronized(this) {
                    if (endpoint !== previous) return
                    reader?.stop()
                    reader = null
                    endpoint = null
                    bindings.forEach { (backend, binding) ->
                        // A read-only check already in flight cannot consume a queued panel open.
                        if (allowStart || binding.start == null) fail(backend, binding, failure)
                    }
                }
                return
            }
        val pending =
            synchronized(this) {
                if (bindings.isEmpty() || endpoint !== previous) return
                bindings.values.forEach { it.start = null }
                if (found !== previous) {
                    reader?.stop()
                    reader = null
                    endpoint = found
                    bindings.keys
                        .filter { it.getConnection() != null }
                        .forEach {
                            transition(
                                it,
                                State(
                                    OpenCodeServerLifecycleState.RESTARTING,
                                    it.state.generation + 1,
                                ),
                            )
                        }
                }
                bindings.filterKeys { it.getConnection() == null }
            }
        for ((backend, binding) in pending) {
            if (!current(backend, binding)) continue
            val location = runCatching {
                if (OpenCodeSettingsState.getInstance().waitForIntellijMcpServer)
                    IntellijMcpServerStartup.waitUntilReady(
                        isStillCurrent = { current(backend, binding) },
                    )
                if (!current(backend, binding)) return@runCatching null
                OpenCodeServerProtocol.fetchLocation(found.url, found.auth, backend.directory)
            }
                .getOrNull()
            synchronized(this) {
                if (!current(backend, binding) || endpoint !== found) return@synchronized
                if (location == null || location.projectID.isNullOrBlank()) {
                    fail(
                        backend,
                        binding,
                        Failure(
                            "The OpenCode service could not verify this project's working directory.",
                        ),
                    )
                    return@synchronized
                }
                val connection =
                    OpenCodeServerConnection(
                        found.url,
                        found.token,
                        found.version,
                        OpenCodeWireProtocol.V2_CLI,
                        backend.state.generation,
                        0,
                        location.directory,
                        location.projectID,
                        location.projectRoot,
                        backend.browserOrigin(found.url),
                    )
                transition(
                    backend,
                    State(OpenCodeServerLifecycleState.RUNNING, connection.generation, connection),
                )
                complete(backend, binding)
                if (reader == null) startReader(found) else publisher().connected(backend.backendId)
            }
        }
    }

    private fun startReader(service: Endpoint) {
        val router =
            OpenCodeServiceEventRouter(
                targets = {
                    synchronized(this) {
                        if (service !== endpoint) emptyMap()
                        else
                            bindings.keys
                                .filter { it.getConnection() != null }
                                .associate { it.key to it.backendId }
                    }
                },
                sessionDirectory = { id ->
                    OpenCodeServerProtocol.fetchSessionInfo(
                            service.url,
                            service.auth,
                            "",
                            id,
                            wireProtocol = OpenCodeWireProtocol.V2_CLI,
                        )
                        ?.directory
                },
                publish = ::publisher,
            )
        reader =
            OpenCodeGlobalEventStream(
                    listener = { router },
                    resolveLocation = router::resolveLocation,
                )
                .also {
                    it.start(service.url, service.auth, wireProtocol = OpenCodeWireProtocol.V2_CLI)
                }
    }

    private fun publisher() =
        ApplicationManager.getApplication()
            .messageBus
            .syncPublisher(OpenCodeGlobalEventListener.TOPIC)

    private fun fail(backend: OpenCodeSharedServiceBackend, binding: Binding, failure: Failure) {
        binding.start = null
        val old = backend.state
        if (old.failure?.detail == failure.detail && binding.callbacks.isEmpty()) return
        transition(
            backend,
            State(OpenCodeServerLifecycleState.FAILED, old.generation + 1, failure = failure),
        )
        complete(backend, binding)
    }

    private fun transition(backend: OpenCodeSharedServiceBackend, next: State) {
        backend.state = next
        ApplicationManager.getApplication()
            .messageBus
            .syncPublisher(OpenCodeServerLifecycleListener.TOPIC)
            .stateChanged(next.lifecycle, backend.backendId)
    }

    private fun complete(backend: OpenCodeSharedServiceBackend, binding: Binding) {
        val state = backend.state
        val callbacks = binding.callbacks.toList()
        binding.callbacks.clear()
        notifyOpenCodeStartCallbacks(callbacks, state.connection != null) { deliver ->
            ApplicationManager.getApplication().invokeLater {
                if (backend.state === state) deliver()
            }
        }
    }
}
