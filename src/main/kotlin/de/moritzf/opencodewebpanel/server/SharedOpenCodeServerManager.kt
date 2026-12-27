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

    override val backendId: String = OpenCodeServerBackend.nativeBackendId(canonicalDirectory)

    private val lock = Any()
    // Workers only. Stop must wait for a child still inside ProcessBuilder.start(), but the
    // caller (often the EDT) must be able to cancel that start immediately. Never take this
    // lock while holding the lifecycle lock.
    private val processLock = Any()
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
    private var browserAuth: OpenCodeBrowserAuth? = null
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
        val existing: OpenCodeServerConnection
        val startId: Long
        synchronized(lock) {
            if (disposed) {
                notifyOpenCodeStartCallbacks(listOf(callback), success = false)
                return
            }
            pendingStarts.add(callback)
            if (starting) return
            starting = true
            allowHealthRestart = true
            existing =
                getConnection()
                    ?: run {
                        enqueueLaunch(project, basePath, beginLaunch(), preserveBackoff = true)
                        setLifecycleState(OpenCodeServerLifecycleState.STARTING)
                        return
                    }
            startId = ++startSequence
            startupProgress.begin(startId)
            // Keep RUNNING while merely validating a healthy server; flipping to STARTING here
            // would flash the status strip in every open panel on each tool-window load.
            if (lifecycleState != OpenCodeServerLifecycleState.RUNNING) {
                setLifecycleState(OpenCodeServerLifecycleState.STARTING)
            }
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            validateExistingServerOrStart(project, basePath, existing, startId)
        }
    }

    /**
     * Caller holds [lock]. Reserve the queue position before publishing to synchronous listeners.
     */
    private fun enqueueLaunch(
        project: Project?,
        basePath: String?,
        startId: Long,
        preserveBackoff: Boolean = false,
    ) {
        stopResourcesAsync(detachServerResources(preserveBackoff)) {
            if (!isCurrentStart(startId)) return@stopResourcesAsync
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
                synchronized(lock) {
                    if (startId != startSequence) return@stopResourcesAsync
                    scheduler.schedule(
                        {
                            if (isCurrentStart(startId)) {
                                startOpenCodeServer(
                                    project?.takeUnless { it.isDisposed },
                                    basePath,
                                    startId,
                                )
                            }
                        },
                        backoffMillis,
                        TimeUnit.MILLISECONDS,
                    )
                }
                return@stopResourcesAsync
            }
            startOpenCodeServer(project?.takeUnless { it.isDisposed }, basePath, startId)
        }
    }

    private fun validateExistingServerOrStart(
        project: Project,
        projectBasePath: String?,
        existing: OpenCodeServerConnection,
        startId: Long,
    ) {
        if (!isCurrentStart(startId)) return
        if (checkServerRespondingWithConfirmation(existing)) {
            if (!isCurrentStart(startId)) return
            if (existing.needsLocation) recoverLocation(existing)
            else if (existing.version == null) {
                val resolved = OpenCodeServerProtocol.probeServerConnection(existing)
                publishServerConnection(startId, resolved)
            }
            finishStart(startId, success = existing.sameProcess(getConnection()))
            return
        }
        synchronized(lock) {
            if (startId != startSequence) return
            serverLogBuffer.expectNewFile(startId)
            enqueueLaunch(project, projectBasePath, startId)
            setLifecycleState(OpenCodeServerLifecycleState.RESTARTING)
        }
    }

    fun isServerRunning(): Boolean = synchronized(lock) { serverRunning }

    override fun getBrowserAuth() = synchronized(lock) { browserAuth }

    /**
     * Verifies right now that the server responds. If it does, [onHealthy] runs on the EDT so the
     * caller can reload its page; otherwise the regular health-check recovery (restart with
     * backoff) is triggered immediately instead of waiting for the next periodic check.
     */
    override fun verifyServerNow(callbackActive: () -> Boolean, onHealthy: () -> Unit) {
        val target = getConnection() ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            // A successful confirmation after a transient miss must wake the waiting page too.
            try {
                if (!checkServerResponding(target) && !checkServerHealth(target))
                    return@executeOnPooledThread
            } catch (e: Exception) {
                thisLogger()
                    .warn("OpenCode health check after browser failure failed: ${e.message}")
                return@executeOnPooledThread
            }
            if (target.needsLocation) recoverLocation(target)
            ApplicationManager.getApplication().invokeLater {
                if (callbackActive() && target.sameProcess(getConnection())) onHealthy()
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

    override fun getServerUrl(): String? = getConnection()?.url

    override fun getServerPassword(): String? = getConnection()?.password

    override fun getConnection(): OpenCodeServerConnection? =
        synchronized(lock) { if (serverRunning) processConnection() else null }

    /** Startup probes the listen address before the panel may use it. */
    private fun processConnection(): OpenCodeServerConnection? =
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

    override fun getServerVersion(): String? = getConnection()?.version

    override fun getWireProtocol(): OpenCodeWireProtocol =
        getConnection()?.wireProtocol ?: OpenCodeWireProtocol.UNKNOWN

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

    override fun recoverLocation(target: OpenCodeServerConnection) {
        if (target != getConnection()) return
        val resolved = target.fetchMissingLocation() ?: return
        synchronized(lock) { if (target == getConnection()) location = resolved }
    }

    private fun publishServerConnection(startId: Long, resolved: OpenCodeServerConnection) {
        synchronized(lock) {
            if (startId == startSequence && resolved.sameProcess(processConnection())) {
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
            browserAuth =
                if (!url.isNullOrBlank() && !password.isNullOrBlank())
                    OpenCodeBrowserAuth(url, password)
                else null
            checkScheduledFuture = checkFuture
        }
    }

    override fun stopServer(onStopped: () -> Unit) {
        synchronized(lock) {
            if (disposed) {
                onStopped()
                return
            }
            startupProgress.finish(startSequence)
            startSequence++
            starting = false
            allowHealthRestart = false
            val callbacks = pendingStarts.toList().also { pendingStarts.clear() }
            // A STOPPED subscriber can immediately request another Start or Stop.
            stopResourcesAsync(detachServerResources()) {
                // Empty cleanup can finish during STOPPED publication. Wait for synchronous
                // listeners before Settings rechecks the project, then run outside the lock.
                synchronized(lock) {}
                onStopped()
            }
            setLifecycleState(OpenCodeServerLifecycleState.STOPPED)
            notifyOpenCodeStartCallbacks(callbacks, success = false)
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
        synchronized(lock) {
            if (disposed) {
                notifyOpenCodeStartCallbacks(listOf(callback), success = false)
                return
            }
            pendingStarts.add(callback)
            if (starting) return
            starting = true
            allowHealthRestart = true
            val requestedState = lifecycleState.manualStartState()
            enqueueLaunch(project, basePath, beginLaunch())
            setLifecycleState(requestedState)
        }
    }

    private fun detachServerResources(preserveBackoff: Boolean = false): ServerResourcesToStop {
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
        if (!preserveBackoff) {
            consecutiveStartFailures = 0
            nextStartAllowedAtMillis = 0L
        }
        return resources
    }

    private fun stopResources(resources: ServerResourcesToStop) =
        synchronized(processLock) {
            resources.future?.cancel(true)
            try {
                disposeServerResources(
                    resources.serverUrl,
                    resources.serverPassword,
                    resources.wireProtocol,
                )
            } finally {
                processTerminator.destroy(resources.process, resources.processDescendants)
            }
        }

    /** Submit under [lock]; only the serial worker may wait for process creation or termination. */
    private fun stopResourcesAsync(resources: ServerResourcesToStop, after: () -> Unit = {}) {
        stopExecutor.execute {
            try {
                stopResources(resources)
            } catch (e: Exception) {
                thisLogger().error("Error stopping OpenCode server resources: ${e.message}")
            } finally {
                try {
                    after()
                } catch (e: Exception) {
                    thisLogger()
                        .error("Error after stopping OpenCode server resources: ${e.message}")
                }
            }
        }
    }

    override fun dispose() {
        try {
            synchronized(lock) {
                if (disposed) return
                disposed = true
                startSequence++
                starting = false
                allowHealthRestart = false
                browserAuth = null
                pendingStarts.clear()
                stopResourcesAsync(detachServerResources())
                stopExecutor.shutdown()
                setLifecycleState(OpenCodeServerLifecycleState.STOPPED)
            }
            // Leave a slow cleanup queued even after the bounded shutdown wait expires.
            if (!stopExecutor.awaitTermination(15, TimeUnit.SECONDS)) {
                thisLogger().warn("Timed out waiting for OpenCode server stop during dispose")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            thisLogger().error("Error disposing OpenCode server manager: ${e.message}")
        }
        globalEventStream.stop()
        scheduler.shutdownNow()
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

    private fun checkServerHealth(target: OpenCodeServerConnection? = getConnection()): Boolean {
        if (target == null || !isHealthRestartAllowed() || !target.sameProcess(getConnection()))
            return false
        if (checkServerRespondingWithConfirmation(target)) return true

        // Confirmation can sleep for several seconds. Abort if stop/settings/dispose changed
        // the world while we were probing — never resurrect an explicitly stopped server.
        if (!target.sameProcess(getConnection()) || !isHealthRestartAllowed()) {
            thisLogger()
                .info("Skipping OpenCode health restart; server state changed during confirmation")
            return false
        }

        val backoffMillis = remainingStartBackoffMillis()
        if (backoffMillis > 0) {
            thisLogger()
                .warn(
                    "Skipping OpenCode server restart during startup backoff for ${backoffMillis}ms",
                )
            return false
        }

        thisLogger().warn("Server is not responding, attempting to restart...")
        restartUnresponsiveServer(target)
        return false
    }

    /** Caller holds [lock]. A health probe alone keeps the running server's log. */
    private fun beginLaunch(): Long {
        val startId = ++startSequence
        startupProgress.begin(startId)
        serverLogBuffer.expectNewFile(startId)
        return startId
    }

    /** Reserves and publishes a health restart under one lock so stop cannot be overtaken. */
    internal fun restartUnresponsiveServer(target: OpenCodeServerConnection): Boolean =
        synchronized(lock) {
            if (starting || disposed || !allowHealthRestart || !target.sameProcess(getConnection()))
                return@synchronized false
            starting = true
            enqueueLaunch(null, preferredBasePath, beginLaunch())
            setLifecycleState(OpenCodeServerLifecycleState.RESTARTING)
            true
        }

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
            // ProgressManager can run the task synchronously and finish it on the EDT. Never
            // occupy the stop queue while waiting for MCP, a listen banner or a Location.
            ApplicationManager.getApplication().executeOnPooledThread {
                if (isCurrentStart(startId)) ProgressManager.getInstance().run(task)
            }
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
        var capturedDescendants: List<ProcessHandle> = emptyList()
        var executable = OpenCodeSettingsState.DEFAULT_EXECUTABLE
        try {
            synchronized(lock) {
                if (startId != startSequence) return
                lastStartFailureDetail = null
            }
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
            val port = portArgumentFor(project, workingDirectory)
            if (!isCurrentStart(startId)) return
            val processBuilder =
                OpenCodeServerProtocol.createProcessBuilder(
                    workingDirectory,
                    password,
                    port,
                    executable,
                    httpProxy = OpenCodeProcessProxyEnvironment.resolveFromSettings(settings),
                    stripInheritedProxy = settings.proxyModeValue() == OpenCodeProxyMode.NONE,
                )
            val process =
                synchronized(processLock) {
                    if (!isCurrentStart(startId)) return
                    val child = startProcess(processBuilder)
                    // A concurrent Stop detached the old state without waiting for startProcess.
                    // Its worker cannot pass processLock until this late child has been terminated.
                    if (!setStartedProcess(startId, child, password)) {
                        processTerminator.destroy(child)
                        return
                    }
                    child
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
                                    if (urlLatch.count > 0) {
                                        OpenCodeServerProtocol.parseServerUrl(line)?.let { url ->
                                            if (setServerUrlForStart(startId, url))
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
                    failStartIfCurrent(startId)
                    return
                }
                urlLatch.await(SERVER_START_POLL_MILLIS, TimeUnit.MILLISECONDS)
                capturedDescendants = captureDescendants(startId, process, capturedDescendants)
                val target = processConnection()
                if (target != null && checkServerResponding(target)) {
                    break
                }
                // On Windows a launcher that spawns the server and returns leaves the server
                // holding our output pipe, so its banner may still follow; give up only once that
                // output ended. (Unix JDKs close the pipe when the launched process exits.)
                if (!process.isAlive && target == null && outputEnded.count == 0L) {
                    break
                }
                // Once the latch is open, await() returns immediately; without a pause the
                // loop would hammer failing health checks back-to-back until the timeout.
                if (urlLatch.count == 0L) {
                    Thread.sleep(SERVER_START_POLL_MILLIS)
                }
            }
            captureDescendants(startId, process, capturedDescendants)
            // Once published, cleanup belongs exclusively to the stop queue.
            if (!isCurrentStart(startId)) return

            val target = processConnection()
            if (target != null && checkServerResponding(target)) {
                fun checkLaunchSettings() {
                    if (!isCurrentStart(startId) || indicator?.isCanceled == true)
                        throw CancellationException()
                    if (portArgumentFor(project, workingDirectory) != port)
                        throw IOException(
                            "The project runtime or port changed. Check This Project and try again.",
                        )
                }
                checkLaunchSettings()
                val stage = "Loading project configuration…"
                startupProgress.step(startId, stage, startupStageExplanation(stage))
                indicator?.text = stage
                val resolved = OpenCodeServerProtocol.probeServerConnection(target)
                checkLaunchSettings()
                publishServerConnection(startId, resolved)
                thisLogger().info("OpenCode server started successfully at ${target.url}")
                finishStart(startId, success = target.sameProcess(processConnection()))
            } else {
                // The user's installation or configuration, not the plugin: warn rather than
                // error, which the IDE would offer to send as a Marketplace exception report.
                val url = target?.url
                val exited = !process.isAlive && outputEnded.count == 0L
                if (exited && url == null) {
                    port.toIntOrNull()?.let { startupProgress.failedBind(startId, it) }
                }
                val detail =
                    describeStartFailure(executable, url, if (exited) process.exitValue() else null)
                thisLogger().warn("Failed to start OpenCode server: $detail")
                failStartIfCurrent(startId, detail)
            }
        } catch (e: Exception) {
            var detail: String? = null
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
                    detail =
                        "OpenCode could not be started as \u201C$executable\u201D: ${e.message}"
                }
                else -> thisLogger().error("Error starting OpenCode server", e)
            }
            failStartIfCurrent(startId, detail)
        }
    }

    /** A settings stop or a new attempt must also wait for failed-launch cleanup. */
    private fun failStartIfCurrent(startId: Long, detail: String? = null) {
        synchronized(lock) {
            if (startId != startSequence) return
            lastStartFailureDetail = detail
            stopResourcesAsync(detachServerResources(preserveBackoff = true)) {
                finishStart(startId, success = false)
            }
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
        val target: OpenCodeServerConnection?
        val callbacks =
            synchronized(lock) {
                if (startId != startSequence) return
                starting = false
                serverRunning = success
                startupProgress.finish(startId)
                val completed = pendingStarts.toList().also { pendingStarts.clear() }
                target = getConnection()
                if (success) {
                    if (target != null)
                        browserAuth = OpenCodeBrowserAuth(target.browserUrl, target.password)
                    recordStartSuccess()
                    startPeriodicCheck()
                } else {
                    cancelPeriodicCheck()
                    recordStartFailure()
                }
                // Stop must not publish STOPPED between the attempt check and RUNNING.
                setLifecycleState(
                    if (success) OpenCodeServerLifecycleState.RUNNING
                    else OpenCodeServerLifecycleState.FAILED,
                )
                completed
            }
        notifyOpenCodeStartCallbacks(
            callbacks,
            success,
            stillRunning = { target?.sameProcess(getConnection()) == true },
        )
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

    private fun portArgumentFor(project: Project?, directory: String?): String {
        if (project != null && !project.isDisposed) {
            lastPortArgument = OpenCodeProjectSettingsState.getInstance(project).portArgument()
        }
        return SbxLaunchSpec.hostPortArgument(directory, lastPortArgument)
            ?: throw IOException(
                "The project no longer uses the Host CLI. Check the runtime in This Project and try again.",
            )
    }

    /**
     * Probes the server once and, on failure, confirms with slower retries before declaring it
     * dead. Right after the machine resumes from sleep a healthy server can need several seconds to
     * answer again; a single 2s probe here used to restart it spuriously, killing sessions that
     * would have survived the sleep untouched. A genuinely dead server fails each probe fast
     * (connection refused), so this only adds the inter-probe delays to real recoveries.
     */
    private fun checkServerRespondingWithConfirmation(target: OpenCodeServerConnection): Boolean {
        if (checkServerResponding(target)) return true
        repeat(OpenCodeServerProtocol.HEALTH_CHECK_CONFIRMATION_ATTEMPTS) { attempt ->
            if (!target.sameProcess(getConnection())) return false
            try {
                Thread.sleep(OpenCodeServerProtocol.HEALTH_CHECK_CONFIRMATION_DELAY_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            thisLogger().info("Confirming failed OpenCode health check (attempt ${attempt + 1})")
            if (
                checkServerResponding(
                    target,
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
        target: OpenCodeServerConnection,
        connectTimeoutMillis: Int = 2000,
        readTimeoutMillis: Int = 2000,
    ): Boolean {
        if (target.password.isBlank() || !target.sameProcess(processConnection())) return false
        val responding =
            OpenCodeServerProtocol.checkServerResponding(
                target.url,
                OpenCodeServerProtocol.buildBasicAuthHeader(target.password),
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
            thisLogger().info("OpenCode health check failed for ${target.url} ($reason)")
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
            serverGeneration++
            serverGenerationStartedAtMillis = System.currentTimeMillis()
            launcherExitNoticeLogged = false
            true
        }
    }

    private fun setServerDescendantsForStart(startId: Long, descendants: List<ProcessHandle>) {
        synchronized(lock) {
            if (startId != startSequence || serverProcess == null) return
            serverProcessDescendants = descendants
        }
    }

    private fun setServerUrlForStart(startId: Long, url: String): Boolean {
        return synchronized(lock) {
            if (startId != startSequence || serverProcess == null) return@synchronized false
            serverUrl = url
            true
        }
    }

    private fun isCurrentStart(startId: Long): Boolean {
        return synchronized(lock) { startId == startSequence }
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
        val connection = getConnection() ?: return
        if (connection.password.isBlank()) return
        globalEventStream.start(
            connection.url,
            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
            backendId,
            connection.wireProtocol,
            canonicalDirectory,
        )
    }
}
