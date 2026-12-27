package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * Process/URL owner behind one OpenCode web origin. One instance per canonical project directory
 * for both Host CLI and Docker Sandbox.
 */
interface OpenCodeServerBackend {
    val backendId: String

    val ownsProcess: Boolean
        get() = true

    /** Both Host CLI and sandbox backends support Auto/Fixed host ports. */
    val offersHostPortControls: Boolean
        get() = true

    fun ensureStarted(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean = { true },
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    )

    /** [onStopped] runs after process cleanup, not merely after publishing STOPPED. */
    fun stopServer(onStopped: () -> Unit = {})

    fun restartServer(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean = { true },
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    )

    fun getServerUrl(): String?

    /** JCEF may use a project-specific origin. JVM requests always use getServerUrl(). */
    fun getBrowserUrl(): String? = getServerUrl()

    fun getServerPassword(): String?

    /** Capture URL, credentials, protocol and generation atomically, or null without a live URL. */
    fun getConnection(): OpenCodeServerConnection?

    /**
     * Read origin and password together. Owned servers keep the last verified pair for a parked
     * document across Stop → Start. A disconnected Shared Service has no browser credentials.
     */
    fun getBrowserAuth(): OpenCodeBrowserAuth? =
        getConnection()?.let { OpenCodeBrowserAuth(it.browserUrl, it.password) }

    fun getServerVersion(): String?

    fun getWireProtocol(): OpenCodeWireProtocol = OpenCodeWireProtocol.UNKNOWN

    fun getLifecycleState(): OpenCodeServerLifecycleState

    fun getServerGeneration(): Long

    fun getServerGenerationStartedAtMillis(): Long

    /** Current attempt's elapsed time and output, not the previous process's uptime. */
    fun getStartupProgress(): OpenCodeStartupProgress? = null

    fun verifyServerNow(callbackActive: () -> Boolean = { true }, onHealthy: () -> Unit)

    /**
     * Worker-only, read-only registration retry for an owned server. Never start, restart or
     * navigate on failure. Shared Service connections already require a verified Location.
     */
    fun recoverLocation(target: OpenCodeServerConnection) = Unit

    /** In-memory availability for the startup strip. Resolve the file off the EDT on click. */
    fun hasCurrentServerLog(): Boolean = false

    /**
     * The log for this backend's current or last start in this IDE session. Never fall back to the
     * newest file in the shared directory: it may belong to a different project.
     */
    fun getCurrentServerLogFile(): Path? = null

    fun consumeUnsupportedServerVersionWarning(): String?

    fun consumeV2ProtocolWarning(): Boolean

    fun consumeCreateStaleWarning(): List<String> = emptyList()

    fun startFailureMessage(): String? = null

    /**
     * Why the last start failed, shown only when the failure card has no more specific diagnosis
     * (missing executable, port conflict). Unlike [startFailureMessage] it never overrides those.
     */
    fun startFailureDetail(): String? = null

    companion object {
        const val NATIVE_ID = "native"
        const val NATIVE_ID_PREFIX = "native:"
        const val SERVICE_ID_PREFIX = "service:"

        fun isSharedService(backendId: String): Boolean = backendId.startsWith(SERVICE_ID_PREFIX)

        /** Host filesystem and executable, including the externally managed service. */
        fun isNative(backendId: String): Boolean {
            return backendId == NATIVE_ID ||
                backendId.startsWith(NATIVE_ID_PREFIX) ||
                isSharedService(backendId)
        }

        fun nativeBackendId(canonicalDirectory: String): String {
            val directory = canonicalDirectory.ifBlank { "unbound" }
            return NATIVE_ID_PREFIX + SbxCli.sandboxName(directory)
        }
    }
}
