package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus

internal fun hostMcpSetupMessage(setup: OpenCodeHostMcpSetupStatus): String {
    val server = setup.server
    if (server.state != IntellijMcpServerStartupState.ENABLED) {
        return "${server.message}. Enable or start IntelliJ MCP, then refresh."
    }
    val endpoint = setup.endpoint ?: return server.message
    return when (setup.entry) {
        OpenCodeHostMcpEntryState.CURRENT ->
            "IntelliJ MCP is running at $endpoint and matches readable global OpenCode config."
        OpenCodeHostMcpEntryState.STALE ->
            "IntelliJ MCP is running at $endpoint, but readable global OpenCode config has no matching endpoint. Copy it or use companion URL sync."
        OpenCodeHostMcpEntryState.MISSING ->
            "IntelliJ MCP is running at $endpoint, but no loopback endpoint was found in readable global OpenCode config. Copy it or add an entry."
    }
}
