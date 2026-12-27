package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeDirectPromptServiceTest {
    @Test
    fun coldPanelDoesNotRetainPromptForLaterDelivery() {
        val service = OpenCodeDirectPromptService()

        assertNull(service.captureTarget())
        assertFalse(service.send(request("secret selection")))
        val delivered = mutableListOf<OpenCodeDirectPromptRequest>()
        service.setHandler {
            delivered += it
            true
        }

        assertEquals(emptyList<OpenCodeDirectPromptRequest>(), delivered)
    }

    @Test
    fun currentPanelReceivesExactRequestAndCanRejectIt() {
        val service = OpenCodeDirectPromptService()
        val delivered = mutableListOf<OpenCodeDirectPromptRequest>()
        service.setHandler {
            delivered += it
            false
        }
        val first = request("first")
        assertFalse(service.send(first))

        service.setHandler {
            delivered += it
            true
        }
        val second = request("second", OpenCodeDirectPromptKind.EXPLAIN_STACK_TRACE)
        assertTrue(service.send(second))
        assertEquals(listOf(first, second), delivered)

        service.setHandler(null)
        assertFalse(service.send(request("third")))
        assertEquals(listOf(first, second), delivered)
    }

    @Test
    fun capturedSnapshotDoesNotFollowLaterTargetChanges() {
        val service = OpenCodeDirectPromptService()
        val original = target()
        service.setTargetProvider { original }
        val captured = service.captureTarget()!!
        service.setTargetProvider { target(panelGeneration = 2) }

        assertEquals(1, captured.panelGeneration)
        assertEquals(2, service.captureTarget()!!.panelGeneration)
        assertTrue(captured.matches("backend", captured.connection, "ses_test", 0))
        assertFalse(captured.matches("other", captured.connection, "ses_test", 0))
        assertFalse(captured.matches("backend", captured.connection, "ses_other", 0))
        assertFalse(captured.matches("backend", captured.connection, "ses_test", 1))
        assertFalse(
            captured.matches(
                "backend",
                captured.connection.copy(browserUrl = "http://other.localhost"),
                "ses_test",
                0,
            ),
        )
    }

    private fun request(
        prompt: String,
        kind: OpenCodeDirectPromptKind = OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
    ) = OpenCodeDirectPromptRequest(prompt, kind, target())

    private fun target(panelGeneration: Long = 1) =
        OpenCodePromptTargetSnapshot(
            panelGeneration,
            "backend",
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "pw",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1L,
                0L,
                locationDirectory = "/workspace",
                projectID = "project",
            ),
            "ses_test",
            0L,
        )
}
