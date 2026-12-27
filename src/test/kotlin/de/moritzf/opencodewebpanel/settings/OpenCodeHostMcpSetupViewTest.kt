package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusDot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeHostMcpSetupViewTest {
    @Test
    fun viewsExplainCurrentStaleMissingAndDisabledStates() {
        val current = hostMcpSetupView(setup(OpenCodeHostMcpEntryState.CURRENT))
        assertEquals(OpenCodeStatusDot.OK, current.dot)
        assertTrue(current.summary.contains("matches readable global OpenCode config"))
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
        assertTrue(disabled.summary.contains("Enable or start IntelliJ MCP"))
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
