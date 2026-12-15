package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceConnection.Start
import java.net.URI
import java.security.MessageDigest

/**
 * Project view of an externally owned service. All mutable lifecycle state belongs to [service].
 */
internal class OpenCodeSharedServiceBackend(
    val directory: String,
    private val service: OpenCodeSharedServiceConnection,
) : OpenCodeServerBackend {
    val key = requireNotNull(OpenCodeServerProtocol.filesystemPathKey(directory))
    private val fingerprint =
        java.util.HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256").digest(key.toByteArray()),
                0,
                16,
            )
    override val backendId = OpenCodeServerBackend.SERVICE_ID_PREFIX + fingerprint
    override val ownsProcess = false
    override val offersHostPortControls = false

    internal data class State(
        val lifecycle: OpenCodeServerLifecycleState = OpenCodeServerLifecycleState.STOPPED,
        val generation: Long = 0,
        val connection: OpenCodeServerConnection? = null,
        val failure: OpenCodeSharedServiceDiscovery.Failure? = null,
    )

    @Volatile internal var state = State()
    val canStartService
        get() = state.failure?.canStart == true

    override fun ensureStarted(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean,
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    ) =
        connect(
            project,
            OpenCodeStartCallback(callbackActive, onStarted, onFailed),
            start =
                Start.PANEL.takeIf { OpenCodeSettingsState.getInstance().autoStartSharedService },
        )

    override fun restartServer(
        project: Project,
        projectBasePath: String?,
        callbackActive: () -> Boolean,
        onStarted: () -> Unit,
        onFailed: () -> Unit,
    ) =
        connect(
            project,
            OpenCodeStartCallback(callbackActive, onStarted, onFailed),
            reconnect = true,
        )

    fun startService(project: Project) {
        if (canStartService) connect(project, start = Start.MANUAL)
    }

    fun panelShown() {
        if (OpenCodeSettingsState.getInstance().autoStartSharedService) service.panelShown(this)
    }

    private fun connect(
        project: Project,
        callback: OpenCodeStartCallback? = null,
        reconnect: Boolean = false,
        start: Start? = null,
    ) {
        if (project.isDisposed) return
        OpenCodeProjectRuntime.getInstance(project).bindService(this)
        service.attach(this, project, callback, reconnect, start)
    }

    fun release(project: Project) = service.detach(this, project)

    override fun stopServer(onStopped: () -> Unit) {
        service.detach(this)
        onStopped()
    }

    override fun verifyServerNow(callbackActive: () -> Boolean, onHealthy: () -> Unit) =
        service.verify(this, callbackActive, onHealthy)

    override fun getConnection() = state.connection

    override fun getServerUrl() = state.connection?.url

    internal fun browserOrigin(url: String) = "http://ocwp-$fingerprint.localhost:${URI(url).port}"

    override fun getBrowserUrl() = state.connection?.browserUrl

    override fun getServerPassword() = state.connection?.password

    override fun getServerVersion() = state.connection?.version

    override fun getWireProtocol() = OpenCodeWireProtocol.V2_CLI

    override fun getLifecycleState() = state.lifecycle

    override fun getServerGeneration() = state.generation

    override fun getServerGenerationStartedAtMillis() = 0L

    override fun isServerReadyForAuth() = state.connection != null

    override fun getServerLogFile() = null

    override fun consumeUnsupportedServerVersionWarning() = null

    override fun consumeV2ProtocolWarning() = false

    override fun startFailureMessage() = state.failure?.detail
}
