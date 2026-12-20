package de.moritzf.opencodewebpanel.server

import com.intellij.mock.MockProject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.sun.net.httpserver.HttpServer
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeSharedServiceConnectionTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val owner = ProcessHandle.current().pid()
    private val registration
        get() = temp.root.toPath().resolve("registration")

    private val config
        get() = temp.root.toPath().resolve("config")

    private val pairs = AtomicInteger()
    private val locations = AtomicInteger()
    private val streams = AtomicInteger()
    private val probes = AtomicInteger()
    private val registrationProbes = AtomicInteger()
    @Volatile private var infoStatus = 200
    @Volatile private var reportedPid = owner
    @Volatile private var rejectClient = false
    private lateinit var connection: OpenCodeSharedServiceConnection

    @Before
    fun fixture() {
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeSettingsState::class.java,
                OpenCodeSettingsState().apply { waitForIntellijMcpServer = false },
                disposable.disposable,
            )
        val url = "http://127.0.0.1:${server.address.port}"
        Files.writeString(
            registration,
            """{"id":"test","pid":$owner,"version":"2.6.4","url":"$url","password":"registration"}""",
        )
        server.createContext("/") { exchange ->
            val client =
                exchange.requestHeaders.getFirst("Authorization") ==
                    OpenCodeServerProtocol.buildBasicAuthHeader("client")
            var status = 200
            val body =
                when (exchange.requestURI.path) {
                    "/api/info" -> {
                        if (!client) registrationProbes.incrementAndGet()
                        status = if (client && rejectClient) 401 else infoStatus
                        probes.incrementAndGet()
                        """{"pid":$reportedPid,"version":"2.6.4"}"""
                    }
                    "/api/pair" -> {
                        pairs.incrementAndGet()
                        """{"code":"fixture_code"}"""
                    }
                    "/auth/connect/fixture_code" -> """{"token":"client"}"""
                    "/api/location" -> {
                        locations.incrementAndGet()
                        val directory = exchange.requestURI.query.substringAfter('=')
                        """{"directory":"$directory","project":{"id":"fixture"}}"""
                    }
                    "/api/event" -> {
                        streams.incrementAndGet()
                        exchange.responseHeaders.add("Content-Type", "text/event-stream")
                        exchange.sendResponseHeaders(200, 0)
                        return@createContext
                    }
                    else -> error("Unexpected service request")
                }.toByteArray()
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    private fun connect(retryWindowMillis: Long = 60_000): OpenCodeSharedServiceBackend {
        connection =
            OpenCodeSharedServiceConnection(
                OpenCodeSharedServiceDiscovery(
                    registration,
                    config,
                    { error("Unexpected start") },
                ) {
                    error("Unexpected launch")
                },
                healthIntervalMillis = 80,
                retryWindowMillis = retryWindowMillis,
            )
        return attach("/workspace")
    }

    private fun attach(
        path: String,
        callback: OpenCodeStartCallback? = null,
    ): OpenCodeSharedServiceBackend {
        val backend = OpenCodeSharedServiceBackend(path, connection)
        val project = MockProject(null, disposable.disposable)
        connection.attach(backend, project, callback, reconnect = false, start = null)
        return backend
    }

    @After
    fun cleanup() {
        if (::connection.isInitialized) connection.dispose()
        server.stop(0)
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() > deadline) fail(description)
            Thread.sleep(10)
        }
    }

    @Test
    fun oneBusyServiceKeepsBothDocumentsAndOnlyResumesVerifiedCallbacksAfterRecovery() {
        val first = connect()
        val second = attach("/other")
        await("both workspaces and one reader") {
            first.getConnection() != null && second.getConnection() != null && streams.get() == 1
        }
        val a = first.getConnection()
        val b = second.getConnection()
        val verified = CountDownLatch(1)
        infoStatus = 503
        first.verifyServerNow { verified.countDown() }
        await("non-blocking reconnect indication") { first.state.retrying && second.state.retrying }
        assertSame(a, first.getConnection())
        assertSame(b, second.getConnection())
        assertEquals(1L, verified.count)
        assertNull(first.startFailureMessage())
        val duringStall = CountDownLatch(1)
        val stale = AtomicInteger()
        second.verifyServerNow({ false }) { stale.incrementAndGet() }
        second.verifyServerNow { duringStall.countDown() }
        infoStatus = 200
        assertTrue(verified.await(10, TimeUnit.SECONDS))
        assertTrue(duringStall.await(10, TimeUnit.SECONDS))
        assertEquals(0, stale.get())
        assertFalse(first.state.retrying || second.state.retrying)
        assertSame(a, first.getConnection())
        assertSame(b, second.getConnection())
        assertEquals(1, registrationProbes.get())
        assertEquals(1, pairs.get())
        assertEquals(1, streams.get())
        assertEquals(2, locations.get())
    }

    @Test
    fun lastDisconnectDuringAnOutageCancelsChecksAndDropsTheOldToken() {
        val backend = connect()
        await("initial connection") { backend.getConnection() != null }
        val original = checkNotNull(backend.getConnection())
        infoStatus = 408
        val stale = AtomicInteger()
        backend.verifyServerNow { stale.incrementAndGet() }
        await("retry") { backend.state.retrying }
        backend.stopServer()
        assertNull(backend.getConnection())
        infoStatus = 200
        val restarted = CountDownLatch(1)
        connection.attach(
            backend,
            MockProject(null, disposable.disposable),
            OpenCodeStartCallback({ true }, restarted::countDown) {},
            reconnect = true,
            start = null,
        )
        assertTrue(restarted.await(10, TimeUnit.SECONDS))
        assertFalse(original.sameProcess(backend.getConnection()))
        assertEquals(2, pairs.get())
        assertEquals(0, stale.get())
    }

    @Test
    fun initialBusyServiceDoesNotPairUntilReadyAndDisconnectCancelsPendingVerification() {
        infoStatus = 429
        val backend = connect()
        val started = CountDownLatch(1)
        val failures = AtomicInteger()
        val other =
            attach(
                "/other",
                OpenCodeStartCallback({ true }, started::countDown) { failures.incrementAndGet() },
            )
        await("repeated verification") { probes.get() >= 3 }
        assertEquals(OpenCodeServerLifecycleState.STARTING, backend.getLifecycleState())
        assertEquals(0, pairs.get())
        infoStatus = 200
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertEquals(0, failures.get())
        assertEquals(1, pairs.get())
        infoStatus = 500
        val verified = AtomicInteger()
        other.verifyServerNow { verified.incrementAndGet() }
        await("retry") { other.state.retrying }
        other.stopServer()
        infoStatus = 200
        await("remaining panel recovered") { !backend.state.retrying }
        assertNotNull(backend.getConnection())
        assertNull(other.getConnection())
        assertEquals(OpenCodeServerLifecycleState.STOPPED, other.getLifecycleState())
        ApplicationManager.getApplication().invokeAndWait { assertEquals(0, verified.get()) }
    }

    @Test
    fun sustainedFailureStillRecoversAutomaticallyAndRevalidatesTheLocation() {
        val backend = connect(retryWindowMillis = 120)
        await("initial connection") { backend.getConnection() != null }
        val original = checkNotNull(backend.getConnection())
        infoStatus = 504
        await("grace period expired") {
            backend.getLifecycleState() == OpenCodeServerLifecycleState.FAILED
        }
        assertNull(backend.getConnection())
        assertTrue(backend.startFailureMessage()!!.contains("automatically"))
        infoStatus = 200
        await("automatic reconnect") { backend.getConnection() != null }
        assertFalse(original.sameProcess(backend.getConnection()))
        assertEquals(1, pairs.get())
        assertEquals(2, locations.get())
        assertNull(backend.startFailureMessage())
    }

    @Test
    fun changedIdentityOrPolicyAndRejectedCredentialsCannotExtendTheGracePeriod() {
        val backend = connect()
        await("initial connection") { backend.getConnection() != null }
        infoStatus = 503
        await("temporary outage") { backend.state.retrying }
        reportedPid = owner + 1
        infoStatus = 200
        await("pid mismatch") { backend.getConnection() == null }
        assertFalse(backend.state.retrying)
        assertEquals(1, pairs.get())
        reportedPid = owner
        await("owner verified again") { backend.getConnection() != null }
        rejectClient = true
        infoStatus = 503
        await("auth rejected, registration check stalled") { backend.getConnection() == null }
        assertFalse(backend.state.retrying)
        rejectClient = false
        infoStatus = 200
        await("authenticated again") { backend.getConnection() != null }
        infoStatus = 503
        await("temporary outage after re-pairing") { backend.state.retrying }
        Files.writeString(config, """{"disabled":true}""")
        await("service disabled") { backend.startFailureMessage()?.contains("disabled") == true }
        assertNull(backend.getConnection())
    }
}
