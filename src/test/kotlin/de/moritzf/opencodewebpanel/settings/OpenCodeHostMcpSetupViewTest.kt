package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeHostMcpSetupViewTest {
    @Test
    fun messagesExplainCurrentStaleMissingAndDisabledStates() {
        assertTrue(
            hostMcpSetupMessage(setup(OpenCodeHostMcpEntryState.CURRENT))
                .contains("matches readable global OpenCode config"),
        )
        assertTrue(
            hostMcpSetupMessage(setup(OpenCodeHostMcpEntryState.STALE))
                .contains("no matching endpoint"),
        )
        assertTrue(
            hostMcpSetupMessage(setup(OpenCodeHostMcpEntryState.MISSING))
                .contains("no loopback endpoint"),
        )
        assertTrue(
            hostMcpSetupMessage(
                    OpenCodeHostMcpSetupStatus(
                        IntellijMcpServerStartupStatus(
                            IntellijMcpServerStartupState.NOT_CONFIGURED_OR_DISABLED,
                            "IntelliJ MCP server is disabled",
                        ),
                        OpenCodeHostMcpEntryState.MISSING,
                        null,
                    ),
                )
                .contains("Enable or start IntelliJ MCP"),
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
