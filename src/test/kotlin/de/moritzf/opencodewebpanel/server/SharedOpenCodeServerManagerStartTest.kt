package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.util.concurrency.AppExecutorUtil
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives the Host CLI start loop end to end, with a local endpoint standing in for OpenCode's
 * health check. The test logger turns any `Logger.error` into a failure: the plugin's error handler
 * would have offered it to the user as a Marketplace exception report.
 */
class SharedOpenCodeServerManagerStartTest : BasePlatformTestCase() {
    private lateinit var directory: Path
    private var health: HttpServer? = null
    private val missNextHealthCheck = AtomicBoolean()

    override fun setUp() {
        super.setUp()
        directory = Files.createTempDirectory("ocwp-start").toRealPath()
    }

    override fun tearDown() {
        try {
            OpenCodeServerBackendRegistry.getInstance().stopAllNativeBackends()
            health?.stop(0)
            directory.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testLauncherThatExitsBeforeTheServerPrintsItsAddressStillStarts() {
        val url = startHealthServer()
        useExecutable("opencode")
        // Windows semantics: the launcher has exited, but the server it spawned holds the output
        // pipe and prints its address after the first poll. A real script cannot model this on
        // Unix, where the JDK closes the pipe as soon as the launched process exits.
        val output = HeldOpenOutput()
        val launcher = ExitedLauncher(output)
        val manager = SharedOpenCodeServerManager(directory.toString()) { launcher }
        // Disposed in reverse: stop the manager before its output ends.
        Disposer.register(testRootDisposable) { output.close() }
        Disposer.register(testRootDisposable, manager)
        AppExecutorUtil.getAppScheduledExecutorService()
            .schedule(
                { output.print("opencode server listening on $url") },
                1_500,
                TimeUnit.MILLISECONDS,
            )

        assertEquals("started", awaitStart(manager))
        assertEquals(url, manager.getServerUrl())
        assertEquals(directory.toString(), manager.getConnection()?.ownedHostDirectory)
        assertNull(manager.startFailureDetail())
    }

    fun testRestartKeepsParkedCredentialsUntilTheNewServerIsVerified() {
        val registering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val url = startHealthServer {
            registering.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            true
        }
        useExecutable("opencode")
        val output = HeldOpenOutput()
        val manager = SharedOpenCodeServerManager(directory.toString()) { ExitedLauncher(output) }
        Disposer.register(testRootDisposable) { output.close() }
        Disposer.register(testRootDisposable, manager)
        val parked = url.replace("127.0.0.1", "localhost")
        val previous = "previous-${System.nanoTime()}"
        manager.installTestServerState(url = parked, password = previous)
        manager.setServerRunning(true)
        val result = AtomicReference<String>()
        manager.restartServer(
            project,
            directory.toString(),
            { true },
            { result.set("started") },
            { result.set("failed") },
        )
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for the next process",
                { manager.getServerProcess() != null },
                5,
            )
            val auth = checkNotNull(manager.getBrowserAuth())
            assertEquals(parked, auth.url)
            assertTrue("A new password was paired with the old origin", previous == auth.password)
            output.print("server listening on $url")
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for registration",
                { registering.count == 0L },
                5,
            )
            assertNull(manager.getConnection())
            assertNull(manager.getBrowserUrl())
            assertNull(manager.getServerPassword())
            assertSame(auth, manager.getBrowserAuth())
        } finally {
            release.countDown()
        }
        assertEquals("started", awaitResult(result))
        val current = checkNotNull(manager.getConnection())
        val auth = checkNotNull(manager.getBrowserAuth())
        assertEquals(url, auth.url)
        assertTrue(current.password == auth.password)
        assertFalse(auth.toString().contains(current.password))
        assertFalse(previous == current.password)
    }

    fun testLaterListenMessagesCannotRedirectTheRegisteredServer() {
        val registering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val url = startHealthServer {
            registering.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            true
        }
        useExecutable("opencode")
        val output = HeldOpenOutput()
        val manager =
            SharedOpenCodeServerManager(directory.toString()) {
                output.print("server listening on $url")
                ExitedLauncher(output)
            }
        Disposer.register(testRootDisposable) { output.close() }
        Disposer.register(testRootDisposable, manager)
        val result = AtomicReference<String>()
        manager.ensureStarted(
            project,
            directory.toString(),
            { true },
            { result.set("started") },
            { result.set("failed") },
        )
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for registration",
                { registering.count == 0L },
                5,
            )
            output.print("server listening on ${url.replace("127.0.0.1", "localhost")}")
            output.print("configuration loaded")
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for the output reader",
                {
                    manager.getStartupProgress()?.recentOutput?.contains("configuration loaded") ==
                        true
                },
                5,
            )
        } finally {
            release.countDown()
        }
        assertEquals("started", awaitResult(result))
        assertEquals(url, manager.getBrowserUrl())
        assertEquals(url, manager.getBrowserAuth()?.url)
        assertEquals(directory.toString(), manager.getConnection()?.locationDirectory)
    }

    fun testChangedWorkspaceCannotLaunchAChildUnderTheOldDirectoryIdentity() {
        useExecutable("opencode")
        val original = Files.createDirectory(directory.resolve("original"))
        val manager =
            SharedOpenCodeServerManager(original.toString()) { error("Unexpected launch") }
        Disposer.register(testRootDisposable, manager)

        assertEquals("failed", awaitStart(manager))
        assertNull(manager.getConnection())
        assertTrue(manager.startFailureDetail().orEmpty().contains("project directory changed"))
    }

    fun testChangedRuntimeCannotLaunchTheHostCliAfterSandboxSelection() {
        useExecutable("opencode")
        val path = writeStampedSpec(directory.toString(), "useSandbox: false")
        assertFalse(SbxLaunchSpec.usesSandbox(directory.toString()))
        val manager =
            SharedOpenCodeServerManager(directory.toString()) { error("Unexpected launch") }
        Disposer.register(testRootDisposable, manager)
        path.editPreservingStamp(": false", ":  true")
        assertEquals("failed", awaitStart(manager))
        assertNull(manager.getConnection())
        assertTrue(manager.startFailureDetail().orEmpty().contains("runtime"))
    }

    fun testChangedRuntimeDuringHostStartupCannotPublishItsConnection() {
        val url = startHealthServer()
        useExecutable("opencode")
        val path = writeStampedSpec(directory.toString(), "useSandbox: false\nhostPort: 49123")
        val output = HeldOpenOutput()
        val manager =
            SharedOpenCodeServerManager(directory.toString()) { builder ->
                assertTrue(builder.command().contains("49123"))
                path.editPreservingStamp(": false", ":  true")
                output.print("opencode server listening on $url")
                ExitedLauncher(output)
            }
        Disposer.register(testRootDisposable) { output.close() }
        Disposer.register(testRootDisposable, manager)
        assertEquals("failed", awaitStart(manager))
        assertNull(manager.getConnection())
        assertTrue(manager.startFailureDetail().orEmpty().contains("runtime"))
    }

    fun testChangingRuntimeDuringLocationRegistrationCancelsTheStart() {
        val path = writeStampedSpec(directory.toString(), "useSandbox: false")
        val manager = locationServer {
            path.editPreservingStamp(": false", ":  true")
            true
        }

        assertEquals("failed", awaitStart(manager))
        assertNull(manager.getConnection())
        assertTrue(manager.startFailureDetail().orEmpty().contains("runtime"))
    }

    fun testReopeningPanelRecoversAMissingLocationWithoutRestartingOrGuessing() {
        val requests = AtomicInteger()
        val manager = locationServer { requests.incrementAndGet() > 1 }
        assertEquals("started", awaitStart(manager))
        val initial = checkNotNull(manager.getConnection())
        assertEquals(OpenCodeWireProtocol.V2_CLI, initial.wireProtocol)
        assertNull(initial.locationDirectory)

        assertEquals("started", awaitStart(manager))
        val recovered = checkNotNull(manager.getConnection())
        assertTrue(initial.sameProcess(recovered))
        assertEquals(directory.toString(), recovered.locationDirectory)
        assertEquals("project", recovered.projectID)
        assertEquals("started", awaitStart(manager))
        assertEquals(2, requests.get())
    }

    fun testHealthVerificationCanRecoverAMissingLocationForTheLoadedPage() {
        val requests = AtomicInteger()
        val manager = locationServer { requests.incrementAndGet() > 1 }
        assertEquals("started", awaitStart(manager))
        val initial = checkNotNull(manager.getConnection())
        assertTrue(initial.needsLocation)

        repeat(2) {
            val result = AtomicReference<String>()
            manager.verifyServerNow { result.set("verified") }
            assertEquals("verified", awaitResult(result))
            val recovered = checkNotNull(manager.getConnection())
            assertTrue(initial.sameProcess(recovered))
            assertEquals(directory.toString(), recovered.locationDirectory)
            assertEquals("project", recovered.projectID)
        }
        assertEquals(2, requests.get())
    }

    fun testRegistrationAloneRetriesWithoutHealthChecksOrRestart() {
        val requests = AtomicInteger()
        val manager = locationServer { requests.incrementAndGet() >= 3 }
        assertEquals("started", awaitStart(manager))
        val initial = checkNotNull(manager.getConnection())
        assertTrue(initial.needsLocation)
        missNextHealthCheck.set(true)
        repeat(3) {
            ApplicationManager.getApplication()
                .executeOnPooledThread { manager.recoverLocation(initial) }
                .get(5, TimeUnit.SECONDS)
        }
        val recovered = checkNotNull(manager.getConnection())
        assertTrue(initial.sameProcess(recovered))
        assertEquals(directory.toString(), recovered.locationDirectory)
        assertEquals(3, requests.get())
        assertTrue("A metadata retry triggered a health probe", missNextHealthCheck.get())
    }

    fun testTransientHealthFailureStillCompletesThePageLocationCheck() {
        val requests = AtomicInteger()
        val manager = locationServer { requests.incrementAndGet() > 1 }
        assertEquals("started", awaitStart(manager))
        val initial = checkNotNull(manager.getConnection())
        missNextHealthCheck.set(true)
        val result = AtomicReference<String>()
        manager.verifyServerNow { result.set("verified") }
        assertEquals("verified", awaitResult(result))
        val recovered = checkNotNull(manager.getConnection())
        assertTrue(initial.sameProcess(recovered))
        assertEquals(directory.toString(), recovered.locationDirectory)
        assertEquals(2, requests.get())
    }

    fun testStopDuringProcessCreationWaitsForTheLateChildBeforeSignallingCleanup() {
        useExecutable("opencode")
        val spawning = CountDownLatch(1)
        val release = CountDownLatch(1)
        val alive = AtomicBoolean(true)
        val stopped = CompletableFuture<Boolean>()
        val manager =
            SharedOpenCodeServerManager(directory.toString()) {
                spawning.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                object : ExitedLauncher(InputStream.nullInputStream()) {
                    override fun isAlive() = alive.get()

                    override fun destroy() = alive.set(false)
                }
            }
        Disposer.register(testRootDisposable, manager)
        val result = AtomicReference<String>()
        ApplicationManager.getApplication().executeOnPooledThread {
            manager.ensureStarted(
                project,
                directory.toString(),
                { true },
                { result.set("started") },
                { result.set("failed") },
            )
        }
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for the launcher",
                { spawning.count == 0L },
                5,
            )
            manager.stopServer { stopped.complete(!alive.get()) }
        } finally {
            release.countDown()
        }
        assertTrue(
            "Stop completed while its process could still bind the port",
            stopped.get(5, TimeUnit.SECONDS),
        )
        assertEquals("failed", awaitResult(result))
        assertNull(manager.getConnection())
    }

    fun testStopDuringRunningPublicationCannotLoadTheStoppedServer() {
        val manager = locationServer { true }
        ApplicationManager.getApplication()
            .messageBus
            .connect(testRootDisposable)
            .subscribe(
                OpenCodeServerLifecycleListener.TOPIC,
                object : OpenCodeServerLifecycleListener {
                    override fun stateChanged(
                        state: OpenCodeServerLifecycleState,
                        backendId: String,
                    ) {
                        if (
                            backendId == manager.backendId &&
                                state == OpenCodeServerLifecycleState.RUNNING
                        )
                            manager.stopServer()
                    }
                },
            )
        assertEquals("failed", awaitStart(manager))
        assertEquals(OpenCodeServerLifecycleState.STOPPED, manager.getLifecycleState())
        assertNull(manager.getConnection())
    }

    fun testStopDuringLocationRegistrationDoesNotWaitForTheHttpTimeout() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val manager = locationServer {
            reading.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            true
        }
        val result = AtomicReference<String>()
        manager.ensureStarted(
            project,
            directory.toString(),
            { true },
            { result.set("started") },
            { result.set("failed") },
        )
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for project registration",
                { reading.count == 0L },
                5,
            )
            val stopped = CountDownLatch(1)
            manager.stopServer(stopped::countDown)
            assertTrue("Stop waited for registration", stopped.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertEquals("failed", awaitResult(result))
        assertEquals(OpenCodeServerLifecycleState.STOPPED, manager.getLifecycleState())
        assertNull(manager.getConnection())
    }

    fun testServerThatExitsBeforeReportingItsAddressFailsFast() {
        if (SystemInfo.isWindows) return
        writeStampedSpec(directory.toString(), "useSandbox: false\nhostPort: 4096")
        useScript(
            """
            echo "Error: Failed to start server. Is port 4096 in use?"
            exit 3
            """,
        )
        val manager = manager()
        val started = System.nanoTime()

        assertEquals("failed", awaitStart(manager))
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(15))
        assertEquals(4096, manager.getStartupProgress()!!.portConflict?.port)
        assertEquals(
            "OpenCode was started as \u201C${directory.resolve("opencode")}\u201D but exited with " +
                "code 3 before reporting its server address.",
            manager.startFailureDetail(),
        )
        // The card shows this attempt's output even with server logs turned off.
        assertTrue(
            manager
                .getStartupProgress()!!
                .recentOutput
                .contains("Error: Failed to start server. Is port 4096 in use?"),
        )
    }

    fun testMissingExecutableFails() {
        val missing = directory.resolve("missing-opencode").toString()
        useExecutable(missing)
        val manager = manager()

        assertEquals("failed", awaitStart(manager))
        assertTrue(
            manager.startFailureDetail()!!,
            manager
                .startFailureDetail()!!
                .startsWith("OpenCode could not be started as \u201C$missing\u201D: "),
        )
    }

    fun testStartFailureDetailNamesWhatWasMissing() {
        val exe = "opencode"
        val url = "http://127.0.0.1:4096"
        assertEquals(
            "OpenCode was started as \u201Copencode\u201D but did not report its server address " +
                "within 60 seconds.",
            SharedOpenCodeServerManager.describeStartFailure(exe, url = null, exitCode = null),
        )
        assertEquals(
            "OpenCode was started as \u201Copencode\u201D and reported $url, but exited with code 1.",
            SharedOpenCodeServerManager.describeStartFailure(exe, url, exitCode = 1),
        )
        assertEquals(
            "OpenCode was started as \u201Copencode\u201D and reported $url, but did not answer " +
                "there within 60 seconds.",
            SharedOpenCodeServerManager.describeStartFailure(exe, url, exitCode = null),
        )
    }

    private fun manager(): SharedOpenCodeServerManager =
        OpenCodeServerBackendRegistry.getInstance()
            .backendForCanonicalDirectory(
                directory.toString(),
            ) as SharedOpenCodeServerManager

    private fun useScript(body: String) {
        val script = directory.resolve("opencode")
        Files.writeString(script, "#!/bin/sh\n" + body.trimIndent() + "\n")
        script.toFile().setExecutable(true)
        useExecutable(script.toString())
    }

    private fun useExecutable(path: String) {
        val settings =
            OpenCodeSettingsState().apply {
                binaryMode = OpenCodeBinaryMode.CUSTOM.name
                binaryPath = path
                enableServerLogs = false
                waitForIntellijMcpServer = false
            }
        ApplicationManager.getApplication()
            .replaceService(OpenCodeSettingsState::class.java, settings, testRootDisposable)
    }

    private fun awaitStart(manager: SharedOpenCodeServerManager): String {
        val result = AtomicReference<String>()
        ApplicationManager.getApplication().executeOnPooledThread {
            manager.ensureStarted(
                project,
                directory.toString(),
                { true },
                { result.set("started") },
                { result.set("failed") },
            )
        }
        return awaitResult(result)
    }

    private fun awaitResult(result: AtomicReference<String>): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (result.get() == null && System.nanoTime() < deadline) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(50)
        }
        return result.get() ?: "no result within 30s"
    }

    /** Blocks like a pipe whose writer is still alive, until [close]. */
    private class HeldOpenOutput : InputStream() {
        private val lines = LinkedBlockingQueue<ByteArray>()
        private var current = ByteArray(0)
        private var position = 0

        fun print(line: String) {
            lines.put("$line\n".toByteArray())
        }

        override fun read(): Int {
            val buffer = ByteArray(1)
            return if (read(buffer, 0, 1) < 0) -1 else buffer[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position == current.size) {
                current = lines.take()
                position = 0
                if (current.isEmpty()) return -1
            }
            val count = minOf(len, current.size - position)
            System.arraycopy(current, position, b, off, count)
            position += count
            return count
        }

        override fun close() {
            lines.put(ByteArray(0))
        }
    }

    private open class ExitedLauncher(private val output: InputStream) : Process() {
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = output

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = 0

        override fun exitValue(): Int = 0

        override fun isAlive(): Boolean = false

        override fun destroy() = Unit
    }

    private fun locationServer(ready: () -> Boolean): SharedOpenCodeServerManager {
        val url = startHealthServer(ready)
        useExecutable("opencode")
        val output = HeldOpenOutput()
        val manager =
            SharedOpenCodeServerManager(directory.toString()) {
                output.print("opencode server listening on $url")
                ExitedLauncher(output)
            }
        Disposer.register(testRootDisposable) { output.close() }
        Disposer.register(testRootDisposable, manager)
        return manager
    }

    private fun startHealthServer(locationReady: (() -> Boolean)? = null): String {
        val server =
            startOpenCodeHealthFixture(directory.toString(), locationReady) {
                !missNextHealthCheck.getAndSet(false)
            }
        health = server
        return "http://127.0.0.1:${server.address.port}"
    }
}
