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
    when (server.state) {
        IntellijMcpServerStartupState.NOT_CONFIGURED_OR_DISABLED ->
            return HostMcpSetupView(
                OpenCodeStatusDot.INACTIVE,
                server.message,
                "Search Settings for MCP Server to enable it, then refresh.",
            )
        IntellijMcpServerStartupState.ENABLED_NOT_RUNNING ->
            return HostMcpSetupView(
                OpenCodeStatusDot.ATTENTION,
                "IntelliJ MCP is enabled but not running",
                "Refresh after the server starts.",
            )
        IntellijMcpServerStartupState.UNAVAILABLE ->
            return HostMcpSetupView(
                OpenCodeStatusDot.ATTENTION,
                "Cannot check IntelliJ MCP setup",
                "Check the MCP Server plugin and refresh.",
            )
        IntellijMcpServerStartupState.ENABLED -> Unit
    }
    val endpoint = setup.endpoint
    if (endpoint == null && setup.entry != OpenCodeHostMcpEntryState.SSE_ONLY) {
        return HostMcpSetupView(
            OpenCodeStatusDot.ATTENTION,
            "Running without a usable loopback endpoint",
        )
    }
    fun attention(summary: String, hint: String) =
        HostMcpSetupView(OpenCodeStatusDot.ATTENTION, summary, "$endpoint\n$hint")
    return when (setup.entry) {
        OpenCodeHostMcpEntryState.CURRENT ->
            HostMcpSetupView(
                OpenCodeStatusDot.OK,
                "Running. The endpoint matches an enabled global OpenCode entry.",
                endpoint,
            )
        OpenCodeHostMcpEntryState.DISABLED ->
            attention(
                "Running. The matching global OpenCode entry is disabled.",
                "Enable the entry in OpenCode to use IntelliJ tools.",
            )
        OpenCodeHostMcpEntryState.STALE ->
            attention(
                "Running. The global OpenCode config has no matching endpoint.",
                "Check the URL in the IntelliJ MCP entry.",
            )
        OpenCodeHostMcpEntryState.MISSING ->
            attention(
                "Running. The global OpenCode config has no loopback endpoint.",
                "To use IntelliJ tools, add this URL as a remote MCP server in OpenCode.",
            )
        OpenCodeHostMcpEntryState.INVALID ->
            attention(
                "Running. Cannot verify the global OpenCode config.",
                "Check the JSON and MCP entries, then refresh. Each file can be up to 4 MiB.",
            )
        OpenCodeHostMcpEntryState.V2_CONFIG ->
            attention(
                "Running. The global MCP config uses the OpenCode 2.x format.",
                "Use the 1.x format for this executable or select a compatible version.",
            )
        OpenCodeHostMcpEntryState.SSE_ONLY ->
            HostMcpSetupView(
                OpenCodeStatusDot.ATTENTION,
                "This IDE only offers legacy SSE",
                "OpenCode 2.x requires Streamable HTTP (IDE 261+). For SSE, select OpenCode 1.18 or later in the 1.x series.",
            )
    }
}
