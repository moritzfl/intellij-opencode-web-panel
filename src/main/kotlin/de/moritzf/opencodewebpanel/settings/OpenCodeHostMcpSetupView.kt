package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusDot

internal data class HostMcpSetupView(
    val dot: OpenCodeStatusDot,
    val summary: String,
    val detail: String? = null,
)

internal fun hostMcpSetupView(setup: OpenCodeHostMcpSetupStatus): HostMcpSetupView {
    val server = setup.server
    if (server.state != IntellijMcpServerStartupState.ENABLED) {
        return HostMcpSetupView(
            if (server.state == IntellijMcpServerStartupState.ENABLED_NOT_RUNNING)
                OpenCodeStatusDot.ATTENTION
            else OpenCodeStatusDot.INACTIVE,
            "${server.message}. Enable or start IntelliJ MCP, then refresh.",
        )
    }
    val endpoint =
        setup.endpoint ?: return HostMcpSetupView(OpenCodeStatusDot.ATTENTION, server.message)
    return when (setup.entry) {
        OpenCodeHostMcpEntryState.CURRENT ->
            HostMcpSetupView(
                OpenCodeStatusDot.OK,
                "Running and matches readable global OpenCode config",
                endpoint,
            )
        OpenCodeHostMcpEntryState.STALE ->
            HostMcpSetupView(
                OpenCodeStatusDot.ATTENTION,
                "Running, but readable global OpenCode config has no matching endpoint",
                "$endpoint\nCopy it or use companion URL sync.",
            )
        OpenCodeHostMcpEntryState.MISSING ->
            HostMcpSetupView(
                OpenCodeStatusDot.ATTENTION,
                "Running, but no loopback endpoint was found in readable global OpenCode config",
                "$endpoint\nCopy it or add an entry.",
            )
    }
}
