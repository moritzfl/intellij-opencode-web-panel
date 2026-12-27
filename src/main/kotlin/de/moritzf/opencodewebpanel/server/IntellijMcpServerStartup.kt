package de.moritzf.opencodewebpanel.server

import java.net.URI

internal object IntellijMcpServerStartup {
    private const val MCP_PLUGIN_ID = "com.intellij.mcpServer"
    private const val PLUGIN_MANAGER_CLASS = "com.intellij.ide.plugins.PluginManager"
    private const val MCP_SETTINGS_CLASS = "com.intellij.mcpserver.settings.McpServerSettings"
    private const val MCP_SERVICE_CLASS = "com.intellij.mcpserver.impl.McpServerService"
    private const val WAIT_TIMEOUT_MILLIS = 30_000L
    private const val POLL_INTERVAL_MILLIS = 500L

    fun currentStatus(): IntellijMcpServerStartupStatus {
        return runCatching {
            val classLoader =
                mcpClassLoader()
                    ?: return IntellijMcpServerStartupStatus(
                        IntellijMcpServerStartupState.PLUGIN_UNAVAILABLE,
                        "The MCP Server plugin is unavailable",
                    )
            val enabled = isMcpServerEnabled(classLoader)
            statusForRuntimeState(
                enabled = enabled,
                service = if (enabled == true) mcpServerService(classLoader) else null,
            )
        }
            .getOrElse { error ->
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.UNAVAILABLE,
                    "IntelliJ MCP server status is unavailable: ${error.message ?: error::class.java.simpleName}",
                )
            }
    }

    fun shouldWaitFor(status: IntellijMcpServerStartupStatus, enabled: Boolean = true): Boolean {
        return enabled && status.state == IntellijMcpServerStartupState.ENABLED_NOT_RUNNING
    }

    /**
     * Polls until [stillWaiting] turns false (READY), the timeout expires, or the start is
     * superseded.
     */
    fun waitUntilReady(
        stillWaiting: () -> Boolean = { shouldWaitFor(currentStatus()) },
        isStillCurrent: () -> Boolean = { true },
        nowMillis: () -> Long = System::currentTimeMillis,
        sleepMillis: (Long) -> Unit = Thread::sleep,
        timeoutMillis: Long = WAIT_TIMEOUT_MILLIS,
        pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    ): IntellijMcpServerWaitResult {
        if (!stillWaiting()) return IntellijMcpServerWaitResult.READY

        val deadlineMillis = nowMillis() + timeoutMillis
        while (isStillCurrent()) {
            val remainingMillis = deadlineMillis - nowMillis()
            if (remainingMillis <= 0L) return IntellijMcpServerWaitResult.TIMED_OUT
            try {
                sleepMillis(minOf(pollIntervalMillis, remainingMillis))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return IntellijMcpServerWaitResult.CANCELLED
            }
            if (!stillWaiting()) return IntellijMcpServerWaitResult.READY
        }
        return IntellijMcpServerWaitResult.CANCELLED
    }

    internal fun statusForRuntimeState(
        enabled: Boolean?,
        service: Any?,
    ): IntellijMcpServerStartupStatus {
        return when {
            enabled == false ->
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.DISABLED,
                    "IntelliJ MCP server is disabled",
                )
            enabled == null ->
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.UNAVAILABLE,
                    "IntelliJ MCP server settings are unavailable",
                )
            service == null ->
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.UNAVAILABLE,
                    "IntelliJ MCP server service is unavailable",
                )
            isMcpServerRunning(service) -> {
                IntellijMcpServerStartupStatus.running(
                    streamUrl = mcpServerUrl(service, "getServerStreamUrl"),
                    sseUrl = mcpServerUrl(service, "getServerSseUrl"),
                )
            }
            else ->
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.ENABLED_NOT_RUNNING,
                    "IntelliJ MCP server is enabled but not running yet",
                )
        }
    }

    private fun mcpClassLoader(): ClassLoader? {
        // Direct plugin descriptor lookup APIs are verifier-visible internal APIs in 2026.2.
        val pluginManagerClass = Class.forName(PLUGIN_MANAGER_CLASS)
        val loadedPlugins =
            pluginManagerClass.getMethod("getLoadedPlugins").invoke(null) as? Iterable<*>
                ?: return null
        return loadedPlugins.firstNotNullOfOrNull { descriptor ->
            if (descriptor?.reflectValue("getPluginId")?.toString() != MCP_PLUGIN_ID)
                return@firstNotNullOfOrNull null
            descriptor.reflectClassLoader("getPluginClassLoader")
        }
    }

    private fun isMcpServerEnabled(classLoader: ClassLoader): Boolean? {
        val settingsClass = Class.forName(MCP_SETTINGS_CLASS, true, classLoader)
        val settings = settingsClass.getMethod("getInstance").invoke(null) ?: return null
        return readEnabled(settings)
    }

    /** Supports the persistent-state wrapper through IU-261 and the IU-263 settings interface. */
    internal fun readEnabled(settings: Any): Boolean? {
        readBoolean(settings, "getEnableMcpServer")?.let {
            return it
        }
        val state =
            runCatching { settings.javaClass.getMethod("getState").invoke(settings) }.getOrNull()
                ?: return null
        return readBoolean(state, "getEnableMcpServer")
    }

    private fun readBoolean(target: Any, method: String): Boolean? = runCatching {
        target.javaClass.getMethod(method).invoke(target) as? Boolean
    }
        .getOrNull()

    private fun mcpServerService(classLoader: ClassLoader): Any? {
        val serviceClass = Class.forName(MCP_SERVICE_CLASS, true, classLoader)
        val companion = serviceClass.getField("Companion").get(null) ?: return null
        return companion.javaClass.getMethod("getInstance").invoke(companion)
    }

    private fun isMcpServerRunning(service: Any): Boolean {
        return service.javaClass.getMethod("isRunning").invoke(service) as? Boolean ?: false
    }

    private fun mcpServerUrl(service: Any, method: String): String? {
        return runCatching {
            service.javaClass.getMethod(method).invoke(service) as? String
        }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun Any.reflectValue(methodName: String): Any? {
        return javaClass.getMethod(methodName).invoke(this)
    }

    private fun Any.reflectClassLoader(methodName: String): ClassLoader? {
        return javaClass.getMethod(methodName).invoke(this) as? ClassLoader
    }
}

internal class IntellijMcpServerStartupStatus
private constructor(
    val state: IntellijMcpServerStartupState,
    val message: String,
    val endpoint: URI?,
    /** Existing 1.x host entries may use this even when the IDE also offers Streamable HTTP. */
    val sseEndpoint: URI?,
) {
    constructor(
        state: IntellijMcpServerStartupState,
        message: String,
    ) : this(state, message, null, null)

    fun endpointFor(openCodeVersion: SbxOpenCodeVersion): URI? {
        if (state != IntellijMcpServerStartupState.ENABLED) return null
        return endpoint?.takeIf {
            openCodeVersion == SbxOpenCodeVersion.V1 || it.rawPath == "/stream"
        }
    }

    companion object {
        /** Only the IDE's advertised transport can authorize a sandbox network rule. */
        fun running(
            streamUrl: String? = null,
            sseUrl: String? = null,
        ): IntellijMcpServerStartupStatus {
            fun advertised(url: String?, path: String) =
                url?.let(OpenCodeServerProtocol::loopbackHttpUri)?.takeIf {
                    it.port in 1..65535 && it.rawPath == path
                }
            val sse = advertised(sseUrl, "/sse")
            val endpoint = advertised(streamUrl, "/stream") ?: sse
            return IntellijMcpServerStartupStatus(
                IntellijMcpServerStartupState.ENABLED,
                if (endpoint == null) "IntelliJ MCP server is running"
                else "IntelliJ MCP server is running at $endpoint",
                endpoint,
                sse,
            )
        }
    }
}

internal enum class IntellijMcpServerStartupState {
    ENABLED,
    ENABLED_NOT_RUNNING,
    DISABLED,
    PLUGIN_UNAVAILABLE,
    UNAVAILABLE,
}

internal enum class IntellijMcpServerWaitResult {
    READY,
    TIMED_OUT,
    CANCELLED,
}
