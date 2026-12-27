package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task.Backgroundable
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodePasswordStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeProxyMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.jetbrains.annotations.TestOnly

class SharedOpenCodeServerManager(
    private val canonicalDirectory: String,
    private val startProcess: (ProcessBuilder) -> Process = ProcessBuilder::start,
) : OpenCodeServerBackend, Disposable {

    companion object {
        private const val SERVER_START_TIMEOUT_MILLIS = 60_000L
        private const val SERVER_START_POLL_MILLIS = 1_000L

        /** [exitCode] is null while the process, or a child holding its output, still runs. */
        internal fun describeStartFailure(
            executable: String,
            url: String?,
            exitCode: Int?,
            timeoutMillis: Long = SERVER_START_TIMEOUT_MILLIS,
        ): String {
            val started = "OpenCode was started as \u201C$executable\u201D"
            val seconds = TimeUnit.MILLISECONDS.toSeconds(timeoutMillis)
            return when {
                url == null && exitCode != null ->
                    "$started but exited with code $exitCode before reporting its server address."
                url == null ->
                    "$started but did not report its server address within $seconds seconds."
                exitCode != null -> "$started and reported $url, but exited with code $exitCode."
                else ->
                    "$started and reported $url, but did not answer there within $seconds seconds."
            }
        }
    }

    private data class ServerResourcesToStop(
        val future: ScheduledFuture<*>?,
        val process: Process?,
        val processDescendants: List<ProcessHandle>,
        val serverUrl: String?,
        val serverPassword: String?,
        val wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.UNKNOWN,
    )

    private data class HealthRestartReservation(
        val basePath: String?,
        val startId: Long,
        val resources: ServerResourcesToStop,
    )

    override val backendId: String = OpenCodeServerBackend.nativeBackendId(canonicalDirectory)

    private val lock = Any()
    private val pendingStarts = mutableListOf<OpenCodeStartCallback>()
    private var startSequence = 0L
    private var starting = false
    private var disposed = false
    // Cleared by stopServer so a health check that already left the "responding?" probe cannot
    // spawn a new process after the user/settings explicitly stopped the server. ensureStarted /
    // restartServer re-enable it.
    private var allowHealthRestart = true
    private var serverRunning = false
    private var lifecycleState = OpenCodeServerLifecycleState.STOPPED
    private var serverProcess: Process? = null
    private var serverUrl: String? = null
    private var serverPassword: String? = null
    private var authServerUrl: String? = null
    private var authServerPassword: String? = null
    private var serverVersion: String? = null
    private var location: OpenCodeServerProtocol.ServerLocation? = null
    private val warnings = OpenCodeBackendWarnings()
    private var wireProtocol = OpenCodeWireProtocol.UNKNOWN
    private var serverGeneration = 0L
    private var serverGenerationStartedAtMillis = 0L
    private var launcherExitNoticeLogged = false

    // Descendants of the launcher process, captured while it is still alive. On Windows the
    // launcher exits after spawning the real server; a dead process reports no descendants,
    // so these handles are the only way to stop the server later.
    private var serverProcessDescendants: List<ProcessHandle> = emptyList()
    private var checkScheduledFuture: ScheduledFuture<*>? = null

    // Written when a periodic-check cycle is (re)started and then only touched by the
    // single-threaded scheduler; volatile covers the cross-thread handoff.
    @Volatile private var lastPeriodicCheckMillis = 0L
    private var preferredBasePath: String? = null
    private var lastPortArgument = OpenCodeServerProtocol.DYNAMIC_PORT
    private var consecutiveStartFailures = 0
    private var nextStartAllowedAtMillis = 0L
    private val processTerminator = OpenCodeProcessTerminator()
    private val globalEventStream = OpenCodeGlobalEventStream()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "OpenCode-Server-Checker-$backendId").apply { isDaemon = true }
    }
    // Serializes dispose + process kill so settings-driven stop and restart never race on a fixed
    // port.
    private val stopExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OpenCode-Server-Stop-$backendId").apply { isDaemon = true }
    }
    private val serverLogBuffer = OpenCodeServerLogBuffer()
    private val startupProgress = OpenCodeStartupProgressTracker()
    @Volatile private var lastStartFailureDetail: String? = null

    override fun getStartupProgress(): OpenCodeStartupProgress? = startupProgress.snapshot()

    override fun hasCurrentServerLog(): Boolean = serverLogBuffer.hasCurrentFile()

    override fun getCurrentServerLogFile(): Path? = serverLogBuffer.currentFile()

    override fun ensureStarted(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean,
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    ) {
        val basePath = rememberBasePath(projectBasePath)
        val callback = OpenCodeStartCallback(callbackActive, onStarted, onFailed)
        if (isDisposed()) {
            notifyOpenCodeStartCallbacks(listOf(callback), success = false)
            return
        }

        val url = getServerUrl()
        if (url != null) {
            val validationId =
                synchronized(lock) {
                    pendingStarts.add(callback)
                    if (starting) return
                    starting = true
                    allowHealthRestart = true
                    (++startSequence).also { startupProgress.begin(it) }
                }
            // Keep RUNNING while merely validating a healthy server; flipping to STARTING here
            // would flash the status strip in every open panel on each tool-window load.
            if (getLifecycleState() != OpenCodeServerLifecycleState.RUNNING) {
                setLifecycleState(OpenCodeServerLifecycleState.STARTING)
            }
            ApplicationManager.getApplication().executeOnPooledThread {
                validateExistingServerOrStart(project, basePath, url, validationId)
            }
            return
        }

        val startId =
            synchronized(lock) {
                pendingStarts.add(callback)
                if (starting) return
                starting = true
                allowHealthRestart = true
                beginLaunch()
            }

        setLifecycleState(OpenCodeServerLifecycleState.STARTING)
        // Drain the stop queue first. After an explicit Stop the kill is still running on
        // stopExecutor; spawning here races it on Windows (port still bound, or the new
        // process starts while descendants of the previous launcher are being signalled).
        // restartServer already waits; opening the panel / ensureStarted must too.
        stopResourcesAsync(ServerResourcesToStop(null, null, emptyList(), null, null)) {
            if (!isCurrentStart(startId)) return@stopResourcesAsync
            destroyCurrentProcess()
            val backoffMillis = remainingStartBackoffMillis()
            if (backoffMillis > 0) {
                startupProgress.step(
                    startId,
                    "Waiting before retry…",
                    "Pausing briefly after the last failed start. OpenCode will retry automatically.",
                    backoffMillis,
                )
                thisLogger()
                    .warn(
                        "Delaying OpenCode server start after recent failure by ${backoffMillis}ms",
                    )
                scheduler.schedule(
                    {
                        if (isCurrentStart(startId)) {
                            startOpenCodeServer(
                                project.takeUnless { it.isDisposed },
                                basePath,
                                startId,
                            )
                        }
                    },
                    backoffMillis,
                    TimeUnit.MILLISECONDS,
                )
                return@stopResourcesAsync
            }
            startOpenCodeServer(project.takeUnless { it.isDisposed }, basePath, startId)
        }
    }

    private fun validateExistingServerOrStart(
        project: Project,
        projectBasePath: String?,
        url: String,
        startId: Long,
    ) {
        if (!isCurrentStart(startId)) return
        if (checkServerRespondingWithConfirmation(url)) {
            if (getServerVersion() == null) refreshServerConnection()
            setServerRunningForStart(startId)
            finishStart(startId, success = true)
            return
        }
        synchronized(lock) {
            if (startId != startSequence) return
            serverLogBuffer.expectNewFile(startId)
        }
        setLifecycleState(OpenCodeServerLifecycleState.RESTARTING)
        destroyCurrentProcess()
        startOpenCodeServer(project, projectBasePath, startId)
    }

    fun isServerRunning(): Boolean = synchronized(lock) { serverRunning }

    /**
     * Whether browser requests and auth challenges may use the current server credentials.
     *
     * True when the last origin and password are known — independent of launcher process liveness
     * and of live [getServerUrl], because stop/restart nulls the live URL while the parked JCEF
     * page still retries. On Windows the launcher also exits after spawning the real server while
     * the endpoint stays up.
     */
    override fun isServerReadyForAuth(): Boolean =
        synchronized(lock) { !authServerUrl.isNullOrBlank() && !authServerPassword.isNullOrBlank() }

    override fun getAuthServerUrl(): String? = synchronized(lock) { authServerUrl }

    override fun getAuthPassword(): String? = synchronized(lock) { authServerPassword }

    /**
     * Verifies right now that the server responds. If it does, [onHealthy] runs on the EDT so the
     * caller can reload its page; otherwise the regular health-check recovery (restart with
     * backoff) is triggered immediately instead of waiting for the next periodic check.
     */
    override fun verifyServerNow(callbackActive: () -> Boolean, onHealthy: () -> Unit) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val url = getServerUrl()
            if (url != null && checkServerResponding(url)) {
                ApplicationManager.getApplication().invokeLater {
                    if (callbackActive()) onHealthy()
                }
                return@executeOnPooledThread
            }
            try {
                checkServerHealth()
            } catch (e: Exception) {
                thisLogger()
                    .warn("OpenCode health check after browser failure failed: ${e.message}")
            }
        }
    }

    override fun getLifecycleState(): OpenCodeServerLifecycleState =
        synchronized(lock) { lifecycleState }

    @TestOnly
    fun setServerRunning(running: Boolean) {
        synchronized(lock) { serverRunning = running }
        setLifecycleState(
            if (running) OpenCodeServerLifecycleState.RUNNING
            else OpenCodeServerLifecycleState.STOPPED,
        )
    }

    fun getServerProcess(): Process? = synchronized(lock) { serverProcess }

    override fun getServerUrl(): String? = synchronized(lock) { serverUrl }

    override fun getServerPassword(): String? = synchronized(lock) { serverPassword }

    override fun getConnection(): OpenCodeServerConnection? =
        synchronized(lock) {
            OpenCodeServerConnection(
                serverUrl ?: return@synchronized null,
                serverPassword ?: return@synchronized null,
                serverVersion,
                wireProtocol,
                serverGeneration,
                serverGenerationStartedAtMillis,
                location?.directory,
                location?.projectID,
                location?.projectRoot,
                ownedHostDirectory = canonicalDirectory.ifBlank { null },
            )
        }

    override fun getServerVersion(): String? = synchronized(lock) { serverVersion }

    override fun getWireProtocol(): OpenCodeWireProtocol = synchronized(lock) { wireProtocol }

    /**
     * Returns an unsupported version once, so several open panels do not show duplicate warnings.
     */
    override fun consumeUnsupportedServerVersionWarning(): String? =
        synchronized(lock) { warnings.consumeUnsupportedVersion(serverVersion) }

    override fun startFailureMessage(): String? = null

    override fun startFailureDetail(): String? = lastStartFailureDetail

    /** Returns true once when the running server would make the embedded page use permission v2. */
    override fun consumeV2ProtocolWarning(): Boolean =
        synchronized(lock) { warnings.consumeEmbeddedV2(wireProtocol) }

    /**
     * Increments each time a new server process is launched (0 while none was ever started). Lets
     * callers distinguish "the server actually restarted" from mere revalidation of a healthy
     * server, e.g. to run one-shot recovery work per server process.
     */
    override fun getServerGeneration(): Long = synchronized(lock) { serverGeneration }

    /**
     * Wall-clock time the current server generation's process was launched (0 while none was ever
     * started). Anything created after this instant happened on the live server and can therefore
     * not have been interrupted by the previous server's death.
     */
    override fun getServerGenerationStartedAtMillis(): Long =
        synchronized(lock) { serverGenerationStartedAtMillis }

    /** Best-effort, off the EDT, before publishing RUNNING. */
    private fun refreshServerConnection() {
        val target = getConnection() ?: return
        val resolved = OpenCodeServerProtocol.probeServerConnection(target)
        synchronized(lock) {
            if (target.sameProcess(getConnection())) {
                serverVersion = resolved.version
                wireProtocol = resolved.wireProtocol
                location = resolved.location
            }
        }
    }

    /** Installs a hand-assembled server state so tests can exercise [stopServer]. */
    @TestOnly
    fun installTestServerState(
        process: Process? = null,
        url: String? = null,
        password: String? = null,
        checkFuture: ScheduledFuture<*>? = null,
    ) {
        synchronized(lock) {
            allowHealthRestart = true
            serverProcess = process
            serverUrl = url
            serverPassword = password
            rememberBrowserAuth(url = url, password = password)
            checkScheduledFuture = checkFuture
        }
    }

    override fun stopServer(onStopped: () -> Unit) {
        try {
            val callbacks: List<OpenCodeStartCallback>
            val resources =
                synchronized(lock) {
                    startupProgress.finish(startSequence)
                    startSequence++
                    starting = false
                    allowHealthRestart = false
                    callbacks = pendingStarts.toList()
                    pendingStarts.clear()
                    detachServerResources()
                }

            setLifecycleState(OpenCodeServerLifecycleState.STOPPED)
            notifyOpenCodeStartCallbacks(callbacks, success = false)
            // Detach under the caller; kill off the EDT so settings apply never freezes the UI
            // while dispose + process termination run (can take several seconds).
            stopResourcesAsync(resources, onStopped)
        } catch (e: Exception) {
            thisLogger().error("Error stopping OpenCode server: ${e.message}")
            onStopped()
        }
    }

    override fun restartServer(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean,
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    ) {
        val basePath = rememberBasePath(projectBasePath)
        val callback = OpenCodeStartCallback(callbackActive, onStarted, onFailed)
        if (isDisposed()) {
            notifyOpenCodeStartCallbacks(listOf(callback), success = false)
            return
        }
        val resources: ServerResourcesToStop
        val requestedState: OpenCodeServerLifecycleState
        val startId =
            synchronized(lock) {
                pendingStarts.add(callback)
                if (starting) return
                starting = true
                allowHealthRestart = true
                requestedState = lifecycleState.manualStartState()
                resources = detachServerResources()
                beginLaunch()
            }

        setLifecycleState(requestedState)
        // Wait for the previous process to finish stopping before binding a new one (fixed port).
        stopResourcesAsync(resources) {
            // The queued start may have been superseded (stopServer, dispose, another restart)
            // while the previous process was still stopping; a stale start must not launch.
            if (isCurrentStart(startId)) {
                startOpenCodeServer(project.takeUnless { it.isDisposed }, basePath, startId)
            }
        }
    }

    private fun detachServerResources(): ServerResourcesToStop {
        val resources =
            ServerResourcesToStop(
                checkScheduledFuture,
                serverProcess,
                serverProcessDescendants,
                serverUrl,
                serverPassword,
                wireProtocol,
            )
        checkScheduledFuture = null
        serverProcess = null
        serverProcessDescendants = emptyList()
        serverRunning = false
        serverUrl = null
        serverPassword = null
        serverVersion = null
        location = null
        wireProtocol = OpenCodeWireProtocol.UNKNOWN
        consecutiveStartFailures = 0
        nextStartAllowedAtMillis = 0L
        return resources
    }

    private fun stopResources(resources: ServerResourcesToStop) {
        resources.future?.cancel(true)
        disposeServerResources(
            resources.serverUrl,
            resources.serverPassword,
            resources.wireProtocol,
        )
        processTerminator.destroy(resources.process, resources.processDescendants)
    }

    /**
     * Runs [stopResources] off the EDT. Unit tests run it inline so assertions see a finished stop.
     * Stops are serialized on [stopExecutor] so a settings-driven stop and a following restart
     * never race on process kill / fixed-port rebind.
     */
    private fun stopResourcesAsync(resources: ServerResourcesToStop, after: (() -> Unit)? = null) {
        val task = Runnable {
            try {
                stopResources(resources)
            } catch (e: Exception) {
                thisLogger().error("Error stopping OpenCode server resources: ${e.message}")
            } finally {
                try {
                    after?.invoke()
                } catch (e: Exception) {
                    thisLogger()
                        .error("Error after stopping OpenCode server resources: ${e.message}")
                }
            }
        }
        val app = ApplicationManager.getApplication()
        if (app != null && app.isUnitTestMode) {
            task.run()
        } else {
            stopExecutor.execute(task)
        }
    }

    private fun isDisposed(): Boolean = synchronized(lock) { disposed }

    override fun dispose() {
        try {
            val resources =
                synchronized(lock) {
                    disposed = true
                    startSequence++
                    starting = false
                    allowHealthRestart = false
                    authServerUrl = null
                    authServerPassword = null
                    pendingStarts.clear()
                    detachServerResources()
                }
            setLifecycleState(OpenCodeServerLifecycleState.STOPPED)
            // On IDE shutdown wait for the kill (bounded) so we do not orphan the server process.
            val finished = CountDownLatch(1)
            stopExecutor.execute {
                try {
                    stopResources(resources)
                } finally {
                    finished.countDown()
                }
            }
            if (!finished.await(15, TimeUnit.SECONDS)) {
                thisLogger().warn("Timed out waiting for OpenCode server stop during dispose")
            }
        } catch (e: Exception) {
            thisLogger().error("Error disposing OpenCode server manager: ${e.message}")
        }
        globalEventStream.stop()
        scheduler.shutdownNow()
        stopExecutor.shutdownNow()
    }

    private fun startPeriodicCheck() {
        synchronized(lock) {
            if (checkScheduledFuture != null) return

            lastPeriodicCheckMillis = System.currentTimeMillis()
            checkScheduledFuture =
                scheduler.scheduleAtFixedRate(
                    {
                        try {
                            publishResumeFromSuspendIfDetected()
                            checkServerHealth()
                        } catch (e: Exception) {
                            thisLogger().error("Error during periodic check: ${e.message}")
                        }
                    },
                    OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS,
                    OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS,
                    TimeUnit.SECONDS,
                )
        }
        thisLogger().info("Started periodic server health check")
    }

    /**
     * The periodic check runs on a fixed monotonic-clock rate, so an oversized wall-clock gap
     * between two runs means the machine was suspended in between. Listeners use this to recover
     * sessions whose turn the suspend severed; publish before the health check so the signal is not
     * lost when the check ends up restarting the server.
     */
    private fun publishResumeFromSuspendIfDetected() {
        val now = System.currentTimeMillis()
        val previous = lastPeriodicCheckMillis
        lastPeriodicCheckMillis = now
        val gap =
            OpenCodeServerProtocol.detectSuspendGapMillis(
                previous,
                now,
                TimeUnit.SECONDS.toMillis(OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS),
            ) ?: return
        thisLogger()
            .info("Detected resume from a ~${gap / 1000}s system suspend; notifying listeners")
        globalEventStream.reconnectNow()
        try {
            ApplicationManager.getApplication()
                .messageBus
                .syncPublisher(OpenCodeSuspendResumeListener.TOPIC)
                .resumedFromSuspend(lastAliveMillis = previous, resumedAtMillis = now)
        } catch (e: Exception) {
            thisLogger().warn("Could not publish OpenCode suspend-resume event: ${e.message}")
        }
    }

    private fun cancelPeriodicCheck(mayInterruptIfRunning: Boolean = false) {
        val future =
            synchronized(lock) { checkScheduledFuture.also { checkScheduledFuture = null } }
        future?.cancel(mayInterruptIfRunning)
    }

    private fun checkServerHealth() {
        val url = getServerUrl()
        if (url == null || !isHealthRestartAllowed() || checkServerRespondingWithConfirmation(url))
            return

        // Confirmation can sleep for several seconds. Abort if stop/settings/dispose changed
        // the world while we were probing — never resurrect an explicitly stopped server.
        if (getServerUrl() != url || isDisposed() || !isHealthRestartAllowed()) {
            thisLogger()
                .info("Skipping OpenCode health restart; server state changed during confirmation")
            return
        }

        val backoffMillis = remainingStartBackoffMillis()
        if (backoffMillis > 0) {
            thisLogger()
                .warn(
                    "Skipping OpenCode server restart during startup backoff for ${backoffMillis}ms",
                )
            return
        }

        thisLogger().warn("Server is not responding, attempting to restart...")
        val reservation = reserveHealthRestart(url) ?: return
        // Serialize kill + rebind on stopExecutor (same path as restartServer) so health never
        // races a settings stop on a fixed port.
        stopResourcesAsync(reservation.resources) {
            if (isCurrentStart(reservation.startId) && isHealthRestartAllowed()) {
                startOpenCodeServer(null, reservation.basePath, reservation.startId)
            } else if (isCurrentStart(reservation.startId)) {
                finishStart(reservation.startId, success = false)
            }
        }
    }

    /** Caller holds [lock]. A health probe alone keeps the running server's log. */
    private fun beginLaunch(): Long {
        val startId = ++startSequence
        startupProgress.begin(startId)
        serverLogBuffer.expectNewFile(startId)
        return startId
    }

    /** Reserves and publishes a health restart under one lock so stop cannot be overtaken. */
    private fun reserveHealthRestart(url: String): HealthRestartReservation? {
        return synchronized(lock) {
            if (starting || disposed || !allowHealthRestart || serverUrl != url)
                return@synchronized null
            starting = true
            val startId = beginLaunch()
            val resources = detachServerResources()
            // Keep the outer lock through publication. Otherwise stopServer can publish STOPPED
            // between reservation and this call, leaving the final visible state RESTARTING.
            setLifecycleState(OpenCodeServerLifecycleState.RESTARTING)
            HealthRestartReservation(preferredBasePath, startId, resources)
        }
    }

    @TestOnly
    internal fun reserveHealthRestartForTests(url: String): Boolean =
        reserveHealthRestart(url) != null

    private fun isHealthRestartAllowed(): Boolean =
        synchronized(lock) { allowHealthRestart && !disposed }

    private fun startOpenCodeServer(project: Project?, projectBasePath: String?, startId: Long) {
        if (project != null) {
            val task =
                object : Backgroundable(project, "Starting OpenCode server", true) {
                    override fun run(indicator: ProgressIndicator) {
                        runOpenCodeServerStart(project, projectBasePath, startId, indicator)
                    }
                }
            ProgressManager.getInstance().run(task)
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            runOpenCodeServerStart(project, projectBasePath, startId, indicator = null)
        }
    }

    private fun runOpenCodeServerStart(
        project: Project?,
        projectBasePath: String?,
        startId: Long,
        indicator: ProgressIndicator?,
    ) {
        var process: Process? = null
        var capturedDescendants: List<ProcessHandle> = emptyList()
        var executable = OpenCodeSettingsState.DEFAULT_EXECUTABLE
        try {
            if (!isCurrentStart(startId)) return
            lastStartFailureDetail = null
            // View Log is already available during MCP startup. Never show the previous attempt.
            serverLogBuffer.startNewFile(startId = startId)
            if (!waitForIntellijMcpServerIfNeeded(startId)) {
                // MCP wait CANCELLED covers both supersession and thread interrupt. Only the
                // still-current case must finishStart — otherwise starting stays true forever.
                failStartIfCurrent(startId)
                return
            }
            // Last check before actually spawning: a start superseded while queued or waiting
            // (stop, dispose, newer restart) must not launch a process at all — especially on
            // Windows, where the launcher can detach the real server before a post-launch
            // rejection captures its descendants for cleanup.
            if (!isCurrentStart(startId)) return
            if (indicator?.isCanceled == true) {
                failStartIfCurrent(startId)
                return
            }
            val password = OpenCodePasswordStore.getInstance().ensurePasswordBlocking()
            val settings = OpenCodeSettingsState.getInstance()
            indicator?.text = "Starting OpenCode…"
            startupProgress.step(
                startId,
                "Starting OpenCode…",
                startupStageExplanation("Starting OpenCode"),
                SERVER_START_TIMEOUT_MILLIS,
            )
            val port = portArgumentFor(project)
            executable = settings.executablePath()
            // The registry can outlive a workspace symlink. Pin the child to the same real
            // directory we advertise to actions, even if the alias changes during startup.
            val workingDirectory =
                (projectBasePath ?: canonicalDirectory.ifBlank { null })?.let {
                    Path.of(it).toRealPath().toString()
                }
            if (canonicalDirectory.isNotBlank() && workingDirectory != canonicalDirectory) {
                throw IOException(
                    "The OpenCode project directory changed. Select the current folder in This Project and try again.",
                )
            }
            val processBuilder =
                OpenCodeServerProtocol.createProcessBuilder(
                    workingDirectory,
                    password,
                    port,
                    executable,
                    httpProxy = OpenCodeProcessProxyEnvironment.resolveFromSettings(settings),
                    stripInheritedProxy = settings.proxyModeValue() == OpenCodeProxyMode.NONE,
                )
            process = startProcess(processBuilder)

            if (!setStartedProcess(startId, process, password)) {
                processTerminator.destroy(process)
                return
            }

            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val urlLatch = CountDownLatch(1)
            val outputEnded = CountDownLatch(1)
            val logThread =
                Thread(
                    {
                        try {
                            reader.useLines { lines ->
                                lines.forEach { line ->
                                    // Server output goes to the dedicated log file; keep the IDE
                                    // log
                                    // at debug so idea.log does not mirror every server line.
                                    val safeLine = line.replace(password, "[redacted]")
                                    thisLogger().debug(safeLine)
                                    serverLogBuffer.append(safeLine, startId)
                                    startupProgress.output(startId, safeLine)
                                    OpenCodeServerProtocol.parseServerUrl(line)?.let { url ->
                                        if (setServerUrlForStart(startId, url)) {
                                            urlLatch.countDown()
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            thisLogger().info("Stopped reading OpenCode output: ${e.message}")
                            serverLogBuffer.append(
                                "Stopped reading OpenCode output: ${e.message}",
                                startId,
                            )
                        }
                        outputEnded.countDown()
                        if (isCurrentStart(startId)) {
                            thisLogger()
                                .warn(
                                    "OpenCode process output stream ended; triggering immediate health check",
                                )
                            ApplicationManager.getApplication().executeOnPooledThread {
                                if (isCurrentStart(startId)) checkServerHealth()
                            }
                        }
                    },
                    "OpenCode-Output-Reader",
                )
            logThread.isDaemon = true
            logThread.start()

            val startTime = System.currentTimeMillis()

            while (
                isCurrentStart(startId) &&
                    (System.currentTimeMillis() - startTime) < SERVER_START_TIMEOUT_MILLIS
            ) {
                if (indicator?.isCanceled == true) {
                    destroyCurrentProcess()
                    clearServerStateForStart(startId)
                    failStartIfCurrent(startId)
                    return
                }
                urlLatch.await(SERVER_START_POLL_MILLIS, TimeUnit.MILLISECONDS)
                capturedDescendants = captureDescendants(startId, process, capturedDescendants)
                val url = getServerUrl()
                if (url != null && checkServerResponding(url)) {
                    break
                }
                // On Windows a launcher that spawns the server and returns leaves the server
                // holding our output pipe, so its banner may still follow; give up only once that
                // output ended. (Unix JDKs close the pipe when the launched process exits.)
                if (!process.isAlive && url == null && outputEnded.count == 0L) {
                    break
                }
                // Once the latch is open, await() returns immediately; without a pause the
                // loop would hammer failing health checks back-to-back until the timeout.
                if (urlLatch.count == 0L) {
                    Thread.sleep(SERVER_START_POLL_MILLIS)
                }
            }
            capturedDescendants = captureDescendants(startId, process, capturedDescendants)

            if (!isCurrentStart(startId)) {
                processTerminator.destroy(process, capturedDescendants)
                return
            }

            val url = getServerUrl()
            if (url != null && checkServerResponding(url)) {
                thisLogger().info("OpenCode server started successfully at $url")
                refreshServerConnection()
                setServerRunningForStart(startId)
                finishStart(startId, success = true)
            } else {
                // The user's installation or configuration, not the plugin: warn rather than
                // error, which the IDE would offer to send as a Marketplace exception report.
                val exited = !process.isAlive && outputEnded.count == 0L
                val detail =
                    describeStartFailure(executable, url, if (exited) process.exitValue() else null)
                lastStartFailureDetail = detail
                thisLogger().warn("Failed to start OpenCode server: $detail")
                destroyCurrentProcess()
                clearServerStateForStart(startId)
                finishStart(startId, success = false)
            }
        } catch (e: Exception) {
            val current = isCurrentStart(startId)
            when (e) {
                is ControlFlowException,
                is CancellationException -> thisLogger().info("OpenCode server start cancelled")
                is InterruptedException -> {
                    Thread.currentThread().interrupt()
                    thisLogger().info("OpenCode server start interrupted")
                }
                // Typically a missing or non-executable binary.
                is IOException -> {
                    thisLogger().warn("Could not start OpenCode: ${e.message}")
                    if (current) {
                        lastStartFailureDetail =
                            "OpenCode could not be started as \u201C$executable\u201D: ${e.message}"
                    }
                }
                else -> thisLogger().error("Error starting OpenCode server", e)
            }
            if (current) {
                destroyCurrentProcess()
                clearServerStateForStart(startId)
                finishStart(startId, success = false)
            } else {
                processTerminator.destroy(process, capturedDescendants)
            }
        }
    }

    /** Clears [starting] and fails pending callbacks when [startId] is still the active start. */
    private fun failStartIfCurrent(startId: Long) {
        if (isCurrentStart(startId)) {
            finishStart(startId, success = false)
        }
    }

    /**
     * Refreshes the descendant snapshot of the launcher process while it is still alive. On Windows
     * the launcher exits after spawning the real server, so this snapshot is the only handle for
     * stopping the server later; keep the last non-empty snapshot.
     */
    private fun captureDescendants(
        startId: Long,
        process: Process,
        previous: List<ProcessHandle>,
    ): List<ProcessHandle> {
        if (!process.isAlive) return previous
        val snapshot = processTerminator.descendantHandles(process)
        if (snapshot.isEmpty()) return previous
        if (snapshot.map { it.pid() }.toSet() != previous.map { it.pid() }.toSet()) {
            setServerDescendantsForStart(startId, snapshot)
        }
        return snapshot
    }

    private fun waitForIntellijMcpServerIfNeeded(startId: Long): Boolean {
        val initialStatus = IntellijMcpServerStartup.currentStatus()
        if (
            !IntellijMcpServerStartup.shouldWaitFor(
                initialStatus,
                OpenCodeSettingsState.getInstance().waitForIntellijMcpServer,
            )
        ) {
            if (initialStatus.state == IntellijMcpServerStartupState.UNAVAILABLE) {
                thisLogger().warn(initialStatus.message)
            } else {
                thisLogger().info(initialStatus.message)
            }
            return true
        }

        thisLogger().info("Waiting for ${initialStatus.message} before starting OpenCode")
        startupProgress.step(startId, "Waiting for IntelliJ MCP…", startupStageExplanation("MCP"))
        ProgressManager.getGlobalProgressIndicator()?.text = "Waiting for IntelliJ MCP…"
        return when (
            IntellijMcpServerStartup.waitUntilReady(
                stillWaiting = {
                    IntellijMcpServerStartup.shouldWaitFor(
                        IntellijMcpServerStartup.currentStatus(),
                        OpenCodeSettingsState.getInstance().waitForIntellijMcpServer,
                    )
                },
                isStillCurrent = { isCurrentStart(startId) },
            )
        ) {
            IntellijMcpServerWaitResult.READY -> true
            IntellijMcpServerWaitResult.TIMED_OUT -> {
                thisLogger()
                    .warn("Timed out waiting for IntelliJ MCP server; starting OpenCode anyway")
                true
            }
            IntellijMcpServerWaitResult.CANCELLED -> false
        }
    }

    private fun finishStart(startId: Long, success: Boolean) {
        val callbacks =
            synchronized(lock) {
                if (startId != startSequence) return
                starting = false
                startupProgress.finish(startId)
                pendingStarts.toList().also { pendingStarts.clear() }
            }

        setLifecycleState(
            if (success) OpenCodeServerLifecycleState.RUNNING
            else OpenCodeServerLifecycleState.FAILED,
        )

        if (success) {
            recordStartSuccess()
            startPeriodicCheck()
        } else {
            cancelPeriodicCheck()
            recordStartFailure()
        }

        notifyOpenCodeStartCallbacks(callbacks, success)
    }

    private fun rememberBasePath(projectBasePath: String?): String? {
        val pinned = canonicalDirectory.ifBlank { null }
        return synchronized(lock) {
            if (!projectBasePath.isNullOrBlank()) {
                preferredBasePath = projectBasePath
            }
            projectBasePath?.ifBlank { null } ?: preferredBasePath ?: pinned
        }
    }

    private fun portArgumentFor(project: Project?): String {
        if (project != null && !project.isDisposed) {
            val settings = OpenCodeProjectSettingsState.getInstance(project)
            lastPortArgument =
                SbxLaunchSpec.portArgument(
                    settings.effectiveProjectDirectory(project.basePath),
                    settings.portArgument(),
                )
        }
        return lastPortArgument
    }

    /**
     * Probes the server once and, on failure, confirms with slower retries before declaring it
     * dead. Right after the machine resumes from sleep a healthy server can need several seconds to
     * answer again; a single 2s probe here used to restart it spuriously, killing sessions that
     * would have survived the sleep untouched. A genuinely dead server fails each probe fast
     * (connection refused), so this only adds the inter-probe delays to real recoveries.
     */
    private fun checkServerRespondingWithConfirmation(serverUrl: String): Boolean {
        if (checkServerResponding(serverUrl)) return true
        repeat(OpenCodeServerProtocol.HEALTH_CHECK_CONFIRMATION_ATTEMPTS) { attempt ->
            try {
                Thread.sleep(OpenCodeServerProtocol.HEALTH_CHECK_CONFIRMATION_DELAY_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            thisLogger().info("Confirming failed OpenCode health check (attempt ${attempt + 1})")
            if (
                checkServerResponding(
                    serverUrl,
                    connectTimeoutMillis =
                        OpenCodeServerProtocol.HEALTH_CHECK_CONFIRMATION_TIMEOUT_MILLIS,
                    readTimeoutMillis =
                        OpenCodeServerProtocol.HEALTH_CHECK_CONFIRMATION_TIMEOUT_MILLIS,
                )
            ) {
                return true
            }
        }
        return false
    }

    private fun checkServerResponding(
        serverUrl: String,
        connectTimeoutMillis: Int = 2000,
        readTimeoutMillis: Int = 2000,
    ): Boolean {
        val password = getServerPassword()
        if (password.isNullOrBlank()) {
            thisLogger()
                .info("OpenCode health check skipped because no server password is available")
            return false
        }
        val responding =
            OpenCodeServerProtocol.checkServerResponding(
                serverUrl,
                OpenCodeServerProtocol.buildBasicAuthHeader(password),
                connectTimeoutMillis,
                readTimeoutMillis,
            )
        val processAlive = getServerProcess()?.isAlive == true
        if (responding && !processAlive) {
            // Normal steady state on Windows, where the launcher exits after spawning the
            // real server - log once per start instead of on every periodic health check.
            val firstNotice =
                synchronized(lock) {
                    (!launcherExitNoticeLogged).also { launcherExitNoticeLogged = true }
                }
            if (firstNotice) {
                thisLogger()
                    .info(
                        "OpenCode server is responding although the tracked launcher process has exited",
                    )
            }
        } else if (!responding) {
            val reason =
                if (processAlive) "server did not respond" else "tracked process is not alive"
            thisLogger().info("OpenCode health check failed for $serverUrl ($reason)")
        }
        return responding
    }

    private fun remainingStartBackoffMillis(nowMillis: Long = System.currentTimeMillis()): Long {
        return synchronized(lock) { (nextStartAllowedAtMillis - nowMillis).coerceAtLeast(0L) }
    }

    private fun recordStartSuccess() {
        synchronized(lock) {
            consecutiveStartFailures = 0
            nextStartAllowedAtMillis = 0L
        }
    }

    private fun recordStartFailure(nowMillis: Long = System.currentTimeMillis()) {
        val delayMillis =
            synchronized(lock) {
                consecutiveStartFailures += 1
                OpenCodeServerProtocol.startFailureBackoffMillis(consecutiveStartFailures).also {
                    delay ->
                    nextStartAllowedAtMillis = nowMillis + delay
                }
            }
        thisLogger()
            .warn("OpenCode server start failed; next automatic start allowed in ${delayMillis}ms")
    }

    private fun destroyCurrentProcess() {
        val resources =
            synchronized(lock) {
                val detached =
                    ServerResourcesToStop(
                        future = null,
                        process = serverProcess,
                        processDescendants = serverProcessDescendants,
                        serverUrl = serverUrl,
                        serverPassword = serverPassword,
                        wireProtocol = wireProtocol,
                    )
                serverProcess = null
                serverProcessDescendants = emptyList()
                serverUrl = null
                serverPassword = null
                serverVersion = null
                location = null
                wireProtocol = OpenCodeWireProtocol.UNKNOWN
                detached
            }
        stopResources(resources)
    }

    private fun disposeServerResources(
        serverUrl: String?,
        password: String?,
        wireProtocol: OpenCodeWireProtocol,
    ) {
        // Dispose via HTTP whenever credentials remain — do not require the launcher process
        // to still be alive (normal steady state on Windows after the launcher exits).
        if (serverUrl.isNullOrBlank() || password.isNullOrBlank()) return
        val disposed =
            OpenCodeServerProtocol.disposeServer(
                serverUrl,
                OpenCodeServerProtocol.buildBasicAuthHeader(password),
                wireProtocol = wireProtocol,
            )
        if (disposed) {
            thisLogger().info("Disposed OpenCode server resources before stopping process")
        } else {
            thisLogger()
                .warn("Could not dispose OpenCode server resources gracefully; terminating process")
        }
    }

    private fun setStartedProcess(startId: Long, process: Process, password: String): Boolean {
        return synchronized(lock) {
            if (startId != startSequence) return@synchronized false
            serverProcess = process
            serverProcessDescendants = emptyList()
            serverUrl = null
            serverPassword = password
            rememberBrowserAuth(password = password)
            serverGeneration++
            serverGenerationStartedAtMillis = System.currentTimeMillis()
            launcherExitNoticeLogged = false
            true
        }
    }

    private fun setServerDescendantsForStart(startId: Long, descendants: List<ProcessHandle>) {
        synchronized(lock) {
            if (startId != startSequence) return
            serverProcessDescendants = descendants
        }
    }

    private fun setServerUrlForStart(startId: Long, url: String): Boolean {
        return synchronized(lock) {
            if (startId != startSequence) return@synchronized false
            serverUrl = url
            rememberBrowserAuth(url = url)
            true
        }
    }

    private fun setServerRunningForStart(startId: Long) {
        synchronized(lock) {
            if (startId == startSequence) {
                serverRunning = true
            }
        }
    }

    private fun isCurrentStart(startId: Long): Boolean {
        return synchronized(lock) { startId == startSequence }
    }

    private fun clearServerStateForStart(startId: Long) {
        synchronized(lock) {
            if (startId != startSequence) return
            serverRunning = false
            serverUrl = null
            serverPassword = null
            serverVersion = null
            location = null
            wireProtocol = OpenCodeWireProtocol.UNKNOWN
            serverProcessDescendants = emptyList()
        }
    }

    /** Caller holds [lock]. Live URL/password may be nulled on stop; this snapshot must not. */
    private fun rememberBrowserAuth(url: String? = null, password: String? = null) {
        if (!url.isNullOrBlank()) authServerUrl = url
        if (!password.isNullOrBlank()) authServerPassword = password
    }

    private fun setLifecycleState(state: OpenCodeServerLifecycleState) {
        val changed =
            synchronized(lock) {
                if (lifecycleState == state) {
                    false
                } else {
                    lifecycleState = state
                    true
                }
            }
        if (changed) {
            updateGlobalEventStream(state)
            try {
                ApplicationManager.getApplication()
                    .messageBus
                    .syncPublisher(OpenCodeServerLifecycleListener.TOPIC)
                    .stateChanged(state, backendId)
            } catch (e: Exception) {
                thisLogger()
                    .warn(
                        "Could not publish OpenCode server lifecycle state ${state.name}: ${e.message}",
                    )
            }
        }
    }

    /**
     * Keeps the JVM-side `/global/event` reader in lockstep with the server lifecycle: one stream
     * while the server runs, none otherwise. Restarts route through a non-RUNNING state first, so a
     * new server process always gets a fresh stream with fresh credentials.
     */
    private fun updateGlobalEventStream(state: OpenCodeServerLifecycleState) {
        if (state != OpenCodeServerLifecycleState.RUNNING) {
            globalEventStream.stop()
            return
        }
        val url = getServerUrl()
        val password = getServerPassword()
        if (url != null && !password.isNullOrBlank()) {
            globalEventStream.start(
                url,
                OpenCodeServerProtocol.buildBasicAuthHeader(password),
                backendId,
                getWireProtocol(),
                canonicalDirectory,
            )
        }
    }
}
