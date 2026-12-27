package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.intellij.mock.MockProject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SbxOpenCodeServerBackendTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()

    @get:Rule val temp = TemporaryFolder()
    @get:Rule val home = TemporaryFolder()

    private val workerFailure = AtomicReference<Throwable>()
    private val executor = lifecycleWorker()

    // Lifecycle tasks run via execute(). JUnit cannot see their uncaught assertions.
    private fun lifecycleWorker() = Executors.newSingleThreadExecutor { task ->
        Thread(task, "Test sandbox lifecycle").apply {
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                workerFailure.compareAndSet(null, error)
            }
        }
    }

    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private val store = SbxSandboxRecordStore()
    private lateinit var directory: String
    private lateinit var hostConfig: Path
    private val forwardedConfig = mutableListOf<Map<String, String>>()
    private var selectedDirectory: String? = null
    private lateinit var record: SbxSandboxRecord
    private lateinit var backend: SbxOpenCodeServerBackend
    private var health: HttpServer? = null
    private var serve: SandboxServe? = null
    private val missNextHealthCheck = AtomicBoolean()
    private var createWorkingDirectory: Path? = null
    private var trusted = true
    private var onTrustCheck: () -> Unit = {}
    private var mcp =
        IntellijMcpServerStartupStatus.running(streamUrl = "http://127.0.0.1:64342/stream")
    private var behavior: (List<String>) -> SbxCommandResult = { command ->
        when (command[1]) {
            "ls" -> listed()
            "daemon" -> SbxCommandResult(17, "daemon unavailable")
            else -> SbxCommandResult(0, "")
        }
    }

    // The production path already supports projects disposed before the queued start executes.
    // This avoids creating progress UI while still exercising ensure/restart/reset themselves.
    private val project =
        Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) {
            _,
            method,
            _ ->
            when (method.name) {
                "isDisposed" -> true
                "toString" -> "Disposed sandbox-test project"
                else -> error("Unexpected project access: ${method.name}")
            }
        } as Project

    @Before
    fun setUp() {
        directory = temp.root.toPath().toRealPath().toString()
        hostConfig = home.root.toPath().toRealPath().resolve("opencode")
        selectedDirectory = directory
        writeStampedSpec(directory, "useSandbox: true")
        record =
            SbxSandboxRecord(
                "owned-id",
                SbxCli.sandboxName(directory),
                "opencode",
                directory,
                createSnapshot = "",
            )
        store.save(directory, record)
        val settings =
            OpenCodeSettingsState().apply {
                enableServerLogs = false
                sbxBinaryMode = OpenCodeBinaryMode.CUSTOM.name
                // Only executable detection touches this file. Every CLI command goes to the fake
                // below.
                sbxBinaryPath =
                    Path.of(
                            System.getProperty("java.home"),
                            "bin",
                            if (File.separatorChar == '\\') "java.exe" else "java",
                        )
                        .toString()
            }
        ApplicationManager.getApplication()
            .replaceService(OpenCodeSettingsState::class.java, settings, disposable.disposable)
        backend =
            SbxOpenCodeServerBackend(
                directory,
                SbxCommandRunner { command, _, _, cwd ->
                    assertFalse("CLI must never run on EDT", SwingUtilities.isEventDispatchThread())
                    if (command[1] == "create") createWorkingDirectory = cwd
                    calls += command[1]
                    try {
                        behavior(command)
                    } catch (cancelled: ProcessCanceledException) {
                        // Expected control flow. An uncaught cancellation still fails the worker.
                        throw cancelled
                    } catch (error: Throwable) {
                        workerFailure.compareAndSet(null, error)
                        throw error
                    }
                },
                { store },
                executor,
                trustCheck = { _, _ ->
                    onTrustCheck()
                    trusted
                },
                projectDirectory = { selectedDirectory },
                serverLogBuffer = OpenCodeServerLogBuffer(temp.root.toPath().resolve("logs")),
                startProcess = { builder ->
                    val keys =
                        setOf(
                            SbxOpencodeConfigOverlay.XDG_CONFIG_HOME_ENV,
                            SbxCli.CONFIG_OVERLAY_ENV,
                        )
                    forwardedConfig +=
                        builder.environment().filterKeys { it in keys && it in builder.command() }
                    checkNotNull(serve) { "Unexpected sandbox launch" }
                },
                intellijMcpStatus = { mcp },
                hostConfigDir = hostConfig,
            )
    }

    @After
    fun tearDown() {
        // Disposal checks inventory again. One-shot edits and startup-only stubs end with the test.
        behavior = { command ->
            check(command[1] == "ls")
            listed("stopped")
        }
        backend.dispose()
        executor.shutdown()
        try {
            assertTrue("Lifecycle worker leaked", executor.awaitTermination(10, TimeUnit.SECONDS))
        } finally {
            health?.stop(0)
        }
        workerFailure.get()?.let { throw it }
    }

    @Test
    fun queuedStopCannotKillALaterStart() = assertStopBeforeStart {
        backend.ensureStarted(project, directory, { false }, {}, {})
    }

    @Test
    fun queuedStopCannotFollowAReplacementSandboxRecord() {
        val replacement = record.copy(sandboxId = "replacement-id")
        behavior = { listed(id = replacement.sandboxId) }
        val stopped = AtomicBoolean()
        executor
            .submit {
                backend.stopServer { stopped.set(true) }
                store.save(directory, replacement)
            }
            .get(5, TimeUnit.SECONDS)
        drain()
        assertTrue(stopped.get())
        assertFalse("stop" in calls)
        assertEquals(replacement, store.recordFor(directory))
    }

    @Test
    fun lossOfOwnershipDuringLocationRegistrationNeverKillsTheReplacementServe() {
        val changed = AtomicBoolean()
        val process = startSandboxFixture {
            store.save(directory, record.copy(sandboxId = "replacement-id"))
            changed.set(true)
            true
        }
        assertTrue(backend.startFailureMessage().orEmpty(), changed.get())
        assertFalse(process.isAlive)
        assertNull(backend.getConnection())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertEquals("replacement-id", store.recordFor(directory)?.sandboxId)
        assertEquals("Only the pre-launch cleanup may exec", 1, calls.count { it == "exec" })
        assertFalse("stop" in calls)
    }

    @Test
    fun aPortRemovedDuringRegistrationNeverBecomesTheBrowserOrigin() {
        val published = AtomicBoolean(true)
        val process =
            startSandboxFixture(
                ports = { _, port ->
                    publishedPorts(if (published.get()) setOf(port) else emptySet())
                },
            ) {
                published.set(false)
                true
            }
        assertFalse(published.get())
        assertFalse(process.isAlive)
        assertNull(backend.getConnection())
        assertNull(backend.getBrowserAuth())
        assertNull(store.recordFor(directory)?.hostPort)
        assertTrue(backend.startFailureMessage().orEmpty().contains("port"))
    }

    @Test
    fun startupRetiresOnlyThePreviouslyRecordedPortAfterTheNewOriginIsReady() {
        val oldPort = 4097
        val otherPort = 4098
        record = record.copy(hostPort = oldPort)
        val events = mutableListOf<String>()
        val published = mutableSetOf(oldPort, otherPort)
        startSandboxFixture(
            ports = { command, port ->
                when {
                    "--publish" in command -> {
                        assertEquals(SbxCli.publishSpec(port), command.last())
                        events += "publish"
                        published += port
                        SbxCommandResult(0, "")
                    }
                    "--unpublish" in command -> {
                        assertEquals(SbxCli.publishSpec(oldPort), command.last())
                        assertEquals(
                            OpenCodeServerProtocol.publishedSandboxUrl(port),
                            backend.getBrowserAuth()?.url,
                        )
                        assertEquals(port, store.recordFor(directory)?.hostPort)
                        events += "retire"
                        published -= oldPort
                        SbxCommandResult(0, "")
                    }
                    else -> publishedPorts(published)
                }
            },
        ) {
            assertTrue(oldPort in published)
            events += "register"
            true
        }
        assertEquals(listOf("publish", "register", "retire"), events)
        assertEquals(setOf(otherPort, health!!.address.port), published)
    }

    @Test
    fun cancellingOldPortCleanupCannotFailAnAlreadyPublishedStart() {
        val oldPort = 4097
        record = record.copy(hostPort = oldPort)
        val cancelled = AtomicBoolean()
        val process =
            startSandboxFixture(
                ports = { command, port ->
                    if ("--unpublish" in command) {
                        assertEquals(
                            OpenCodeServerLifecycleState.RUNNING,
                            backend.getLifecycleState(),
                        )
                        cancelled.set(true)
                        throw ProcessCanceledException()
                    }
                    publishedPorts(setOf(oldPort, port))
                },
            ) {
                true
            }
        assertTrue(cancelled.get())
        assertTrue(process.isAlive)
        assertEquals(SbxFailureKind.NONE, backend.lastFailure())
        assertEquals(OpenCodeServerLifecycleState.RUNNING, backend.getLifecycleState())
        assertEquals(health!!.address.port, store.recordFor(directory)?.hostPort)
        assertEquals(backend.getBrowserAuth()?.url, backend.getServerUrl())
    }

    @Test
    fun revalidationRecoversTheSandboxLocationWithoutRestartingServe() {
        val requests = AtomicInteger()
        val process = startSandboxFixture { requests.incrementAndGet() > 1 }
        val original =
            checkNotNull(backend.getConnection()) { backend.startFailureMessage().orEmpty() }
        assertTrue(original.needsLocation)
        repeat(2) {
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            val recovered = checkNotNull(backend.getConnection())
            assertTrue(original.sameProcess(recovered))
            assertEquals(SbxCli.guestBindPath(directory), recovered.locationDirectory)
            assertEquals("project", recovered.projectID)
        }
        assertTrue(process.isAlive)
        assertEquals(2, requests.get())
        assertEquals(1, calls.count { it == "exec" })
    }

    @Test
    fun registrationRetryCannotPublishAfterASandboxStop() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val process = startSandboxFixture {
            if (requests.incrementAndGet() == 1) false
            else {
                reading.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                true
            }
        }
        val original = checkNotNull(backend.getConnection())
        calls.clear() // Exclude the pre-launch cleanup of a leftover guest serve.
        val retry =
            ApplicationManager.getApplication().executeOnPooledThread {
                backend.recoverLocation(original)
            }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            backend.stopServer()
            assertNull(backend.getConnection())
        } finally {
            release.countDown()
        }
        retry.get(5, TimeUnit.SECONDS)
        drain()
        assertNull(backend.getConnection())
        assertFalse(process.isAlive)
        assertEquals(listOf("ls", "exec", "ls", "stop"), calls.toList())
    }

    @Test
    fun transientHealthFailureStillCompletesTheSandboxLocationCheck() {
        val requests = AtomicInteger()
        val process = startSandboxFixture { requests.incrementAndGet() > 1 }
        val original = checkNotNull(backend.getConnection())
        missNextHealthCheck.set(true)
        val verified = CountDownLatch(1)
        backend.verifyServerNow { verified.countDown() }
        drain()
        val recovered = checkNotNull(backend.getConnection())
        assertEquals(SbxCli.guestBindPath(directory), recovered.locationDirectory)
        assertTrue(original.sameProcess(recovered))
        assertTrue(verified.await(5, TimeUnit.SECONDS))
        assertTrue(process.isAlive)
        assertEquals(2, requests.get())
    }

    @Test
    fun replacementDuringLocationRetryReceivesNeitherTheCallbackNorCleanup() {
        val requests = AtomicInteger()
        val process = startSandboxFixture {
            if (requests.incrementAndGet() == 1) false
            else {
                store.save(directory, record.copy(sandboxId = "replacement-id"))
                true
            }
        }
        val verified = AtomicBoolean()
        backend.verifyServerNow { verified.set(true) }
        drain()
        ApplicationManager.getApplication().invokeAndWait {}
        assertEquals(2, requests.get())
        assertFalse(verified.get())
        assertNull(backend.getConnection()?.locationDirectory)
        backend.stopServer()
        drain()
        assertFalse(process.isAlive)
        assertEquals(1, calls.count { it == "exec" })
        assertFalse("stop" in calls)
    }

    @Test
    fun sameVmWithUpdatedSettingsStillStopsTheTrackedServe() {
        val process = startSandboxFixture { true }
        val current = checkNotNull(store.recordFor(directory))
        store.save(directory, current.copy(kits = "extra"))
        backend.stopServer()
        drain()
        assertFalse(process.isAlive)
        assertEquals(listOf("ls", "exec", "ls", "stop"), calls.takeLast(4))
    }

    @Test
    fun replacementWhileStartCallbackIsWaitingCannotOpenTheOldSandbox() {
        startSandboxFixture { true }
        val result = AtomicReference<String>()
        val app = ApplicationManager.getApplication()
        app.invokeAndWait {
            backend.ensureStarted(
                project,
                directory,
                { true },
                { result.set("started") },
                { result.set("failed") },
            )
            drain()
            store.save(directory, record.copy(sandboxId = "replacement-id"))
        }
        app.invokeAndWait {}
        assertEquals("failed", result.get())
        assertNull(backend.getConnection())
        assertNull(backend.getBrowserUrl())
        assertNull(backend.getBrowserAuth())
    }

    @Test
    fun stopWithdrawsTheConnectionBeforeTheSandboxWorkerCanRun() {
        val process = startSandboxFixture { true }
        val original = checkNotNull(backend.getConnection())
        executor
            .submit {
                backend.stopServer()
                assertTrue(process.isAlive)
                assertNull(backend.getConnection())
                assertNull(backend.getBrowserUrl())
                // The parked page can still authenticate while its own VM is shutting down.
                val auth = checkNotNull(backend.getBrowserAuth())
                assertEquals(original.browserUrl, auth.url)
                assertTrue(original.password == auth.password)
            }
            .get(5, TimeUnit.SECONDS)
        drain()
        assertFalse(process.isAlive)
        assertNotNull(backend.getBrowserAuth())
        store.save(directory, record.copy(sandboxId = "replacement-id"))
        assertNull(backend.getBrowserAuth())
    }

    @Test
    fun revalidationNeverLaunchesTheReplacementWhenServeOwnershipWasLost() {
        val process = startSandboxFixture { true }
        store.save(directory, record.copy(sandboxId = "replacement-id"))
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertNull(backend.getConnection())
        assertFalse(process.isAlive)
        assertEquals(1, calls.count { it == "exec" })
        assertFalse("stop" in calls)
    }

    @Test
    fun retryAfterCancellingAQueuedStartShowsFreshProgressImmediately() {
        // Hold the serial worker so that neither start can finish before the UI reads its state.
        executor
            .submit {
                backend.ensureStarted(project, directory, { false }, {}, {})
                backend.stopServer()
                assertEquals(SbxFailureKind.CANCELLED, backend.lastFailure())
                backend.restartServer(project, directory, { false }, {}, {})
                assertEquals(SbxFailureKind.NONE, backend.lastFailure())
                assertEquals(OpenCodeServerLifecycleState.STARTING, backend.getLifecycleState())
            }
            .get(5, TimeUnit.SECONDS)
        drain()
    }

    @Test
    fun setupChecksRunOnSerialWorkerAfterPendingStop() {
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(
                    directory,
                    hostPort = OpenCodeSettingsState.getInstance().hostPortOrNull(),
                ),
            ),
        )
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed(if (calls.contains("stop")) "stopped" else "running")
                "stop" -> SbxCommandResult(0, "")
                else -> error("Setup checks must not boot stopped sandbox")
            }
        }
        backend.stopServer()
        val steps = backend.checkSetup().get(5, TimeUnit.SECONDS)
        assertEquals(listOf("ls", "stop", "ls"), calls.toList())
        assertFalse(steps.last().done)
        assertTrue(steps.last().detail.contains("Start this sandbox"))
    }

    @Test
    fun restartAlsoWaitsForQueuedStop() = assertStopBeforeStart {
        backend.restartServer(project, directory, { false }, {}, {})
    }

    @Test
    fun resetWaitsForStopThenRemovesBeforeStarting() {
        saveSandboxSpec()
        assertStopBeforeStart(
            expected = listOf("ls", "stop", "ls", "rm", "version", "diagnose", "daemon"),
        ) {
            resetSandbox()
        }
        assertNull(store.recordFor(directory))
    }

    @Test
    fun diagnoseFallsBackOnlyForUnsupportedFormatFlag() {
        val commands = mutableListOf<List<String>>()
        behavior = { command ->
            when (command[1]) {
                "diagnose" -> {
                    commands += command
                    if ("--format" in command) SbxCommandResult(1, "unknown flag: --format")
                    else SbxCommandResult(0, "{}")
                }
                "version" -> SbxCommandResult(0, "sbx version v0.53.0")
                "daemon" -> SbxCommandResult(19, "stop after diagnose")
                else -> error("Unexpected command $command")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        val executable = commands.first().first()
        assertEquals(
            listOf(
                SbxCli.buildDiagnoseJsonCommand(executable),
                SbxCli.buildLegacyDiagnoseJsonCommand(executable),
            ),
            commands,
        )
        assertFalse(SbxCli.optionUnsupported("failed to format diagnostic report", "--format"))
    }

    @Test
    fun legacyDaemonFallbackIsUsedOnlyWhenDetachIsUnsupported() {
        val daemonCommands = mutableListOf<List<String>>()
        behavior = { command ->
            when (command[1]) {
                "daemon" -> {
                    daemonCommands += command
                    if (command.last() == "--detach") SbxCommandResult(2, "unknown flag: --detach")
                    else SbxCommandResult(0, "started")
                }
                "ls" -> SbxCommandResult(19, "stop after daemon")
                else -> SbxCommandResult(0, "")
            }
        }

        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()

        val executable = daemonCommands.first().first()
        assertEquals(
            listOf(
                SbxCli.buildDaemonStartCommand(executable),
                SbxCli.buildLegacyDaemonStartCommand(executable),
            ),
            daemonCommands,
        )
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertFalse(calls.contains("create"))
    }

    @Test
    fun daemonStartupErrorDoesNotRetryInForeground() {
        behavior = { command ->
            if (command[1] == "daemon") SbxCommandResult(-1, "Command timed out after 60000ms")
            else SbxCommandResult(0, "")
        }

        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()

        assertEquals(1, calls.count { it == "daemon" })
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
    }

    @Test
    fun failedPolicyCheckOffersARecheckInsteadOfClaimingThePolicyIsMissing() {
        val empty = """{"rules":[]}"""
        for ((result, failure) in
            listOf(
                SbxCommandResult(1, empty) to SbxFailureKind.POLICY_CHECK_FAILED,
                SbxCommandResult(0, "{}") to SbxFailureKind.POLICY_CHECK_FAILED,
                SbxCommandResult(0, empty) to SbxFailureKind.POLICY_UNINITIALIZED,
            )) {
            behavior = { command ->
                when (command[1]) {
                    "ls" -> listed()
                    "policy" -> {
                        assertEquals("ls", command[2])
                        result
                    }
                    else -> SbxCommandResult(0, "")
                }
            }
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertEquals(failure, backend.lastFailure())
            val message = checkNotNull(backend.startFailureMessage())
            assertEquals(
                failure == SbxFailureKind.POLICY_CHECK_FAILED,
                message.contains("Check Network Policy"),
            )
            assertEquals(
                failure == SbxFailureKind.POLICY_UNINITIALIZED,
                message.contains("Set Up Default Network Policy"),
            )
            assertFalse(OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent)
        }
    }

    @Test
    fun upgradeRunsOpencodeUpgradeAndSurfacesCliOutputAsStage() {
        var stageDuringUpgrade: String? = null
        val original = behavior
        behavior = { command ->
            if (command.contains("upgrade")) {
                assertEquals(SbxCli.buildExecUpgradeCommand(command[0], record.name), command)
                stageDuringUpgrade = backend.startupStage()
                SbxCommandResult(0, "Upgraded to 1.19.5")
            } else {
                original(command)
            }
        }
        upgradeSandbox()
        drain()
        assertEquals("Upgrading OpenCode…", stageDuringUpgrade)
        assertTrue(calls.contains("exec"))
        assertTrue(calls.indexOf("exec") < calls.indexOf("diagnose"))
    }

    @Test
    fun failedUpgradeKeepsSessionsAndDoesNotStartServe() {
        val original = behavior
        behavior = { command ->
            if (command.contains("upgrade")) {
                SbxCommandResult(1, "upgrade failed")
            } else {
                original(command)
            }
        }
        upgradeSandbox()
        drain()
        assertEquals(SbxFailureKind.UPGRADE_FAILED, backend.lastFailure())
        assertFalse(calls.contains("diagnose"))
    }

    @Test
    fun dockersOpenCode2KitIsUpgradedWithOpenCodesInstaller() {
        val settings = OpenCodeSettingsState.getInstance()
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                    .copy(useSandbox = true, openCodeVersion = SbxOpenCodeVersion.V2),
            ),
        )
        var upgraded = false
        val original = behavior
        behavior = { command ->
            if (decodedGuestScript(command)?.contains("opencode upgrade") == true) {
                assertEquals(
                    SbxCli.buildExecUpgradeCommand(command[0], record.name, SbxOpenCodeVersion.V2),
                    command,
                )
                upgraded = true
                SbxCommandResult(0, "opencode v2.3.1")
            } else {
                original(command)
            }
        }
        upgradeSandbox()
        drain()
        assertTrue(upgraded)
        assertNotEquals(SbxFailureKind.UPGRADE_FAILED, backend.lastFailure())
        assertTrue(calls.contains("diagnose"))
    }

    @Test
    fun leftoverGuestServeIsKilledBeforeLaunch() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(useSandbox = true, enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        store.save(
            directory,
            record.copy(kits = SbxCli.normalizeLineList(spec.kits.joinToString("\n"))),
        )
        var pkills = 0
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("running")
                "exec" -> {
                    if (decodedGuestScript(command)?.contains("pkill -TERM") == true) pkills++
                    SbxCommandResult(0, "")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals("No host serve process existed, yet a guest serve may", 1, pkills)
    }

    @Test
    fun resetLeavesBackendAbleToStartAgain() {
        saveSandboxSpec()
        resetSandbox()
        drain()
        calls.clear()
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(listOf("version", "diagnose", "daemon"), calls.toList())
    }

    @Test
    fun sbxWithoutDockersOpenCodeKitStopsBeforeTouchingSandboxes() {
        behavior = { command ->
            when (command[1]) {
                "version" -> SbxCommandResult(0, "sbx version v0.49.1 c5b19951af")
                else -> error("An old sbx would create the retired OpenCode 1.x template")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(listOf("version"), calls.toList())
        assertEquals(SbxFailureKind.SBX_TOO_OLD, backend.lastFailure())
        val message = backend.startFailureMessage()!!
        assertTrue(message.contains("0.49.1"))
        assertTrue(message.contains(SbxCli.MINIMUM_SBX_VERSION))
    }

    @Test
    fun vmWithThePluginInstalledOpenCodeMustBeRecreatedFor2x() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val legacyVm =
            listed("running", listOf(directory, SbxCli.legacyGuestOpenCodeDataHome(record.name)))
        fun start(version: SbxOpenCodeVersion) {
            calls.clear()
            assertNotNull(
                SbxLaunchSpec.persist(
                    SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                        .copy(
                            useSandbox = true,
                            enableIntellijMcp = false,
                            openCodeVersion = version,
                        ),
                ),
            )
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
        }
        behavior = { command ->
            when (command[1]) {
                "ls" -> legacyVm
                "exec" -> error("The legacy VM must not start serve for 2.x")
                else -> SbxCommandResult(0, "")
            }
        }
        start(SbxOpenCodeVersion.V2)
        assertEquals(SbxFailureKind.RECREATE_REQUIRED, backend.lastFailure())
        val reviewed = target()
        assertFalse(reviewed.canUpgrade)
        assertFalse(backend.performSandboxAction(project, reviewed, SbxSandboxAction.UPGRADE))
        assertTrue(backend.pendingRecreateReasons().single().contains("Docker's sandbox kit"))
        assertFalse(calls.contains("rm"))
        assertFalse(calls.contains("create"))

        behavior = { command ->
            when (command[1]) {
                "ls" -> legacyVm
                "exec" -> SbxCommandResult(1, "stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        start(SbxOpenCodeVersion.V1)
        assertTrue("1.x never launched that copy", calls.contains("exec"))
        assertTrue(backend.pendingRecreateReasons().isEmpty())
    }

    @Test
    fun kitNeedingNewPermissionsOffersRecreateInsteadOfAnUnansweredPrompt() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(useSandbox = true, kits = listOf("./network-kit"), enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        acknowledge(spec)
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("running")
                "kit" ->
                    SbxCommandResult(
                        1,
                        "warning: this change requests permissions beyond what this sandbox was granted\n" +
                            "  + network.runtime.allow: api.mistral.ai\n" +
                            "error: stdin is not a terminal; run this command in a terminal to answer the prompt",
                    )
                "exec" -> error("Start must stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxFailureKind.RECREATE_REQUIRED, backend.lastFailure())
        assertTrue(backend.pendingRecreateReasons().single().contains("./network-kit"))
        assertEquals("Not recorded as installed", "", store.recordFor(directory)?.kits)
        assertFalse(calls.contains("rm"))
        assertFalse(calls.contains("create"))
    }

    @Test
    fun appendedKitsPreserveSandboxAndCheckpointSuccessfulAdditions() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    kits = listOf("./first-kit", "./second-kit"),
                    enableIntellijMcp = false,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        acknowledge(spec)
        val added = mutableListOf<String>()
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped")
                "kit" -> {
                    assertEquals("add", command[2])
                    added += command.last()
                    if (command.last() == "./second-kit")
                        SbxCommandResult(21, "unsupported kit field")
                    else SbxCommandResult(0, "kit added")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(listOf("./first-kit", "./second-kit"), added)
        assertEquals(record.copy(kits = "./first-kit"), store.recordFor(directory))
        assertFalse(calls.contains("rm"))
        assertFalse(calls.contains("create"))
        assertTrue(backend.startFailureMessage()!!.contains("Add sandbox kit failed (exit 21)"))

        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(listOf("./first-kit", "./second-kit", "./second-kit"), added)
        assertFalse("Do not retry an already installed kit or delete the VM", calls.contains("rm"))
    }

    @Test
    fun projectSpecControlsProvisioningAndCreateFailureIsReported() {
        store.remove(directory)
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    memory = "8g",
                    cpus = "4",
                    kits = listOf("./opencode-network-kit"),
                    hostPort = 49123,
                    enableIntellijMcp = false,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        acknowledge(spec)
        var createArgs: List<String>? = null
        behavior = { command ->
            when (command[1]) {
                "ls" -> SbxCommandResult(0, """{"sandboxes":[]}""")
                "create" -> {
                    createArgs = command
                    SbxCommandResult(21, "kit source not allowed")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(listOf("version", "diagnose", "daemon", "ls", "create"), calls.toList())
        assertEquals(Path.of(directory), createWorkingDirectory)
        assertEquals(
            SbxCli.buildCreateCommand(
                settings.sbxBinaryPath,
                record.name,
                directory,
                memory = "8g",
                cpus = "4",
                hostPort = 49123,
                kits = spec.kits,
                extraWorkspaces =
                    SbxCli.extraMountCreateArgs(
                        SbxCli.sandboxProtectMounts(directory, spec.kits) +
                            listOf(SbxCli.persistSandboxMount(record.name)),
                        directory,
                    ),
                agent = SbxCli.V1_KIT,
            ),
            createArgs,
        )
        assertEquals(spec, SbxLaunchSpec.load(directory))
        assertTrue(backend.startFailureMessage()!!.contains("Create sandbox failed (exit 21)"))
        assertTrue(backend.startFailureMessage()!!.contains("kit source not allowed"))
        assertNull(backend.getStartupProgress()!!.portConflict)
    }

    @Test
    fun createFailureIdentifiesOnlyTheRequestedHostPortWithLogsDisabled() {
        store.remove(directory)
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = 49123)
                .copy(useSandbox = true, enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        var failedPort = 49124
        behavior = { command ->
            when (command[1]) {
                "ls" -> SbxCommandResult(0, "[]")
                "create" ->
                    SbxCommandResult(
                        1,
                        "error: publish host 127.0.0.1:$failedPort -> sandbox port 4096/tcp4: port not available: " +
                            "mapping ports: failed to bind host port 127.0.0.1:$failedPort: address already in use",
                    )
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertNull(backend.getStartupProgress()!!.portConflict)
        failedPort = 49123
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertEquals(49123, backend.getStartupProgress()!!.portConflict?.port)
        assertNull(store.recordFor(directory))
    }

    @Test
    fun pinnedImageIsCreatedRecordedAndAChangedPinWarnsUntilReset() {
        store.remove(directory)
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    enableIntellijMcp = false,
                    openCodeVersion = SbxOpenCodeVersion.V2,
                    openCodeImage = "2.2.7",
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        acknowledge(spec)
        var created = false
        var createArgs: List<String>? = null
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    if (created)
                        listed(
                            workspaces =
                                listOf(directory, SbxCli.sandboxPersistDataHome(record.name)),
                        )
                    else SbxCommandResult(0, "[]")
                "create" -> {
                    created = true
                    createArgs = command
                    SbxCommandResult(0, "")
                }
                "exec" -> SbxCommandResult(1, "stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        val pinned = "docker.io/sbx/opencode:2.2.7"
        assertEquals(
            listOf(pinned, directory),
            createArgs!!.drop(createArgs.indexOf(pinned)).take(2),
        )
        assertEquals(pinned, store.recordFor(directory)!!.openCodeImage)
        assertTrue(backend.consumeCreateStaleWarning().isEmpty())

        assertNotNull(SbxLaunchSpec.persist(spec.copy(openCodeImage = null)))
        calls.clear()
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("A changed pin never recreates on its own", calls.contains("rm"))
        assertFalse(calls.contains("create"))
        assertEquals(listOf("Docker image latest"), backend.consumeCreateStaleWarning())
    }

    @Test
    fun sandboxCreateStreamsProgressBeforeCommandReturnsWithoutDiskLogging() {
        store.remove(directory)
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        assertFalse(settings.enableServerLogs)
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                    .copy(
                        useSandbox = true,
                        enableIntellijMcp = false,
                    ),
            ),
        )
        lateinit var subject: SbxOpenCodeServerBackend
        var observedDuringCreate: OpenCodeStartupProgress? = null
        var indicatorText: String? = null
        var generationStartedAt: Long? = null
        val runner =
            object : SbxCommandRunner {
                override fun run(
                    command: List<String>,
                    env: Map<String, String>,
                    timeoutMillis: Long,
                    workingDirectory: Path?,
                ) =
                    if (command[1] == "ls") SbxCommandResult(0, """{"sandboxes":[]}""")
                    else SbxCommandResult(0, "")

                override fun run(
                    command: List<String>,
                    env: Map<String, String>,
                    timeoutMillis: Long,
                    workingDirectory: Path?,
                    onOutputLine: (String) -> Unit,
                ): SbxCommandResult {
                    if (command[1] != "create")
                        return run(command, env, timeoutMillis, workingDirectory)
                    onOutputLine("Downloaded base image layer")
                    observedDuringCreate = subject.getStartupProgress()
                    indicatorText = ProgressManager.getGlobalProgressIndicator()?.text
                    generationStartedAt = subject.getServerGenerationStartedAtMillis()
                    return SbxCommandResult(21, "stop after progress probe")
                }
            }
        val worker = lifecycleWorker()
        subject =
            SbxOpenCodeServerBackend(
                directory,
                runner,
                { store },
                worker,
                trustCheck = { _, _ -> true },
                projectDirectory = { selectedDirectory },
            )
        // The disposed-project path uses EmptyProgressIndicator, which discards text.
        val liveProject = MockProject(null, disposable.disposable)
        try {
            subject.ensureStarted(liveProject, directory, { false }, {}, {})
            worker.submit {}.get(10, TimeUnit.SECONDS)
            val progress = checkNotNull(observedDuringCreate)
            assertEquals("Creating sandbox…", indicatorText)
            assertEquals(0L, generationStartedAt)
            assertEquals(SbxFailureKind.COMMAND_FAILED, subject.lastFailure())
            assertTrue(progress.stage.contains("Creating sandbox"))
            assertTrue(progress.recentOutput.contains("Downloaded base image layer"))
            assertTrue(progress.elapsedMillis < 10_000)
        } finally {
            subject.dispose()
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(liveProject) }
        }
    }

    @Test
    fun untrustedProjectNeverCreatesASandbox() {
        store.remove(directory)
        trusted = false
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(
                    directory,
                    hostPort = OpenCodeSettingsState.getInstance().hostPortOrNull(),
                )
                .copy(useSandbox = true, enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        behavior = { command ->
            if (command[1] == "ls") SbxCommandResult(0, """{"sandboxes":[]}""")
            else SbxCommandResult(0, "")
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("create"))
        assertEquals(SbxFailureKind.UNTRUSTED_PROJECT, backend.lastFailure())
    }

    @Test
    fun writableMissingOrDuplicateConfigMountNeverReachesAnExistingOrAdoptedVm() {
        val spec = prepareConfigShare()
        store.acknowledgeExposure(
            directory,
            SbxExposure.of(spec, directory, hostConfigDir = hostConfig).fingerprint,
        )
        for (adopted in listOf(false, true)) {
            store.save(directory, record.copy(adopted = adopted, shareHostConfig = !adopted))
            for (mounts in
                listOf(
                    emptyList(),
                    listOf(hostConfig.toString()),
                    listOf("$hostConfig:ro", hostConfig.toString()),
                    listOf("$hostConfig:ro", "$hostConfig/commands"),
                )) {
                behavior = { command ->
                    if (command[1] == "ls") listed(workspaces = listOf(directory) + mounts)
                    else SbxCommandResult(0, "")
                }
                backend.ensureStarted(project, directory, { false }, {}, {})
                drain()
                assertEquals(
                    backend.startFailureMessage(),
                    SbxFailureKind.RECREATE_REQUIRED,
                    backend.lastFailure(),
                )
                assertTrue(
                    backend.startFailureMessage(),
                    SbxCli.SHARED_CONFIG_REQUIRED in backend.pendingRecreateReasons(),
                )
                assertTrue(backend.startFailureMessage().orEmpty().contains("sbx ls --json"))
            }
        }
        assertTrue(forwardedConfig.isEmpty())
        assertFalse(calls.any { it in setOf("exec", "create", "kit", "rm", "policy") })
    }

    @Test
    fun configShareOnAnAdoptedVmRechecksApprovalTrustAndInventoryBeforeLaunch() {
        prepareConfigShare()
        store.save(directory, record.copy(adopted = true))
        var afterKill = false
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    listed(
                        workspaces =
                            listOf(directory, if (afterKill) "$hostConfig" else "$hostConfig:ro"),
                    )
                "exec" -> {
                    afterKill = true
                    SbxCommandResult(0, "")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        fun start(expected: SbxFailureKind) {
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertEquals(backend.startFailureMessage(), expected, backend.lastFailure())
            assertTrue(forwardedConfig.isEmpty())
        }
        start(SbxFailureKind.EXPOSURE_UNCONFIRMED)
        assertTrue(backend.acknowledgeExposure())
        trusted = false
        start(SbxFailureKind.UNTRUSTED_PROJECT)
        assertFalse(afterKill)
        trusted = true
        start(SbxFailureKind.RECREATE_REQUIRED)
        assertTrue(afterKill)
        assertFalse(calls.any { it in setOf("create", "rm", "policy") })
    }

    @Test
    fun createdSandboxWithAWritableConfigBindIsKeptForExplicitResetWithoutLaunching() {
        val spec = prepareConfigShare()
        store.remove(directory)
        store.acknowledgeExposure(
            directory,
            SbxExposure.of(spec, directory, hostConfigDir = hostConfig).fingerprint,
        )
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    if ("create" in calls)
                        listed(workspaces = listOf(directory, hostConfig.toString()))
                    else SbxCommandResult(0, "[]")
                "create" -> {
                    assertTrue(command.contains("${SbxCli.posixPath(hostConfig.toString())}:ro"))
                    SbxCommandResult(0, "")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(
            backend.startFailureMessage(),
            SbxFailureKind.RECREATE_REQUIRED,
            backend.lastFailure(),
        )
        assertEquals(record.sandboxId, store.recordFor(directory)?.sandboxId)
        assertTrue(forwardedConfig.isEmpty())
        assertFalse(calls.any { it in setOf("exec", "rm", "policy") })
    }

    @Test
    fun missingHostConfigKeepsTheGuestDefaultsAndHasNoCommandRoot() {
        startSandboxFixture(shareConfig = true) { true }
        val connection =
            checkNotNull(backend.getConnection()) { backend.startFailureMessage().orEmpty() }
        assertNull(connection.sandboxSharedConfig)
        assertTrue(forwardedConfig.single().isEmpty())
    }

    @Test
    fun overlappingGuestLinksBlockResetBeforeRemovingTheExistingSandbox() {
        val spec = prepareConfigShare()
        val guest = SbxCli.guestBindPath(hostConfig.toString())
        val link = SbxExtraMount(directory, "$guest/commands")
        assertNotNull(SbxLaunchSpec.persist(spec.copy(extraMounts = listOf(link))))
        behavior = { command ->
            if (command[1] == "ls") listed(workspaces = listOf(directory, "$hostConfig:ro"))
            else SbxCommandResult(0, "")
        }
        resetSandbox()
        drain()
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertTrue(backend.startFailureMessage().orEmpty().contains("overlaps"))
        assertEquals(record, store.recordFor(directory))
        assertFalse(calls.any { it in setOf("exec", "create", "rm", "policy") })
    }

    @Test
    fun changingTheConfigAliasDuringGuestSetupRequiresReviewOfTheNewDirectory() {
        val spec = prepareConfigShare()
        val initial = home.newFolder("first").toPath().toRealPath()
        val changed = home.newFolder("second").toPath().toRealPath()
        Files.delete(hostConfig)
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(hostConfig, initial) }.isSuccess,
        )
        store.save(directory, record.copy(shareHostConfig = true))
        store.acknowledgeExposure(
            directory,
            SbxExposure.of(spec, directory, hostConfigDir = hostConfig).fingerprint,
        )
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    listed(
                        workspaces =
                            listOf(
                                directory,
                                "$initial:${SbxCli.guestBindPath(hostConfig.toString())}:ro",
                            ),
                    )
                "exec" -> {
                    Files.delete(hostConfig)
                    Files.createSymbolicLink(hostConfig, changed)
                    SbxCommandResult(0, "")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(
            backend.startFailureMessage(),
            SbxFailureKind.EXPOSURE_UNCONFIRMED,
            backend.lastFailure(),
        )
        assertTrue(
            backend
                .pendingExposure()!!
                .items
                .single()
                .contains(SbxCli.posixPath(changed.toString())),
        )
        assertTrue(forwardedConfig.isEmpty())
    }

    @Test
    fun onlyVerifiedShareSuppliesTheGuestConfigurationAndCommandRoot() {
        Files.createDirectory(hostConfig)
        Files.writeString(
            hostConfig.resolve("opencode.json"),
            """{"mcp":{"local":{"type":"remote","url":"http://localhost:55123/mcp"},"ide-alias":{"type":"remote","url":"http://localhost:64342/stream"}}}""",
        )
        startSandboxFixture(shareConfig = true) { true }
        val connection =
            checkNotNull(backend.getConnection()) { backend.startFailureMessage().orEmpty() }
        assertEquals(hostConfig.toString(), connection.sandboxSharedConfig)
        val env = forwardedConfig.single()
        assertEquals(SbxCli.guestBindPath(hostConfig.parent.toString()), env["XDG_CONFIG_HOME"])
        val overlay = checkNotNull(env[SbxCli.CONFIG_OVERLAY_ENV])
        assertTrue(overlay.contains("host.docker.internal:55123/mcp"))
        assertFalse(overlay.contains("64342"))
        assertFalse("policy" in calls)
    }

    @Test
    fun sharingAloneNeverForwardsTheListenerThatOpenedDuringGuestSetup() {
        Files.createDirectory(hostConfig)
        Files.writeString(
            hostConfig.resolve("opencode.json"),
            """{"mcp":{"alias":{"type":"remote","url":"http://localhost:55123/stream"}}}""",
        )
        startSandboxFixture(
            shareConfig = true,
            afterKill = {
                mcp =
                    IntellijMcpServerStartupStatus.running(
                        streamUrl = "http://localhost:55123/stream",
                    )
            },
        ) {
            true
        }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        assertEquals(
            mapOf("XDG_CONFIG_HOME" to SbxCli.guestBindPath(hostConfig.parent.toString())),
            forwardedConfig.single(),
        )
        assertFalse("policy" in calls)
    }

    private fun prepareConfigShare(): SbxLaunchSpec {
        Files.createDirectory(hostConfig)
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(directory)
                .copy(
                    useSandbox = true,
                    persistSandboxSessions = false,
                    protectSandboxFiles = false,
                    shareHostOpencodeConfig = true,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        return spec
    }

    @Test
    fun existingAndAdoptedSandboxesNeedTrustAndApprovalForTheActualMcpPort() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(directory).copy(useSandbox = true, enableIntellijMcp = true)
        assertNotNull(SbxLaunchSpec.persist(spec))
        val grants = mutableListOf<List<String>>()
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed()
                "policy" -> {
                    grants += command.drop(1)
                    SbxCommandResult(1, "stop at policy request")
                }
                "exec" -> SbxCommandResult(1, "unexpected guest work")
                else -> SbxCommandResult(0, "")
            }
        }
        fun start(expected: SbxFailureKind) {
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertEquals(expected, backend.lastFailure())
        }
        for (adopted in listOf(false, true)) {
            store.save(directory, record.copy(adopted = adopted))
            store.acknowledgeExposure(directory, "")
            grants.clear()
            mcp =
                IntellijMcpServerStartupStatus.running(streamUrl = "http://127.0.0.1:64342/stream")
            start(SbxFailureKind.EXPOSURE_UNCONFIRMED)
            assertTrue(backend.pendingExposure()!!.items.single().contains("localhost:64342"))
            val first = backend.pendingExposure()!!
            backend.acknowledgeExposure(first)
            trusted = false
            start(SbxFailureKind.UNTRUSTED_PROJECT)
            trusted = true
            mcp =
                IntellijMcpServerStartupStatus.running(streamUrl = "http://127.0.0.1:61777/stream")
            start(SbxFailureKind.EXPOSURE_UNCONFIRMED)
            assertTrue(backend.pendingExposure()!!.items.single().contains("localhost:61777"))
            assertNotEquals(first.fingerprint, backend.pendingExposure()!!.fingerprint)
            assertTrue(grants.isEmpty())
            backend.acknowledgeExposure()
            start(SbxFailureKind.COMMAND_FAILED)
            assertEquals(
                listOf("policy", "allow", "network", "--sandbox", record.name, "localhost:61777"),
                grants.single(),
            )
        }
        assertFalse(
            "No recreation or guest command needed",
            calls.any { it in listOf("create", "exec", "rm") },
        )
    }

    @Test
    fun stopRemovesOnlyTheNewMcpRuleEvenIfAnAdoptedVmIsAlreadyStopped() {
        record = record.copy(adopted = true)
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy) { true }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        assertTrue(policy.present)
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertTrue(policy.present)
        assertEquals(1, policy.grants)
        val serveBehavior = behavior
        behavior = { command ->
            if (command[1] == "ls") listed("stopped") else serveBehavior(command)
        }
        backend.stopServer()
        drain()
        assertFalse("Stop left the IDE port open", policy.present)
        assertEquals(1, policy.removals)
        backend.stopServer()
        drain()
        assertEquals(1, policy.removals)
        assertFalse("stop" in calls)
    }

    @Test
    fun aDuplicateGrantSurvivesFailedStartupAndStop() {
        val policy = McpPolicy(record.name).apply { present = true }
        startSandboxFixture(policy = policy, ports = { _, _ -> SbxCommandResult(1, "failed") }) {
            true
        }
        assertNull(backend.getConnection())
        assertEquals(1, policy.grants)
        backend.stopServer()
        drain()
        assertTrue(policy.present)
        assertEquals(0, policy.removals)
    }

    @Test
    fun retryRechecksAnUnconfirmedRemovalBeforeReusingTheSandbox() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy) { true }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        val original = behavior
        behavior = { command ->
            if (command.drop(1).take(2) == listOf("policy", "rm"))
                SbxCommandResult(-1, "temporary failure")
            else original(command)
        }
        backend.stopServer()
        drain()
        assertTrue(policy.present)
        // Turning off MCP must not silently restart a VM while the old grant is still open.
        val spec = checkNotNull(SbxLaunchSpec.load(directory))
        assertNotNull(SbxLaunchSpec.persist(spec.copy(enableIntellijMcp = false)))
        serve = SandboxServe()
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertNull(backend.getConnection())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertTrue(backend.startFailureMessage().orEmpty().contains("sbx policy ls"))
        assertEquals(1, forwardedConfig.size)
        behavior = { command ->
            if (command.drop(1).take(2) == listOf("policy", "ls"))
                SbxCommandResult(0, """{"rules":[""")
            else original(command)
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertNull(backend.getConnection())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertTrue(policy.present)
        assertEquals(1, forwardedConfig.size)
        behavior = original
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        assertFalse(policy.present)
        assertEquals(1, policy.removals)
        assertEquals(1, policy.grants)
        assertTrue(forwardedConfig.last().isEmpty())
    }

    @Test
    fun restartDoesNotTurnAFailedPolicyLookupIntoAPreExistingGrant() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy) { true }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        val original = behavior
        behavior = { command ->
            if (command.drop(1).take(2) == listOf("policy", "ls"))
                SbxCommandResult(1, "temporary failure")
            else original(command)
        }
        backend.stopServer()
        drain()
        assertTrue(policy.present)
        behavior = original
        serve = SandboxServe()
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        assertEquals(1, policy.removals)
        assertEquals(2, policy.grants)
        backend.stopServer()
        drain()
        assertFalse(policy.present)
        assertEquals(2, policy.removals)
    }

    @Test
    fun timeoutAfterGrantRollsBackBeforeAnyGuestProcessIsRecorded() {
        val policy = McpPolicy(record.name).apply { grantExit = -1 }
        startSandboxFixture(policy = policy) { true }
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertFalse("exec" in calls)
        assertFalse("A failed command can still have created a rule", policy.present)
        assertEquals(1, policy.removals)
    }

    @Test
    fun stopDuringGrantRollsBackBeforeReusingTheVm() {
        val policy = McpPolicy(record.name).apply { afterGrant = { backend.stopServer() } }
        startSandboxFixture(policy = policy) { true }
        drain()
        assertNull(backend.getConnection())
        assertFalse("exec" in calls)
        assertFalse(policy.present)
        assertEquals(1, policy.removals)
    }

    @Test
    fun losingTheIdeListenerDuringGrantWithdrawsAccessBeforeLaunching() {
        val policy =
            McpPolicy(record.name).apply {
                afterGrant = {
                    mcp =
                        IntellijMcpServerStartupStatus(
                            IntellijMcpServerStartupState.NOT_CONFIGURED_OR_DISABLED,
                            "Disabled",
                        )
                }
            }
        startSandboxFixture(policy = policy) { true }
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertFalse("exec" in calls)
        assertFalse(policy.present)
        assertEquals(1, policy.removals)
    }

    @Test
    fun movingTheIdeListenerDuringGuestCleanupCannotLaunchWithTheOldGrant() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(
            policy = policy,
            afterKill = {
                mcp =
                    IntellijMcpServerStartupStatus.running(
                        streamUrl = "http://localhost:61777/stream",
                    )
            },
        ) {
            true
        }
        assertTrue(forwardedConfig.isEmpty())
        assertTrue(backend.startFailureMessage().orEmpty().contains("endpoint changed"))
        assertFalse(policy.present)
        assertEquals(1, policy.removals)
    }

    @Test
    fun trustWithdrawnAfterTheGrantBlocksLaunchAndRevokesTheRule() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy, afterKill = { trusted = false }) { true }
        assertTrue(forwardedConfig.isEmpty())
        assertEquals(SbxFailureKind.UNTRUSTED_PROJECT, backend.lastFailure())
        assertFalse(policy.present)
        assertEquals(1, policy.removals)
    }

    @Test
    fun replacingTheVmDuringGuestCleanupCannotReceiveTheOverlayOrCleanup() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(
            policy = policy,
            afterKill = {
                val original = behavior
                behavior = { command ->
                    if (command[1] == "ls") listed(id = "replacement-id") else original(command)
                }
            },
        ) {
            true
        }
        assertTrue(forwardedConfig.isEmpty())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertEquals(0, policy.removals)
    }

    @Test
    fun anExistingVmWithoutSharedMountsIsVerifiedBeforeGuestCleanup() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        saveSandboxSpec()
        var first = true
        behavior = { command ->
            when (command[1]) {
                "ls" -> if (first) listed().also { first = false } else listed(id = "replacement")
                "exec" -> SbxCommandResult(23, "unexpected cleanup")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("exec" in calls)
        assertTrue(forwardedConfig.isEmpty())
        assertEquals(record, store.recordFor(directory))
        assertTrue(backend.startFailureMessage().orEmpty().contains("changed"))
    }

    @Test
    fun replacingAnUnsharedVmDuringGuestCleanupCannotReceiveTheServePassword() {
        startSandboxFixture(afterKill = { behavior = { listed(id = "replacement") } }) { true }
        assertTrue(forwardedConfig.isEmpty())
        assertNull(backend.getConnection())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
    }

    @Test
    fun stopCannotFollowAReplacementAfterStoppingTheGuestProcess() {
        val process = startSandboxFixture { true }
        assertNotNull(backend.getConnection())
        calls.clear()
        behavior = { command ->
            if (command[1] == "ls") {
                if ("exec" in calls) listed(id = "replacement") else listed()
            } else SbxCommandResult(0, "")
        }
        backend.stopServer()
        drain()
        assertTrue("exec" in calls)
        assertFalse("stop" in calls)
        assertFalse(process.isAlive)
    }

    @Test
    fun cancelledLaunchRollsBackMcpBeforeReturningTheFailure() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy, ports = { _, _ -> throw ProcessCanceledException() }) {
            true
        }
        assertNull(backend.getConnection())
        assertEquals(SbxFailureKind.CANCELLED, backend.lastFailure())
        assertFalse(policy.present)
        assertEquals(1, policy.removals)
    }

    @Test
    fun restartReleasesTheFirstGrantAndDisposalReleasesItsSuccessor() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy) { true }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        serve = SandboxServe()
        backend.restartServer(project, directory, { false }, {}, {})
        drain()
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        assertEquals(2, policy.grants)
        assertEquals(1, policy.removals)
        assertTrue(policy.present)
        backend.dispose()
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
        assertFalse(policy.present)
        assertEquals(2, policy.removals)
    }

    @Test
    fun resetReleasesMcpBeforeRemovingTheOldVm() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy) { true }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        val original = behavior
        behavior = { command ->
            if (command[1] == "rm") {
                assertFalse(policy.present)
                SbxCommandResult(1, "stop at removal")
            } else original(command)
        }
        resetSandbox()
        drain()
        assertTrue("rm" in calls)
        assertEquals(1, policy.removals)
    }

    @Test
    fun aReplacedVmCannotInheritTheOldMcpCleanup() {
        val policy = McpPolicy(record.name)
        startSandboxFixture(policy = policy) { true }
        assertNotNull(backend.startFailureMessage(), backend.getConnection())
        val original = behavior
        behavior = { command ->
            if (command[1] == "ls") listed(id = "replacement-id") else original(command)
        }
        backend.stopServer()
        drain()
        assertEquals(0, policy.removals)
        assertTrue(policy.present)
    }

    @Test
    fun mcpApprovalIsRequiredBeforeCreationAndAgainIfTheIdePortChangesDuringCreate() {
        store.remove(directory)
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(directory).copy(useSandbox = true, enableIntellijMcp = true)
        assertNotNull(SbxLaunchSpec.persist(spec))
        var created = false
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    if (created)
                        listed(
                            workspaces =
                                listOf(directory, SbxCli.sandboxPersistDataHome(record.name)),
                        )
                    else SbxCommandResult(0, "[]")
                "create" -> {
                    created = true
                    mcp =
                        IntellijMcpServerStartupStatus.running(
                            streamUrl = "http://localhost:62000/stream",
                        )
                    SbxCommandResult(0, "")
                }
                "policy",
                "exec" -> error("Unapproved port")
                else -> SbxCommandResult(0, "")
            }
        }
        fun review(): SbxExposure {
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
            return checkNotNull(backend.pendingExposure())
        }
        val initial = review()
        assertFalse(created)
        assertTrue(initial.items.single().contains("localhost:64342"))
        assertTrue(backend.acknowledgeExposure(initial))
        val current = review()
        assertTrue(created)
        assertTrue(current.items.single().contains("localhost:62000"))
        assertFalse(
            "A stale card cannot clear the new review",
            backend.acknowledgeExposure(initial),
        )
        assertEquals(current, backend.pendingExposure())
        assertFalse(store.isExposureAcknowledged(directory, current.fingerprint))
        assertTrue(backend.acknowledgeExposure(current))
        assertFalse(backend.acknowledgeExposure(current))
    }

    @Test
    fun changesDuringTheFinalInventoryCannotGrantMcpAccess() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(directory).copy(useSandbox = true, enableIntellijMcp = true)
        val granted = SbxExposure.of(spec, directory) { mcp }
        fun refuse(expected: SbxFailureKind, change: () -> SbxCommandResult) {
            trusted = true
            store.save(directory, record)
            store.acknowledgeExposure(directory, granted.fingerprint)
            assertNotNull(SbxLaunchSpec.persist(spec))
            var reads = 0
            behavior = { command ->
                when (command[1]) {
                    "ls" -> if (++reads == 1) listed() else change()
                    "policy",
                    "exec" -> error("Refused access must leave the VM unchanged")
                    else -> SbxCommandResult(0, "")
                }
            }
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertEquals(2, reads)
            assertEquals(expected, backend.lastFailure())
        }
        refuse(SbxFailureKind.COMMAND_FAILED) { listed(id = "replacement-id") }
        refuse(SbxFailureKind.COMMAND_FAILED) {
            store.save(directory, record.copy(sandboxId = "replacement-id"))
            listed()
        }
        refuse(SbxFailureKind.COMMAND_FAILED) {
            assertNotNull(SbxLaunchSpec.persist(spec.copy(enableIntellijMcp = false)))
            listed()
        }
        refuse(SbxFailureKind.UNTRUSTED_PROJECT) {
            trusted = false
            listed()
        }
        refuse(SbxFailureKind.EXPOSURE_UNCONFIRMED) {
            store.acknowledgeExposure(directory, "")
            listed()
        }
        refuse(SbxFailureKind.COMMAND_FAILED) {
            mcp =
                IntellijMcpServerStartupStatus.running(streamUrl = "http://localhost:62345/stream")
            listed()
        }
    }

    @Test
    fun disabledMissingOrIncompatibleMcpDoesNotRequireAGrantOrChangeNetworkPolicy() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed()
                "exec" -> SbxCommandResult(2, "stop before serve")
                "policy" -> error("No endpoint to grant")
                else -> SbxCommandResult(0, "")
            }
        }
        val spec =
            SbxLaunchSpec.defaults(directory)
                .copy(useSandbox = true, openCodeVersion = SbxOpenCodeVersion.V2)
        for ((optIn, status) in
            listOf(
                false to mcp,
                true to
                    IntellijMcpServerStartupStatus.running(sseUrl = "http://localhost:64342/sse"),
                true to
                    IntellijMcpServerStartupStatus.running(
                        streamUrl = "http://example.org:64342/stream",
                    ),
                true to
                    IntellijMcpServerStartupStatus(
                        IntellijMcpServerStartupState.NOT_CONFIGURED_OR_DISABLED,
                        "Disabled",
                    ),
            )) {
            calls.clear()
            mcp = status
            assertNotNull(SbxLaunchSpec.persist(spec.copy(enableIntellijMcp = optIn)))
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertNull(backend.pendingExposure())
            assertTrue(calls.toString(), "exec" in calls)
            assertFalse("policy" in calls)
        }
    }

    @Test
    fun unacknowledgedHostAccessBlocksCreateUntilAllowed() {
        store.remove(directory)
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val outsideDir = java.nio.file.Files.createTempDirectory("ocwp-outside").toRealPath()
        outsideDir.toFile().deleteOnExit()
        val outside = outsideDir.toString()
        val spec =
            SbxLaunchSpec.defaults(
                    directory,
                    hostPort = OpenCodeSettingsState.getInstance().hostPortOrNull(),
                )
                .copy(
                    useSandbox = true,
                    enableIntellijMcp = false,
                    extraMounts = listOf(SbxExtraMount(outside, outside)),
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        behavior = { command ->
            when (command[1]) {
                "ls" -> SbxCommandResult(0, """{"sandboxes":[]}""")
                "create" -> SbxCommandResult(21, "stop after create")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("create"))
        assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
        assertTrue(
            backend
                .startFailureMessage()!!
                .contains("Host path mounted read-write: ${SbxCli.posixPath(outside)}"),
        )

        // A spec edited while the consent dialog is open must not inherit its acknowledgement.
        assertNotNull(SbxLaunchSpec.persist(spec.copy(shareHostOpencodeConfig = true)))
        backend.acknowledgeExposure()
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("create"))
        assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
        backend.acknowledgeExposure()
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertTrue(calls.contains("create"))

        calls.clear()
        store.remove(directory)
        assertNotNull(SbxLaunchSpec.persist(spec))
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("A changed grant asks again", calls.contains("create"))
        assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
    }

    @Test
    fun unverifiedCreateNeverDeletesByNameOrClaimsOwnership() {
        store.remove(directory)
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(useSandbox = true, enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        behavior = { command ->
            when (command[1]) {
                "ls" -> SbxCommandResult(0, """{"sandboxes":[]}""")
                "create" -> SbxCommandResult(0, "")
                "rm" -> SbxCommandResult(0, "")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertTrue(calls.contains("create"))
        assertFalse("The name might already belong to another VM", calls.contains("rm"))
        assertNull(store.recordFor(directory))
        assertEquals(SbxFailureKind.FOREIGN_SANDBOX, backend.lastFailure())
        assertTrue(backend.startFailureMessage()!!.contains("Retry"))
    }

    @Test
    fun extraWorkspaceFirstDoesNotMarkOwnedSandboxForeign() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(useSandbox = true, enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        store.save(
            directory,
            record.copy(kits = SbxCli.normalizeLineList(spec.kits.joinToString("\n"))),
        )
        val persist = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(persist))
        val protect = "$directory/opencode-sbx"
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped", listOf(protect, persist, directory))
                "exec" -> SbxCommandResult(1, "link skipped")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("create"))
        assertFalse(calls.contains("rm"))
        assertNull(backend.foreignSandbox())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
    }

    @Test
    fun namedSandboxUsesTheReviewedNameBeforeAndAfterReset() {
        store.remove(directory)
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec = checkNotNull(SbxLaunchSpec.load(directory)).copy(name = "legacy-${record.name}")
        assertNotNull(SbxLaunchSpec.persist(spec))
        acknowledge(spec)
        val path = SbxCli.sandboxPersistDataHome(spec.name)
        assertEquals(spec.name, backend.diagnostics().name)
        assertEquals(path, backend.diagnostics().persistPath)
        var id: String? = null
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    id?.let {
                        listed(id = it, name = spec.name, workspaces = listOf(directory, path))
                    } ?: SbxCommandResult(0, "[]")
                "create" -> {
                    assertEquals(spec.name, command[command.indexOf("--name") + 1])
                    assertTrue(command.toString(), path in command)
                    id = "created-${calls.size}"
                    SbxCommandResult(0, "")
                }
                "rm" -> {
                    assertEquals(spec.name, command.last())
                    id = null
                    SbxCommandResult(0, "")
                }
                "exec" -> SbxCommandResult(1, "stop after provisioning")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        val first = target()
        assertEquals(spec.name, first.record.name)
        resetSandbox(first)
        drain()
        assertNotEquals(first.record.sandboxId, target().record.sandboxId)
        assertEquals(spec.name, target().record.name)
        assertEquals(2, calls.count { it == "create" })
    }

    @Test
    fun resetChecksForAnOccupiedReplacementNameBeforeDeletingTheOwnedVm() {
        val desired = SbxCli.sandboxName(directory)
        record = record.copy(name = "previous-name")
        store.save(directory, record)
        val owned = listed().stdout.substringAfter('[').substringBeforeLast(']')
        val other =
            listed(name = desired, id = "foreign", workspaces = listOf("/other"))
                .stdout
                .substringAfter('[')
                .substringBeforeLast(']')
        behavior = { command ->
            if (command[1] == "ls") SbxCommandResult(0, "[$owned,$other]")
            else SbxCommandResult(1, "unexpected")
        }
        resetSandbox()
        drain()
        assertFalse("rm" in calls)
        assertEquals(record, store.recordFor(directory))
        assertTrue(backend.startFailureMessage().orEmpty().contains(desired))
    }

    @Test
    fun missingVmCannotSilentlySwitchAwayFromItsVerifiedConversations() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val name = "old-${record.name}"
        val storePath = SbxCli.sandboxPersistDataHome(name)
        Files.createDirectories(Path.of(storePath))
        val original =
            record.copy(
                name = name,
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(storePath)),
                sessionStoreLinked = true,
            )
        store.save(directory, original)
        behavior = { command ->
            if (command[1] == "ls") SbxCommandResult(0, "[]") else SbxCommandResult(0, "")
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("create" in calls)
        assertEquals(original, store.recordFor(directory))
        assertTrue(backend.startFailureMessage().orEmpty().contains("Reset"))
    }

    @Test
    fun creatingWithoutTheRequestedSessionStoreCannotClaimConversationsAreSafe() {
        store.remove(directory)
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val expected = SbxCli.sandboxPersistDataHome(record.name)
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    if ("create" in calls) listed(workspaces = listOf(directory, "$expected:ro"))
                    else SbxCommandResult(0, "[]")
                "create" -> {
                    assertTrue(expected in command)
                    SbxCommandResult(0, "")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        val created = checkNotNull(store.recordFor(directory))
        assertTrue(SbxCli.recordHasPersistMount(created, expected) != true)
        assertEquals(SbxFailureKind.RECREATE_REQUIRED, backend.lastFailure())
        assertFalse(calls.any { it in setOf("exec", "rm", "policy") })
        assertTrue(forwardedConfig.isEmpty())
    }

    @Test
    fun aReplacementVmOrChangedStoreCannotReceiveTheSessionLink() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val persist = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(persist))
        for (replaced in listOf(false, true)) {
            calls.clear()
            var reads = 0
            behavior = { command ->
                when (command[1]) {
                    "ls" ->
                        if (++reads == 1) listed(workspaces = listOf(directory, persist))
                        else if (replaced)
                            listed(workspaces = listOf(directory, persist), id = "another-id")
                        else listed(workspaces = listOf(directory, "$persist:ro"))
                    else -> SbxCommandResult(0, "")
                }
            }
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertTrue("expected a fresh inventory", reads >= 2)
            assertFalse(calls.toString(), calls.any { it in setOf("exec", "rm", "policy") })
            assertTrue(forwardedConfig.isEmpty())
        }
    }

    @Test
    fun runtimeStartFailureExplainsThatMountLinkWasNotReached() {
        val message =
            startWithLinkFailure(
                SbxCommandResult(
                    1,
                    "error: failed to start sandbox: start runtime: request failed: 500 Internal Server Error",
                ),
            )

        assertTrue(message.startsWith("Docker Sandboxes could not start the sandbox VM."))
        assertTrue(message.contains("mount-link script did not run"))
        assertTrue(message.contains("sbx daemon status"))
        assertTrue(message.contains("locked task bundle"))
        assertTrue(message.contains("restart the host operating system"))
        assertTrue(message.contains("Link extra mount failed (exit 1)"))
        assertTrue(message.contains("500 Internal Server Error"))
    }

    @Test
    fun linkTimeoutExplainsThatStoppedVmMayBeStarting() {
        val message =
            startWithLinkFailure(SbxCommandResult(-1, "\nCommand timed out after 30000ms"))

        assertTrue(
            message.startsWith("Docker Sandboxes did not respond while preparing sandbox mounts."),
        )
        assertTrue(message.contains("stopped VM"))
        assertTrue(message.contains("sbx daemon status"))
        assertTrue(message.contains("Link extra mount failed."))
        assertFalse(message.contains("exit -1"))
        assertTrue(message.contains("Command timed out after 30000ms"))
        assertFalse(message.contains("restart the host operating system"))
    }

    @Test
    fun mountScriptFailureKeepsItsOriginalDetails() {
        val output = "opencode-link: /home/agent/docs already exists as a directory"
        val message = startWithLinkFailure(SbxCommandResult(1, output))

        assertEquals("Link extra mount failed (exit 1).\n$output", message)
    }

    @Test
    fun readOnlyWorkspaceSuffixDoesNotRecreateExistingVm() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val mount = temp.newFolder("shared-config").toPath().toRealPath().toString()
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    enableIntellijMcp = false,
                    extraMounts =
                        listOf(SbxExtraMount(mount, "/home/agent/shared-config", readOnly = true)),
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        store.save(
            directory,
            record.copy(kits = SbxCli.normalizeLineList(spec.kits.joinToString("\n"))),
        )
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped", listOf(directory, "$mount:ro"))
                "exec" -> SbxCommandResult(1, "stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("Attached :ro mounts must not trigger VM removal", calls.contains("rm"))
        assertFalse(calls.contains("create"))
        assertEquals("owned-id", store.recordFor(directory)?.sandboxId)
    }

    @Test
    fun livePortChangeKeepsTheOriginalMappingUntilTheNewOneIsHealthy() =
        withLivePortChange { ports ->
            assertNull(ports.apply())
            assertEquals(listOf("publish", "health", "remove:${ports.oldPort}"), ports.events)
            assertEquals(setOf(ports.newPort, ports.otherPort), ports.published)
            assertEquals(ports.newPort, store.recordFor(directory)?.hostPort)
            val url = OpenCodeServerProtocol.publishedSandboxUrl(ports.newPort)
            assertEquals(ports.original.copy(url = url, browserUrl = url), backend.getConnection())
            assertEquals(url, backend.getBrowserAuth()?.url)
            assertEquals(listOf(OpenCodeServerLifecycleState.RUNNING), ports.states)
            assertTrue(ports.process.isAlive)
        }

    @Test
    fun openingAnotherPanelDuringHealthCannotCancelTheLivePortChange() =
        withLivePortChange { ports ->
            val requested = AtomicBoolean()
            ports.healthCheck = {
                if (requested.compareAndSet(false, true))
                    backend.ensureStarted(project, directory, { false }, {}, {})
                true
            }
            assertNull(ports.apply())
            drain()
            assertTrue(requested.get())
            assertEquals(ports.newPort, store.recordFor(directory)?.hostPort)
            assertEquals(setOf(ports.newPort, ports.otherPort), ports.published)
            assertEquals(
                OpenCodeServerProtocol.publishedSandboxUrl(ports.newPort),
                backend.getServerUrl(),
            )
            assertEquals(ports.original.generation, backend.getConnection()?.generation)
        }

    @Test
    fun resetAndUpgradeCannotOvertakeAQueuedLiveChange() = withLivePortChange { ports ->
        val reviewed = target()
        try {
            executor
                .submit {
                    backend.applyLiveSettings(project, reviewed)
                    assertNull(backend.managementTarget(project))
                    for (action in SbxSandboxAction.entries) {
                        assertFalse(backend.performSandboxAction(project, reviewed, action))
                    }
                }
                .get(5, TimeUnit.SECONDS)
        } finally {
            drain()
        }
        assertEquals(ports.newPort, target().record.hostPort)
        assertTrue(ports.process.isAlive)
    }

    @Test
    fun newerApplySupersedesAnInFlightRemapAndCompletesBothRequests() =
        withLivePortChange { ports ->
            val completed = mutableListOf<String?>()
            lateinit var first: CompletionStage<Unit>
            lateinit var second: CompletionStage<Unit>
            ports.onPublish = {
                first = checkNotNull(backend.pendingLiveSettings)
                assertNotNull(SbxLaunchSpec.persist(ports.before.spec.copy(hostPort = null)))
                val automatic =
                    ports.before.copy(
                        destination = checkNotNull(SbxLaunchSpecSnapshot.read(directory)),
                    )
                backend.applyLiveSettings(project, automatic) { completed += it }
                second = checkNotNull(backend.pendingLiveSettings)
            }
            backend.applyLiveSettings(project, target()) {
                completed += it
                assertEquals(second, backend.pendingLiveSettings)
            }
            drain()
            // The first task enqueues the second while publishing the candidate.
            drain()
            assertNotEquals(first, second)
            assertTrue(first.toCompletableFuture().isDone)
            assertTrue(second.toCompletableFuture().isDone)
            assertEquals(listOf(null, null), completed)
            assertNull(backend.pendingLiveSettings)
            assertNull(target().record.hostPort)
            assertEquals(ports.original, backend.getConnection())
            assertEquals(listOf("publish", "remove:${ports.newPort}"), ports.events)
            assertEquals(setOf(ports.oldPort, ports.otherPort), ports.published)
            assertTrue(ports.states.isEmpty())
        }

    @Test
    fun unhealthyLivePortLeavesTheRunningConnectionAndPreviousMappingIntact() =
        withLivePortChange { ports ->
            ports.healthCheck = { false }
            assertTrue(ports.apply().orEmpty().contains("port"))
            assertEquals(listOf("publish", "health", "remove:${ports.newPort}"), ports.events)
            ports.assertUnchanged()
        }

    @Test
    fun anUnhealthyMappingThatPredatesApplyIsNeverRemoved() = withLivePortChange { ports ->
        ports.published.add(ports.newPort)
        ports.healthCheck = { false }
        assertNotNull(ports.apply())
        assertEquals(listOf("health"), ports.events)
        assertEquals(ports.original, backend.getConnection())
        assertEquals(ports.before.record, store.recordFor(directory))
    }

    @Test
    fun anExistingHealthyPortStillUpdatesThePanelAndPreservesOtherMappings() =
        withLivePortChange { ports ->
            ports.published.add(ports.newPort)
            assertNull(ports.apply())
            assertEquals(listOf("health", "remove:${ports.oldPort}"), ports.events)
            assertEquals(setOf(ports.newPort, ports.otherPort), ports.published)
            assertEquals(ports.newPort, store.recordFor(directory)?.hostPort)
            assertEquals(listOf(OpenCodeServerLifecycleState.RUNNING), ports.states)
            assertNull(ports.apply())
            assertEquals(listOf("health", "remove:${ports.oldPort}"), ports.events)
            assertEquals(1, ports.states.size)
        }

    @Test
    fun liveRemapKeepsPreexistingPortsOnAnAdoptedVm() {
        record = record.copy(adopted = true)
        withLivePortChange { ports ->
            assertNull(ports.apply())
            assertEquals(listOf("publish", "health"), ports.events)
            assertEquals(setOf(ports.oldPort, ports.otherPort, ports.newPort), ports.published)
            assertEquals(ports.newPort, store.recordFor(directory)?.hostPort)
            assertEquals(
                OpenCodeServerProtocol.publishedSandboxUrl(ports.newPort),
                backend.getServerUrl(),
            )
        }
    }

    @Test
    fun aServeThatExitsBeforeRemappingNeverProbesTheCandidate() = withLivePortChange { ports ->
        ports.process.destroy()
        val warning = checkNotNull(ports.apply())
        assertTrue(warning, warning.contains("stopped"))
        assertTrue(ports.events.isEmpty())
        assertEquals(ports.before.record, store.recordFor(directory))
        assertEquals(ports.original.url, backend.getBrowserAuth()?.url)
    }

    @Test
    fun aPortRemovedDuringHealthCannotReplaceTheOldOrigin() = withLivePortChange { ports ->
        ports.healthCheck = {
            ports.published.remove(ports.newPort)
            true
        }
        assertNotNull(ports.apply())
        assertEquals(listOf("publish", "health"), ports.events)
        ports.assertUnchanged()
    }

    @Test
    fun publishingToAReplacedVmCannotSendServeCredentialsOrRemoveAnyMapping() =
        withLivePortChange { ports ->
            ports.onPublish = { ports.inventoryId = "different-vm" }
            assertNotNull(ports.apply())
            assertEquals(listOf("publish"), ports.events)
            assertEquals(ports.before.record, store.recordFor(directory))
        }

    @Test
    fun oldPortCleanupFailureReportsBothPortsAndKeepsTheVerifiedConnection() =
        withLivePortChange { ports ->
            ports.removeFails = true
            val warning = checkNotNull(ports.apply())
            assertTrue(warning, warning.contains(ports.oldPort.toString()))
            assertTrue(warning, warning.contains(ports.newPort.toString()))
            assertEquals(listOf("publish", "health", "remove:${ports.oldPort}"), ports.events)
            assertEquals(ports.newPort, store.recordFor(directory)?.hostPort)
            assertEquals(
                OpenCodeServerProtocol.publishedSandboxUrl(ports.newPort),
                backend.getServerUrl(),
            )
            assertEquals(backend.getServerUrl(), backend.getBrowserAuth()?.url)
            assertTrue(ports.process.isAlive)
            assertEquals(listOf(OpenCodeServerLifecycleState.RUNNING), ports.states)
        }

    @Test
    fun rollbackFailureReportsTheMappingThatMayStillBePublished() = withLivePortChange { ports ->
        ports.removeFails = true
        ports.healthCheck = { false }
        val warning = checkNotNull(ports.apply())
        assertTrue(warning, warning.contains("did not answer"))
        assertTrue(warning, warning.contains(ports.newPort.toString()))
        assertTrue(warning, warning.contains("remove"))
        assertEquals(listOf("publish", "health", "remove:${ports.newPort}"), ports.events)
        assertEquals(ports.original, backend.getConnection())
        assertEquals(ports.before.record, store.recordFor(directory))
        assertTrue(ports.states.isEmpty())
    }

    @Test
    fun serveExitDuringPortHealthPreventsPublication() = withLivePortChange { ports ->
        ports.healthCheck = {
            ports.process.destroy()
            true
        }
        assertNotNull(ports.apply())
        assertEquals(listOf("publish", "health", "remove:${ports.newPort}"), ports.events)
        assertEquals(ports.before.record, store.recordFor(directory))
        assertEquals(ports.original.url, backend.getBrowserAuth()?.url)
        assertTrue(ports.states.isEmpty())
    }

    @Test
    fun livePortChangeRechecksTheSavedProjectAfterHealth() = withLivePortChange { ports ->
        ports.healthCheck = {
            SbxLaunchSpec.persist(ports.before.spec)
            true
        }
        assertNotNull(ports.apply())
        assertEquals(listOf("publish", "health", "remove:${ports.newPort}"), ports.events)
        ports.assertUnchanged()
    }

    @Test
    fun livePortChangeCannotFollowAReplacementRecordDuringHealth() = withLivePortChange { ports ->
        val replacement = ports.before.record.copy(sandboxId = "replacement")
        ports.healthCheck = {
            store.save(directory, replacement)
            true
        }
        assertNotNull(ports.apply())
        assertEquals(replacement, store.recordFor(directory))
        assertEquals(listOf("publish", "health"), ports.events)
        assertNull(backend.getBrowserAuth())
        assertNull(backend.getConnection())
        assertTrue(ports.states.isEmpty())
    }

    @Test
    fun aReusedVmNameCannotReceivePortCleanupAfterHealth() = withLivePortChange { ports ->
        ports.healthCheck = {
            ports.inventoryId = "different-vm"
            true
        }
        assertNotNull(ports.apply())
        assertEquals(listOf("publish", "health"), ports.events)
        assertEquals(ports.before.record, store.recordFor(directory))
        assertTrue(ports.states.isEmpty())
    }

    @Test
    fun stopDuringPortHealthNeverPublishesTheNewOriginOrRestarts() = withLivePortChange { ports ->
        val stopped = CountDownLatch(1)
        ports.healthCheck = {
            backend.stopServer { stopped.countDown() }
            true
        }
        ports.apply()
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(OpenCodeServerLifecycleState.STOPPED), ports.states)
        assertEquals(listOf("publish", "health", "remove:${ports.newPort}"), ports.events)
        assertEquals(ports.before.record, store.recordFor(directory))
        assertNull(backend.getConnection())
        assertEquals(ports.original.url, backend.getBrowserAuth()?.url)
        assertFalse(ports.process.isAlive)
    }

    @Test
    fun aFailedHealthCheckAfterStopDoesNotClaimThePanelIsStillRunning() =
        withLivePortChange { ports ->
            ports.healthCheck = {
                backend.stopServer()
                false
            }
            assertNull(ports.apply())
            drain()
            assertEquals(listOf("publish", "health", "remove:${ports.newPort}"), ports.events)
            assertEquals(listOf(OpenCodeServerLifecycleState.STOPPED), ports.states)
            assertNull(backend.getConnection())
        }

    @Test
    fun stopFromARemapListenerPreventsAnyFurtherMappingChanges() = withLivePortChange { ports ->
        ports.onRunning = { backend.stopServer() }
        assertNull(ports.apply())
        drain()
        assertEquals(listOf("publish", "health"), ports.events)
        assertEquals(
            listOf(OpenCodeServerLifecycleState.RUNNING, OpenCodeServerLifecycleState.STOPPED),
            ports.states,
        )
        assertNull(backend.getConnection())
        assertFalse(ports.process.isAlive)
    }

    @Test
    fun stopBeforeQueuedLivePortChangePreventsAllPortCommands() = withLivePortChange { ports ->
        val reviewed = target()
        val done = CountDownLatch(1)
        executor
            .submit {
                backend.applyLiveSettings(project, reviewed) { done.countDown() }
                backend.stopServer()
            }
            .get(5, TimeUnit.SECONDS)
        drain()
        assertEquals(0L, done.count)
        assertEquals(listOf(OpenCodeServerLifecycleState.STOPPED), ports.states)
        assertTrue(ports.events.isEmpty())
        assertEquals(ports.before.record, store.recordFor(directory))
        assertFalse(ports.process.isAlive)
    }

    @Test
    fun automaticPortReusesTheLiveOriginWithoutReloadingThePage() = withLivePortChange { ports ->
        assertNotNull(SbxLaunchSpec.persist(ports.before.spec.copy(hostPort = null)))
        assertNull(ports.apply())
        assertEquals(ports.original, backend.getConnection())
        assertNull(store.recordFor(directory)?.hostPort)
        assertTrue(ports.events.isEmpty())
        assertTrue(ports.states.isEmpty())
    }

    @Test
    fun stoppedSandboxDefersTheSavedPortWithoutStartingTheVmOrClaimingAPublication() {
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = 49123)
                    .copy(useSandbox = true, enableIntellijMcp = false),
            ),
        )
        behavior = { command ->
            assertEquals("ls", command[1])
            listed("stopped")
        }
        var error: String? = "No completion"
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertNull(error)
        assertEquals(49123, SbxLaunchSpec.load(directory)?.hostPort)
        assertEquals(record, store.recordFor(directory))
        assertNull(backend.getConnection())
    }

    private fun withLivePortChange(test: (LivePorts) -> Unit) {
        LivePorts().use(test)
    }

    private inner class LivePorts(mounts: List<SbxExtraMount> = emptyList()) : AutoCloseable {
        var workspaces = listOf(directory) + SbxCli.extraMountCreateArgs(mounts, directory)
        val process =
            startSandboxFixture(mounts = mounts, extraWorkspaces = workspaces.drop(1)) { true }
        val original = checkNotNull(backend.getConnection())
        val oldPort = checkNotNull(this@SbxOpenCodeServerBackendTest.health).address.port
        val states = mutableListOf<OpenCodeServerLifecycleState>()
        val before = target()
        val events = Collections.synchronizedList(mutableListOf<String>())
        @Volatile var healthCheck: () -> Boolean = { true }
        @Volatile var inventoryId = before.record.sandboxId
        var onPublish: () -> Unit = {}
        var onRunning: () -> Unit = {}
        var removeFails = false
        private val replacement =
            startOpenCodeHealthFixture(SbxCli.guestBindPath(directory)) {
                events += "health"
                healthCheck()
            }
        val newPort = replacement.address.port
        val otherPort = (49123..49125).first { it != oldPort && it != newPort }
        val published = Collections.synchronizedSet(mutableSetOf(oldPort, otherPort))

        init {
            ApplicationManager.getApplication()
                .messageBus
                .connect(disposable.disposable)
                .subscribe(
                    OpenCodeServerLifecycleListener.TOPIC,
                    object : OpenCodeServerLifecycleListener {
                        override fun stateChanged(
                            state: OpenCodeServerLifecycleState,
                            backendId: String,
                        ) {
                            if (backendId != backend.backendId) return
                            states += state
                            if (state == OpenCodeServerLifecycleState.RUNNING) onRunning()
                        }
                    },
                )
            assertNotNull(SbxLaunchSpec.persist(before.spec.copy(hostPort = newPort)))
            behavior = { command ->
                when {
                    command[1] == "ls" -> listed(id = inventoryId, workspaces = workspaces)
                    command[1] == "stop" || command[1] == "exec" -> SbxCommandResult(0, "")
                    "--publish" in command -> {
                        assertEquals(SbxCli.publishSpec(newPort), command.last())
                        events += "publish"
                        published.add(newPort)
                        onPublish()
                        SbxCommandResult(0, "")
                    }
                    "--unpublish" in command -> {
                        val port = published.single { SbxCli.publishSpec(it) == command.last() }
                        events += "remove:$port"
                        if (removeFails) SbxCommandResult(1, "cleanup failed")
                        else {
                            published.remove(port)
                            SbxCommandResult(0, "")
                        }
                    }
                    command[1] == "ports" -> publishedPorts(published)
                    else -> error("Unexpected ${command[1]}")
                }
            }
        }

        fun apply(): String? {
            var error: String? = "No completion"
            backend.applyLiveSettings(project, target()) { error = it }
            drain()
            return error
        }

        fun assertUnchanged() {
            assertEquals(setOf(oldPort, otherPort), published)
            assertEquals(before.record, store.recordFor(directory))
            assertEquals(original, backend.getConnection())
            assertEquals(original.url, backend.getBrowserAuth()?.url)
            assertNull(backend.startFailureMessage())
            assertTrue(process.isAlive)
            assertTrue(states.isEmpty())
        }

        override fun close() = replacement.stop(0)
    }

    @Test
    fun livePortApplyRemapsWithoutStoppingTheVm() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    hostPort = 49123,
                    enableIntellijMcp = false,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        var published = false
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("running")
                "ports" ->
                    when {
                        command.contains("--unpublish") ->
                            error("No active serve owns this mapping")
                        command.contains("--publish") -> {
                            published = true
                            SbxCommandResult(0, "")
                        }
                        else ->
                            SbxCommandResult(
                                0,
                                """[{"host_ip":"127.0.0.1","host_port":${if (published) 49123 else 49161},"sandbox_port":4096,"protocol":"tcp4"}]""",
                            )
                    }
                else -> SbxCommandResult(0, "")
            }
        }
        val done = CountDownLatch(1)
        backend.applyLiveSettings(project, target()) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        drain()
        assertFalse(calls.contains("stop"))
        assertFalse(calls.contains("create"))
        assertTrue(calls.contains("ports"))
        assertEquals(49123, store.recordFor(directory)!!.hostPort)
    }

    @Test
    fun takenFixedPortKeepsTheRunningMappingAndReportsTheError() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                    .copy(
                        useSandbox = true,
                        hostPort = 49123,
                        enableIntellijMcp = false,
                    ),
            ),
        )
        val portCommands = mutableListOf<String>()
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("running")
                "ports" ->
                    when {
                        command.contains("--publish") -> {
                            portCommands += "publish"
                            SbxCommandResult(1, "address already in use")
                        }
                        command.contains("--unpublish") -> {
                            portCommands += "unpublish"
                            SbxCommandResult(0, "")
                        }
                        else ->
                            SbxCommandResult(
                                0,
                                """[{"host_ip":"127.0.0.1","host_port":49161,"sandbox_port":4096,"protocol":"tcp4"}]""",
                            )
                    }
                else -> SbxCommandResult(0, "")
            }
        }
        var error: String? = null
        val done = CountDownLatch(1)
        backend.applyLiveSettings(project, target()) {
            error = it
            done.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("publish"), portCommands)
        assertTrue(error!!.contains("address already in use"))
        assertNull(
            "Record keeps the port that is actually published",
            store.recordFor(directory)!!.hostPort,
        )
    }

    @Test
    fun startNeverRecreatesDeletedSettingsOrUsesAnOldSandboxChoice() {
        val path = writeStampedSpec(directory, "useSandbox:  true")
        assertTrue(SbxLaunchSpec.usesSandbox(directory))
        path.editPreservingStamp(":  true", ": false")
        fun start() {
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertEquals(emptyList<String>(), calls.toList())
            assertEquals(record, store.recordFor(directory))
            assertTrue(backend.startFailureMessage()!!.contains("no longer selected"))
        }
        start()
        Files.delete(path)
        start()
        assertFalse(Files.exists(path))
    }

    @Test
    fun replacementRechecksTheRuntimeAfterTheInventoryRead() {
        val path = writeStampedSpec(directory, "useSandbox:  true")
        behavior = { command ->
            if (command[1] == "ls") path.editPreservingStamp(":  true", ": false")
            listed()
        }
        resetSandbox()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(record, store.recordFor(directory))
        assertTrue(backend.startFailureMessage()!!.contains("no longer selected"))
    }

    @Test
    fun missingInstalledDirectoryStopsGuestSetupBeforeAddingKitsOrLinking() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val path = SbxCli.sandboxPersistDataHome(record.name)
        val snapshot = SbxCli.createSnapshot("4g", "2", true, listOf(path))
        store.save(directory, record.copy(createSnapshot = snapshot, sessionStoreLinked = true))
        saveSandboxSpec(listOf("fixture-kit"))
        acknowledge(checkNotNull(SbxLaunchSpec.load(directory)))
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed(workspaces = listOf(directory, path))
                "exec" -> SbxCommandResult(1, "unexpected")
                else -> SbxCommandResult(0, "")
            }
        }
        assertTrue(Files.notExists(Path.of(path)))
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.toString(), calls.any { it in setOf("exec", "kit", "rm", "create") })
        assertTrue(Files.notExists(Path.of(path)))
        assertTrue(backend.startFailureMessage().orEmpty().contains("storage"))
    }

    @Test
    fun disabledPersistenceCannotBypassAnIncompleteCopyDuringReset() {
        writeStampedSpec(directory, "persistSandboxSessions: false")
        val path = SbxCli.sandboxPersistDataHome(record.name)
        val marker = Files.createDirectories(Path.of(path, ".ocwp-copy-pending"))
        val snapshot = SbxCli.createSnapshot("4g", "2", true, listOf(path))
        behavior = { command ->
            if (command[1] == "ls") listed(workspaces = listOf(directory, path))
            else SbxCommandResult(1, "unexpected")
        }
        for (created in listOf("", snapshot)) {
            for (linked in listOf(false, true)) {
                store.save(
                    directory,
                    record.copy(createSnapshot = created, sessionStoreLinked = linked),
                )
                resetSandbox()
                drain()
                assertFalse("rm" in calls)
                assertTrue(Files.isDirectory(marker))
                assertTrue(backend.startFailureMessage().orEmpty().contains(".ocwp-copy-pending"))
            }
        }
    }

    @Test
    fun resetRechecksTheCopyMarkerAfterTheInventoryRead() {
        val path = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(path))
        val snapshot = SbxCli.createSnapshot("4g", "2", true, listOf(path))
        store.save(directory, record.copy(createSnapshot = snapshot, sessionStoreLinked = true))
        behavior = { command ->
            if (command[1] == "ls") {
                Files.createDirectory(Path.of(path, ".ocwp-copy-pending"))
                listed(workspaces = listOf(directory, path))
            } else SbxCommandResult(1, "unexpected")
        }
        resetSandbox()
        drain()
        assertFalse("rm" in calls)
        assertTrue(backend.startFailureMessage().orEmpty().contains(".ocwp-copy-pending"))
    }

    @Test
    fun resetRejectsAnAmbiguousInstalledStoreEvenWithoutALinkReceipt() {
        writeStampedSpec(directory, "persistSandboxSessions: false")
        val path = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(path))
        for ((binds, diagnostic) in
            listOf(
                listOf("$path:ro") to "storage",
                listOf(path, path) to "storage",
                // Unnormalized paths fail inventory validation before storage can be inspected.
                listOf("$path/../${record.name}") to "sbx ls --json",
            )) {
            calls.clear()
            behavior = { command ->
                if (command[1] == "ls") listed(workspaces = listOf(directory) + binds)
                else SbxCommandResult(1, "unexpected")
            }
            resetSandbox()
            drain()
            assertFalse(binds.toString(), "rm" in calls)
            val message = backend.startFailureMessage().orEmpty()
            assertTrue("$binds: $message", message.contains(diagnostic))
        }
    }

    @Test
    fun replacementProtectsAStoreKnownOnlyFromInventoryEvenWhenPersistenceIsOff() {
        fun block(conflict: SbxSandboxConflict?) {
            val docs = temp.root.toPath().toRealPath().resolve("docs")
            Files.createDirectories(docs)
            val mount = SbxExtraMount(docs.toString(), SbxCli.persistSandboxGuestPath())
            val spec =
                SbxLaunchSpec.defaults(directory)
                    .copy(
                        useSandbox = true,
                        persistSandboxSessions = false,
                        extraMounts = listOf(mount),
                    )
            assertNotNull(SbxLaunchSpec.persist(spec))
            val path = SbxCli.sandboxPersistDataHome(record.name)
            Files.createDirectories(Path.of(path))
            calls.clear()
            behavior = { command ->
                if (command[1] == "ls")
                    listed(
                        workspaces = listOf(directory, path),
                        id = conflict?.id ?: record.sandboxId,
                    )
                else SbxCommandResult(1, "unexpected")
            }
            if (conflict == null) resetSandbox()
            else
                backend.resolveSandboxConflict(
                    project,
                    conflict,
                    SbxConflictResolution.DELETE_AND_REPLACE,
                )
            drain()
            assertEquals(listOf("ls"), calls.toList())
            assertTrue(backend.startFailureMessage().orEmpty().contains("conversation storage"))
            assertEquals(record, store.recordFor(directory))
        }
        block(null)
        block(startWithConflict())
    }

    @Test
    fun resetRechecksTheMountDestinationAfterInventory() {
        val initial = temp.newFolder("inside").toPath().toRealPath()
        val other = home.newFolder("outside").toPath().toRealPath()
        val alias = initial.resolveSibling("docs")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, initial) }.isSuccess,
        )
        val spec =
            SbxLaunchSpec.defaults(directory)
                .copy(
                    useSandbox = true,
                    extraMounts = listOf(SbxExtraMount("./docs", "/home/agent/docs")),
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        behavior = { command ->
            if (command[1] == "ls") {
                Files.delete(alias)
                Files.createSymbolicLink(alias, other)
                listed()
            } else SbxCommandResult(1, "unexpected")
        }
        resetSandbox()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun replacingAConflictProtectsAnIncompleteCopyEvenWithPersistenceDisabled() {
        val conflict = startWithConflict()
        writeStampedSpec(directory, "persistSandboxSessions: false")
        val path = SbxCli.sandboxPersistDataHome(conflict.name)
        behavior = { command ->
            if (command[1] == "ls") {
                Files.createDirectories(Path.of(path, ".ocwp-copy-pending"))
                listed(workspaces = listOf(directory, path), id = conflict.id)
            } else SbxCommandResult(1, "unexpected")
        }
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertFalse("rm" in calls)
        assertTrue(backend.startFailureMessage().orEmpty().contains(".ocwp-copy-pending"))
    }

    @Test
    fun missingVmRecoveryNeverRecreatesAStoreLostDuringAccessReview() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val path = SbxCli.sandboxPersistDataHome(record.name)
        val folder = Files.createDirectories(Path.of(path))
        store.save(
            directory,
            record.copy(
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(path)),
                sessionStoreLinked = true,
            ),
        )
        var reviews = 0
        onTrustCheck = { if (++reviews == 2) Files.delete(folder) }
        behavior = { command ->
            when (command[1]) {
                "ls" -> SbxCommandResult(0, "[]")
                "create" -> SbxCommandResult(1, "unexpected")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertTrue(reviews >= 2)
        assertTrue(Files.notExists(folder))
        assertFalse("create" in calls)
        assertTrue(backend.startFailureMessage().orEmpty().contains("storage"))
    }

    @Test
    fun startupCannotClaimStorageThatChangedWhileOpeningTheLocation() {
        val path = SbxCli.sandboxPersistDataHome(record.name)
        val folder = Files.createDirectories(Path.of(path))
        record = record.copy(createSnapshot = SbxCli.createSnapshot("4g", "2", false, listOf(path)))
        startSandboxFixture(persist = true, extraWorkspaces = listOf(path)) {
            Files.createDirectories(folder.resolve(".ocwp-copy-pending"))
            true
        }
        assertTrue(Files.exists(folder.resolve(".ocwp-copy-pending")))
        assertNull(backend.getConnection())
        assertNull(backend.diagnostics().persistActive)
        assertTrue(backend.startFailureMessage().orEmpty().contains(".ocwp-copy-pending"))
    }

    @Test
    fun navigationKeepsTheInstalledBindsAcrossPendingYamlEditsAndLivePortChanges() {
        val original = temp.newFolder("original").toPath().toRealPath()
        val pending = temp.newFolder("pending").toPath().toRealPath()
        val host = SbxCli.posixPath(original.toString())
        val guest = SbxCli.guestBindPath(directory)
        val mount = SbxExtraMount(host, "$guest/docs", readOnly = true)
        LivePorts(listOf(mount)).use { ports ->
            val settings = target().spec
            assertNotNull(
                SbxLaunchSpec.persist(
                    settings.copy(
                        extraMounts =
                            listOf(mount.copy(hostPath = SbxCli.posixPath(pending.toString()))),
                        persistSandboxSessions = true,
                        workingDirectory = "./pending",
                    ),
                ),
            )
            assertNull(ports.apply())
            val live = checkNotNull(backend.getConnection())
            assertNotEquals(ports.original.url, live.url)
            assertEquals(ports.original.sandboxMounts, live.sandboxMounts)
            assertEquals(directory, live.ownedHostDirectory)
            val mounts = checkNotNull(live.sandboxMounts)
            assertTrue(mounts.contains(guest to SbxCli.posixPath(directory)))
            assertEquals(
                "$host/file.kt",
                OpenCodeHostPaths.translateGuestPath("$guest/docs/file.kt", mounts),
            )
            assertNull(
                OpenCodeHostPaths.translateGuestPath(SbxCli.persistSandboxGuestPath(), mounts),
            )
            assertTrue(Path.of(directory, "docs") in live.sandboxShadowedRoots)
            assertEquals(mounts, backend.getBrowserAuth()?.sandboxPaths?.mounts)
        }
    }

    @Test
    fun absentOptionalBindsNeverBecomeNavigationAliasesAfterLaunch() {
        val missing = Path.of(directory, "later")
        val guest = "/home/agent/optional"
        startSandboxFixture(mounts = listOf(SbxExtraMount(missing.toString(), guest))) { true }
        Files.createDirectory(missing)
        val mounts = checkNotNull(backend.getConnection()?.sandboxMounts)
        assertNull(OpenCodeHostPaths.translateGuestPath(guest, mounts))
    }

    @Test
    fun adoptedVmSkipsLinksForUnattachedHostFoldersAndNeverClaimsAStore() {
        val host = temp.newFolder("docs").toPath().toRealPath()
        val path = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(path))
        record = record.copy(adopted = true)
        startSandboxFixture(
            mounts = listOf(SbxExtraMount(host.toString(), "/home/agent/docs")),
            persist = true,
            extraWorkspaces = listOf(path),
        ) {
            true
        }
        val mounts = checkNotNull(backend.getConnection()?.sandboxMounts)
        assertNull(OpenCodeHostPaths.translateGuestPath("/home/agent/docs", mounts))
        assertNull(OpenCodeHostPaths.translateGuestPath(SbxCli.persistSandboxGuestPath(), mounts))
        assertNull(backend.diagnostics().persistActive)
        assertFalse(target().record.sessionStoreLinked)
        assertEquals("Only the leftover serve check may run", 1, calls.count { it == "exec" })
    }

    @Test
    fun disablingPersistenceKeepsOnlyAPreviouslyLinkedStoreInNavigation() {
        val path = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(path))
        record =
            record.copy(
                createSnapshot = SbxCli.createSnapshot("4g", "2", false, listOf(path)),
                sessionStoreLinked = true,
            )
        startSandboxFixture(persist = false, extraWorkspaces = listOf(path)) { true }
        val mounts = checkNotNull(backend.getConnection()?.sandboxMounts)
        assertEquals(
            path,
            OpenCodeHostPaths.translateGuestPath(SbxCli.persistSandboxGuestPath(), mounts),
        )
        assertEquals(true, backend.diagnostics().persistActive)
    }

    @Test
    fun attachedButUnlinkedStoreCannotSupplyAConversationPath() {
        val path = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(path))
        record = record.copy(createSnapshot = SbxCli.createSnapshot("4g", "2", false, listOf(path)))
        startSandboxFixture(persist = false, extraWorkspaces = listOf(path)) { true }
        val mounts = checkNotNull(backend.getConnection()?.sandboxMounts)
        assertNull(OpenCodeHostPaths.translateGuestPath(SbxCli.persistSandboxGuestPath(), mounts))
        assertNull(backend.diagnostics().persistActive)
        assertFalse(target().record.sessionStoreLinked)
    }

    @Test
    fun changedBindDuringPortHealthCannotReplaceTheOriginalConnection() {
        val mount = SbxExtraMount(temp.newFolder("attached").canonicalPath, "/home/agent/docs")
        LivePorts(listOf(mount)).use { ports ->
            ports.healthCheck = {
                ports.workspaces = listOf(directory)
                true
            }
            val error = ports.apply()
            ports.assertUnchanged()
            assertTrue(error.orEmpty().contains("mount"))
        }
    }

    @Test
    fun retargetedHostAliasCannotRedirectNavigationOrReplaceTheConnection() {
        val original = temp.newFolder("original").toPath().toRealPath()
        val changed = temp.newFolder("changed").toPath().toRealPath()
        val alias = original.resolveSibling("shared")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, original) }.isSuccess,
        )
        val guest = "/home/agent/docs"
        LivePorts(listOf(SbxExtraMount(alias.toString(), guest))).use { ports ->
            ports.healthCheck = {
                Files.delete(alias)
                Files.createSymbolicLink(alias, changed)
                true
            }
            val error = ports.apply()
            ports.assertUnchanged()
            assertTrue(error.orEmpty(), error.orEmpty().contains("mount"))
            val mappings = checkNotNull(backend.getConnection()?.sandboxMounts)
            assertEquals(
                SbxCli.posixPath(original.toString()),
                OpenCodeHostPaths.translateGuestPath(guest, mappings),
            )
        }
    }

    @Test
    fun retargetedConfigAliasDuringStartupCannotBePublishedAsTheMountedFolder() {
        val original = home.newFolder("original").toPath().toRealPath()
        val changed = home.newFolder("changed").toPath().toRealPath()
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(hostConfig, original) }.isSuccess,
        )
        startSandboxFixture(shareConfig = true) {
            Files.delete(hostConfig)
            Files.createSymbolicLink(hostConfig, changed)
            true
        }
        assertEquals(changed, hostConfig.toRealPath())
        assertNull(backend.getConnection())
        assertNull(backend.getBrowserAuth())
        assertTrue(backend.startFailureMessage().orEmpty().contains("mount"))
    }

    @Test
    fun startupRechecksExtraBindsBeforePublishingTheirMappings() {
        val host = temp.newFolder("attached").canonicalPath
        val mount = SbxExtraMount(host, "/home/agent/docs")
        val extras = mutableListOf(host)
        startSandboxFixture(mounts = listOf(mount), extraWorkspaces = extras) {
            extras.clear()
            true
        }
        assertTrue(extras.isEmpty())
        assertNull(backend.getConnection())
        assertNull(backend.getBrowserAuth())
        assertTrue(backend.startFailureMessage().orEmpty().contains("mount"))
    }

    @Test
    fun startupRechecksTheConfigMountAfterTheLocationIsReady() {
        Files.createDirectories(hostConfig)
        startSandboxFixture(shareConfig = true) {
            behavior = { command ->
                when (command[1]) {
                    "ls" -> listed(workspaces = listOf(directory, hostConfig.toString()))
                    "ports" -> publishedPorts(setOf(checkNotNull(health).address.port))
                    else -> SbxCommandResult(0, "")
                }
            }
            true
        }
        assertNull(backend.getConnection())
        assertNull(backend.getBrowserAuth())
        assertTrue(backend.startFailureMessage().orEmpty().contains("read-only"))
    }

    @Test
    fun workingDirectoryAliasCannotSwitchDuringStartupEvenWithinTheWorkspace() {
        val first = Files.createDirectory(Path.of(directory, "first"))
        val second = Files.createDirectory(Path.of(directory, "second"))
        val selected = Path.of(directory, "selected")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(selected, first) }.isSuccess,
        )
        startSandboxFixture(workingDirectory = "./selected") {
            Files.delete(selected)
            Files.createSymbolicLink(selected, second)
            true
        }
        assertEquals(second, selected.toRealPath())
        assertNull(backend.getConnection())
        assertNull(backend.getBrowserAuth())
        assertTrue(backend.startFailureMessage().orEmpty().contains("working directory"))
    }

    @Test
    fun duplicateExtraBindsCannotSupplyAGuestLink() {
        val docs = temp.newFolder("two-binds").canonicalPath
        startSandboxFixture(
            mounts = listOf(SbxExtraMount(docs, "/home/agent/docs")),
            extraWorkspaces = listOf(docs, "$docs:ro"),
        ) {
            true
        }
        assertFalse("exec" in calls)
        assertNull(backend.getConnection())
        assertTrue(backend.startFailureMessage().orEmpty().contains("mount"))
    }

    @Test
    fun changingThePanelDataRootCannotDisconnectTheInstalledStoreOnReset() {
        val previous = SbxCli.sandboxPersistDataHome(record.name, home.root.toPath().toRealPath())
        val snapshot = SbxCli.createSnapshot("4g", "2", true, listOf(previous))
        for (linked in listOf(false, true)) {
            store.save(
                directory,
                record.copy(createSnapshot = snapshot, sessionStoreLinked = linked),
            )
            behavior = { command ->
                if (command[1] == "ls") listed(workspaces = listOf(directory, previous))
                else SbxCommandResult(1, "unexpected")
            }
            resetSandbox()
            drain()
            assertFalse("rm" in calls)
            assertTrue(backend.startFailureMessage().orEmpty().contains("data directory"))
        }
    }

    @Test
    fun aChangedStoreInvalidatesTheResetReviewBeforeRemovingTheVm() {
        val persist = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(persist))
        store.save(
            directory,
            record.copy(
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(persist)),
                sessionStoreLinked = true,
            ),
        )
        assertEquals(true, backend.diagnostics().persistActive)
        behavior = { listed(workspaces = listOf(directory, "$persist:ro")) }
        val reviewed = target()
        resetSandbox(reviewed)
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertNull(backend.diagnostics().persistActive)
        assertTrue(backend.startFailureMessage().orEmpty().contains("The VM was kept"))
        assertFalse(backend.performSandboxAction(project, reviewed, SbxSandboxAction.RESET))
        assertEquals(record.sandboxId, target().record.sandboxId)
    }

    @Test
    fun resetRefusesToRemoveAnOldVmWhenItsRecordChangesDuringInventory() {
        val replacement = record.copy(sandboxId = "different-id")
        behavior = { command ->
            if (command[1] == "ls") store.save(directory, replacement)
            listed()
        }
        resetSandbox()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(replacement, store.recordFor(directory))
    }

    @Test
    fun resetChecksTheVmAfterReviewingAccessForItsReplacement() {
        var id = record.sandboxId
        onTrustCheck = { id = "replacement" }
        behavior = { command ->
            if (command[1] == "ls") listed(id = id) else SbxCommandResult(1, "unexpected")
        }
        resetSandbox()
        drain()
        assertEquals("replacement", id)
        assertFalse("rm" in calls)
        assertEquals(record, store.recordFor(directory))
        assertEquals(SbxFailureKind.FOREIGN_SANDBOX, backend.lastFailure())
    }

    @Test
    fun resetRequiresTheReviewedNameAgentAndOneWritableProjectWorkspace() {
        for (invalid in
            listOf(
                listed(name = "renamed"),
                listed(agent = "other"),
                listed(workspaces = emptyList()),
                listed(workspaces = listOf("$directory:ro")),
                listed(workspaces = listOf(directory, directory)),
                listed(workspaces = listOf(directory, "$directory:ro")),
                listed(workspaces = listOf(directory, "$directory:rw")),
                listed(workspaces = listOf(directory, "relative")),
            )) {
            calls.clear()
            behavior = { command ->
                if (command[1] == "ls") invalid else SbxCommandResult(1, "unexpected")
            }
            resetSandbox()
            drain()
            assertEquals(invalid.stdout, listOf("ls"), calls.toList())
            assertEquals(record, store.recordFor(directory))
        }
    }

    @Test
    fun upgradeRequiresTheReviewedWorkspaceAndCurrentTrust() {
        for (withdrawTrust in listOf(false, true)) {
            calls.clear()
            behavior = { command ->
                if (command[1] == "ls") {
                    if (withdrawTrust) trusted = false
                    if (withdrawTrust) listed() else listed(workspaces = listOf("/other"))
                } else SbxCommandResult(1, "unexpected")
            }
            upgradeSandbox()
            drain()
            assertEquals(listOf("ls"), calls.toList())
            assertEquals(record, store.recordFor(directory))
        }
    }

    @Test
    fun stopCannotActOnAnInconsistentInventoryEvenWhenTheIdMatches() {
        behavior = { listed(name = "unreviewed") }
        backend.stopServer()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun removalCompletionCannotClearANewerOwnershipRecord() {
        val replacement = record.copy(sandboxId = "different-id")
        behavior = { command ->
            if (command[1] == "rm") store.save(directory, replacement)
            listed()
        }
        resetSandbox()
        drain()
        assertEquals(replacement, store.recordFor(directory))
        assertEquals(listOf("ls", "rm"), calls.toList())
    }

    @Test
    fun upgradeNeverFollowsAReplacementRecordDuringInventory() {
        val replacement = record.copy(sandboxId = "different-id")
        behavior = { command ->
            if (command[1] == "ls") store.save(directory, replacement)
            listed(id = replacement.sandboxId)
        }
        upgradeSandbox()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(replacement, store.recordFor(directory))
    }

    @Test
    fun upgradeDoesNotSwitchInstallersAfterConfirmation() {
        val path = writeStampedSpec(directory, "useSandbox: true\nopenCodeVersion: 1.x")
        behavior = { command ->
            if (command[1] == "ls") path.editPreservingStamp("1.x", "2.x")
            listed()
        }
        upgradeSandbox()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun stoppedVmCannotUpgradeWithAnInstallerForAnotherKit() {
        for (created in SbxOpenCodeVersion.entries) {
            store.save(directory, record.copy(openCodeImage = SbxCli.agentFor(created)))
            for (requested in SbxOpenCodeVersion.entries) {
                writeStampedSpec(
                    directory,
                    "useSandbox: true\nopenCodeVersion: ${requested.yamlValue()}",
                )
                val reviewed = target()
                assertEquals(created == requested, reviewed.canUpgrade)
                if (requested != created)
                    assertFalse(
                        backend.performSandboxAction(project, reviewed, SbxSandboxAction.UPGRADE),
                    )
            }
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun startingWithADifferentRecordedKitRequiresResetBeforeChangingTheGuest() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        store.save(directory, record.copy(openCodeImage = SbxCli.V1_KIT))
        writeStampedSpec(directory, "useSandbox: true\nopenCodeVersion: 2.x")
        behavior = { command ->
            when (command[1]) {
                "version",
                "diagnose",
                "daemon" -> SbxCommandResult(0, "")
                "ls" -> listed()
                else -> error("A different Docker kit requires an explicit Reset")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxFailureKind.RECREATE_REQUIRED, backend.lastFailure())
        assertTrue(backend.pendingRecreateReasons().single().contains("OpenCode 2"))
        assertFalse(target().canUpgrade)
        assertEquals(record.sandboxId, store.recordFor(directory)?.sandboxId)
        calls.clear()
        var refusal: String? = null
        backend.applyLiveSettings(project, target()) { refusal = it }
        drain()
        assertTrue(refusal.orEmpty().contains("Reset Sandbox"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun sandboxControlsRequireTheCurrentOwnedVmAndAValidSavedSpec() {
        val reviewed = target()
        val replacement = record.copy(sandboxId = "replacement-id")
        store.save(directory, replacement)
        for (action in SbxSandboxAction.entries) {
            assertFalse(backend.performSandboxAction(project, reviewed, action))
        }
        store.remove(directory)
        assertNull(backend.managementTarget(project))
        store.save(directory, replacement)
        writeStampedSpec(directory, "useSandbox: broken")
        assertNull(backend.managementTarget(project))
        writeStampedSpec(directory, "useSandbox: false")
        assertNull(backend.managementTarget(project))
        saveSandboxSpec()
        selectedDirectory = temp.newFolder().toString()
        assertNull(backend.managementTarget(project))
        selectedDirectory = directory
        assertEquals(replacement, target().record)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aSecondActionCannotReplaceAnInProgressSandboxChange() {
        val reviewed = target()
        val release = CountDownLatch(1)
        executor.execute { assertTrue(release.await(10, TimeUnit.SECONDS)) }
        try {
            assertTrue(backend.performSandboxAction(project, reviewed, SbxSandboxAction.UPGRADE))
            assertNull(backend.managementTarget(project))
            for (action in SbxSandboxAction.entries) {
                assertFalse(backend.performSandboxAction(project, reviewed, action))
            }
        } finally {
            release.countDown()
        }
        drain()
        assertEquals(1, calls.count { it == "exec" })
        assertFalse("rm" in calls)
    }

    @Test
    fun queuedSandboxActionsRejectAnEditedSpecBeforeTouchingDocker() {
        OpenCodeSettingsState.getInstance().enableServerLogs = true
        var previousLog: Path? = null
        for (action in SbxSandboxAction.entries) {
            val path = writeStampedSpec(directory, "useSandbox: true\n# before")
            val reviewed = target()
            val release = CountDownLatch(1)
            executor.execute { assertTrue(release.await(10, TimeUnit.SECONDS)) }
            try {
                assertTrue(
                    backend.performSandboxAction(project, reviewed, action) {
                        error("A stopped sandbox reports the refusal through the startup card")
                    },
                )
                path.editPreservingStamp("before", "after!")
            } finally {
                release.countDown()
            }
            drain()
            assertTrue(calls.isEmpty())
            assertTrue(backend.startFailureMessage()!!.contains("changed"))
            assertEquals(record, store.recordFor(directory))
            val log = checkNotNull(backend.getCurrentServerLogFile())
            assertNotEquals(previousLog, log)
            assertTrue(Files.readString(log).contains("changed"))
            previousLog = log
        }
    }

    @Test
    fun stopCancelsAQueuedSandboxActionWithoutAStaleWarningOrNewLog() {
        OpenCodeSettingsState.getInstance().enableServerLogs = true
        val reviewed = target()
        val refused = AtomicBoolean()
        executor
            .submit {
                assertTrue(
                    backend.performSandboxAction(project, reviewed, SbxSandboxAction.RESET) {
                        refused.set(true)
                    },
                )
                writeStampedSpec(directory, "useSandbox: true\n# changed")
                backend.stopServer()
            }
            .get(5, TimeUnit.SECONDS)
        drain()
        assertEquals(OpenCodeServerLifecycleState.STOPPED, backend.getLifecycleState())
        assertFalse(refused.get())
        assertNull(backend.getCurrentServerLogFile())
        assertEquals(listOf("ls", "stop"), calls.toList())
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun changingProjectsDuringInventoryCancelsResetUpgradeAndLiveChanges() {
        val other = temp.newFolder().toString()
        behavior = { command ->
            if (command[1] == "ls") selectedDirectory = other
            listed()
        }
        for (action in SbxSandboxAction.entries) {
            selectedDirectory = directory
            assertTrue(backend.performSandboxAction(project, target(), action))
            drain()
            assertEquals(listOf("ls"), calls.toList())
            assertTrue(backend.startFailureMessage()!!.contains("changed"))
            calls.clear()
        }
        selectedDirectory = directory
        var error: String? = null
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertTrue(error.orEmpty().contains("changed"))
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun completedUpgradeCannotStartADifferentSandbox() {
        val replacement = record.copy(sandboxId = "replacement-id")
        behavior = { command ->
            if (command[1] == "exec") store.save(directory, replacement)
            listed()
        }
        upgradeSandbox()
        drain()
        assertEquals(listOf("ls", "exec"), calls.toList())
        assertEquals(replacement, store.recordFor(directory))
    }

    @Test
    fun upgradeNeverCreatesANewVmIfTheOriginalDisappearsBeforeRestart() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        behavior = { command ->
            if (command[1] == "ls" && "exec" in calls) SbxCommandResult(0, """{"sandboxes":[]}""")
            else listed()
        }
        upgradeSandbox()
        drain()
        assertTrue("exec" in calls)
        assertFalse("create" in calls)
        assertNull(backend.managementTarget(project))
        assertEquals(record, store.recordFor(directory))
        assertEquals(SbxFailureKind.FOREIGN_SANDBOX, backend.lastFailure())
    }

    @Test
    fun resetDoesNotStartANewVmIfTheUserSelectedAnotherDirectoryDuringRemoval() {
        behavior = { command ->
            if (command[1] == "rm") selectedDirectory = null
            listed()
        }
        resetSandbox()
        drain()
        assertEquals(listOf("ls", "rm"), calls.toList())
        assertNull(store.recordFor(directory))
    }

    @Test
    fun resetChecksProjectAgainAfterSlowNetworkPolicyLookup() {
        behavior = { command ->
            when (command[1]) {
                "ls" -> if ("rm" in calls) SbxCommandResult(0, "[]") else listed()
                "policy" -> {
                    selectedDirectory = null
                    SbxCommandResult(0, """{"rules":[{"scope":"global"}]}""")
                }
                "create" -> SbxCommandResult(1, "unexpected create")
                else -> SbxCommandResult(0, "")
            }
        }
        resetSandbox()
        drain()
        assertTrue("policy" in calls)
        assertFalse("create" in calls)
        assertTrue(backend.startFailureMessage()!!.contains("changed"))
    }

    @Test
    fun aReplacedRecordCannotReceiveLiveKitsOrPorts() {
        val replacement = record.copy(sandboxId = "different-id")
        saveSandboxSpec(kits = listOf("./new-kit"))
        val spec = checkNotNull(SbxLaunchSpec.load(directory))
        acknowledge(spec)
        behavior = { command ->
            if (command[1] == "ls") store.save(directory, replacement)
            listed()
        }
        var error: String? = null
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertNotNull(error)
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(replacement, store.recordFor(directory))
    }

    @Test
    fun changedKitOrLostTrustBlocksLiveInstallationAndPreservesTheRunningVm() {
        saveSandboxSpec(kits = listOf("./new-kit"))
        val spec = checkNotNull(SbxLaunchSpec.load(directory))
        acknowledge(spec)
        val kit = Path.of(directory).resolve("new-kit/spec.yaml")
        fun applyBlocked() {
            var error: String? = null
            backend.applyLiveSettings(project, target()) { error = it }
            drain()
            assertNotNull(error)
            assertFalse("kit" in calls)
            assertFalse("ports" in calls)
            assertFalse("stop" in calls)
            assertEquals(record, store.recordFor(directory))
        }
        trusted = false
        applyBlocked()
        trusted = true
        behavior = { command ->
            if (command[1] == "ls") Files.writeString(kit, "kind: changed\n")
            listed()
        }
        applyBlocked()
    }

    @Test
    fun installingAKitRechecksTheVmAfterReviewingAccess() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        saveSandboxSpec(kits = listOf("./new-kit"))
        acknowledge(checkNotNull(SbxLaunchSpec.load(directory)))
        var id = record.sandboxId
        onTrustCheck = { id = "replacement" }
        behavior = { command ->
            if (command[1] == "ls") listed(id = id) else SbxCommandResult(0, "")
        }
        var error: String? = null
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertNotNull(error)
        assertFalse("kit" in calls)
        assertEquals(record, store.recordFor(directory))
        id = record.sandboxId
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("kit" in calls)
        assertFalse("exec" in calls)
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun resetKeepsTheInstalledVmIfTheKitFolderHasNoDescriptor() {
        saveSandboxSpec(listOf("./new-kit"))
        Files.createDirectory(Path.of(directory).resolve("new-kit"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SbxExposure.of(checkNotNull(SbxLaunchSpec.load(directory)), directory)
        }
        behavior = { command ->
            if (command[1] == "ls") listed() else SbxCommandResult(1, "unexpected")
        }
        resetSandbox()
        drain()
        assertFalse(calls.toString(), "rm" in calls)
        assertEquals(record, store.recordFor(directory))
        val message = backend.startFailureMessage().orEmpty()
        assertTrue(message, message.contains("spec.yaml"))
    }

    @Test
    fun kitEditsDuringTheLastInventoryReadCannotBeInstalledOrRemoveTheVm() {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        saveSandboxSpec(kits = listOf("./new-kit"))
        val spec = checkNotNull(SbxLaunchSpec.load(directory))
        val kit = Path.of(directory).resolve("new-kit/spec.yaml")
        fun editDuringRead(read: Int) {
            acknowledge(spec)
            calls.clear()
            var reads = 0
            behavior = { command ->
                when (command[1]) {
                    "ls" -> {
                        if (++reads == read) Files.writeString(kit, "kind: other\n")
                        listed()
                    }
                    "kit",
                    "rm" -> SbxCommandResult(1, "unexpected")
                    else -> SbxCommandResult(0, "")
                }
            }
        }
        editDuringRead(2)
        var error: String? = null
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertFalse("kit" in calls)
        assertTrue(error.orEmpty(), error.orEmpty().contains("access changed"))
        editDuringRead(2)
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse("kit" in calls)
        assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
        editDuringRead(1)
        resetSandbox()
        drain()
        assertFalse("rm" in calls)
        assertEquals(SbxFailureKind.EXPOSURE_UNCONFIRMED, backend.lastFailure())
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun liveApplyNeverChangesPortsAfterSwitchingToHost() {
        val path = writeStampedSpec(directory, "useSandbox:  true\nhostPort: 49123")
        assertTrue(SbxLaunchSpec.usesSandbox(directory))
        behavior = { command ->
            if (command[1] == "ls") path.editPreservingStamp(":  true", ": false")
            listed("stopped")
        }
        var error: String? = null
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertNotNull(error)
        assertEquals(record, store.recordFor(directory))
        assertEquals(listOf("ls"), calls.toList())
    }

    @Test
    fun changedKitDuringInstallationStopsBeforeTheNextKit() {
        saveSandboxSpec(kits = listOf("./first-kit", "./second-kit"))
        val spec = checkNotNull(SbxLaunchSpec.load(directory))
        acknowledge(spec)
        behavior = { command ->
            if (command[1] == "kit") {
                Files.writeString(
                    Path.of(directory).resolve("second-kit/spec.yaml"),
                    "kind: changed\n",
                )
                SbxCommandResult(0, "kit added")
            } else listed()
        }
        var error: String? = null
        backend.applyLiveSettings(project, target()) { error = it }
        drain()
        assertTrue(error.orEmpty().contains("access changed"))
        assertEquals(listOf("ls", "ls", "kit", "ls"), calls.toList())
        assertEquals("./first-kit", store.recordFor(directory)?.kits)
    }

    @Test
    fun liveKitApplyAppendsWithoutStoppingTheVm() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    kits = listOf("./first-kit", "./second-kit"),
                    enableIntellijMcp = false,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        acknowledge(spec)
        store.save(directory, record.copy(kits = "./first-kit"))
        val added = mutableListOf<String>()
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped")
                "kit" -> {
                    added += command.last()
                    SbxCommandResult(0, "kit added")
                }
                else -> SbxCommandResult(0, "")
            }
        }
        val done = CountDownLatch(1)
        backend.applyLiveSettings(project, target()) { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        drain()
        assertEquals(listOf("./second-kit"), added)
        assertFalse(calls.contains("stop"))
        assertFalse(calls.contains("create"))
        assertEquals("./first-kit\n./second-kit", store.recordFor(directory)!!.kits)
    }

    @Test
    fun rejectedStopStillRunsOnStopped() {
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        val stopped = CountDownLatch(1)
        backend.stopServer { stopped.countDown() }
        assertTrue(
            "Rejected lifecycle work must still hand off",
            stopped.await(5, TimeUnit.SECONDS),
        )
    }

    @Test
    fun stopCompletionRunsAfterCleanup() {
        backend.stopServer { calls += "stopped callback" }
        drain()
        assertEquals(listOf("ls", "stop", "stopped callback"), calls.toList())
        assertStoppedBackend(backend)
    }

    @Test
    fun failedVmStopStillSignalsHandoff() {
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed()
                "stop" -> SbxCommandResult(2, "vm still running")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.stopServer { calls += "stopped callback" }
        drain()
        assertEquals(listOf("ls", "stop", "stopped callback"), calls.toList())
        assertEquals(OpenCodeServerLifecycleState.FAILED, backend.getLifecycleState())
        assertTrue(backend.startFailureMessage()!!.contains("vm still running"))
    }

    @Test
    fun adoptedSandboxIsNotDeletedWhenProvisioningDiffers() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    kits = listOf("./new-kit"),
                    extraMounts = listOf(SbxExtraMount("/tmp/docs", "/home/agent/docs")),
                    enableIntellijMcp = false,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        store.save(directory, record.copy(adopted = true, kits = ""))
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped")
                "exec" -> SbxCommandResult(1, "link skipped")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("rm"))
        assertFalse(calls.contains("create"))
        assertEquals(record.copy(adopted = true, kits = ""), store.recordFor(directory))
    }

    @Test
    fun adoptedSandboxNeverReceivesKitAdds() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    kits = listOf("./team-kit"),
                    enableIntellijMcp = false,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        store.save(directory, record.copy(adopted = true, kits = ""))
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped")
                "exec" -> SbxCommandResult(1, "stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("kit"))
        backend.applyLiveSettings(project, target())
        drain()
        assertFalse(calls.contains("kit"))
    }

    @Test
    fun startNeverRecreatesWhenThePulledSpecNeedsANewVm() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val removed = "/tmp/ocwp-removed-mount"
        for ((spec, recordKits, workspaces) in
            listOf(
                Triple(
                    SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                        .copy(kits = listOf("./b", "./a")),
                    "./a\n./b",
                    listOf(directory),
                ),
                Triple(
                    SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                        .copy(shareHostOpencodeConfig = true),
                    "",
                    listOf(directory),
                ),
                Triple(
                    SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull()),
                    "",
                    listOf(directory, removed),
                ),
            )) {
            calls.clear()
            assertNotNull(
                SbxLaunchSpec.persist(spec.copy(useSandbox = true, enableIntellijMcp = false)),
            )
            store.save(directory, record.copy(kits = recordKits))
            behavior = { command ->
                when (command[1]) {
                    "ls" -> listed("running", workspaces)
                    else -> SbxCommandResult(0, "")
                }
            }
            backend.ensureStarted(project, directory, { false }, {}, {})
            drain()
            assertFalse(calls.contains("rm"))
            assertFalse(calls.contains("create"))
            assertEquals(SbxFailureKind.RECREATE_REQUIRED, backend.lastFailure())
            assertTrue(backend.pendingRecreateReasons().isNotEmpty())
            assertEquals("owned-id", store.recordFor(directory)?.sandboxId)
        }
        assertTrue(backend.pendingRecreateReasons().single().contains(removed))
    }

    @Test
    fun resetRemovesTheVmThatStartRefusedToRecreate() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                    .copy(
                        useSandbox = true,
                        enableIntellijMcp = false,
                        kits = listOf("./b"),
                    ),
            ),
        )
        store.save(directory, record.copy(kits = "./a"))
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    if (calls.contains("rm")) SbxCommandResult(0, """{"sandboxes":[]}""")
                    else listed("running")
                "create" -> SbxCommandResult(21, "stop after create")
                else -> SbxCommandResult(0, "")
            }
        }
        acknowledge(SbxLaunchSpec.load(directory)!!)
        resetSandbox()
        drain()
        assertTrue(calls.indexOf("rm") < calls.indexOf("create"))
    }

    @Test
    fun missingMountPathIsSkippedInsteadOfDestroyingTheVm() {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                    .copy(
                        useSandbox = true,
                        enableIntellijMcp = false,
                        extraMounts =
                            listOf(
                                SbxExtraMount("/definitely/missing/ocwp-mount", "/home/agent/data"),
                            ),
                    ),
            ),
        )
        store.save(directory, record)
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("running")
                "exec" -> SbxCommandResult(1, "stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertFalse(calls.contains("rm"))
        assertFalse(calls.contains("create"))
        assertTrue(backend.pendingRecreateReasons().isEmpty())
    }

    @Test
    fun adoptingTheDisplayedSandboxKeepsItsVmAndStartsItAsAdopted() {
        val conflict = startWithConflict()
        assertTrue(conflict.canAdopt)
        assertTrue(conflict.canReplace)
        assertTrue(backend.startFailureMessage()!!.contains(conflict.name))
        assertEquals(SbxOwnership.FOREIGN, backend.diagnostics().ownership)
        behavior = { command ->
            if (command[1] == "ls") listed(id = conflict.id)
            else SbxCommandResult(1, "stop after adoption")
        }
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.ADOPT)
        drain()
        val adopted = checkNotNull(store.recordFor(directory))
        assertTrue(adopted.adopted)
        assertEquals(conflict.id, adopted.sandboxId)
        assertNull(backend.foreignSandbox())
        assertEquals(SbxOwnership.ADOPTED, backend.diagnostics().ownership)
        assertFalse(calls.contains("rm"))
    }

    @Test
    fun replacementRefusesAReusedNameAndDoesNotReplayOldConsent() {
        val conflict = startWithConflict()
        behavior = { listed(id = "replacement-id") }
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertEquals(SbxFailureKind.FOREIGN_SANDBOX, backend.lastFailure())
        assertNull(backend.foreignSandbox())
        assertEquals(SbxOwnership.FOREIGN, backend.diagnostics().ownership)
        assertFalse(calls.contains("rm"))
        assertFalse(calls.contains("create"))
        assertEquals(record, store.recordFor(directory))
        assertTrue(backend.startFailureMessage()!!.contains("Retry"))
    }

    @Test
    fun replacementVerifiesThenRemovesOnlyTheConfirmedVmAndRecordsTheNewOne() {
        val conflict = startWithConflict()
        calls.clear()
        var removed: String? = null
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    when {
                        "create" in calls ->
                            listed(
                                id = "fresh-id",
                                workspaces =
                                    listOf(directory, SbxCli.sandboxPersistDataHome(record.name)),
                            )
                        removed != null -> SbxCommandResult(0, "[]")
                        else -> listed(id = conflict.id)
                    }
                "rm" -> {
                    removed = command.last()
                    SbxCommandResult(0, "")
                }
                "exec" -> SbxCommandResult(1, "stop after provisioning")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertEquals(conflict.name, removed)
        assertEquals(listOf("ls", "rm"), calls.take(2))
        assertEquals(1, calls.count { it == "rm" })
        assertEquals(1, calls.count { it == "create" })
        assertEquals("fresh-id", store.recordFor(directory)?.sandboxId)
        assertEquals(SbxOwnership.OWNED, backend.diagnostics().ownership)
        assertFalse(backend.hasSandboxConflict())
    }

    @Test
    fun replacementRefusesNewOwnershipEvenWhenTheNameAndIdStillMatch() {
        val conflict = startWithConflict()
        val other = temp.newFolder("owner").canonicalPath
        store.save(other, record.copy(sandboxId = conflict.id, workspace = other))
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertFalse("rm" in calls)
        assertFalse("create" in calls)
        assertEquals(conflict.id, store.recordFor(other)?.sandboxId)
        assertTrue(backend.hasSandboxConflict())
    }

    @Test
    fun conflictResolutionRechecksTheVmAfterReviewingAccess() {
        val conflict = startWithConflict()
        var id = conflict.id
        onTrustCheck = { id = "replacement" }
        behavior = { command ->
            if (command[1] == "ls") listed(id = id) else SbxCommandResult(1, "unexpected")
        }
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertEquals("replacement", id)
        assertFalse("rm" in calls)
        assertEquals(record, store.recordFor(directory))
        assertTrue(backend.hasSandboxConflict())
    }

    @Test
    fun onlyOneProjectCanClaimAnUnownedVmAfterCheckingTheSameInventory() {
        val other = temp.newFolder("owner").canonicalPath
        val shared = record.copy(sandboxId = "shared-id", adopted = true)
        val first = shared.copy(workspace = other)
        assertTrue(store.replaceIfCurrent(other, null, first))
        assertFalse(store.replaceIfCurrent(directory, record, shared))
        assertEquals(first, store.recordFor(other))
        assertEquals(record, store.recordFor(directory))
        assertTrue(store.replaceIfCurrent(other, first, null))
        assertTrue(store.replaceIfCurrent(directory, record, shared))
    }

    @Test
    fun replacementRequiresUnambiguousInventoryAndFreshConfirmation() {
        val conflict = startWithConflict()
        behavior = {
            val row =
                """{"name":"${conflict.name}","id":"${conflict.id}","agent":"opencode","workspaces":${jsonWorkspaces(listOf(directory))}}"""
            SbxCommandResult(0, """[$row,{"name":"${conflict.name}"}]""")
        }
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertTrue(backend.startFailureMessage()!!.contains("ownership"))
        assertFalse(backend.startFailureMessage()!!.contains("exit 0"))
        assertTrue(backend.hasSandboxConflict())
        val refreshed = startWithConflict()
        assertEquals(conflict, refreshed)
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertFalse("rm" in calls)
        assertFalse("create" in calls)
        assertEquals(record, store.recordFor(directory))
    }

    @Test
    fun changedSettingsWhileCheckingAConflictCancelBothResolutions() {
        for (resolution in SbxConflictResolution.entries) {
            val conflict = startWithConflict()
            val path = writeStampedSpec(directory, "useSandbox:  true")
            calls.clear()
            behavior = {
                path.editPreservingStamp(":  true", ": false")
                listed(id = conflict.id)
            }
            backend.resolveSandboxConflict(project, conflict, resolution)
            drain()
            assertEquals(listOf("ls"), calls.toList())
            assertEquals(record, store.recordFor(directory))
            assertTrue(backend.startFailureMessage()!!.contains("no longer selected"))
        }
    }

    @Test
    fun conflictActionsDoNotFollowAProjectSwitchDuringInventory() {
        for (resolution in SbxConflictResolution.entries) {
            selectedDirectory = directory
            val conflict = startWithConflict()
            calls.clear()
            behavior = { command ->
                selectedDirectory = null
                if (command[1] == "ls") listed(id = conflict.id)
                else SbxCommandResult(1, "project changed")
            }
            backend.resolveSandboxConflict(project, conflict, resolution)
            drain()
            assertEquals(listOf("ls"), calls.toList())
            assertEquals(record, store.recordFor(directory))
            assertTrue(backend.startFailureMessage()!!.contains("changed"))
        }
    }

    @Test
    fun conflictActionsPreserveOwnershipChangedWhileFetchingInventory() {
        val replacement = record.copy(sandboxId = "new-owner")
        for (resolution in SbxConflictResolution.entries) {
            store.save(directory, record)
            val conflict = startWithConflict()
            calls.clear()
            behavior = {
                store.save(directory, replacement)
                listed(id = conflict.id)
            }
            backend.resolveSandboxConflict(project, conflict, resolution)
            drain()
            assertEquals(listOf("ls"), calls.toList())
            assertEquals(replacement, store.recordFor(directory))
        }
    }

    @Test
    fun replacementDoesNotDeleteTheVmWhenCreationWouldBeBlocked() {
        val conflict = startWithConflict()
        trusted = false
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertEquals(SbxFailureKind.UNTRUSTED_PROJECT, backend.lastFailure())
        assertFalse("rm" in calls)
        assertFalse("create" in calls)
    }

    @Test
    fun aMissingKitNamesTheSetupProblemBeforeReplacingAnyVm() {
        val conflict = startWithConflict()
        val spec = checkNotNull(SbxLaunchSpec.load(directory))
        assertNotNull(SbxLaunchSpec.persist(spec.copy(kits = listOf("./missing-kit"))))
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        val message = checkNotNull(backend.startFailureMessage())
        assertTrue(message, message.contains("missing-kit"))
        assertTrue(message, message.contains("Project Settings"))
        assertFalse("rm" in calls)
        assertTrue(backend.hasSandboxConflict())
    }

    @Test
    fun conflictWithAnotherProjectsSandboxOffersNeitherAdoptionNorRemoval() {
        val other = temp.newFolder("other").canonicalPath
        store.save(other, record.copy(sandboxId = "foreign-id", workspace = other))
        val conflict = startWithConflict()
        assertFalse(conflict.canAdopt)
        assertFalse(conflict.canReplace)
        assertFalse(backend.startFailureMessage()!!.contains("Adopt it"))
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertFalse(calls.contains("rm"))
    }

    @Test
    fun differentWorkspaceCannotBeAdoptedAndFailedRemovalIsNotHiddenByAnotherStart() {
        val other = temp.newFolder("other").canonicalPath
        val conflict = startWithConflict(other)
        assertFalse(conflict.canAdopt)
        assertTrue(conflict.canReplace)
        backend.resolveSandboxConflict(project, conflict, SbxConflictResolution.DELETE_AND_REPLACE)
        drain()
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertTrue(backend.startFailureMessage()!!.contains("remove refused"))
        assertEquals("rm", calls.last())
        assertNull(backend.foreignSandbox())
        assertEquals(SbxOwnership.FOREIGN, backend.diagnostics().ownership)
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed()
                "exec" -> SbxCommandResult(1, "stop before serve")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxOwnership.OWNED, backend.diagnostics().ownership)
    }

    @Test
    fun anotherProjectsVmMountingThisDirectoryIsNotForeign() {
        store.remove(directory)
        val other = "/tmp/other-project"
        store.save(other, SbxSandboxRecord("other-id", "ide-ocwp-other", "opencode", other))
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                    .copy(useSandbox = true, enableIntellijMcp = false),
            ),
        )
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    SbxCommandResult(
                        0,
                        """{"sandboxes":[{"id":"other-id","name":"ide-ocwp-other","agent":"opencode","status":"running","workspaces":${jsonWorkspaces(listOf(other, directory))}}]}""",
                    )
                "create" -> SbxCommandResult(21, "stop after create")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertNull(backend.foreignSandbox())
        assertTrue(calls.contains("create"))
        assertFalse(calls.contains("rm"))
    }

    @Test
    fun liveProjectProgressIsDisposedOnEdtWithoutMaskingStartupResult() {
        val liveProject = MockProject(null, disposable.disposable)
        val disposed = CountDownLatch(1)
        val disposedOnEdt = AtomicBoolean()
        val original = behavior
        behavior = { command ->
            if (command[1] == "diagnose") {
                val indicator = ProgressManager.getInstance().progressIndicator
                assertTrue(
                    "Exercise the real UI indicator, not the disposed-project fallback",
                    indicator is BackgroundableProcessIndicator,
                )
                Disposer.register(
                    indicator as Disposable,
                    Disposable {
                        disposedOnEdt.set(SwingUtilities.isEventDispatchThread())
                        disposed.countDown()
                    },
                )
            }
            original(command)
        }
        backend.ensureStarted(liveProject, directory, { false }, {}, {})
        drain()
        assertTrue("Progress indicator leaked", disposed.await(5, TimeUnit.SECONDS))
        assertTrue("Progress UI must be disposed on EDT", disposedOnEdt.get())
        assertEquals(listOf("version", "diagnose", "daemon"), calls.toList())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        assertTrue(backend.startFailureMessage()!!.contains("exit 17"))
    }

    @Test
    fun failedDaemonDoesNotContinueOrBootVmDuringCleanup() {
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(listOf("version", "diagnose", "daemon"), calls.toList())
        assertEquals(OpenCodeServerLifecycleState.FAILED, backend.getLifecycleState())
        assertTrue(backend.startFailureMessage()!!.contains("exit 17"))
        assertTrue(backend.startFailureMessage()!!.contains("daemon unavailable"))
    }

    @Test
    fun resetRechecksTheSavedRuntimeEvenWhenAnExternalEditPreservedTheStamp() {
        val path = writeStampedSpec(directory, "useSandbox:  true")
        assertTrue(SbxLaunchSpec.usesSandbox(directory))
        val reviewed = target()
        path.editPreservingStamp(":  true", ": false")
        resetSandbox(reviewed)
        drain()
        assertFalse("rm" in calls)
        assertFalse("create" in calls)
        assertEquals(record, store.recordFor(directory))
        assertTrue(backend.startFailureMessage()!!.contains("no longer selected"))
    }

    @Test
    fun resetKeepsTheCurrentVmWhenTheReplacementCannotBeProvisioned() {
        saveSandboxSpec(kits = listOf("./missing-kit"))
        resetSandbox()
        drain()
        assertTrue(backend.startFailureMessage()!!.contains("missing-kit"))
        assertEquals(record, store.recordFor(directory))
        assertFalse("rm" in calls)
        assertFalse("create" in calls)
    }

    @Test
    fun resetRefusesAReusedNameAndStopsShowingThePreviousOwnersDetails() {
        saveSandboxSpec()
        behavior = { listed(id = "replacement-id") }
        resetSandbox()
        drain()
        assertEquals(listOf("ls"), calls.toList())
        assertEquals(record, store.recordFor(directory))
        assertEquals(SbxOwnership.FOREIGN, backend.diagnostics().ownership)
        assertTrue(backend.startFailureMessage()!!.contains("Retry"))
    }

    @Test
    fun failedRemovalKeepsOwnershipAndDoesNotStart() {
        saveSandboxSpec()
        behavior = { command ->
            if (command[1] == "ls") listed() else SbxCommandResult(9, "remove refused")
        }
        resetSandbox()
        drain()
        assertEquals(record, store.recordFor(directory))
        assertEquals(listOf("ls", "rm"), calls.toList())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
    }

    @Test
    fun malformedListCannotEraseOwnership() {
        saveSandboxSpec()
        behavior = { SbxCommandResult(0, "not JSON") }
        resetSandbox()
        drain()
        assertEquals(record, store.recordFor(directory))
        assertEquals(listOf("ls"), calls.toList())
    }

    @Test
    fun stopOfAnAlreadyStoppedVmNeverExecs() {
        behavior = { listed("stopped") }
        val stopped = CountDownLatch(1)
        backend.stopServer { stopped.countDown() }
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        drain()
        assertEquals(listOf("ls"), calls.toList())
    }

    @Test
    fun failedStopStillInvokesOnStopped() {
        behavior = { SbxCommandResult(9, "ls failed") }
        val stopped = CountDownLatch(1)
        backend.stopServer { stopped.countDown() }
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        drain()
        assertEquals(listOf("ls"), calls.toList())
    }

    @Test
    fun healthyPublishedUrlSkipsDeadMappingsAndUsesALaterPort() {
        val ports =
            listOf(
                SbxPortMapping("127.0.0.1", 49154, 4096, "tcp4"),
                SbxPortMapping("127.0.0.1", 49156, 4096, "tcp4"),
            )
        val probed = mutableListOf<String>()
        val url =
            healthyPublishedSandboxUrl(ports, desiredHostPort = null, password = "probe") {
                candidate,
                _ ->
                probed += candidate
                candidate.endsWith(":49156")
            }
        assertEquals("http://127.0.0.1:49156", url)
        assertEquals(listOf("http://127.0.0.1:49154", "http://127.0.0.1:49156"), probed)
    }

    @Test
    fun exitedServeFailsBeforeAnotherHealthOrPortAttempt() {
        val process =
            object : Process() {
                override fun getOutputStream() = ByteArrayOutputStream()

                override fun getInputStream() = ByteArrayInputStream(byteArrayOf())

                override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())

                override fun waitFor() = 23

                override fun exitValue() = 23

                override fun destroy() = Unit

                override fun isAlive() = false
            }
        val error =
            assertThrows(SbxCommandFailure::class.java) {
                checkSbxServeAlive(process) { "serve failed" }
            }
        assertTrue(error.message!!.contains("exit 23"))
        assertEquals("serve failed", error.output)
    }

    private fun assertStopBeforeStart(
        expected: List<String> = listOf("ls", "stop", "version", "diagnose", "daemon"),
        start: () -> Unit,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val starting = CountDownLatch(1)
        val original = behavior
        behavior = { command ->
            if (command[1] == "stop") {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
            if (command[1] == "diagnose") starting.countDown()
            original(command)
        }
        try {
            backend.stopServer()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            start()
            assertFalse("Start overtook pending Stop", starting.await(150, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
        }
        drain()
        assertEquals(expected, calls.toList())
    }

    private fun drain() = executor.submit {}.get(10, TimeUnit.SECONDS)

    private class SandboxServe : Process() {
        private val alive = AtomicBoolean(true)

        override fun getOutputStream() = ByteArrayOutputStream()

        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())

        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())

        override fun waitFor() = 0

        override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 0

        override fun destroy() = alive.set(false)

        override fun isAlive() = alive.get()
    }

    private fun publishedPorts(ports: Set<Int>) =
        SbxCommandResult(
            0,
            ports.joinToString(prefix = "[", postfix = "]") {
                """{"host_ip":"127.0.0.1","host_port":$it,"sandbox_port":4096,"protocol":"tcp4"}"""
            },
        )

    private class McpPolicy(private val name: String) {
        var present = false
        var grants = 0
        var removals = 0
        var grantExit = 0
        var afterGrant = {}
        private val id = "bb65b73c-3799-45a3-b47b-e746aafce496"
        private val target = "localhost:64342"

        fun run(command: List<String>): SbxCommandResult {
            val args = command.drop(2)
            return when (args.first()) {
                "allow" -> {
                    assertEquals(listOf("allow", "network", "--sandbox", name, target), args)
                    grants++
                    val added =
                        "Added rule $id to policy local (scope: sandbox:$name): $target [tcp]"
                    val stdout =
                        if (present)
                            "Already covered in policy local (scope: sandbox:$name): $target [tcp] (by rule \"$id\")"
                        else added
                    present = true
                    afterGrant()
                    // The combined log can contain unrelated output from stderr.
                    SbxCommandResult(grantExit, "$added\n$stdout", "$stdout\n")
                }
                "ls" -> {
                    assertEquals(listOf("ls", name, "--json"), args)
                    val row = if (!present) "" else mcpPolicyRow(name, id, target)
                    SbxCommandResult(0, "stderr notice", """{"rules":[$row]}""")
                }
                "rm" -> {
                    assertEquals(
                        listOf("rm", "network", "--sandbox", name, "--id", id, "--force"),
                        args,
                    )
                    assertTrue(present)
                    present = false
                    removals++
                    SbxCommandResult(0, "Removed rule from policy local: id=$id")
                }
                else -> error("Unexpected policy command: $args")
            }
        }
    }

    private fun startSandboxFixture(
        ports: (List<String>, Int) -> SbxCommandResult = { _, port -> publishedPorts(setOf(port)) },
        policy: McpPolicy? = null,
        shareConfig: Boolean = false,
        persist: Boolean = false,
        workingDirectory: String = "./",
        mounts: List<SbxExtraMount> = emptyList(),
        extraWorkspaces: List<String> = emptyList(),
        afterKill: () -> Unit = {},
        ready: () -> Boolean,
    ): SandboxServe {
        val server =
            startOpenCodeHealthFixture(
                SbxCli.guestBindPath(
                    Path.of(directory).resolve(workingDirectory).toRealPath().toString(),
                ),
                ready,
            ) {
                !missNextHealthCheck.getAndSet(false)
            }
        health = server
        val port = server.address.port
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = port)
                .copy(
                    useSandbox = true,
                    persistSandboxSessions = persist,
                    workingDirectory = workingDirectory,
                    extraMounts = mounts,
                    protectSandboxFiles = false,
                    enableIntellijMcp = policy != null,
                    shareHostOpencodeConfig = shareConfig,
                    openCodeVersion = SbxOpenCodeVersion.V2,
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        if (policy != null || shareConfig || mounts.isNotEmpty())
            store.acknowledgeExposure(
                directory,
                SbxExposure.of(spec, directory, hostConfigDir = hostConfig) { mcp }.fingerprint,
            )
        record =
            record.copy(
                openCodeImage = SbxCli.agentFor(spec.openCodeVersion),
                shareHostConfig = shareConfig,
            )
        store.save(directory, record)
        val configBind =
            if (shareConfig && Files.isDirectory(hostConfig))
                SbxWorkspaceBind.forPath(
                        hostConfig.toString(),
                        readOnly = true,
                        keepGuestPath = true,
                    )
                    .argument
            else null
        behavior = { command ->
            when (command[1]) {
                "ls" ->
                    listed(
                        workspaces =
                            listOf(directory) + extraWorkspaces + listOfNotNull(configBind),
                        id = checkNotNull(store.recordFor(directory)).sandboxId,
                    )
                "ports" -> ports(command, port)
                "policy" -> checkNotNull(policy).run(command)
                "exec" -> SbxCommandResult(0, "").also { afterKill() }
                else -> SbxCommandResult(0, "")
            }
        }
        val process = SandboxServe()
        serve = process
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        return process
    }

    private fun target() = checkNotNull(backend.managementTarget(project))

    private fun resetSandbox(reviewed: SbxSandboxTarget = target()) {
        assertTrue(backend.performSandboxAction(project, reviewed, SbxSandboxAction.RESET))
    }

    private fun upgradeSandbox() {
        assertTrue(backend.performSandboxAction(project, target(), SbxSandboxAction.UPGRADE))
    }

    private fun saveSandboxSpec(kits: List<String> = emptyList()) {
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(directory)
                    .copy(useSandbox = true, enableIntellijMcp = false, kits = kits),
            ),
        )
    }

    private fun startWithConflict(workspace: String = directory): SbxSandboxConflict {
        OpenCodeSettingsState.getInstance().sbxNetworkPolicyConsent = true
        saveSandboxSpec()
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed(workspaces = listOf(workspace), id = "foreign-id")
                "rm" -> SbxCommandResult(1, "remove refused")
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertEquals(SbxFailureKind.FOREIGN_SANDBOX, backend.lastFailure())
        return checkNotNull(backend.foreignSandbox())
    }

    private fun startWithLinkFailure(result: SbxCommandResult): String {
        val settings = OpenCodeSettingsState.getInstance().apply { sbxNetworkPolicyConsent = true }
        val spec =
            SbxLaunchSpec.defaults(directory, hostPort = settings.hostPortOrNull())
                .copy(useSandbox = true, enableIntellijMcp = false)
        assertNotNull(SbxLaunchSpec.persist(spec))
        store.save(
            directory,
            record.copy(kits = SbxCli.normalizeLineList(spec.kits.joinToString("\n"))),
        )
        val persist = SbxCli.sandboxPersistDataHome(record.name)
        Files.createDirectories(Path.of(persist))
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("stopped", listOf(directory, persist))
                "exec" -> result
                else -> SbxCommandResult(0, "")
            }
        }
        backend.ensureStarted(project, directory, { false }, {}, {})
        drain()
        assertTrue(calls.contains("exec"))
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
        return backend.startFailureMessage()!!
    }

    private fun acknowledge(spec: SbxLaunchSpec) {
        spec.kits.filter(SbxCli::isLocalKitRef).forEach { ref ->
            val kit =
                java.nio.file.Files.createDirectories(java.nio.file.Path.of(directory).resolve(ref))
            java.nio.file.Files.writeString(kit.resolve("spec.yaml"), "kind: mixin\n")
        }
        store.acknowledgeExposure(
            directory,
            SbxExposure.of(SbxLaunchSpec.load(directory) ?: spec, directory).fingerprint,
        )
    }

    private fun listed(
        status: String = "running",
        workspaces: List<String> = listOf(directory),
        id: String = "owned-id",
        name: String = record.name,
        agent: String = "opencode",
    ): SbxCommandResult {
        return SbxCommandResult(
            0,
            """{"sandboxes":[{"id":"$id","name":"$name","agent":"$agent","status":"$status","workspaces":${jsonWorkspaces(workspaces)}}]}""",
        )
    }

    private fun jsonWorkspaces(workspaces: List<String>): String =
        JsonArray().apply { workspaces.forEach { add(it) } }.toString()
}
