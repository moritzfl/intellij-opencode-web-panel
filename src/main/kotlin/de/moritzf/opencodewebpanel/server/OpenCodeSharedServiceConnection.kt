package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend.State
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery.Endpoint
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery.Failure
import java.nio.file.Files
import java.nio.file.Path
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

    /** Neither a launch request nor a verified path transfers to another IDE project. */
    private class Selection(val path: String) {
        var start: Start? = null
        var verified: Boolean? = null
    }

    private class Binding {
        val projects = mutableMapOf<Project, Selection>()
        val callbacks = mutableListOf<OpenCodeStartCallback>()
        val verifications = mutableListOf<() -> Unit>()
        val startRequested
            get() = projects.values.any { it.start != null }

        fun clearStarts() = projects.values.forEach { it.start = null }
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
        selected: String = backend.directory,
    ) {
        if (disposed || project.isDisposed) return
        val binding = bindings.getOrPut(backend) { Binding() }
        val selection =
            binding.projects[project]?.takeIf { it.path == selected }
                ?: Selection(selected).also { binding.projects[project] = it }
        fun attached() =
            !project.isDisposed &&
                current(backend, binding) &&
                binding.projects[project] === selection
        val subscriber =
            callback?.copy(
                onStarted = {
                    if (synchronized(this) { attached() && selection.verified == true })
                        callback.onStarted()
                    else callback.onFailed()
                },
            )
        val running = backend.getConnection()
        if (running == null) {
            subscriber?.let(binding.callbacks::add)
            begin(backend, binding, project, reconnect, start)
            return
        }
        // Never let a stale alias borrow a running Location or reconnect its other clients.
        worker.execute {
            val problem = hostProblem(backend, binding)
            synchronized(this) {
                if (
                    !attached() ||
                        backend.getConnection() !== running ||
                        (problem == null && selection.verified != true)
                ) {
                    notifyOpenCodeStartCallbacks(listOfNotNull(subscriber), success = false)
                    return@execute
                }
                subscriber?.let(binding.callbacks::add)
                when {
                    problem != null -> fail(backend, binding, Failure(problem))
                    reconnect -> begin(backend, binding, project, reconnect = true, start = null)
                    misses == 0 -> complete(backend, binding)
                }
            }
        }
    }

    @Synchronized
    fun verified(backend: OpenCodeSharedServiceBackend, project: Project): Boolean =
        bindings[backend]?.projects?.get(project)?.verified == true

    private fun begin(
        backend: OpenCodeSharedServiceBackend,
        binding: Binding,
        project: Project,
        reconnect: Boolean,
        start: Start?,
    ) {
        val state = backend.state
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
        if (start != null) requestStart(binding, project, start)
        else if (!pending) {
            val attempt = backend.state
            worker.execute { if (backend.state === attempt) refresh() }
        }
    }

    /**
     * Reopening a hidden panel can beat the next health check. Keep its live document if healthy.
     */
    @Synchronized
    fun panelShown(backend: OpenCodeSharedServiceBackend, project: Project) {
        val binding = bindings[backend] ?: return // Includes an explicit Disconnect.
        if (project !in binding.projects || project.isDisposed) return
        val running = backend.getConnection()
        if (OpenCodeSettingsState.getInstance().autoStartSharedService) {
            if (running != null || backend.canStartService)
                requestStart(binding, project, Start.PANEL)
        } else if (running != null) {
            // Opting out of service launch still permits checking the local workspace.
            worker.execute {
                val problem = hostProblem(backend, binding) ?: return@execute
                synchronized(this) {
                    if (current(backend, binding) && backend.getConnection() === running)
                        fail(backend, binding, Failure(problem))
                }
            }
        }
    }

    private fun requestStart(binding: Binding, project: Project, start: Start) {
        val selection = binding.projects[project] ?: return
        if (project.isDisposed) return
        val pending = binding.startRequested
        if (selection.start != Start.MANUAL) selection.start = start
        if (pending) return
        worker.execute {
            // If the requester closed, still finish read-only discovery for waiting panels.
            val allowStart =
                synchronized(this) {
                    if (binding !in bindings.values) return@execute
                    if (!binding.startRequested && binding.callbacks.isEmpty()) return@execute
                    binding.startRequested
                }
            refresh(allowStart)
        }
    }

    private fun requestedExecutable(attempt: Long): String? {
        val settings = OpenCodeSettingsState.getInstance()
        fun Selection.requested() =
            when (start) {
                Start.MANUAL -> true
                Start.PANEL -> settings.autoStartSharedService
                null -> false
            }
        val requests =
            synchronized(this) {
                if (attempt != cycle || disposed) return null
                bindings.filterValues { it.startRequested }
            }
        // A checkout can change the runtime during the CLI probe. Never hold the service lock
        // while reading a project file: attach and detach also run on the EDT.
        for ((backend, binding) in requests) {
            val choices = synchronized(this) { binding.projects.filterValues { it.requested() } }
            if (choices.isEmpty() || SbxLaunchSpec.usesSandbox(backend.directory)) continue
            for ((project, selected) in choices) {
                if (project.isDisposed || !matches(backend, selected.path)) continue
                synchronized(this) {
                    if (
                        attempt == cycle &&
                            current(backend, binding) &&
                            binding.projects[project] === selected &&
                            !project.isDisposed &&
                            selected.requested()
                    )
                        return settings.executablePath()
                }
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
        if (project != null) {
            if (binding.projects.remove(project) == null || binding.projects.isNotEmpty()) return
        }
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

    private fun matches(backend: OpenCodeSharedServiceBackend, selected: String): Boolean {
        val root = runCatching { Path.of(selected).toRealPath() }.getOrNull() ?: return false
        return root.toString() == backend.directory && Files.isDirectory(root)
    }

    /** Snapshot the project choices under the lock; resolve links and read YAML on the worker. */
    private fun hostProblem(backend: OpenCodeSharedServiceBackend, binding: Binding): String? {
        val selections = synchronized(this) { binding.projects.filterKeys { !it.isDisposed } }
        val valid = selections.values.map { it.path }.distinct().filter { matches(backend, it) }
        val sandbox = valid.isNotEmpty() && SbxLaunchSpec.usesSandbox(backend.directory)
        val available =
            synchronized(this) {
                var changed = false
                selections.forEach { (project, selection) ->
                    if (binding.projects[project] !== selection) return@forEach
                    val verified = !sandbox && !project.isDisposed && selection.path in valid
                    if (selection.verified != null && selection.verified != verified) changed = true
                    selection.verified = verified
                }
                val active =
                    binding.projects.any { (project, selection) ->
                        !project.isDisposed && selection.verified == true
                    }
                // One window may need to unload or resume while the Location stays healthy.
                // Publish after the current probe has finished consuming its start requests.
                val running = backend.getConnection()
                if (active && changed && running != null && current(backend, binding)) {
                    worker.execute {
                        synchronized(this) {
                            if (current(backend, binding) && backend.getConnection() === running)
                                transition(backend, backend.state)
                        }
                    }
                }
                active
            }
        if (sandbox)
            return "The project no longer uses the Host CLI. Check the runtime in This Project."
        if (!available)
            return "The OpenCode project directory changed. Check the directory in This Project."
        return null
    }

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
                            if (allowStart) bindings.values.forEach { it.clearStarts() }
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
                        if (allowStart || !binding.startRequested || !failure.canStart) {
                            fail(backend, binding, failure)
                        } else retireConnection(backend)
                    }
                }
                return
            }
        // A probe can stall longer than a directory selection lasts. Ordinary healthy ticks
        // need no filesystem work; validate before resuming a waiting panel.
        val waiting =
            synchronized(this) {
                if (attempt != cycle) return
                bindings.filter { (backend, binding) ->
                    found === previous &&
                        backend.getConnection() != null &&
                        (binding.callbacks.isNotEmpty() ||
                            binding.startRequested ||
                            binding.verifications.isNotEmpty())
                }
            }
        val problems = waiting.mapValues { (backend, binding) -> hostProblem(backend, binding) }
        val pending =
            synchronized(this) {
                if (attempt != cycle) return
                misses = 0
                bindings.values.forEach { it.clearStarts() }
                if (found !== previous) {
                    reader?.stop()
                    reader = null
                    endpoint = found
                    forEachBinding { backend, _ -> retireConnection(backend) }
                } else {
                    forEachBinding { backend, binding ->
                        val existing = backend.getConnection() ?: return@forEachBinding
                        val problem = problems[backend]
                        if (problem != null && waiting[backend] === binding) {
                            fail(backend, binding, Failure(problem))
                            return@forEachBinding
                        }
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
            var problem = hostProblem(backend, binding)
            val location = runCatching {
                if (
                    problem == null && OpenCodeSettingsState.getInstance().waitForIntellijMcpServer
                ) {
                    IntellijMcpServerStartup.waitUntilReady(
                        isStillCurrent = { current(backend, binding) },
                    )
                    problem = hostProblem(backend, binding)
                }
                if (problem != null || !current(backend, binding)) return@runCatching null
                OpenCodeServerProtocol.fetchLocation(found.url, found.auth, backend.directory)
            }
                .getOrNull()
            if (location != null) problem = hostProblem(backend, binding)
            synchronized(this) {
                if (!current(backend, binding) || endpoint !== found) return@synchronized
                if (problem != null || location == null || location.projectID.isNullOrBlank()) {
                    fail(
                        backend,
                        binding,
                        Failure(
                            problem
                                ?: "The OpenCode service could not verify this project's working directory.",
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
        binding.clearStarts()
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
