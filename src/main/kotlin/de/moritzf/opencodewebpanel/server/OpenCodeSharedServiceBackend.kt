package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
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
    val key = OpenCodeServerProtocol.directoryKey(directory)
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
        val retrying: Boolean = false,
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
            selected = projectBasePath,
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
            selected = projectBasePath,
            reconnect = true,
        )

    fun startService(project: Project) {
        if (canStartService)
            connect(
                project,
                selected =
                    OpenCodeProjectSettingsState.getInstance(project)
                        .effectiveProjectDirectory(project.basePath),
                start = Start.MANUAL,
            )
    }

    fun panelShown(project: Project) = service.panelShown(this, project)

    private fun connect(
        project: Project,
        callback: OpenCodeStartCallback? = null,
        selected: String?,
        reconnect: Boolean = false,
        start: Start? = null,
    ) {
        if (project.isDisposed) return
        OpenCodeProjectRuntime.getInstance(project).bindService(this)
        service.attach(this, project, callback, reconnect, start, selected ?: directory)
    }

    fun release(project: Project) = service.detach(this, project)

    fun verified(project: Project) = service.verified(this, project)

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

    override fun consumeUnsupportedServerVersionWarning() = null

    override fun consumeV2ProtocolWarning() = false

    override fun startFailureMessage() = state.failure?.detail
}
