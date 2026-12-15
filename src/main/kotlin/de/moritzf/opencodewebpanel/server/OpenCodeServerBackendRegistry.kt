package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.serviceContainer.NonInjectable
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState

/**
 * Application-wide map from canonical directory to browser origin. Dedicated and sandbox servers
 * own one process per workspace; shared origins borrow one external service.
 */
class OpenCodeServerBackendRegistry
@NonInjectable
internal constructor(
    private val service: OpenCodeSharedServiceConnection,
) : Disposable {
    constructor() : this(OpenCodeSharedServiceConnection())

    private val lock = Any()
    private val nativeBackends = linkedMapOf<String, SharedOpenCodeServerManager>()
    private val serviceBackends = linkedMapOf<String, OpenCodeSharedServiceBackend>()
    private val sbxBackends = linkedMapOf<String, SbxOpenCodeServerBackend>()

    companion object {
        fun getInstance(): OpenCodeServerBackendRegistry {
            return ApplicationManager.getApplication()
                .getService(OpenCodeServerBackendRegistry::class.java)
        }
    }

    fun nativeBackend(): OpenCodeServerBackend {
        return backendForCanonicalDirectory(null)
    }

    fun backendFor(project: Project?): OpenCodeServerBackend {
        if (project == null || project.isDisposed) return nativeBackend()
        val directory =
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath)
        return backendForCanonicalDirectory(directory)
    }

    fun backendForCanonicalDirectory(canonicalDirectory: String?): OpenCodeServerBackend {
        val directory =
            OpenCodeServerProtocol.canonicalOpenCodeDirectory(canonicalDirectory)
                ?: canonicalDirectory?.trim()?.takeIf { it.isNotBlank() }
        if (directory == null) {
            synchronized(lock) {
                return nativeBackends.getOrPut("") { SharedOpenCodeServerManager("") }
            }
        }
        if (SbxLaunchSpec.usesSandbox(directory)) {
            val key = OpenCodeServerProtocol.filesystemPathKey(directory) ?: directory
            synchronized(lock) {
                return sbxBackends.getOrPut(key) { SbxOpenCodeServerBackend(directory) }
            }
        }
        val key = OpenCodeServerProtocol.filesystemPathKey(directory) ?: directory
        synchronized(lock) {
            if (OpenCodeSettingsState.getInstance().useSharedService) {
                return serviceBackends.getOrPut(key) {
                    OpenCodeSharedServiceBackend(directory, service)
                }
            }
            return nativeBackends.getOrPut(key) { SharedOpenCodeServerManager(directory) }
        }
    }

    fun backend(backendId: String): OpenCodeServerBackend? {
        synchronized(lock) {
            nativeBackends.values
                .firstOrNull { it.backendId == backendId }
                ?.let {
                    return it
                }
            return serviceBackends.values.firstOrNull { it.backendId == backendId }
                ?: sbxBackends.values.firstOrNull { it.backendId == backendId }
        }
    }

    /** Every backend created so far, in any lifecycle state. */
    fun backends(): List<OpenCodeServerBackend> =
        synchronized(lock) { nativeBackends.values + sbxBackends.values + serviceBackends.values }

    fun stopAllNativeBackends() {
        val backends = synchronized(lock) { nativeBackends.values.toList() }
        backends.forEach { it.stopServer() }
    }

    fun stopAllSbxBackends() {
        val backends = synchronized(lock) { sbxBackends.values.toList() }
        backends.forEach { it.stopServer() }
    }

    override fun dispose() {
        val natives: List<SharedOpenCodeServerManager>
        val sandboxes: List<SbxOpenCodeServerBackend>
        synchronized(lock) {
            natives = nativeBackends.values.toList().also { nativeBackends.clear() }
            serviceBackends.clear()
            sandboxes = sbxBackends.values.toList().also { sbxBackends.clear() }
        }
        service.dispose()
        natives.forEach { it.dispose() }
        sandboxes.forEach { it.dispose() }
    }
}
