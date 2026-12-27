package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Test

class IntellijMcpRuntimeRestoreTest {
    class FakeState(var enabled: Boolean) {
        fun getEnableMcpServer(): Boolean = enabled

        fun setEnableMcpServer(value: Boolean) {
            enabled = value
        }
    }

    class FakeService(
        private val state: FakeState,
        var running: Boolean,
    ) {
        fun isRunning(): Boolean = running

        fun start() {
            running = true
            state.enabled = true
        }

        fun stop() {
            running = false
            state.enabled = false
        }
    }

    @Test
    fun restorePreservesEveryEnabledRunningCombination() {
        for (enabled in listOf(false, true)) {
            for (running in listOf(false, true)) {
                val state = FakeState(enabled)
                val service = FakeService(state, running)
                // Simulate the live test enabling and starting MCP before restoration.
                state.enabled = true
                service.running = true

                restoreIntellijMcpRuntime(state, service, enabled, running)

                val context = "previous enabled=$enabled, running=$running"
                assertEquals(context, enabled, state.enabled)
                assertEquals(context, running, service.running)
            }
        }
    }

    @Test
    fun restoreRestartsRunningServiceAndReappliesDisabledFlagLast() {
        val state = FakeState(enabled = false)
        val service = FakeService(state, running = false)

        restoreIntellijMcpRuntime(state, service, previousEnabled = false, wasRunning = true)

        assertEquals(true, service.running)
        assertEquals(false, state.enabled)
    }
}
