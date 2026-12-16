package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.intellij.mock.MockProject
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

    private val executor = Executors.newSingleThreadExecutor()
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private val store = SbxSandboxRecordStore()
    private lateinit var directory: String
    private lateinit var record: SbxSandboxRecord
    private lateinit var backend: SbxOpenCodeServerBackend
    private var createWorkingDirectory: Path? = null
    private var trusted = true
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
                    behavior(command)
                },
                { store },
                executor,
                trustCheck = { _, _ -> trusted },
            )
    }

    @After
    fun tearDown() {
        backend.dispose()
        executor.shutdown()
        assertTrue("Lifecycle worker leaked", executor.awaitTermination(10, TimeUnit.SECONDS))
    }

    @Test
    fun queuedStopCannotKillALaterStart() = assertStopBeforeStart {
        backend.ensureStarted(project, directory, { false }, {}, {})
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
            backend.resetSandbox(project, { false }, {}, {})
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
        backend.upgradeOpenCodeBinary(project)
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
        backend.upgradeOpenCodeBinary(project)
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
        backend.upgradeOpenCodeBinary(project)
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
        backend.resetSandbox(project, { false }, {}, {})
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
                "ls" -> if (created) listed("running") else SbxCommandResult(0, "[]")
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
            createArgs!!.drop(createArgs!!.indexOf(pinned)).take(2),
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
                    assertEquals(
                        "Creating sandbox…",
                        ProgressManager.getGlobalProgressIndicator()?.text,
                    )
                    assertEquals(0L, subject.getServerGenerationStartedAtMillis())
                    return SbxCommandResult(21, "stop after progress probe")
                }
            }
        val worker = Executors.newSingleThreadExecutor()
        subject =
            SbxOpenCodeServerBackend(
                directory,
                runner,
                { store },
                worker,
                trustCheck = { _, _ -> true },
            )
        try {
            subject.ensureStarted(project, directory, { false }, {}, {})
            worker.submit {}.get(10, TimeUnit.SECONDS)
            val progress = checkNotNull(observedDuringCreate)
            assertTrue(progress.stage.contains("Creating sandbox"))
            assertTrue(progress.recentOutput.contains("Downloaded base image layer"))
            assertTrue(progress.elapsedMillis < 10_000)
        } finally {
            subject.dispose()
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))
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
        behavior = { command ->
            when (command[1]) {
                "ls" -> listed("running")
                "ports" ->
                    when {
                        command.contains("--unpublish") -> SbxCommandResult(0, "")
                        command.contains("--publish") -> SbxCommandResult(0, "")
                        else ->
                            SbxCommandResult(
                                0,
                                """[{"host_ip":"127.0.0.1","host_port":49161,"sandbox_port":4096,"protocol":"tcp4"}]""",
                            )
                    }
                else -> SbxCommandResult(0, "")
            }
        }
        val done = CountDownLatch(1)
        backend.applyLiveSettings { done.countDown() }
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
        backend.applyLiveSettings {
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
        backend.applyLiveSettings { done.countDown() }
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
        backend.applyLiveSettings()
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
        backend.resetSandbox(project, { false }, {}, {})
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
    fun resetKeepsTheCurrentVmWhenTheReplacementCannotBeProvisioned() {
        saveSandboxSpec(kits = listOf("./missing-kit"))
        backend.resetSandbox(project, { false }, {}, {})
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
        backend.resetSandbox(project, { false }, {}, {})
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
        backend.resetSandbox(project, { false }, {}, {})
        drain()
        assertEquals(record, store.recordFor(directory))
        assertEquals(listOf("ls", "rm"), calls.toList())
        assertEquals(SbxFailureKind.COMMAND_FAILED, backend.lastFailure())
    }

    @Test
    fun malformedListCannotEraseOwnership() {
        saveSandboxSpec()
        behavior = { SbxCommandResult(0, "not JSON") }
        backend.resetSandbox(project, { false }, {}, {})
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
    ): SbxCommandResult {
        return SbxCommandResult(
            0,
            """{"sandboxes":[{"id":"$id","name":"${record.name}","agent":"opencode","status":"$status","workspaces":${jsonWorkspaces(workspaces)}}]}""",
        )
    }

    private fun jsonWorkspaces(workspaces: List<String>): String =
        JsonArray().apply { workspaces.forEach { add(it) } }.toString()
}
