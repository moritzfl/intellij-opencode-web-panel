package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeBackendSupportTest {
    @Test
    fun ownedChecksReconnectAndPublishOnceBeforeProbingOnlyTheirLiveGeneration() {
        for (backend in listOf("sbx:fixture", "native:fixture")) {
            val original =
                OpenCodeServerConnection(
                    "http://127.0.0.1:4096",
                    "fixture",
                    null,
                    OpenCodeWireProtocol.V1_18,
                    2L,
                    500L,
                )
            var live: OpenCodeServerConnection? = original
            val operations = mutableListOf<String>()
            val check =
                OpenCodeHealthCheck(
                    backend,
                    original.generation,
                    { live },
                    reconnect = { operations += "reconnect" },
                    health = { operations += "health" },
                    publish = { wake ->
                        assertEquals(OpenCodeSuspendResume(backend, 2L, 31_000L, 601_000L), wake)
                        assertTrue(wake.matches(backend, live))
                        assertFalse(wake.matches("native:other", live))
                        assertFalse(wake.matches(backend, original.copy(generation = 3L)))
                        assertFalse(wake.matches(backend, null))
                        operations += "wake"
                    },
                    lastCheckMillis = 1_000L,
                )
            check.check(31_000L)
            check.check(601_000L)
            check.check(601_001L)
            live = null
            check.check(1_001_000L)
            live = original.copy(generation = 3L)
            check.check(1_601_000L)
            assertEquals(listOf("health", "reconnect", "wake", "health", "health"), operations)
            live = original
            OpenCodeHealthCheck(
                    backend,
                    original.generation,
                    { live },
                    reconnect = { live = it.copy(generation = 3L) },
                    health = { error("Old schedule probed a replacement") },
                    publish = { error("Old schedule published a wake for a replacement") },
                    lastCheckMillis = 1_000L,
                )
                .check(601_000L)
        }
    }

    @Test
    fun warningHistoryIsBackendLocalAndOnlyConsumedWhenApplicable() {
        val first = OpenCodeBackendWarnings()
        val second = OpenCodeBackendWarnings()
        assertNull(first.consumeUnsupportedVersion(null))
        assertNull(first.consumeUnsupportedVersion("2.0.18"))
        assertEquals("1.17.0", first.consumeUnsupportedVersion(" 1.17.0 "))
        assertNull(first.consumeUnsupportedVersion("1.17.0"))
        assertEquals("1.17.0", second.consumeUnsupportedVersion("1.17.0"))
        assertFalse(first.consumeEmbeddedV2(OpenCodeWireProtocol.V2_CLI))
        assertTrue(first.consumeEmbeddedV2(OpenCodeWireProtocol.V1_18_EMBEDDED_V2))
        assertFalse(first.consumeEmbeddedV2(OpenCodeWireProtocol.V1_18_EMBEDDED_V2))
        assertTrue(second.consumeEmbeddedV2(OpenCodeWireProtocol.V1_18_EMBEDDED_V2))
    }

    @Test
    fun callbacksRecheckEligibilityAfterDispatch() {
        val queued = mutableListOf<() -> Unit>()
        val delivered = mutableListOf<String>()
        var active = true
        val closed =
            OpenCodeStartCallback(
                { active },
                { delivered += "closed" },
                { delivered += "closed failure" },
            )
        val live =
            OpenCodeStartCallback({ true }, { delivered += "started" }, { delivered += "failed" })
        notifyOpenCodeStartCallbacks(listOf(closed, live), true, dispatch = queued::add)
        active = false
        queued.removeFirst()()
        notifyOpenCodeStartCallbacks(listOf(live), false, dispatch = queued::add)
        queued.removeFirst()()
        assertEquals(listOf("started", "failed"), delivered)
    }

    @Test
    fun anEarlierSubscriberCanStopTheServerDuringDelivery() {
        val delivered = mutableListOf<String>()
        var running = true
        val first =
            OpenCodeStartCallback({ true }, { running = false }, { error("unexpected failure") })
        val second =
            OpenCodeStartCallback({ true }, { delivered += "started" }, { delivered += "failed" })
        notifyOpenCodeStartCallbacks(listOf(first, second), true, stillRunning = { running }) {
            it()
        }
        assertEquals(listOf("failed"), delivered)
    }

    @Test
    fun versionProbeCannotPublishIntoAnotherProcessEvenOnReusedPort() {
        val target =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "secret",
                null,
                OpenCodeWireProtocol.UNKNOWN,
                1,
                100,
            )
        assertFalse(target.sameProcess(null))
        assertFalse(target.sameProcess(target.copy(generation = 2)))
        assertFalse(target.sameProcess(target.copy(password = "rotated")))
        assertFalse(target.sameProcess(target.copy(url = "http://127.0.0.1:4097")))
        assertTrue(target.sameProcess(target.copy(version = "2.0.18")))
        assertFalse(target.toString().contains("secret"))
    }
}
