package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusDot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeHostMcpSetupViewTest {
    @Test
    fun viewsExplainCurrentStaleMissingAndDisabledStates() {
        val current = hostMcpSetupView(setup(OpenCodeHostMcpEntryState.CURRENT))
        assertEquals(OpenCodeStatusDot.OK, current.dot)
        assertTrue(current.summary.contains("matches an enabled global OpenCode entry"))
        assertEquals("http://127.0.0.1:64342/sse", current.detail)

        val stale = hostMcpSetupView(setup(OpenCodeHostMcpEntryState.STALE))
        assertEquals(OpenCodeStatusDot.ATTENTION, stale.dot)
        assertTrue(stale.summary.contains("no matching endpoint"))

        val missing = hostMcpSetupView(setup(OpenCodeHostMcpEntryState.MISSING))
        assertEquals(OpenCodeStatusDot.ATTENTION, missing.dot)
        assertTrue(missing.summary.contains("no loopback endpoint"))

        val disabled =
            hostMcpSetupView(
                OpenCodeHostMcpSetupStatus(
                    IntellijMcpServerStartupStatus(
                        IntellijMcpServerStartupState.NOT_CONFIGURED_OR_DISABLED,
                        "IntelliJ MCP server is disabled",
                    ),
                    OpenCodeHostMcpEntryState.MISSING,
                    null,
                ),
            )
        assertEquals(OpenCodeStatusDot.INACTIVE, disabled.dot)
        assertTrue(disabled.detail!!.contains("Search Settings for MCP Server"))
    }

    @Test
    fun guidanceDistinguishesConfigurationFromTransportProblems() {
        for ((entry, hint) in
            listOf(
                OpenCodeHostMcpEntryState.DISABLED to "Enable the entry",
                OpenCodeHostMcpEntryState.INVALID to "Check the JSON",
                OpenCodeHostMcpEntryState.V2_CONFIG to "Use the 1.x format",
            )) {
            val view = hostMcpSetupView(setup(entry))
            assertEquals(OpenCodeStatusDot.ATTENTION, view.dot)
            assertTrue(view.detail!!.contains(hint))
        }
        val sseOnly =
            hostMcpSetupView(setup(OpenCodeHostMcpEntryState.CURRENT).forHostVersion("2.0.17"))
        assertEquals(OpenCodeStatusDot.ATTENTION, sseOnly.dot)
        assertTrue(sseOnly.detail!!.contains("Streamable HTTP"))
        assertFalse(sseOnly.detail.contains("/sse"))
        val unavailable = setup(OpenCodeHostMcpEntryState.MISSING).copy(endpoint = null)
        assertTrue(
            hostMcpSetupView(unavailable).summary.contains("without a usable loopback endpoint"),
        )
    }

    private fun setup(entry: OpenCodeHostMcpEntryState) =
        OpenCodeHostMcpSetupStatus(
            IntellijMcpServerStartupStatus(
                IntellijMcpServerStartupState.ENABLED,
                "running",
                sseUrl = "http://127.0.0.1:64342/sse",
            ),
            entry,
            "http://127.0.0.1:64342/sse",
        )
}
