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
    private val healthIntervalMillis: Long = 8_000,
    private val retryWindowMillis: Long = 60_000,
) : Disposable {
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "OpenCode shared service").apply { isDaemon = true }
    }

    private class Binding {
        val projects = mutableSetOf<Project>()
        val callbacks = mutableListOf<OpenCodeStartCallback>()
        val verifications = mutableListOf<() -> Unit>()
        var start: Start? = null
    }

    enum class Start {
        PANEL,
        MANUAL,
    }

    private val bindings = mutableMapOf<OpenCodeSharedServiceBackend, Binding>()
    private var health: ScheduledFuture<*>? = null
    private var cycle = 0L
    private var firstMissNanos = 0L
    private var misses = 0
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
            if (misses == 0) complete(backend, binding)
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
            if (!current(backend, binding)) return
        }
        if (start != null) requestStart(binding, start)
        else if (!pending) {
            val attempt = backend.state
            worker.execute { if (backend.state === attempt) refresh() }
        }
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

    private fun requestedExecutable(attempt: Long): String? {
        val settings = OpenCodeSettingsState.getInstance()
        fun Binding.requested() =
            start != null &&
                (start == Start.MANUAL || settings.autoStartSharedService) &&
                projects.any { !it.isDisposed }
        val requests =
            synchronized(this) {
                if (attempt != cycle || disposed) return null
                bindings.filterValues { it.requested() }
            }
        // A checkout can change the runtime during the CLI probe. Never hold the service lock
        // while reading a project file: attach and detach also run on the EDT.
        for ((backend, binding) in requests) {
            if (SbxLaunchSpec.usesSandbox(backend.directory)) continue
            synchronized(this) {
                if (attempt == cycle && current(backend, binding) && binding.requested())
                    return settings.executablePath()
            }
        }
        return null
    }

    @Synchronized
    fun verify(backend: OpenCodeSharedServiceBackend, active: () -> Boolean, healthy: () -> Unit) {
        val before = backend.getConnection() ?: return
        val binding = bindings[backend] ?: return
        worker.execute {
            synchronized(this) {
                if (!current(backend, binding) || !before.sameProcess(backend.getConnection()))
                    return@execute
                binding.verifications.add {
                    if (active() && before.sameProcess(backend.getConnection())) healthy()
                }
                // A failed main-frame load still needs its reload when the next probe succeeds.
                // Retaining the old connection during a stall is not evidence that it is healthy.
                if (misses > 0) return@execute
            }
            refresh()
        }
    }

    @Synchronized
    fun detach(backend: OpenCodeSharedServiceBackend, project: Project? = null) {
        val binding = bindings[backend] ?: return
        if (project != null && (!binding.projects.remove(project) || binding.projects.isNotEmpty()))
            return
        bindings.remove(backend)
        complete(backend, binding, State(generation = backend.state.generation + 1))
        if (bindings.isEmpty()) disconnect()
    }

    private fun disconnect() {
        cycle++
        misses = 0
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

    /**
     * A synchronous lifecycle subscriber can disconnect or replace a binding during publication.
     */
    private inline fun forEachBinding(action: (OpenCodeSharedServiceBackend, Binding) -> Unit) {
        for ((backend, binding) in bindings.toMap()) {
            if (current(backend, binding)) action(backend, binding)
        }
    }

    /**
     * One timer for the entire service, including all projects waiting for initial verification.
     */
    private fun refresh(allowStart: Boolean = false) {
        val attempt =
            synchronized(this) {
                if (bindings.isEmpty()) return
                health?.cancel(false)
                cycle
            }
        try {
            probe(attempt, allowStart)
        } finally {
            synchronized(this) {
                if (attempt == cycle && bindings.isNotEmpty()) {
                    val delay =
                        when (misses) {
                            1 -> minOf(2_000L, healthIntervalMillis)
                            2 -> minOf(4_000L, healthIntervalMillis)
                            else -> healthIntervalMillis
                        }
                    health = worker.schedule({ refresh() }, delay, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun probe(attempt: Long, allowStart: Boolean) {
        val previous =
            synchronized(this) {
                if (attempt != cycle) return
                endpoint
            }
        val found =
            try {
                discovery.discover(
                    previous,
                    if (allowStart) ({ requestedExecutable(attempt) }) else null,
                )
            } catch (e: Exception) {
                val failure =
                    e as? Failure ?: Failure("Could not read the OpenCode service registration.")
                synchronized(this) {
                    if (attempt != cycle) return
                    if (failure.retryable) {
                        // Keep the live document, client token and event reader through short
                        // stalls. Only a panel open or an explicit Start can authorize a launch;
                        // every scheduled retry goes back through read-only discovery.
                        val now = System.nanoTime()
                        if (misses++ == 0) firstMissNanos = now
                        if (
                            TimeUnit.NANOSECONDS.toMillis(now - firstMissNanos) < retryWindowMillis
                        ) {
                            if (allowStart) bindings.values.forEach { it.start = null }
                            if (misses == 2)
                                forEachBinding { backend, _ -> backend.showRetrying(true) }
                            return
                        }
                    } else misses = 0
                    reader?.stop()
                    reader = null
                    // Even after the grace period expires, recheck the same client token before
                    // asking for a new one. It is no longer published to the browser or readers.
                    if (!failure.retryable) endpoint = null
                    forEachBinding { backend, binding ->
                        // Only a missing service can benefit from a queued launch. Revoked
                        // credentials and invalid registrations must retire every binding now.
                        if (allowStart || binding.start == null || !failure.canStart) {
                            fail(backend, binding, failure)
                        } else retireConnection(backend)
                    }
                }
                return
            }
        val pending =
            synchronized(this) {
                if (attempt != cycle) return
                misses = 0
                bindings.values.forEach { it.start = null }
                if (found !== previous) {
                    reader?.stop()
                    reader = null
                    endpoint = found
                    forEachBinding { backend, _ -> retireConnection(backend) }
                } else {
                    forEachBinding { backend, binding ->
                        val existing = backend.getConnection() ?: return@forEachBinding
                        backend.showRetrying(false)
                        if (backend.getConnection() !== existing) return@forEachBinding
                        complete(backend, binding)
                        binding.verifications.forEach {
                            ApplicationManager.getApplication().invokeLater(it)
                        }
                        binding.verifications.clear()
                    }
                }
                if (attempt != cycle) return
                bindings.filterKeys { it.getConnection() == null }
            }
        for ((backend, binding) in pending) {
            if (!current(backend, binding)) continue
            // Both the MCP wait and the Location request can outlive a project runtime change.
            var sandbox = SbxLaunchSpec.usesSandbox(backend.directory)
            val location = runCatching {
                if (!sandbox && OpenCodeSettingsState.getInstance().waitForIntellijMcpServer) {
                    IntellijMcpServerStartup.waitUntilReady(
                        isStillCurrent = { current(backend, binding) },
                    )
                    sandbox = SbxLaunchSpec.usesSandbox(backend.directory)
                }
                if (sandbox || !current(backend, binding)) return@runCatching null
                OpenCodeServerProtocol.fetchLocation(found.url, found.auth, backend.directory)
            }
                .getOrNull()
            if (location != null) sandbox = SbxLaunchSpec.usesSandbox(backend.directory)
            synchronized(this) {
                if (!current(backend, binding) || endpoint !== found) return@synchronized
                if (sandbox || location == null || location.projectID.isNullOrBlank()) {
                    fail(
                        backend,
                        binding,
                        Failure(
                            if (sandbox)
                                "The project no longer uses the Host CLI. Check the runtime in This Project."
                            else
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
                complete(
                    backend,
                    binding,
                    State(OpenCodeServerLifecycleState.RUNNING, connection.generation, connection),
                )
                // Disconnect during RUNNING has already dropped the token and stopped the reader.
                if (backend.getConnection() !== connection || endpoint !== found)
                    return@synchronized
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
        complete(
            backend,
            binding,
            State(OpenCodeServerLifecycleState.FAILED, old.generation + 1, failure = failure),
        )
    }

    private fun OpenCodeSharedServiceBackend.showRetrying(value: Boolean) {
        if (state.connection != null && state.retrying != value)
            transition(this, state.copy(retrying = value))
    }

    private fun retireConnection(backend: OpenCodeSharedServiceBackend) {
        if (backend.getConnection() == null) return
        transition(
            backend,
            State(OpenCodeServerLifecycleState.RESTARTING, backend.state.generation + 1),
        )
    }

    private fun transition(backend: OpenCodeSharedServiceBackend, next: State) {
        if (next.connection == null) bindings[backend]?.verifications?.clear()
        backend.state = next
        ApplicationManager.getApplication()
            .messageBus
            .syncPublisher(OpenCodeServerLifecycleListener.TOPIC)
            .stateChanged(next.lifecycle, backend.backendId)
    }

    private fun complete(
        backend: OpenCodeSharedServiceBackend,
        binding: Binding,
        state: State = backend.state,
    ) {
        // Drain before publishing. A subscriber can immediately start a new attempt on this
        // binding.
        val callbacks = binding.callbacks.toList()
        binding.callbacks.clear()
        if (state !== backend.state) transition(backend, state)
        notifyOpenCodeStartCallbacks(
            callbacks,
            state.connection != null,
            stillRunning = { backend.getConnection() === state.connection },
        )
    }
}
