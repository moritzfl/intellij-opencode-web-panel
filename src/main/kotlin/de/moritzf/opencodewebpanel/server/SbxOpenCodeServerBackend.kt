package de.moritzf.opencodewebpanel.server

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task.Backgroundable
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.EdtInvocationManager
import de.moritzf.opencodewebpanel.configuration.OpenCodePasswordStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture

internal class SbxCommandFailure(
    val stage: String,
    exitCode: Int,
    val output: String,
    /**
     * False for OpenCode's own output, whose provider errors must not read as an sbx login problem.
     */
    val fromSbx: Boolean = true,
) : Exception(if (exitCode > 0) "$stage failed (exit $exitCode)." else "$stage failed.")

/** A kit that widens the sandbox's permissions; only a new sandbox can grant it without a TTY. */
internal class SbxKitNeedsRecreate(ref: String) :
    Exception(
        "kit $ref requests new permissions, which sbx approves for an existing sandbox only in a terminal",
    )

internal fun checkSbxServeAlive(process: Process, output: () -> String) {
    if (!process.isAlive) {
        throw SbxCommandFailure(
            "OpenCode serve exited before health",
            process.exitValue(),
            output(),
            fromSbx = false,
        )
    }
}

internal fun healthyPublishedSandboxUrl(
    ports: List<SbxPortMapping>,
    desiredHostPort: Int?,
    password: String,
    responding: (serverUrl: String, basicAuthHeader: String) -> Boolean = { url, auth ->
        OpenCodeServerProtocol.checkServerResponding(url, auth)
    },
): String? {
    val auth = OpenCodeServerProtocol.buildBasicAuthHeader(password)
    for (port in SbxCli.publishedHostPorts(ports, desiredHostPort = desiredHostPort)) {
        val url = OpenCodeServerProtocol.publishedSandboxUrl(port)
        if (OpenCodeServerProtocol.isLoopbackServerUrl(url) && responding(url, auth)) return url
    }
    return null
}

internal enum class SbxFailureKind {
    NONE,
    SBX_NOT_FOUND,
    SBX_TOO_OLD,
    NOT_AUTHENTICATED,
    UNSUPPORTED_OS,
    POLICY_UNINITIALIZED,
    POLICY_CHECK_FAILED,
    FOREIGN_SANDBOX,
    SERVE_UNHEALTHY,
    COMMAND_FAILED,
    UPGRADE_FAILED,
    CANCELLED,
    UNTRUSTED_PROJECT,
    EXPOSURE_UNCONFIRMED,
    RECREATE_REQUIRED,
}

internal data class SbxSandboxConflict(
    val name: String,
    val id: String,
    val canAdopt: Boolean,
    val canReplace: Boolean,
    val previousRecord: SbxSandboxRecord?,
)

internal enum class SbxConflictResolution {
    ADOPT,
    DELETE_AND_REPLACE,
}

internal enum class SbxSandboxAction {
    UPGRADE,
    RESET,
}

/** Everything the user reviewed before authorizing a change to an existing VM. */
internal data class SbxSandboxTarget(
    val backend: SbxOpenCodeServerBackend,
    val destination: SbxLaunchSpecSnapshot,
    val record: SbxSandboxRecord,
) {
    val spec = requireNotNull(destination.spec?.takeIf { it.useSandbox })
    val canUpgrade: Boolean
        get() = backend.canUpgrade(spec, record)
}

private fun defaultSandboxTrustCheck(project: Project?, directory: String): Boolean = runCatching {
    if (project != null && !project.isDisposed) {
        TrustedProjects.isProjectTrusted(project)
    } else {
        TrustedProjects.isProjectTrusted(Path.of(directory))
    }
}
    .getOrDefault(false)

internal class SbxOpenCodeServerBackend(
    private val canonicalDirectory: String,
    private val commandRunner: SbxCommandRunner = SbxProcessRunner,
    private val recordStore: () -> SbxSandboxRecordStore = { SbxSandboxRecordStore.getInstance() },
    private val lifecycleExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OpenCode-Sbx-Lifecycle").apply { isDaemon = true }
    },
    private val trustCheck: (Project?, String) -> Boolean = ::defaultSandboxTrustCheck,
    private val projectDirectory: (Project) -> String? = { project ->
        if (project.isDisposed) null
        else
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath)
    },
    private val serverLogBuffer: OpenCodeServerLogBuffer = OpenCodeServerLogBuffer(),
    private val startProcess: (ProcessBuilder) -> Process = ProcessBuilder::start,
    private val intellijMcpStatus: () -> IntellijMcpServerStartupStatus =
        IntellijMcpServerStartup::currentStatus,
    private val hostConfigDir: Path = SbxOpencodeConfigOverlay.hostConfigDir(),
) : OpenCodeServerBackend {

    override val backendId: String = "sbx:${SbxCli.sandboxName(canonicalDirectory)}"
    override val offersHostPortControls: Boolean = true

    private val lock = Any()
    private val pendingStarts = mutableListOf<OpenCodeStartCallback>()
    private var startSequence = 0L
    // Opening another panel revalidates the running serve. Only a new Apply, Stop or restart
    // supersedes a live change. Settings can observe completion even after reopening the page.
    @Volatile
    var pendingLiveSettings: CompletionStage<Unit>? = null
        private set

    private var starting = false
    private var disposed = false
    private var allowHealthRestart = true
    private var lifecycleState = OpenCodeServerLifecycleState.STOPPED
    private var serverProcess: Process? = null
    // The project record can be replaced while a health or Location request is in flight.
    private var serveSandboxId: String? = null
    private var serverUrl: String? = null
    private var serverPassword: String? = null

    private var browserAuth: OpenCodeBrowserAuth? = null
    private var serverVersion: String? = null
    private var location: OpenCodeServerProtocol.ServerLocation? = null
    private val warnings = OpenCodeBackendWarnings()
    private var wireProtocol = OpenCodeWireProtocol.UNKNOWN
    private var serverGeneration = 0L
    private var serverGenerationStartedAtMillis = 0L
    private var lastFailure = SbxFailureKind.NONE
    private var lastFailureDetails: String? = null
    private var startupStage: String? = null
    private var unsupportedSbxVersion: String? = null
    private var lastRecovery: OpenCodeRecoveryNotice? = null
    // A retry invalidates the card's actions immediately, but only a verified inventory or
    // successful resolution can make the old ownership record trustworthy again.
    private var unverifiedSandboxName: String? = null
    private var lastForeignSandbox: SbxSandboxConflict? = null
    private var pendingCreateStaleReasons: List<String> = emptyList()
    private var warnedCreateSnapshot: String? = null
    private var pendingExposure: SbxExposure? = null
    private var pendingRecreateReasons: List<String> = emptyList()

    /** Indicator of the running start; cancelling it stops the current sbx command. */
    private var activeIndicator: ProgressIndicator? = null

    private var checkScheduledFuture: ScheduledFuture<*>? = null
    private val globalEventStream = OpenCodeGlobalEventStream()
    private val processTerminator = OpenCodeProcessTerminator()
    private val startupProgress = OpenCodeStartupProgressTracker()
    private val mcpNetwork =
        SbxMcpNetworkAccess(
            commandRunner,
            { recordStore().recordFor(canonicalDirectory) },
        ) { message ->
            serverLogBuffer.append(message)
            thisLogger().warn(message)
            val app = ApplicationManager.getApplication()
            if (!app.isDisposed && !app.isUnitTestMode) {
                app.invokeLater {
                    Notification(
                            OpenCodeServerProtocol.NOTIFICATION_GROUP_ID,
                            "Review sandbox access to IntelliJ MCP",
                            message,
                            NotificationType.WARNING,
                        )
                        .notify(null)
                }
            }
        }

    override fun getStartupProgress(): OpenCodeStartupProgress? = startupProgress.snapshot()

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "OpenCode-Sbx-Checker").apply { isDaemon = true }
    }

    fun lastFailure(): SbxFailureKind = synchronized(lock) { lastFailure }

    fun foreignSandbox(): SbxSandboxConflict? = synchronized(lock) { lastForeignSandbox }

    fun hasSandboxConflict(): Boolean = synchronized(lock) { unverifiedSandboxName != null }

    /** Read on a worker. An invalid spec still selects this backend for diagnostics. */
    fun managementTarget(project: Project): SbxSandboxTarget? {
        val record = recordStore().recordFor(canonicalDirectory) ?: return null
        if (!canManageSandbox()) return null
        val destination = SbxLaunchSpecSnapshot.read(projectDirectory(project)) ?: return null
        if (destination.directory != canonicalDirectory || destination.spec?.useSandbox != true)
            return null
        return SbxSandboxTarget(this, destination, record)
    }

    private fun canManageSandbox() =
        synchronized(lock) {
            !disposed &&
                !starting &&
                !lifecycleState.starting &&
                pendingLiveSettings == null &&
                unverifiedSandboxName == null
        }

    /** A different Docker kit needs a new VM. An in-place upgrade cannot switch kits. */
    fun canUpgrade(spec: SbxLaunchSpec, record: SbxSandboxRecord): Boolean =
        synchronized(lock) {
            lastFailure != SbxFailureKind.RECREATE_REQUIRED &&
                !record.requiresKitChange(spec.openCodeVersion) &&
                SbxCli.openCodeVersionMismatch(spec.openCodeVersion, serverVersion) == null
        }

    private fun checkTarget(project: Project, target: SbxSandboxTarget) {
        if (
            target.backend !== this ||
                target.destination.directory != canonicalDirectory ||
                SbxLaunchSpecSnapshot.read(projectDirectory(project)) != target.destination
        )
            throw SbxCommandFailure(
                "Check sandbox settings",
                -1,
                "The project directory or sandbox settings changed. Review This Project and try again.",
                fromSbx = false,
            )
    }

    private fun conflictFor(
        entry: SbxSandboxListEntry,
        record: SbxSandboxRecord?,
    ): SbxSandboxConflict {
        val available =
            SbxCli.isValidSandboxName(entry.name) &&
                recordStore().directoryForSandboxId(entry.id) == null
        return SbxSandboxConflict(
            entry.name,
            entry.id,
            canAdopt = available && entry.canRunOpenCode(canonicalDirectory),
            canReplace = available,
            previousRecord = record,
        )
    }

    /**
     * A confirmation belongs to the displayed VM, even if its name was reused while the dialog was
     * open.
     */
    fun resolveSandboxConflict(
        project: Project,
        conflict: SbxSandboxConflict,
        resolution: SbxConflictResolution,
    ) {
        synchronized(lock) {
            if (
                lastForeignSandbox !== conflict ||
                    lifecycleState != OpenCodeServerLifecycleState.FAILED
            )
                return
            when (resolution) {
                SbxConflictResolution.ADOPT -> if (!conflict.canAdopt) return
                SbxConflictResolution.DELETE_AND_REPLACE -> if (!conflict.canReplace) return
            }
            // Report the whole operation as one attempt; a failed removal must not be hidden by
            // Retry.
            enqueueStart(
                project,
                OpenCodeStartCallback({ false }, {}, {}),
                OpenCodeServerLifecycleState.STARTING,
            ) { startId ->
                val spec = sandboxSpecForChange(project)
                val record = conflict.previousRecord
                checkOwnership(record)
                // Checking local kits can take longer than the lifetime of the confirmed VM.
                val access =
                    if (resolution == SbxConflictResolution.DELETE_AND_REPLACE) {
                        val previous = record?.let {
                            checkSandboxInputs { SbxSessionStore.installed(it) }
                        }
                        approvedExposure(startId, spec, project, previous)
                            ?: return@enqueueStart false
                    } else null
                val executable = sbxExecutable()
                val listed =
                    parseSandboxList(
                        requiredCommand(
                            "Verify sandbox",
                            SbxCli.buildLsCommand(executable),
                            30_000L,
                        ),
                    )
                checkOwnership(record)
                val entry =
                    SbxCli.conflictingSandbox(
                        listed,
                        spec.name,
                        canonicalDirectory,
                        ::ownedByAnotherDirectory,
                    )
                if (
                    entry == null ||
                        conflictFor(entry, record) != conflict ||
                        (record != null && SbxCli.findOwnedSandbox(listed, record) != null)
                ) {
                    fail(startId, SbxFailureKind.FOREIGN_SANDBOX)
                    return@enqueueStart false
                }
                if (!stillApproved(startId, project, access)) return@enqueueStart false
                sandboxSpecForChange(project, spec)
                when (resolution) {
                    SbxConflictResolution.ADOPT ->
                        updateOwnership(
                            record,
                            SbxSandboxRecord(
                                entry.id,
                                entry.name,
                                entry.agent,
                                canonicalDirectory,
                                adopted = true,
                            ),
                        )
                    SbxConflictResolution.DELETE_AND_REPLACE -> {
                        if (!verifyReplacement(startId, project, spec, record, entry))
                            return@enqueueStart false
                        if (recordStore().directoryForSandboxId(entry.id) != null)
                            ownershipChanged()
                        requiredCommand(
                            "Remove sandbox",
                            SbxCli.buildRmForceCommand(executable, entry.name),
                            60_000L,
                        )
                        // The old record was absent from the verified inventory. If creation
                        // fails, Settings must not present that record as the new VM.
                        updateOwnership(record, null)
                    }
                }
                synchronized(lock) { unverifiedSandboxName = null }
                true
            }
        }
    }

    override fun startFailureMessage(): String? {
        return when (lastFailure()) {
            SbxFailureKind.NONE -> null
            SbxFailureKind.SBX_NOT_FOUND ->
                "The sbx CLI was not found. Install Docker Sandboxes (brew install docker/tap/sbx or winget install Docker.sbx), or choose its path under OpenCode Settings, Docker Sandboxes tab."
            SbxFailureKind.SBX_TOO_OLD ->
                "Docker Sandboxes ${synchronized(lock) { unsupportedSbxVersion }} is too old. " +
                    "OpenCode comes from Docker's OpenCode sandbox kits, which need sbx ${SbxCli.MINIMUM_SBX_VERSION} or later. " +
                    "Update sbx (brew upgrade docker/tap/sbx or winget upgrade Docker.sbx), then Retry."
            SbxFailureKind.UPGRADE_FAILED ->
                "OpenCode could not be upgraded inside the sandbox. Sessions were kept. Retry to start the current version."
            SbxFailureKind.NOT_AUTHENTICATED ->
                "Docker Sandboxes is not signed in. Run sbx login in a terminal, then Retry."
            SbxFailureKind.UNSUPPORTED_OS ->
                "Docker Sandboxes is not supported on this machine. Switch this project to the Host CLI runtime."
            SbxFailureKind.POLICY_UNINITIALIZED ->
                "No sandbox network policy was found. In OpenCode Settings → Docker Sandboxes, choose Set Up Default Network Policy, or switch this project to Host CLI."
            SbxFailureKind.POLICY_CHECK_FAILED ->
                "Could not check the sandbox network policy. In OpenCode Settings → Docker Sandboxes, choose Check Network Policy, then retry."
            SbxFailureKind.FOREIGN_SANDBOX -> {
                val conflict =
                    foreignSandbox()
                        ?: return "The recorded sandbox could not be verified. Retry to check this project's sandbox again."
                val guidance =
                    when {
                        conflict.canAdopt ->
                            "Adopt it to keep its data. Replacing it deletes the VM and its local data."
                        conflict.canReplace ->
                            "Only an OpenCode sandbox mounted at this project directory can be adopted. Replacing it deletes the VM and its local data."
                        else ->
                            "This project cannot adopt or delete it. Check the directory in Project Settings."
                    }
                "Sandbox “${conflict.name}” already uses this name or directory. $guidance"
            }
            SbxFailureKind.SERVE_UNHEALTHY ->
                "The sandbox started but OpenCode did not become available on the published loopback port."
            SbxFailureKind.COMMAND_FAILED ->
                synchronized(lock) { lastFailureDetails }
                    ?: "A Docker Sandboxes command failed. Check the recent output, then retry."
            SbxFailureKind.CANCELLED -> "Start was cancelled."
            SbxFailureKind.UNTRUSTED_PROJECT ->
                "Trust this project before creating a Docker Sandbox or granting it more access. " +
                    "You can also switch to Host CLI in This Project."
            SbxFailureKind.EXPOSURE_UNCONFIRMED -> {
                val items = synchronized(lock) { pendingExposure?.items }.orEmpty()
                "opencode-sbx.yaml gives this sandbox access beyond the project:\n" +
                    items.joinToString("\n") { "• $it" } +
                    "\nReview the file, then choose Allow and Start."
            }
            SbxFailureKind.RECREATE_REQUIRED -> {
                val reasons = synchronized(lock) { pendingRecreateReasons }
                buildString {
                    append("This sandbox differs from opencode-sbx.yaml:\n")
                    append(reasons.joinToString("\n") { "• $it" })
                    if (
                        SbxCli.SHARED_CONFIG_REQUIRED in reasons ||
                            SbxCli.SESSION_STORE_REQUIRED in reasons
                    ) {
                        append(
                            "\nCheck the mounts in This Project and sbx ls --json before recreating.",
                        )
                    }
                    append(
                        "\nRecreate the sandbox to apply the settings, or revert the file. Recreating deletes VM-only data.",
                    )
                }
            }
        }
    }

    fun pendingRecreateReasons(): List<String> = synchronized(lock) { pendingRecreateReasons }

    fun pendingExposure(): SbxExposure? = synchronized(lock) { pendingExposure }

    /**
     * Records exactly the exposure shown by the failure card. Start recomputes the fingerprint on
     * its worker, so edits while the dialog is open require another acknowledgement.
     */
    fun acknowledgeExposure(exposure: SbxExposure? = pendingExposure()): Boolean =
        synchronized(lock) {
            if (
                exposure == null ||
                    pendingExposure !== exposure ||
                    lastFailure != SbxFailureKind.EXPOSURE_UNCONFIRMED ||
                    lifecycleState != OpenCodeServerLifecycleState.FAILED ||
                    disposed
            )
                return false
            recordStore().acknowledgeExposure(canonicalDirectory, exposure.fingerprint)
            pendingExposure = null
            lastFailure = SbxFailureKind.NONE
            true
        }

    fun startupStage(): String? = synchronized(lock) { startupStage }

    fun lastRecoveryNotice(): OpenCodeRecoveryNotice? = synchronized(lock) { lastRecovery }

    fun diagnostics(): SbxDiagnosticsSnapshot {
        val conflict = synchronized(lock) { unverifiedSandboxName }
        val record = recordStore().recordFor(canonicalDirectory)
        val spec = SbxLaunchSpec.load(canonicalDirectory)
        return SbxDiagnosticsSnapshot.from(
            specName = conflict ?: spec?.name ?: SbxCli.sandboxName(canonicalDirectory),
            record = record,
            foreign = conflict != null,
            serverUrl = getServerUrl(),
            version = getServerVersion(),
            persistEnabled = spec?.persistSandboxSessions ?: true,
        )
    }

    fun checkSetup(): CompletableFuture<List<SbxSetupStep>> {
        val result = CompletableFuture<List<SbxSetupStep>>()
        synchronized(lock) {
            if (disposed) return CompletableFuture.completedFuture(emptyList())
            runOnLifecycle(onReject = { result.complete(emptyList()) }) {
                try {
                    val spec = SbxLaunchSpec.load(canonicalDirectory)
                    result.complete(
                        if (spec == null) {
                            listOf(
                                SbxSetupStep(
                                    "Project spec",
                                    false,
                                    "Apply valid sandbox settings before checking setup",
                                    skipped = true,
                                ),
                            )
                        } else {
                            SbxSetupDiagnostics.check(
                                sbxExecutable(),
                                recordStore().recordFor(canonicalDirectory),
                                commandRunner,
                            )
                        },
                    )
                } catch (error: Exception) {
                    result.completeExceptionally(error)
                }
            }
        }
        return result
    }

    override fun hasCurrentServerLog(): Boolean = serverLogBuffer.hasCurrentFile()

    override fun getCurrentServerLogFile(): Path? = serverLogBuffer.currentFile()

    override fun ensureStarted(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean,
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    ) {
        enqueueStart(
            project,
            OpenCodeStartCallback(callbackActive, onStarted, onFailed),
            OpenCodeServerLifecycleState.STARTING,
        )
    }

    // Keep a parked document authenticated across Stop → Start only for its own VM.
    override fun getBrowserAuth() =
        synchronized(lock) {
            browserAuth?.takeIf {
                it.sandboxId != null &&
                    it.sandboxId == recordStore().recordFor(canonicalDirectory)?.sandboxId
            }
        }

    override fun verifyServerNow(callbackActive: () -> Boolean, onHealthy: () -> Unit) {
        val target = getConnection() ?: return
        runOnLifecycle {
            if (!isRunningServe(target)) return@runOnLifecycle
            try {
                if (!checkServerResponding(target) && !checkServerHealth(target))
                    return@runOnLifecycle
            } catch (e: Exception) {
                thisLogger()
                    .warn("OpenCode SBX health check after browser failure failed: ${e.message}")
                return@runOnLifecycle
            }
            if (target.needsLocation) recoverLocation(target)
            ApplicationManager.getApplication().invokeLater {
                if (callbackActive() && isRunningServe(target)) onHealthy()
            }
        }
    }

    override fun getLifecycleState(): OpenCodeServerLifecycleState =
        synchronized(lock) { lifecycleState }

    override fun getServerUrl(): String? = getConnection()?.url

    override fun getServerPassword(): String? = getConnection()?.password

    override fun getConnection(): OpenCodeServerConnection? =
        synchronized(lock) {
            if (lifecycleState == OpenCodeServerLifecycleState.RUNNING) serveConnection() else null
        }

    /** Caller holds [lock]. Only startup may inspect a connection before publishing RUNNING. */
    private fun serveConnection(): OpenCodeServerConnection? {
        val id = serveSandboxId ?: return null
        if (id != recordStore().recordFor(canonicalDirectory)?.sandboxId) return null
        val paths = browserAuth?.takeIf { it.sandboxId == id }?.sandboxPaths ?: return null
        return OpenCodeServerConnection(
            serverUrl ?: return null,
            serverPassword ?: return null,
            serverVersion,
            wireProtocol,
            serverGeneration,
            serverGenerationStartedAtMillis,
            location?.directory,
            location?.projectID,
            location?.projectRoot,
            sandboxSharedConfig = paths.sharedConfig?.toString(),
            sandboxShadowedRoots = paths.shadowedRoots,
            ownedHostDirectory = paths.hostDirectory,
            sandboxMounts = paths.mounts,
        )
    }

    override fun getServerVersion(): String? = getConnection()?.version

    override fun getWireProtocol(): OpenCodeWireProtocol =
        getConnection()?.wireProtocol ?: OpenCodeWireProtocol.UNKNOWN

    override fun consumeUnsupportedServerVersionWarning(): String? =
        synchronized(lock) { warnings.consumeUnsupportedVersion(serverVersion) }

    override fun consumeV2ProtocolWarning(): Boolean =
        synchronized(lock) { warnings.consumeEmbeddedV2(wireProtocol) }

    override fun consumeCreateStaleWarning(): List<String> =
        synchronized(lock) {
            val reasons = pendingCreateStaleReasons
            pendingCreateStaleReasons = emptyList()
            reasons
        }

    private fun noteStaleCreate(
        record: SbxSandboxRecord,
        memory: String,
        cpus: String,
        protectSandboxFiles: Boolean,
        extraCreateArgs: List<String>,
        shareHostConfig: Boolean,
        persistSandboxSessions: Boolean,
        spec: SbxLaunchSpec,
    ) {
        val desired =
            SbxCli.createSnapshot(memory, cpus, protectSandboxFiles, extraCreateArgs) +
                "\n" +
                SbxCli.agentFor(spec.openCodeVersion, spec.openCodeImage) +
                "\n" +
                spec.name
        val reasons =
            SbxCli.staleCreateReasons(
                record,
                memory,
                cpus,
                protectSandboxFiles,
                extraCreateArgs,
                shareHostConfig,
                persistSandboxSessions,
            ) +
                listOfNotNull(
                    "sandbox name".takeIf { !record.adopted && record.name != spec.name },
                    SbxCli.staleOpenCodeImageReason(
                        record,
                        spec.openCodeVersion,
                        spec.openCodeImage,
                    ),
                )
        synchronized(lock) {
            if (reasons.isEmpty()) {
                pendingCreateStaleReasons = emptyList()
                return
            }
            if (warnedCreateSnapshot == desired) return
            pendingCreateStaleReasons = reasons
            warnedCreateSnapshot = desired
        }
    }

    override fun getServerGeneration(): Long = synchronized(lock) { serverGeneration }

    override fun getServerGenerationStartedAtMillis(): Long =
        synchronized(lock) { serverGenerationStartedAtMillis }

    override fun stopServer(onStopped: () -> Unit) {
        synchronized(lock) {
            if (disposed) {
                onStopped()
                return
            }
            cancelPendingStarts()
            allowHealthRestart = false
            val expected = recordStore().recordFor(canonicalDirectory)
            // Enqueue while holding the same lock as Start. A later Start cannot overtake this
            // stop.
            runOnLifecycle(onReject = onStopped) {
                try {
                    if (!stopOwnedServe(stopVm = true, expected = expected)) {
                        setLifecycleState(OpenCodeServerLifecycleState.FAILED)
                    }
                } finally {
                    onStopped()
                }
            }
            // Publish only after enqueue: a synchronous lifecycle subscriber may request Start.
            setLifecycleState(OpenCodeServerLifecycleState.STOPPED)
        }
    }

    /** [onDone] receives an error message when a live change (kit add, port remap) failed. */
    fun applyLiveSettings(
        project: Project,
        target: SbxSandboxTarget,
        onDone: (error: String?) -> Unit = {},
    ) {
        synchronized(lock) {
            if (disposed) {
                onDone(null)
                return
            }
            val request = CompletableFuture<Unit>()
            pendingLiveSettings = request
            fun current() = pendingLiveSettings === request
            fun finish(error: String?) {
                val deliver =
                    synchronized(lock) { current().also { if (it) pendingLiveSettings = null } }
                request.complete(Unit)
                onDone(error.takeIf { deliver })
            }
            runOnLifecycle(onReject = { finish(null) }) {
                var error: String? = null
                try {
                    if (current()) error = applyLiveOnWorker(project, target, ::current)
                } catch (cancelled: ProcessCanceledException) {
                    throw cancelled
                } catch (e: SbxCommandFailure) {
                    // This is a Settings warning, not a failed server launch.
                    error = commandFailureDetails(e)
                } catch (e: Exception) {
                    thisLogger().warn("Live sandbox apply failed: ${e.message}")
                    error = e.message ?: e::class.java.simpleName
                } finally {
                    finish(error)
                }
            }
        }
    }

    override fun restartServer(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean,
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    ) {
        enqueueStart(
            project,
            OpenCodeStartCallback(callbackActive, onStarted, onFailed),
            getLifecycleState().manualStartState(),
        )
    }

    /** Reset replaces the VM; Upgrade keeps it. Neither supersedes an in-progress operation. */
    fun performSandboxAction(
        project: Project,
        target: SbxSandboxTarget,
        action: SbxSandboxAction,
        onRefused: () -> Unit = {},
    ): Boolean {
        synchronized(lock) {
            if (
                target.backend !== this ||
                    !canManageSandbox() ||
                    (action == SbxSandboxAction.UPGRADE && !target.canUpgrade) ||
                    recordStore().recordFor(canonicalDirectory) != target.record
            )
                return false
            enqueueStart(
                project,
                OpenCodeStartCallback({ false }, {}, {}),
                OpenCodeServerLifecycleState.RESTARTING,
                change = SandboxChange(target, action, onRefused),
            )
            return true
        }
    }

    private data class SandboxChange(
        val target: SbxSandboxTarget,
        val action: SbxSandboxAction,
        val onRefused: () -> Unit,
    ) {
        // After Reset, creation may proceed only while nobody has claimed a replacement VM.
        val recordAfterChange = target.record.takeIf { action == SbxSandboxAction.UPGRADE }
    }

    fun dispose() {
        synchronized(lock) {
            if (disposed) return
            cancelPendingStarts()
            disposed = true
            allowHealthRestart = false
            browserAuth = null
            val expected = recordStore().recordFor(canonicalDirectory)
            setLifecycleState(OpenCodeServerLifecycleState.STOPPED)
            runOnLifecycle(onReject = { scheduler.shutdownNow() }) {
                try {
                    stopOwnedServe(stopVm = true, expected = expected)
                } finally {
                    scheduler.shutdownNow()
                }
            }
            lifecycleExecutor.shutdown()
        }
    }

    private fun cancelPendingStarts() {
        if (starting) lastFailure = SbxFailureKind.CANCELLED
        pendingLiveSettings = null
        startupProgress.finish(startSequence)
        startSequence++
        activeIndicator?.cancel()
        starting = false
        val callbacks = pendingStarts.toList()
        pendingStarts.clear()
        notifyOpenCodeStartCallbacks(callbacks, success = false)
    }

    private fun runOnLifecycle(onReject: () -> Unit = {}, action: () -> Unit) {
        try {
            lifecycleExecutor.execute(action)
        } catch (_: RejectedExecutionException) {
            onReject()
        }
    }

    private fun enqueueStart(
        project: Project?,
        callback: OpenCodeStartCallback,
        state: OpenCodeServerLifecycleState,
        change: SandboxChange? = null,
        prepare: (Long) -> Boolean = { true },
    ) {
        synchronized(lock) {
            if (disposed) {
                notifyOpenCodeStartCallbacks(listOf(callback), success = false)
                return
            }
            pendingStarts.add(callback)
            if (starting) return
            starting = true
            allowHealthRestart = true
            lastFailure = SbxFailureKind.NONE
            lastFailureDetails = null
            lastForeignSandbox = null
            pendingExposure = null
            pendingRecreateReasons = emptyList()
            val startId = ++startSequence
            startupProgress.begin(startId)
            startupStage = null
            // Until the worker verifies a confirmed change, the running panel still owns its
            // document, event stream and log, just as it does during an ensureStarted probe.
            val validating =
                lifecycleState == OpenCodeServerLifecycleState.RUNNING &&
                    (state == OpenCodeServerLifecycleState.STARTING || change != null)
            if (!validating || change != null) pendingLiveSettings = null
            if (!validating) serverLogBuffer.expectNewFile(startId)
            runOnLifecycle(
                onReject = {
                    starting = false
                    val callbacks = pendingStarts.toList()
                    pendingStarts.clear()
                    notifyOpenCodeStartCallbacks(callbacks, success = false)
                },
            ) {
                if (!isCurrentStart(startId)) return@runOnLifecycle
                try {
                    if (!validating) serverLogBuffer.startNewFile(startId = startId)
                    val spec = sandboxSpecForChange(project)
                    if (change != null) {
                        checkTarget(checkNotNull(project), change.target)
                        checkOwnership(change.target.record)
                    }
                    if (validating) {
                        val existing = getConnection()
                        if (change == null && existing == null) ownershipChanged()
                        if (change == null && existing != null && checkServerResponding(existing)) {
                            if (!isCurrentStart(startId)) return@runOnLifecycle
                            if (existing.needsLocation) recoverLocation(existing)
                            if (!isCurrentStart(startId)) return@runOnLifecycle
                            sandboxSpecForChange(project, spec)
                            if (!isRunningServe(existing)) ownershipChanged()
                            finishStart(startId, success = true)
                            return@runOnLifecycle
                        }
                        synchronized(lock) {
                            if (startId != startSequence) return@runOnLifecycle
                            serverLogBuffer.expectNewFile(startId)
                            setLifecycleState(OpenCodeServerLifecycleState.RESTARTING)
                        }
                        serverLogBuffer.startNewFile(startId = startId)
                    }
                    if (!isCurrentStart(startId)) return@runOnLifecycle
                    stopOwnedServe(stopVm = false, expected = change?.target?.record)
                    if (!isCurrentStart(startId)) return@runOnLifecycle
                    mcpNetwork.pendingCleanup?.let { warning ->
                        // Do not boot a VM with the last launch's grant still open, even if the
                        // saved settings now disable MCP. Cleanup has already run for this attempt.
                        recordCommandFailure(
                            SbxCommandFailure(
                                "Remove previous IntelliJ MCP access",
                                -1,
                                warning,
                                fromSbx = false,
                            ),
                        )
                        finishStart(startId, success = false)
                        return@runOnLifecycle
                    }
                    if (
                        change?.action == SbxSandboxAction.RESET &&
                            !prepareSandboxReset(startId, checkNotNull(project), change.target)
                    )
                        return@runOnLifecycle
                    if (prepare(startId) && isCurrentStart(startId))
                        startServe(project, startId, change)
                } catch (e: SbxCommandFailure) {
                    if (!isCurrentStart(startId)) return@runOnLifecycle
                    if (change != null && validating && getConnection() != null) {
                        // Pending panel opens can still use this server. Only the management
                        // request failed, so it needs separate feedback from the startup card.
                        if (finishStart(startId, success = true)) change.onRefused()
                    } else {
                        recordCommandFailure(e)
                        fail(startId, SbxFailureKind.COMMAND_FAILED)
                    }
                } catch (e: Exception) {
                    thisLogger().warn("Error starting OpenCode sandbox", e)
                    fail(startId, SbxFailureKind.SERVE_UNHEALTHY)
                }
            }
            if (!validating) setLifecycleState(state)
        }
    }

    /**
     * Called only by the lifecycle worker; progress must not reschedule startup onto another pool.
     */
    private fun startServe(project: Project?, startId: Long, change: SandboxChange?) {
        if (project != null && !project.isDisposed) {
            val title =
                if (change?.action == SbxSandboxAction.UPGRADE) "Upgrading OpenCode in sandbox"
                else "Starting OpenCode sandbox"
            val task =
                object : Backgroundable(project, title, true) {
                    override fun run(indicator: ProgressIndicator) {
                        runStart(startId, indicator, project, change)
                    }
                }
            val indicator = progressIndicatorOnEdt(task)
            try {
                runWithCancellableIndicator(startId, indicator) {
                    ProgressManager.getInstance().runProcess({ task.run(indicator) }, indicator)
                }
            } finally {
                // ProgressWindow owns Swing UI; queue disposal after its EDT initialization.
                EdtInvocationManager.invokeLaterIfNeeded { Disposer.dispose(indicator) }
            }
            return
        }
        // Health restarts have no project UI; an indicator still lets Stop cancel sbx commands.
        val indicator = EmptyProgressIndicator()
        runWithCancellableIndicator(startId, indicator) {
            ProgressManager.getInstance()
                .runProcess({ runStart(startId, indicator = null, project, change) }, indicator)
        }
    }

    private fun runWithCancellableIndicator(
        startId: Long,
        indicator: ProgressIndicator,
        action: () -> Unit,
    ) {
        synchronized(lock) {
            if (startId != startSequence) return
            activeIndicator = indicator
        }
        try {
            action()
        } catch (_: ProcessCanceledException) {
            // A superseding start reports its own outcome; a user cancel still has to finish this
            // one.
            if (isCurrentStart(startId)) fail(startId, SbxFailureKind.CANCELLED)
        } finally {
            synchronized(lock) { if (activeIndicator === indicator) activeIndicator = null }
        }
    }

    private fun progressIndicatorOnEdt(task: Backgroundable): BackgroundableProcessIndicator {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) return BackgroundableProcessIndicator(task)
        var indicator: BackgroundableProcessIndicator? = null
        // Only constructs the indicator; must not wait for a modal Settings dialog to close.
        app.invokeAndWait({ indicator = BackgroundableProcessIndicator(task) }, ModalityState.any())
        return checkNotNull(indicator)
    }

    private fun runStart(
        startId: Long,
        indicator: ProgressIndicator?,
        project: Project?,
        change: SandboxChange?,
    ) {
        try {
            if (!isCurrentStart(startId)) return
            if (change != null) {
                checkNotNull(project)
                if (
                    change.action == SbxSandboxAction.UPGRADE &&
                        !runOpenCodeBinaryUpgrade(startId, project, change.target, indicator)
                )
                    return
                checkTarget(project, change.target)
                checkOwnership(change.recordAfterChange)
            }
            noteStartupStage("Checking Docker Sandboxes…")
            indicator?.text = "Checking Docker Sandboxes…"
            val sbx = OpenCodeServerProtocol.detectExecutablePath(sbxExecutable())
            if (sbx == null) {
                fail(startId, SbxFailureKind.SBX_NOT_FOUND)
                return
            }
            // Older CLIs still create the retired OpenCode 1.x template for the `opencode` agent.
            val version =
                runStartupCommand(
                    "Checking Docker Sandboxes",
                    SbxCli.buildVersionCommand(sbx),
                    15_000L,
                )
            val tooOld = SbxCli.unsupportedSbxVersion(version.stdout)
            if (tooOld != null) {
                synchronized(lock) { unsupportedSbxVersion = tooOld }
                fail(startId, SbxFailureKind.SBX_TOO_OLD)
                return
            }
            var diagnose =
                runStartupCommand(
                    "Checking Docker Sandboxes",
                    SbxCli.buildDiagnoseJsonCommand(sbx),
                    30_000L,
                )
            if (diagnose.exitCode != 0 && SbxCli.optionUnsupported(diagnose.output, "--format")) {
                diagnose =
                    runStartupCommand(
                        "Checking Docker Sandboxes (legacy CLI)",
                        SbxCli.buildLegacyDiagnoseJsonCommand(sbx),
                        30_000L,
                    )
            }
            if (
                SbxCli.diagnoseReportsUnsupported(diagnose.stdout) ||
                    SbxCli.looksUnsupportedHost(
                        System.getProperty("os.name").orEmpty(),
                        System.getProperty("os.arch").orEmpty(),
                    )
            ) {
                dumpDiagnose(diagnose.output)
                fail(startId, SbxFailureKind.UNSUPPORTED_OS)
                return
            }
            noteStartupStage("Starting sandbox daemon…")
            indicator?.text = "Starting sandbox daemon…"
            startSandboxDaemon(sbx)
            val ls = requiredCommand("List sandboxes", SbxCli.buildLsCommand(sbx), 30_000L)
            if (!isCurrentStart(startId)) return
            val settings = OpenCodeSettingsState.getInstance()
            if (change != null) checkTarget(checkNotNull(project), change.target)
            if (
                SbxLaunchSpec.refreshLaunchers(
                    sandboxSpecForChange(project, change?.target?.spec),
                ) == null
            ) {
                throw SbxCommandFailure(
                    "Save sandbox settings",
                    -1,
                    "Could not read or write ${SbxLaunchSpec.PROJECT_SPEC_NAME} in $canonicalDirectory.",
                    fromSbx = false,
                )
            }
            if (!settings.sbxNetworkPolicyConsent) {
                // A policy set up in a terminal or by the organisation counts as consent.
                val policies =
                    commandRunner.run(SbxCli.buildPolicyLsCommand(sbx), emptyMap(), 30_000L)
                if (!isCurrentStart(startId)) return
                val policy =
                    policies.takeIf { it.exitCode == 0 }?.let { SbxCli.policyState(it.stdout) }
                when (policy) {
                    true -> settings.sbxNetworkPolicyConsent = true
                    false -> return fail(startId, SbxFailureKind.POLICY_UNINITIALIZED)
                    null -> return fail(startId, SbxFailureKind.POLICY_CHECK_FAILED)
                }
            }
            val spec = sandboxSpecForChange(project, change?.target?.spec)
            var record = recordStore().recordFor(canonicalDirectory)
            if (change != null && record != change.recordAfterChange) ownershipChanged()
            val listed = parseSandboxList(ls)
            val owned = record?.let { verifiedOwnedSandbox(listed, it) }
            if (change?.action == SbxSandboxAction.UPGRADE && owned == null) {
                fail(startId, SbxFailureKind.FOREIGN_SANDBOX)
                return
            }
            val name = owned?.name ?: spec.name
            val conflicting =
                SbxCli.conflictingSandbox(
                    listed,
                    name,
                    canonicalDirectory,
                    ::ownedByAnotherDirectory,
                )
            if (owned == null && conflicting != null) {
                fail(startId, SbxFailureKind.FOREIGN_SANDBOX, conflictFor(conflicting, record))
                return
            }
            synchronized(lock) {
                if (startId != startSequence) return
                unverifiedSandboxName = null
            }
            val shareHostConfig = spec.shareHostOpencodeConfig
            val sharedConfigMount =
                if (shareHostConfig) SbxOpencodeConfigOverlay.hostConfigShareMount(hostConfigDir)
                else null
            if (shareHostConfig && sharedConfigMount == null) {
                serverLogBuffer.append(
                    "Skipping shared OpenCode config: $hostConfigDir is not a directory.",
                    startId,
                )
            }
            val requestedMounts =
                existingExtraMounts(
                    SbxOpencodeConfigOverlay.withHostConfigShare(
                        checkSandboxInputs {
                            SbxCli.resolveExtraMounts(spec.extraMounts, canonicalDirectory)
                        },
                        sharedConfigMount,
                    ),
                )
            val protectMounts =
                if (spec.protectSandboxFiles) {
                    checkSandboxInputs {
                        SbxCli.sandboxProtectMounts(canonicalDirectory, spec.kits)
                    }
                } else {
                    emptyList()
                }
            val requestedStore = SbxSessionStore.requested(spec)
            val installed = record?.let { current ->
                checkSandboxInputs {
                    SbxSessionStore.installed(current, owned?.workspaces.orEmpty())
                }
            }
            if (owned == null && installed != null && installed != requestedStore) {
                synchronized(lock) {
                    pendingRecreateReasons =
                        listOf(
                            "The previous VM is missing. Reset Sandbox will start without its conversation folder: ${installed.hostPath}",
                        )
                }
                fail(startId, SbxFailureKind.RECREATE_REQUIRED)
                return
            }
            if (installed != null) {
                checkSandboxInputs { SbxSessionStore.checkDirectory(installed, mustExist = true) }
            }
            fun createBinds() =
                SbxCli.extraMountCreateArgs(
                    protectMounts + listOfNotNull(requestedStore) + requestedMounts,
                    canonicalDirectory,
                    setOfNotNull(
                        sharedConfigMount?.hostPath?.let(SbxCli::posixPath),
                        requestedStore?.hostPath,
                    ),
                )
            val extraCreateArgs = checkSandboxInputs { createBinds() }
            val kitRefs = SbxCli.parseKitRefs(spec.kits.joinToString("\n"))
            val kitsText = SbxCli.normalizeLineList(spec.kits.joinToString("\n"))
            val memory = spec.memory
            val cpus = spec.cpus
            val desiredHostPort = spec.hostPort
            var listedWorkspaces = owned?.workspaces.orEmpty()
            val desiredKits = SbxCli.parseLineList(kitsText)
            if (owned != null) {
                // Plugin-owned stores count as known even when their option is off now.
                val pluginMounts = protectMounts + listOfNotNull(installed)
                val reasons =
                    SbxCli.recreateReasons(
                        record,
                        listedWorkspaces,
                        canonicalDirectory,
                        kitsText,
                        shareHostConfig,
                        requestedMounts,
                        pluginMounts,
                        sharedConfigMount?.hostPath,
                        SbxCli.legacyGuestOpenCodeDataHome(name),
                        spec.openCodeVersion,
                    )
                if (reasons.isNotEmpty()) {
                    synchronized(lock) { pendingRecreateReasons = reasons }
                    fail(startId, SbxFailureKind.RECREATE_REQUIRED)
                    return
                }
                record =
                    try {
                        appendUniqueKits(sbx, record, desiredKits) { current ->
                            val access =
                                approvedExposure(startId, spec, project, installed) ?: return
                            val before =
                                currentSandbox(sbx, current, "Verify sandbox before adding kit")
                            checkSandboxInputs {
                                SbxSessionStore.verify(current, before.workspaces, installed)
                            }
                            if (!stillApproved(startId, project, access)) return
                            // The inventory read may have outlived local kit or mount edits.
                            approvedExposure(startId, spec, project, installed) ?: return
                        }
                    } catch (e: SbxKitNeedsRecreate) {
                        synchronized(lock) { pendingRecreateReasons = listOfNotNull(e.message) }
                        fail(startId, SbxFailureKind.RECREATE_REQUIRED)
                        return
                    }
            }
            val createAgent = SbxCli.agentFor(spec.openCodeVersion, spec.openCodeImage)
            var createdNow = false
            if (record == null || owned == null) {
                approvedExposure(startId, spec, project, installed) ?: return
                checkOwnership(record)
                requestedStore?.let { mount ->
                    checkSandboxInputs {
                        val previous =
                            installed
                                ?: change?.target?.record?.let { SbxSessionStore.installed(it) }
                        SbxSessionStore.prepare(mount, existing = mount == previous)
                    }
                }
                checkSandboxInputs {
                    require(createBinds() == extraCreateArgs) {
                        "A sandbox mount changed during setup. Review the host paths and retry."
                    }
                }
                noteStartupStage("Creating sandbox…")
                indicator?.text = "Creating sandbox…"
                requiredCommand(
                    "Create sandbox",
                    SbxCli.buildCreateCommand(
                        sbx,
                        name,
                        canonicalDirectory,
                        memory = memory,
                        cpus = cpus,
                        hostPort = desiredHostPort,
                        extraWorkspaces = extraCreateArgs,
                        kits = kitRefs,
                        agent = createAgent,
                    ),
                    FIRST_START_TIMEOUT_MILLIS,
                    Path.of(canonicalDirectory),
                    onFailure = { output ->
                        if (desiredHostPort != null)
                            startupProgress.failedBind(startId, desiredHostPort, output)
                    },
                )
                val afterCreate =
                    parseSandboxList(
                        requiredCommand(
                            "List created sandbox",
                            SbxCli.buildLsCommand(sbx),
                            30_000L,
                        ),
                    )
                val createdEntry = afterCreate.singleOrNull {
                    it.name == name &&
                        it.canRunOpenCode(canonicalDirectory) &&
                        !ownedByAnotherDirectory(it)
                }
                if (createdEntry == null) {
                    // A name alone is not evidence that the VM is ours. Retry can discover
                    // the created VM and offer adoption once its identity is available.
                    fail(startId, SbxFailureKind.FOREIGN_SANDBOX)
                    return
                }
                val createdRecord =
                    SbxSandboxRecord(
                        sandboxId = createdEntry.id,
                        name = createdEntry.name,
                        agent = createdEntry.agent,
                        workspace = canonicalDirectory,
                        kits = kitsText,
                        shareHostConfig = shareHostConfig,
                        hostPort = desiredHostPort,
                        createSnapshot =
                            SbxCli.createSnapshot(
                                memory,
                                cpus,
                                spec.protectSandboxFiles,
                                extraCreateArgs,
                            ),
                        openCodeImage = createAgent,
                    )
                updateOwnership(record, createdRecord)
                record = createdRecord
                listedWorkspaces = createdEntry.workspaces
                createdNow = true
            } else {
                noteStaleCreate(
                    record,
                    memory,
                    cpus,
                    spec.protectSandboxFiles,
                    extraCreateArgs,
                    shareHostConfig,
                    spec.persistSandboxSessions,
                    spec,
                )
            }
            if (!isCurrentStart(startId)) return
            val sharedRoot = sharedConfigMount?.let { Path.of(it.hostPath) }
            val store = if (createdNow) requestedStore else installed
            // Adopted VMs have their own provisioning. Never create a dangling guest link
            // or translate it to a host directory that the VM does not actually mount.
            val extraMounts =
                if (!record.adopted) requestedMounts
                else
                    requestedMounts.filter {
                        val attached =
                            it == sharedConfigMount ||
                                SbxCli.hasExactWorkspace(
                                    listedWorkspaces,
                                    SbxWorkspaceBind.forPath(
                                            it.hostPath,
                                            it.readOnly,
                                            keepGuestPath = false,
                                        )
                                        .source,
                                    it.readOnly,
                                )
                        if (!attached)
                            serverLogBuffer.append(
                                "Skipping ${it.hostPath}: the adopted sandbox has no matching mount.",
                                startId,
                            )
                        attached
                    }
            val paths = checkSandboxInputs {
                SbxMountedPaths(spec, record, extraMounts, sharedRoot, store)
            }
            val linkStore = paths.linkStore
            fun verifyMounts(workspaces: List<String>): Boolean {
                val problems = checkSandboxInputs { paths.problems(record, workspaces) }
                if (SbxCli.SESSION_STORE_REQUIRED in problems) clearStoreVerification(record)
                if (problems.isNotEmpty()) {
                    synchronized(lock) { pendingRecreateReasons = problems }
                    fail(startId, SbxFailureKind.RECREATE_REQUIRED)
                    return false
                }
                return true
            }
            // Read the inventory after expensive preparation, immediately before each named
            // command. Even a VM without shared mounts receives the serve password.
            fun verifyGuest(stage: String, access: SbxExposure? = null): Boolean {
                if (!isCurrentStart(startId)) return false
                val current = currentSandbox(sbx, record, stage)
                if (!verifyMounts(current.workspaces)) return false
                sandboxSpecForChange(project, spec, paths.hostDirectory)
                checkOwnership(record)
                return stillApproved(startId, project, access)
            }
            // Includes adopted VMs, and the actual inventory after a successful create.
            if (!verifyMounts(listedWorkspaces)) return
            val sharedMounts = extraMounts.isNotEmpty() || store != null
            if (sharedMounts) approvedExposure(startId, spec, project, store) ?: return
            if (spec.enableIntellijMcp && !waitForIntellijMcpServerIfNeeded(startId)) {
                failStartIfCurrent(startId)
                return
            }
            sandboxSpecForChange(project, spec)
            checkOwnership(record)
            for (mount in paths.mountedExtras + listOfNotNull(linkStore)) {
                if (!SbxCli.needsSandboxLink(mount)) continue
                if (!isCurrentStart(startId)) return
                // An earlier guest setup step can outlive the VM. Never replace a directory
                // based on create arguments or an inventory read before those steps.
                val access = approvedExposure(startId, spec, project, store) ?: return
                if (!verifyGuest("Verify sandbox before linking mounts", access)) return
                requiredCommand(
                    "Link extra mount",
                    SbxCli.buildLinkExtraMountCommand(
                        sbx,
                        name,
                        mount,
                        replaceExistingDirectory = mount === linkStore,
                    ),
                    30_000L,
                    onFailure = { if (mount === linkStore) clearStoreVerification(record) },
                )
            }
            val mcpStatus =
                if (spec.enableIntellijMcp || sharedRoot != null) intellijMcpStatus() else null
            val mcpEndpoint =
                mcpStatus?.takeIf { spec.enableIntellijMcp }?.endpointFor(spec.openCodeVersion)
            if (
                spec.enableIntellijMcp &&
                    mcpStatus?.state == IntellijMcpServerStartupState.ENABLED &&
                    mcpEndpoint == null
            ) {
                val requirement =
                    if (mcpStatus.endpoint != null) {
                        "OpenCode 2.x requires Streamable HTTP (IDE 2026.1+)."
                    } else {
                        "No usable IntelliJ MCP endpoint was found."
                    }
                val warning =
                    "IntelliJ MCP is unavailable for OpenCode ${spec.openCodeVersion.yamlValue()} on this IDE. " +
                        "$requirement Continuing without IntelliJ MCP tools."
                serverLogBuffer.append(warning, startId)
                startupProgress.output(startId, warning)
                thisLogger().warn(warning)
            }
            fun verifyListener(endpoint: java.net.URI?) {
                if (intellijMcpStatus().endpoint != endpoint)
                    throw SbxCommandFailure(
                        "Verify IntelliJ MCP",
                        -1,
                        "The IntelliJ MCP endpoint changed. Retry to review the current port.",
                        fromSbx = false,
                    )
            }
            fun approvedMcp(): SbxExposure? {
                val access =
                    approvedExposure(startId, spec, project, store) { checkNotNull(mcpStatus) }
                        ?: return null
                checkOwnership(record)
                verifyListener(mcpEndpoint)
                ProgressManager.checkCanceled()
                return access.takeIf { isCurrentStart(startId) }
            }
            if (mcpEndpoint != null) {
                // sbx policy addresses a local VM by name. Check its ID again after waiting for
                // the IDE and before granting access, including for previously adopted VMs.
                val access = approvedMcp() ?: return
                if (!verifyGuest("Verify sandbox for IntelliJ MCP", access)) return
                verifyListener(mcpEndpoint)
                mcpNetwork.allow(sbx, name, record.sandboxId, mcpEndpoint.port) { command ->
                    // Finish the bounded write so Stop can recover the ID even during cancellation.
                    ProgressManager.getInstance().computeInNonCancelableSection<
                        SbxCommandResult,
                        RuntimeException,
                    > {
                        runStartupCommand("Allow IntelliJ MCP connection", command, 15_000L)
                    }
                }
                approvedMcp() ?: return
            }
            val password = OpenCodePasswordStore.getInstance().ensurePasswordBlocking()
            if (!isCurrentStart(startId)) return
            // A serve from an earlier IDE session, superseded start, or host-side timeout can
            // outlive its `sbx exec` client. It would hold 4096 or answer health with stale env.
            if (!verifyGuest("Verify sandbox before guest cleanup")) return
            killLeftoverGuestServe(sbx, name)
            if (!isCurrentStart(startId)) return
            val listener =
                mcpEndpoint ?: if (sharedRoot != null) intellijMcpStatus().endpoint else null
            val extraEnv =
                SbxOpencodeConfigOverlay.environment(
                    sharedRoot,
                    mcpEndpoint,
                    listener?.port,
                    spec.openCodeVersion,
                    mountedSource = paths.sharedConfigSource,
                ) { message ->
                    serverLogBuffer.append(message, startId)
                    startupProgress.output(startId, message)
                }
            val processBuilder =
                ProcessBuilder(
                        SbxCli.buildExecServeCommand(
                            sbx,
                            name,
                            paths.hostDirectory,
                            extraEnvKeys = extraEnv.keys.toList(),
                        ),
                    )
                    .redirectErrorStream(true)
            processBuilder.environment()["PATH"] = OpenCodeServerProtocol.resolvePath()
            OpenCodeProcessLaunch.setServePassword(processBuilder.environment(), password)
            extraEnv.forEach { (key, value) -> processBuilder.environment()[key] = value }
            processBuilder.directory(java.io.File(canonicalDirectory))
            val launchAccess =
                when {
                    mcpEndpoint != null -> approvedMcp() ?: return
                    sharedMounts -> approvedExposure(startId, spec, project, store) ?: return
                    else -> null
                }
            if (!verifyGuest("Verify sandbox before launch", launchAccess)) return
            // An alias in the shared config must not forward a newly opened IDE port.
            if (mcpEndpoint != null || SbxCli.CONFIG_OVERLAY_ENV in extraEnv)
                verifyListener(listener)
            if (!isCurrentStart(startId)) return
            val process = startProcess(processBuilder)
            if (!setStartedProcess(startId, process, password, record.sandboxId)) {
                processTerminator.destroy(process)
                return
            }
            val serveOutput = StringBuffer()
            val outputReader =
                Thread(
                        {
                            try {
                                BufferedReader(InputStreamReader(process.inputStream)).useLines {
                                    lines ->
                                    lines.forEach { line ->
                                        val safeLine = line.replace(password, "[redacted]")
                                        synchronized(serveOutput) {
                                            serveOutput.append(safeLine).append('\n')
                                            if (serveOutput.length > 8192)
                                                serveOutput.delete(0, serveOutput.length - 8192)
                                        }
                                        thisLogger().debug(safeLine)
                                        serverLogBuffer.append(safeLine, startId)
                                        startupProgress.output(startId, safeLine)
                                    }
                                }
                            } catch (e: Exception) {
                                thisLogger()
                                    .info("Stopped reading OpenCode sandbox output: ${e.message}")
                            }
                        },
                        "OpenCode-Sbx-Output-Reader",
                    )
                    .apply {
                        isDaemon = true
                        start()
                    }
            noteStartupStage("Starting OpenCode server…")
            indicator?.text = "Starting OpenCode server…"
            val timeout = if (createdNow) FIRST_START_TIMEOUT_MILLIS else RECONNECT_TIMEOUT_MILLIS
            val launchedAt = System.currentTimeMillis()
            val deadline = launchedAt + timeout
            var healthyUrl: String? = null
            var extraPublishes = 0
            var publishFailures = 0
            val publishing = SbxServePorts(commandRunner, sbx, record)
            while (isCurrentStart(startId) && System.currentTimeMillis() < deadline) {
                checkSbxServeAlive(process) {
                    outputReader.join(1_000L)
                    serveOutput.toString()
                }
                if (indicator?.isCanceled == true) {
                    fail(startId, SbxFailureKind.CANCELLED)
                    return
                }
                var ports = publishing.read()
                if (ports == null) {
                    Thread.sleep(1_000L)
                    continue
                }
                if (!process.isAlive || !isCurrentStart(startId)) continue
                checkOwnership(record)
                healthyUrl = healthyPublishedSandboxUrl(ports, desiredHostPort, password)
                if (healthyUrl != null) break
                val known = SbxCli.publishedHostPorts(ports, desiredHostPort = desiredHostPort)
                val waitText =
                    if (known.isEmpty()) {
                        "Publishing sandbox port…"
                    } else {
                        "Waiting for OpenCode on ${known.joinToString { "127.0.0.1:$it" }}…"
                    }
                noteStartupStage(waitText)
                indicator?.text = waitText
                // A mapping that exists but does not answer is usually serve still booting; only
                // republish (a stale mapping can reset) once serve had time to listen.
                val booting = System.currentTimeMillis() - launchedAt < REPUBLISH_GRACE_MILLIS
                // A successful CLI call may precede a visible mapping. Do not allocate a new
                // ephemeral port on each poll or reset an adopted VM's original binding.
                val repairLimit = if (desiredHostPort == null) 1 else 3
                val repair = !booting && (!record.adopted || desiredHostPort == null)
                if (extraPublishes < repairLimit && (known.isEmpty() || repair)) {
                    val result =
                        publishing.publishIfMissing(
                            ports,
                            desiredHostPort,
                            force = known.isNotEmpty(),
                        ) {
                            sandboxSpecForChange(project, spec)
                            checkOwnership(record)
                            process.isAlive &&
                                isCurrentStart(startId) &&
                                indicator?.isCanceled != true
                        }
                    if (!isCurrentStart(startId)) return
                    if (result.error != null && ++publishFailures >= 2) {
                        if (desiredHostPort != null)
                            startupProgress.failedBind(startId, desiredHostPort, result.error)
                        recordCommandFailure(
                            SbxCommandFailure("Publish sandbox port", -1, result.error),
                        )
                        fail(startId, SbxFailureKind.COMMAND_FAILED)
                        return
                    }
                    if (result.published) {
                        extraPublishes++
                        ports = publishing.read() ?: continue
                        if (!process.isAlive || !isCurrentStart(startId)) continue
                        checkOwnership(record)
                        healthyUrl = healthyPublishedSandboxUrl(ports, desiredHostPort, password)
                        if (healthyUrl != null) break
                    }
                }
                thisLogger()
                    .info(
                        "Sandbox serve is not healthy yet on ${known.ifEmpty { listOf("no published port") }}",
                    )
                Thread.sleep(1_000L)
            }
            if (!isCurrentStart(startId)) {
                processTerminator.destroy(process)
                return
            }
            if (healthyUrl == null || !process.isAlive) {
                thisLogger().warn("Failed to start OpenCode sandbox server")
                fail(startId, SbxFailureKind.SERVE_UNHEALTHY)
                return
            }
            sandboxSpecForChange(project, spec)
            checkOwnership(record)
            val target =
                synchronized(lock) {
                    if (startId != startSequence) return
                    OpenCodeServerConnection(
                        healthyUrl,
                        password,
                        null,
                        OpenCodeWireProtocol.UNKNOWN,
                        serverGeneration,
                        serverGenerationStartedAtMillis,
                    )
                }
            val stage = "Loading project configuration…"
            noteStartupStage(stage)
            indicator?.text = stage
            val resolved = OpenCodeServerProtocol.probeServerConnection(target)
            if (!isCurrentStart(startId)) return
            indicator?.checkCanceled()
            // Loading a Location can take seconds. Never hand a now-unmapped port to the browser.
            val verifiedPorts =
                publishing
                    .read { vm -> checkSandboxInputs { paths.verify(record, vm.workspaces) } }
                    .orEmpty()
            val healthyPort =
                verifiedPorts.singleOrNull {
                    OpenCodeServerProtocol.publishedSandboxUrl(it.hostPort) == healthyUrl
                }
                    ?: throw SbxCommandFailure(
                        "Verify sandbox ports",
                        -1,
                        "The sandbox port changed during startup. Check the sandbox ports and try again.",
                        fromSbx = false,
                    )
            sandboxSpecForChange(project, spec, paths.hostDirectory)
            indicator?.checkCanceled()
            checkSbxServeAlive(process) { serveOutput.toString() }
            // Each version is a different Docker kit; switching an existing VM needs a new one.
            // Adopted VMs keep whatever their owner provisioned.
            val mismatch =
                if (record.adopted) null
                else SbxCli.openCodeVersionMismatch(spec.openCodeVersion, resolved.version)
            if (mismatch != null) {
                synchronized(lock) { pendingRecreateReasons = listOf(mismatch) }
                fail(startId, SbxFailureKind.RECREATE_REQUIRED)
                return
            }
            val previousUrl =
                if (record.adopted) null
                else
                    getBrowserAuth()?.url
                        ?: record.hostPort?.let(OpenCodeServerProtocol::publishedSandboxUrl)
            val updated =
                record.copy(
                    hostPort = desiredHostPort,
                    sessionStoreLinked = linkStore != null,
                )
            synchronized(lock) {
                if (startId != startSequence) return
                checkOwnership(record)
                if (updated != record) updateOwnership(record, updated)
                serverUrl = healthyUrl
                serverVersion = resolved.version
                wireProtocol = resolved.wireProtocol
                location = resolved.location
                browserAuth =
                    OpenCodeBrowserAuth(
                        healthyUrl,
                        password,
                        record.sandboxId,
                        paths,
                    )
                finishStart(startId, success = true)
            }
            publishing
                .retirePrevious(verifiedPorts, previousUrl, healthyPort.hostPort) {
                    sandboxSpecForChange(project, spec)
                    isCurrentStart(startId) &&
                        process.isAlive &&
                        recordStore().recordFor(canonicalDirectory) == updated
                }
                ?.let { thisLogger().warn(it) }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: InterruptedException) {
            if (isCurrentStart(startId)) fail(startId, SbxFailureKind.CANCELLED)
            Thread.currentThread().interrupt()
        } catch (e: SbxCommandFailure) {
            if (!isCurrentStart(startId)) return
            if (indicator?.isCanceled == true) {
                fail(startId, SbxFailureKind.CANCELLED)
                return
            }
            recordCommandFailure(e)
            fail(
                startId,
                if (e.fromSbx && looksUnauthenticated(e.output)) SbxFailureKind.NOT_AUTHENTICATED
                else SbxFailureKind.COMMAND_FAILED,
            )
        } catch (e: Exception) {
            if (looksLikeMissingSbx(e)) {
                fail(startId, SbxFailureKind.SBX_NOT_FOUND)
                return
            }
            thisLogger().warn("Error starting OpenCode sandbox: ${e.message}")
            fail(startId, SbxFailureKind.SERVE_UNHEALTHY)
        }
    }

    /**
     * A teammate's mount that does not exist on this machine is skipped, like the launcher does.
     */
    private fun existingExtraMounts(mounts: List<SbxExtraMount>): List<SbxExtraMount> =
        mounts.filter { mount ->
            val exists = runCatching {
                java.nio.file.Files.exists(Path.of(mount.hostPath))
            }
                .getOrDefault(false)
            if (!exists) {
                val message =
                    "Skipping sandbox mount ${mount.hostPath}: it does not exist on this machine."
                serverLogBuffer.append(message)
                thisLogger().warn(message)
            }
            exists
        }

    private fun appendsKits(record: SbxSandboxRecord, desiredKits: List<String>): Boolean {
        // Adopted VMs keep unknown provisioning: their kits may already be installed.
        if (record.adopted) return false
        val previousKits = SbxCli.parseLineList(record.kits)
        return desiredKits.size > previousKits.size &&
            desiredKits.take(previousKits.size) == previousKits
    }

    /** A missing host variable or unreadable local kit is a setup problem, not a dead server. */
    private inline fun <T> checkSandboxInputs(read: () -> T): T =
        try {
            read()
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (error: Exception) {
            throw SbxCommandFailure(
                "Check sandbox mounts and kits",
                -1,
                "${error.message ?: error.javaClass.simpleName}\nReview Resources, Mounts and Kits in Project Settings.",
                fromSbx = false,
            )
        }

    private fun sandboxExposure(
        spec: SbxLaunchSpec,
        activeStore: SbxExtraMount? = null,
        mcpStatus: () -> IntellijMcpServerStartupStatus = intellijMcpStatus,
    ): SbxExposure = checkSandboxInputs {
        SbxExposure.of(
            spec,
            canonicalDirectory,
            hostConfigDir = hostConfigDir,
            activeStore = activeStore,
            mcpStatus = mcpStatus,
        )
    }

    /** Recheck trust and kit contents on the worker, including between slow kit installations. */
    private fun approvedExposure(
        startId: Long,
        spec: SbxLaunchSpec,
        project: Project?,
        activeStore: SbxExtraMount? = null,
        mcpStatus: () -> IntellijMcpServerStartupStatus = intellijMcpStatus,
    ): SbxExposure? {
        if (!stillApproved(startId, project, null)) return null
        val exposure = sandboxExposure(spec, activeStore, mcpStatus)
        sandboxSpecForChange(project, spec)
        return exposure.takeIf { stillApproved(startId, project, it) }
    }

    /** A slow VM inventory read can outlive project trust or the reviewed access grant. */
    private fun stillApproved(startId: Long, project: Project?, exposure: SbxExposure?): Boolean {
        if (!isCurrentStart(startId)) return false
        if (!trustCheck(project, canonicalDirectory)) {
            fail(startId, SbxFailureKind.UNTRUSTED_PROJECT)
            return false
        }
        if (exposure != null && !isAcknowledged(exposure)) {
            synchronized(lock) {
                if (startId != startSequence) return false
                pendingExposure = exposure
            }
            fail(startId, SbxFailureKind.EXPOSURE_UNCONFIRMED)
            return false
        }
        return isCurrentStart(startId)
    }

    private fun isAcknowledged(exposure: SbxExposure) =
        recordStore().isExposureAcknowledged(canonicalDirectory, exposure.fingerprint)

    private inline fun appendUniqueKits(
        sbx: String,
        record: SbxSandboxRecord,
        desiredKits: List<String>,
        beforeAdd: (SbxSandboxRecord) -> Unit,
    ): SbxSandboxRecord {
        if (!appendsKits(record, desiredKits)) return record
        val previousKits = SbxCli.parseLineList(record.kits)
        var current = record
        for (index in previousKits.size until desiredKits.size) {
            beforeAdd(current)
            checkOwnership(current)
            val ref = SbxCli.parseKitRefs(desiredKits[index]).single()
            val added =
                runStartupCommand(
                    "Add sandbox kit",
                    SbxCli.buildAddKitCommand(sbx, current.name, ref),
                    FIRST_START_TIMEOUT_MILLIS,
                    Path.of(canonicalDirectory),
                )
            if (added.exitCode != 0) {
                if (SbxCli.kitAddNeedsTerminalApproval(added.output)) {
                    throw SbxKitNeedsRecreate(desiredKits[index])
                }
                throw SbxCommandFailure("Add sandbox kit", added.exitCode, added.output)
            }
            val updated = current.copy(kits = desiredKits.take(index + 1).joinToString("\n"))
            updateOwnership(current, updated)
            current = updated
            currentSandbox(sbx, current, "Verify sandbox after kit addition")
        }
        return current
    }

    /**
     * Returns a user-facing error, or null when the live changes were applied (or nothing to do).
     */
    private fun applyLiveOnWorker(
        project: Project,
        target: SbxSandboxTarget,
        stillCurrent: () -> Boolean,
    ): String? {
        checkTarget(project, target)
        val spec = target.spec
        var record = target.record
        checkOwnership(record)
        if (record.requiresKitChange(spec.openCodeVersion)) {
            return "OpenCode ${spec.openCodeVersion.yamlValue()} requires a different Docker kit. Use Reset Sandbox to apply the saved settings."
        }
        val sbx =
            OpenCodeServerProtocol.detectExecutablePath(sbxExecutable())
                ?: return "The sbx CLI was not found."
        val listed =
            parseSandboxList(
                requiredCommand("List sandbox for live apply", SbxCli.buildLsCommand(sbx), 30_000L),
            )
        checkOwnership(record)
        val owned = verifiedOwnedSandbox(listed, record) ?: ownershipChanged()
        if (!stillCurrent()) return null
        val desiredKits =
            SbxCli.parseLineList(SbxCli.normalizeLineList(spec.kits.joinToString("\n")))
        record =
            try {
                appendUniqueKits(sbx, record, desiredKits) { current ->
                    if (!stillCurrent()) return null
                    if (!trustCheck(project, canonicalDirectory))
                        return "Trust this project before installing sandbox kits."
                    val installed = checkSandboxInputs {
                        SbxSessionStore.installed(current, owned.workspaces)
                    }
                    val access = sandboxExposure(spec, installed)
                    if (!isAcknowledged(access))
                        return "Sandbox access changed. Review Mounts and Kits in This Project, then restart OpenCode."
                    val before = currentSandbox(sbx, current, "Verify sandbox before adding kit")
                    checkSandboxInputs {
                        SbxSessionStore.verify(current, before.workspaces, installed)
                    }
                    if (!stillCurrent()) return null
                    if (!trustCheck(project, canonicalDirectory))
                        return "Trust this project before installing sandbox kits."
                    val latest = sandboxExposure(spec, installed)
                    checkTarget(project, target)
                    if (!stillCurrent()) return null
                    if (!trustCheck(project, canonicalDirectory))
                        return "Trust this project before installing sandbox kits."
                    if (latest != access || !isAcknowledged(latest))
                        return "Sandbox access changed. Review Mounts and Kits in This Project, then restart OpenCode."
                }
            } catch (e: SbxKitNeedsRecreate) {
                return "The ${e.message}. The sandbox keeps running without it; " +
                    "restart OpenCode and choose Recreate Sandbox to apply it."
            }
        checkTarget(project, target)
        checkOwnership(record)
        if (!stillCurrent()) return null
        return applyLivePort(project, target.copy(record = record), stillCurrent, sbx, owned)
    }

    private fun applyLivePort(
        project: Project,
        target: SbxSandboxTarget,
        stillCurrent: () -> Boolean,
        sbx: String,
        owned: SbxSandboxListEntry,
    ): String? {
        val record = target.record
        val active = getConnection()
        val paths =
            if (active == null) null else getBrowserAuth()?.sandboxPaths ?: ownershipChanged()
        val desired = target.spec.hostPort
        val updated = record.copy(hostPort = desired)
        // Caller holds lock. Stop supersedes Apply; a crashed process needs a recovery hint.
        fun currentServe(): Boolean {
            if (!stillCurrent()) return false
            if (active == null) return true
            if (!isRunningServe(active)) return false
            if (serverProcess?.isAlive != true)
                throw SbxCommandFailure(
                    "Change sandbox port",
                    -1,
                    "OpenCode stopped during the port change. Start the server to use the saved port.",
                    fromSbx = false,
                )
            return true
        }
        fun current(): Boolean {
            if (!stillCurrent()) return false
            checkTarget(project, target)
            checkOwnership(record)
            return synchronized(lock) { currentServe() }
        }
        // Auto can keep the live binding. Kit-only edits must not reset a working page either.
        if (owned.status != "running") return null // Start will apply the saved YAML.
        if (desired == null || active?.url == OpenCodeServerProtocol.publishedSandboxUrl(desired)) {
            synchronized(lock) {
                if (currentServe() && updated != record) updateOwnership(record, updated)
            }
            return null
        }
        val publishing = SbxServePorts(commandRunner, sbx, record)
        val ports =
            publishing.read()
                ?: return "The sandbox stopped. The saved port will apply at the next start."
        if (!current()) return null
        val result = publishing.publishIfMissing(ports, desired)
        if (result.error != null) {
            if (!current()) return null
            val detail = redactCommandOutput(result.error)
            val kept = active?.let { "The panel kept ${it.url}. " }.orEmpty()
            return "$detail\n${kept}Choose another port or Auto select in This Project."
        }
        var committed = false
        fun activate(): String? {
            val candidate = if (result.published) publishing.read().orEmpty() else ports
            if (!current()) return null
            if (candidate.none { it.hostPort == desired })
                return "Docker Sandboxes did not publish port $desired. Check the sandbox ports."
            // A running VM may have no IDE-owned serve. Never probe or retire its other bindings.
            if (active != null) {
                val healthy = healthyPublishedSandboxUrl(candidate, desired, active.password)
                if (!current()) return null
                if (healthy == null)
                    return "OpenCode did not answer on port $desired. The panel kept ${active.url}. Choose another port in This Project."
                val verified =
                    publishing
                        .read { vm ->
                            checkSandboxInputs { checkNotNull(paths).verify(record, vm.workspaces) }
                        }
                        .orEmpty()
                if (!current()) return null
                if (verified.none { it.hostPort == desired })
                    return "Port $desired is no longer published. Check the sandbox ports."
            }
            synchronized(lock) {
                if (!currentServe()) return null
                updateOwnership(record, updated)
                committed = true
                if (active == null) return null
                val url = OpenCodeServerProtocol.publishedSandboxUrl(desired)
                serverUrl = url
                browserAuth =
                    OpenCodeBrowserAuth(
                        url,
                        active.password,
                        record.sandboxId,
                        paths,
                    )
                publishLifecycleState(OpenCodeServerLifecycleState.RUNNING)
            }
            return null
        }
        var rollbackWarning: String? = null
        val failure =
            try {
                activate()
            } catch (e: SbxCommandFailure) {
                commandFailureDetails(e)
            } finally {
                if (result.published && !committed) {
                    rollbackWarning =
                        publishing.rollback(desired) {
                            recordStore().recordFor(canonicalDirectory) == record
                        }
                }
            }
        if (failure != null || rollbackWarning != null)
            return listOfNotNull(failure, rollbackWarning).joinToString("\n")
        if (!committed || record.adopted) return null
        return publishing.retirePrevious(ports, active?.url, desired) {
            checkTarget(project, target)
            synchronized(lock) {
                stillCurrent() &&
                    serverProcess?.isAlive == true &&
                    recordStore().recordFor(canonicalDirectory) == updated
            }
        }
    }

    private fun fail(startId: Long, kind: SbxFailureKind, conflict: SbxSandboxConflict? = null) {
        synchronized(lock) {
            // Once RUNNING has been published, cancelling best-effort port cleanup must leave
            // the new connection and its event reader intact.
            if (startId != startSequence || !starting) return
            lastFailure = kind
            if (kind == SbxFailureKind.FOREIGN_SANDBOX) {
                unverifiedSandboxName = conflict?.name ?: SbxCli.sandboxName(canonicalDirectory)
                lastForeignSandbox = conflict
            }
        }
        stopOwnedServe(stopVm = false)
        finishStart(startId, success = false)
    }

    private fun requiredCommand(
        stage: String,
        command: List<String>,
        timeoutMillis: Long,
        workingDirectory: Path? = null,
        onFailure: (String) -> Unit = {},
    ): SbxCommandResult {
        val result = runStartupCommand(stage, command, timeoutMillis, workingDirectory)
        if (result.exitCode != 0) {
            onFailure(result.output)
            throw SbxCommandFailure(stage, result.exitCode, result.output)
        }
        return result
    }

    private fun runStartupCommand(
        stage: String,
        command: List<String>,
        timeoutMillis: Long,
        workingDirectory: Path? = null,
    ): SbxCommandResult {
        val id = synchronized(lock) { startSequence.takeIf { starting } }
        if (id != null) {
            val title =
                when (stage) {
                    "Create sandbox" -> "Creating sandbox…"
                    "List sandboxes" -> "Finding this project's sandbox…"
                    "Link extra mount" -> "Preparing sandbox folders…"
                    "Add sandbox kit" -> "Installing sandbox tools…"
                    "Allow IntelliJ MCP connection" -> "Connecting IntelliJ tools…"
                    else -> "$stage…"
                }
            startupProgress.step(id, title, startupStageExplanation(stage), timeoutMillis)
            ProgressManager.getGlobalProgressIndicator()?.text = title
            serverLogBuffer.append("[$stage]", id)
        }
        // JSON inventory/diagnostics belong to parsers, not the human activity feed.
        val streamOutput =
            command.getOrNull(1) in setOf("create", "kit", "exec", "daemon") && "--json" !in command
        val result =
            commandRunner.run(command, emptyMap(), timeoutMillis, workingDirectory) { line ->
                if (id != null && streamOutput) recordStartupOutput(id, line)
            }
        if (id != null) {
            val outcome =
                if (result.exitCode == 0) "$stage completed"
                else "$stage exited (${result.exitCode})"
            startupProgress.output(id, outcome)
            serverLogBuffer.append(outcome, id)
        }
        return result
    }

    private fun recordStartupOutput(startId: Long, line: String) {
        val password = synchronized(lock) { serverPassword ?: browserAuth?.password }
        val safeLine = if (password.isNullOrBlank()) line else line.replace(password, "[redacted]")
        startupProgress.output(startId, safeLine)
        serverLogBuffer.append(safeLine, startId)
    }

    private fun parseSandboxList(result: SbxCommandResult): List<SbxSandboxListEntry> =
        SbxCli.parseLsJsonOrNull(result.stdout, requireUniqueIdentities = true)
            ?: throw SbxCommandFailure(
                "Read sandbox list",
                result.exitCode,
                "Could not verify sandbox ownership. Check the names, IDs and workspaces in sbx ls --json, then retry.",
            )

    private fun startSandboxDaemon(sbx: String) {
        val result =
            runStartupCommand(
                "Starting sandbox daemon",
                SbxCli.buildDaemonStartCommand(sbx),
                60_000L,
            )
        if (result.exitCode == 0) return
        if (SbxCli.daemonDetachUnsupported(result.output)) {
            requiredCommand(
                "Start sandbox daemon",
                SbxCli.buildLegacyDaemonStartCommand(sbx),
                60_000L,
            )
            return
        }
        throw SbxCommandFailure("Start sandbox daemon", result.exitCode, result.output)
    }

    private fun redactCommandOutput(output: String): String {
        val password = synchronized(lock) { serverPassword ?: browserAuth?.password }
        val safe = if (password.isNullOrBlank()) output else output.replace(password, "[redacted]")
        return safe.takeLast(8192)
    }

    private fun commandFailureDetails(error: SbxCommandFailure): String {
        val output = redactCommandOutput(error.output)
        val hint =
            if (SbxCli.reportsLegacyKitFormat(output)) {
                "Docker's OpenCode sandbox kit uses kit schemaVersion \"3\", and sbx cannot combine it with " +
                    "v1/v2 kits. Convert those kits to v3 (in the project settings, Kits → Edit " +
                    "spec.yaml → Restore Template rewrites the extra-network kit), then Retry."
            } else if (error.stage == "Link extra mount") {
                when {
                    output.contains("failed to start runtime", ignoreCase = true) ||
                        output.contains("start sandbox: start runtime", ignoreCase = true) ->
                        "Docker Sandboxes could not start the sandbox VM. The mount-link script did not run. " +
                            "Check the daemon log (`sbx daemon status` shows its path). If it reports a locked task bundle, " +
                            "restart the host operating system to release the lock, then Retry."
                    output.contains("Command timed out after", ignoreCase = true) ->
                        "Docker Sandboxes did not respond while preparing sandbox mounts. This command can also start " +
                            "a stopped VM; check the daemon log (`sbx daemon status` shows its path), then Retry."
                    else -> null
                }
            } else null
        return listOfNotNull(hint, error.message, output)
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    private fun recordCommandFailure(error: SbxCommandFailure) {
        val details = commandFailureDetails(error)
        synchronized(lock) {
            lastFailure = SbxFailureKind.COMMAND_FAILED
            lastFailureDetails = details
        }
        serverLogBuffer.append(details)
        thisLogger().warn(details)
    }

    /** The serial worker can outlive a runtime switch or an external edit to the project file. */
    private fun sandboxSpecForChange(
        project: Project?,
        expected: SbxLaunchSpec? = null,
        workingDirectory: String? = null,
    ): SbxLaunchSpec {
        // Only automatic health recovery has no originating project.
        val directory = if (project == null) canonicalDirectory else projectDirectory(project)
        val current = SbxLaunchSpecSnapshot.read(directory)
        val inspection = current?.inspection
        val spec = current?.spec
        val problem =
            when {
                current?.directory != canonicalDirectory ->
                    "The OpenCode project directory changed."
                inspection is SbxLaunchSpecInspection.Invalid ->
                    "Invalid ${inspection.path}: ${inspection.reason}"
                spec?.useSandbox != true ->
                    "Docker Sandbox is no longer selected for this directory."
                expected != null && spec != expected -> "The project sandbox settings changed."
                workingDirectory != null &&
                    (inspection as? SbxLaunchSpecInspection.Valid)?.workingDirectory?.toString() !=
                        workingDirectory -> "The sandbox working directory changed."
                else -> return spec
            }
        throw SbxCommandFailure(
            "Check sandbox settings",
            -1,
            "$problem\nReview the runtime in This Project and try again.",
            fromSbx = false,
        )
    }

    private fun ownershipChanged(): Nothing =
        throw SbxCommandFailure(
            "Check sandbox ownership",
            -1,
            "The sandbox for this project changed. Review Docker Sandbox in This Project and try again.",
            fromSbx = false,
        )

    private fun checkOwnership(expected: SbxSandboxRecord?) {
        if (recordStore().recordFor(canonicalDirectory) != expected) ownershipChanged()
    }

    /** An inconsistent row is never evidence that the old VM is gone and can be recreated. */
    private fun verifiedOwnedSandbox(
        inventory: List<SbxSandboxListEntry>,
        record: SbxSandboxRecord,
    ): SbxSandboxListEntry? {
        val entry = SbxCli.findOwnedSandbox(inventory, record) ?: return null
        if (
            !record.canAddress(entry) || !SbxCli.sameMountHost(record.workspace, canonicalDirectory)
        )
            ownershipChanged()
        return entry
    }

    private fun currentSandbox(
        sbx: String,
        record: SbxSandboxRecord,
        stage: String,
    ): SbxSandboxListEntry {
        val inventory =
            parseSandboxList(requiredCommand(stage, SbxCli.buildLsCommand(sbx), 15_000L))
        checkOwnership(record)
        return verifiedOwnedSandbox(inventory, record) ?: ownershipChanged()
    }

    private fun updateOwnership(expected: SbxSandboxRecord?, replacement: SbxSandboxRecord?) {
        if (!recordStore().replaceIfCurrent(canonicalDirectory, expected, replacement))
            ownershipChanged()
    }

    private fun clearStoreVerification(record: SbxSandboxRecord) {
        if (record.sessionStoreLinked)
            updateOwnership(record, record.copy(sessionStoreLinked = false))
    }

    /**
     * Re-resolve the spec's host paths and kits after the CLI has identified the installed store.
     */
    private fun verifyReplacement(
        startId: Long,
        project: Project,
        spec: SbxLaunchSpec,
        record: SbxSandboxRecord?,
        vm: SbxSandboxListEntry?,
    ): Boolean {
        val installed = checkSandboxInputs { SbxSessionStore.checkReplacement(spec, record, vm) }
        approvedExposure(startId, spec, project, installed) ?: return false
        checkOwnership(record)
        return isCurrentStart(startId)
    }

    /** Check the replacement first. Keep the ownership record until removal succeeds. */
    private fun prepareSandboxReset(
        startId: Long,
        project: Project,
        target: SbxSandboxTarget,
    ): Boolean {
        val spec = target.spec
        val record = target.record
        checkTarget(project, target)
        checkOwnership(record)
        val previous = checkSandboxInputs { SbxSessionStore.installed(record) }
        val access = approvedExposure(startId, spec, project, previous) ?: return false
        val executable = sbxExecutable()
        val listed =
            parseSandboxList(
                requiredCommand(
                    "List sandbox before removal",
                    SbxCli.buildLsCommand(executable),
                    30_000L,
                ),
            )
        sandboxSpecForChange(project, spec)
        checkTarget(project, target)
        checkOwnership(record)
        if (!stillApproved(startId, project, access)) return false
        val owned = verifiedOwnedSandbox(listed, record)
        val conflict =
            SbxCli.conflictingSandbox(
                listed.filterNot(record::matches),
                spec.name,
                canonicalDirectory,
                ::ownedByAnotherDirectory,
            )
        if (conflict != null && owned != null) {
            throw SbxCommandFailure(
                "Check replacement sandbox",
                -1,
                "Sandbox “${conflict.name}” already uses the new name or workspace. The current VM was kept.",
                fromSbx = false,
            )
        }
        if (
            owned != null &&
                record.sessionStoreLinked &&
                (previous == null || !SbxCli.persistMountIsAttached(owned.workspaces, previous))
        ) {
            clearStoreVerification(record)
            throw SbxCommandFailure(
                "Verify sandbox conversation storage",
                -1,
                "Storage changed since the last start. Check your conversations before confirming Reset Sandbox again. The VM was kept.",
                fromSbx = false,
            )
        }
        if (!verifyReplacement(startId, project, spec, record, owned)) return false
        checkTarget(project, target)
        if (owned != null) {
            requiredCommand(
                "Remove sandbox",
                SbxCli.buildRmForceCommand(executable, owned.name),
                60_000L,
            )
        } else if (conflict != null || listed.any { it.name == record.name }) {
            fail(startId, SbxFailureKind.FOREIGN_SANDBOX)
            return false
        }
        updateOwnership(record, null)
        SbxCli.deleteLegacyGuestOpenCode(record.name)
        return true
    }

    private fun ownedByAnotherDirectory(entry: SbxSandboxListEntry): Boolean {
        val owner = recordStore().directoryForSandboxId(entry.id) ?: return false
        return !SbxCli.sameMountHost(owner, canonicalDirectory)
    }

    private fun dumpDiagnose(output: String) {
        if (output.isBlank()) return
        serverLogBuffer.append("========== sbx diagnose (JSON) ==========")
        output.lineSequence().forEach { line -> serverLogBuffer.append(line) }
    }

    private fun failStartIfCurrent(startId: Long) {
        if (isCurrentStart(startId)) {
            finishStart(startId, success = false)
        }
    }

    private fun waitForIntellijMcpServerIfNeeded(startId: Long): Boolean {
        val settings = OpenCodeSettingsState.getInstance()
        val initialStatus = intellijMcpStatus()
        if (
            !IntellijMcpServerStartup.shouldWaitFor(
                initialStatus,
                settings.waitForIntellijMcpServer,
            )
        ) {
            return true
        }
        noteStartupStage("Waiting for IntelliJ MCP…")
        return when (
            IntellijMcpServerStartup.waitUntilReady(
                stillWaiting = {
                    IntellijMcpServerStartup.shouldWaitFor(
                        intellijMcpStatus(),
                        OpenCodeSettingsState.getInstance().waitForIntellijMcpServer,
                    )
                },
                isStillCurrent = { isCurrentStart(startId) },
            )
        ) {
            IntellijMcpServerWaitResult.READY -> true
            IntellijMcpServerWaitResult.TIMED_OUT -> true
            IntellijMcpServerWaitResult.CANCELLED -> false
        }
    }

    private fun finishStart(startId: Long, success: Boolean): Boolean {
        synchronized(lock) {
            if (startId != startSequence) return false
            starting = false
            startupStage = null
            startupProgress.finish(startId)
            if (success) lastFailure = SbxFailureKind.NONE
            val callbacks = pendingStarts.toList().also { pendingStarts.clear() }
            val target = serveConnection()
            if (success) startPeriodicCheck() else cancelPeriodicCheck()
            setLifecycleState(
                if (success) OpenCodeServerLifecycleState.RUNNING
                else OpenCodeServerLifecycleState.FAILED,
            )
            notifyOpenCodeStartCallbacks(
                callbacks,
                success,
                stillRunning = { target != null && isRunningServe(target) },
            )
            return true
        }
    }

    private fun startPeriodicCheck() {
        synchronized(lock) {
            if (checkScheduledFuture != null) return
            checkScheduledFuture =
                OpenCodeHealthCheck(
                        backendId,
                        serverGeneration,
                        ::getConnection,
                        reconnect = { target ->
                            synchronized(lock) {
                                if (target.sameProcess(getConnection()))
                                    globalEventStream.reconnectNow()
                            }
                        },
                        health = { checkServerHealth(it) },
                    )
                    .schedule(scheduler)
        }
    }

    private fun cancelPeriodicCheck() {
        val future =
            synchronized(lock) { checkScheduledFuture.also { checkScheduledFuture = null } }
        future?.cancel(false)
    }

    private fun checkServerHealth(target: OpenCodeServerConnection? = getConnection()): Boolean {
        if (target == null || !isRunningServe(target)) return false
        if (checkServerResponding(target)) return true
        synchronized(lock) {
            if (starting || disposed || !allowHealthRestart || !isRunningServe(target)) return false
            thisLogger().warn("Sandbox OpenCode server is not responding, restarting serve")
            lastRecovery =
                OpenCodeRecoveryNotice(
                    "sandbox serve was not responding",
                    System.currentTimeMillis(),
                )
            enqueueStart(
                null,
                OpenCodeStartCallback({ false }, {}, {}),
                OpenCodeServerLifecycleState.RESTARTING,
            )
        }
        return false
    }

    private fun checkServerResponding(target: OpenCodeServerConnection): Boolean =
        OpenCodeServerProtocol.checkServerResponding(
            target.url,
            OpenCodeServerProtocol.buildBasicAuthHeader(target.password),
        )

    private fun isRunningServe(target: OpenCodeServerConnection): Boolean =
        target.sameProcess(getConnection())

    override fun recoverLocation(target: OpenCodeServerConnection) {
        if (target != getConnection()) return
        val resolved = target.fetchMissingLocation() ?: return
        synchronized(lock) { if (target == getConnection()) location = resolved }
    }

    /** Cleanup must finish even when it runs for a cancelled start. */
    private fun stopOwnedServe(stopVm: Boolean, expected: SbxSandboxRecord? = null): Boolean {
        var ok = true
        ProgressManager.getInstance().executeNonCancelableSection {
            try {
                ok = stopOwnedServeNow(stopVm, expected)
            } finally {
                // A failed launch can own a rule before it has a serve process or an origin.
                mcpNetwork.release()
            }
        }
        return ok
    }

    private fun stopOwnedServeNow(stopVm: Boolean, expected: SbxSandboxRecord?): Boolean {
        cancelPeriodicCheck()
        val url: String?
        val password: String?
        val process: Process?
        val sandboxId: String?
        val protocol: OpenCodeWireProtocol
        synchronized(lock) {
            url = serverUrl
            password = serverPassword
            process = serverProcess
            sandboxId = serveSandboxId ?: expected?.sandboxId
            protocol = wireProtocol
            serverProcess = null
            serveSandboxId = null
            serverUrl = null
            serverPassword = null
            serverVersion = null
            location = null
            wireProtocol = OpenCodeWireProtocol.UNKNOWN
        }
        var ok = true
        try {
            val record = recordStore().recordFor(canonicalDirectory) ?: return true
            // Only the local sbx exec handle is still ours if a different VM took its place.
            if (record.sandboxId != sandboxId) return true
            if (!url.isNullOrBlank() && !password.isNullOrBlank()) {
                OpenCodeServerProtocol.disposeServer(
                    url,
                    OpenCodeServerProtocol.buildBasicAuthHeader(password),
                    wireProtocol = protocol,
                )
            }
            // exec auto-starts a stopped VM. A failed/dead launch must not boot it just to pkill.
            if (process?.isAlive != true && !stopVm) return true
            if (!stopVm && expected != null) checkOwnership(expected)
            val executable = sbxExecutable()
            val listed =
                requiredCommand(
                    "List sandbox before stop",
                    SbxCli.buildLsCommand(executable),
                    30_000L,
                )
            val owned =
                verifiedOwnedSandbox(parseSandboxList(listed), record)?.takeIf {
                    it.status == "running"
                }
            if (owned == null) return true
            checkOwnership(record)
            if (process?.isAlive == true) {
                val killed =
                    commandRunner.run(
                        SbxCli.buildRemotePkillCommand(executable, owned.name),
                        emptyMap(),
                        15_000L,
                    )
                // pkill returns 1 when serve already exited.
                if (killed.exitCode !in 0..1) {
                    recordCommandFailure(
                        SbxCommandFailure("Stop OpenCode serve", killed.exitCode, killed.output),
                    )
                    ok = false
                }
            }
            if (stopVm) {
                try {
                    checkOwnership(record)
                    // pkill may have taken seconds. The replacement is not ours to stop.
                    if (
                        process != null &&
                            currentSandbox(executable, record, "Verify sandbox before stop")
                                .status != "running"
                    )
                        return ok
                    requiredCommand(
                        "Stop sandbox",
                        SbxCli.buildStopCommand(executable, owned.name),
                        60_000L,
                    )
                } catch (e: SbxCommandFailure) {
                    recordCommandFailure(e)
                    ok = false
                }
            }
        } catch (e: SbxCommandFailure) {
            recordCommandFailure(e)
            ok = false
        } finally {
            processTerminator.destroy(process)
        }
        return ok
    }

    private fun killLeftoverGuestServe(sbx: String, name: String) {
        val killed =
            commandRunner.run(SbxCli.buildRemotePkillCommand(sbx, name), emptyMap(), 15_000L)
        // pkill returns 1 when nothing matched.
        if (killed.exitCode !in 0..1) {
            throw SbxCommandFailure("Stop leftover OpenCode serve", killed.exitCode, killed.output)
        }
    }

    private fun setStartedProcess(
        startId: Long,
        process: Process,
        password: String,
        sandboxId: String,
    ): Boolean {
        return synchronized(lock) {
            if (startId != startSequence) return@synchronized false
            serverProcess = process
            serveSandboxId = sandboxId
            serverUrl = null
            serverPassword = password
            serverGeneration++
            // Interrupted-session recovery treats unfinished turns older than this as cut off;
            // it must be the launch of this serve, not the latest (possibly healthy) start request.
            serverGenerationStartedAtMillis = System.currentTimeMillis()
            true
        }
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
        if (changed) publishLifecycleState(state)
    }

    /** A verified live port change also needs a fresh reader and every panel on the new origin. */
    private fun publishLifecycleState(state: OpenCodeServerLifecycleState) {
        updateGlobalEventStream(state)
        try {
            ApplicationManager.getApplication()
                .messageBus
                .syncPublisher(OpenCodeServerLifecycleListener.TOPIC)
                .stateChanged(state, backendId)
        } catch (e: Exception) {
            thisLogger()
                .warn(
                    "Could not publish OpenCode sandbox lifecycle state ${state.name}: ${e.message}",
                )
        }
    }

    private fun updateGlobalEventStream(state: OpenCodeServerLifecycleState) {
        if (state != OpenCodeServerLifecycleState.RUNNING) {
            globalEventStream.stop()
            return
        }
        val connection = getConnection() ?: return
        val directory = connection.ownedHostDirectory ?: return
        if (connection.password.isBlank()) return
        globalEventStream.start(
            connection.url,
            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
            backendId,
            connection.wireProtocol,
            SbxCli.guestBindPath(directory),
        )
    }

    private fun sbxExecutable(): String {
        return OpenCodeServerProtocol.resolveExecutableForLaunch(
            OpenCodeSettingsState.getInstance().sbxExecutablePath(),
        )
    }

    private fun looksLikeMissingSbx(error: Throwable): Boolean {
        val text = listOfNotNull(error.message, error.cause?.message).joinToString(" ")
        return text.contains("No such file or directory", ignoreCase = true)
    }

    private fun runOpenCodeBinaryUpgrade(
        startId: Long,
        project: Project,
        target: SbxSandboxTarget,
        indicator: ProgressIndicator?,
    ): Boolean {
        if (!isCurrentStart(startId)) return false
        val executable = sbxExecutable()
        val listed =
            parseSandboxList(
                requiredCommand(
                    "List sandbox before upgrade",
                    SbxCli.buildLsCommand(executable),
                    30_000L,
                ),
            )
        checkTarget(project, target)
        checkOwnership(target.record)
        if (!stillApproved(startId, project, null)) return false
        val owned = verifiedOwnedSandbox(listed, target.record)
        if (owned == null) {
            fail(startId, SbxFailureKind.FOREIGN_SANDBOX)
            return false
        }
        checkSandboxInputs {
            val store = SbxSessionStore.installed(target.record, owned.workspaces)
            SbxSessionStore.verify(target.record, owned.workspaces, store)
        }
        val headline = "Upgrading OpenCode…"
        noteStartupStage(headline, UPGRADE_TIMEOUT_MILLIS)
        indicator?.text = headline
        val upgraded =
            commandRunner.run(
                SbxCli.buildExecUpgradeCommand(executable, owned.name, target.spec.openCodeVersion),
                emptyMap(),
                UPGRADE_TIMEOUT_MILLIS,
                null,
            ) { line ->
                recordStartupOutput(startId, line)
                val stage = line.take(STAGE_MAX_CHARS)
                synchronized(lock) { if (startId == startSequence) startupStage = stage }
                indicator?.text = stage
            }
        if (!isCurrentStart(startId)) return false
        if (upgraded.exitCode != 0) {
            thisLogger()
                .warn("opencode upgrade failed (exit ${upgraded.exitCode}): ${upgraded.output}")
            fail(startId, SbxFailureKind.UPGRADE_FAILED)
            return false
        }
        return true
    }

    private fun noteStartupStage(stage: String, quietBudgetMillis: Long = 60_000L) {
        synchronized(lock) {
            startupStage = stage
            if (starting)
                startupProgress.step(
                    startSequence,
                    stage,
                    startupStageExplanation(stage),
                    quietBudgetMillis,
                )
        }
    }

    private fun isCurrentStart(startId: Long): Boolean =
        synchronized(lock) { startId == startSequence }

    private fun looksUnauthenticated(output: String): Boolean {
        val text = output.lowercase()
        return text.contains("not logged in") ||
            text.contains("please run") && text.contains("login") ||
            text.contains("unauthorized") ||
            text.contains("authentication required")
    }

    companion object {
        private const val FIRST_START_TIMEOUT_MILLIS = 10 * 60 * 1000L
        private const val RECONNECT_TIMEOUT_MILLIS = 60_000L
        // OpenCode's installer allows itself 5 minutes per download step; a 2.x release is ~250 MB.
        private const val UPGRADE_TIMEOUT_MILLIS = 600_000L
        private const val STAGE_MAX_CHARS = 120
        private const val REPUBLISH_GRACE_MILLIS = 10_000L
    }
}
