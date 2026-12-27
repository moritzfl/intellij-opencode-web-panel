package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionAccess
import de.moritzf.opencodewebpanel.server.OpenCodeSessionApi
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend
import java.nio.file.Files
import java.nio.file.Path

/** Recheck the saved runtime and live path before a worker acts on the project's behalf. */
internal fun Project.isCurrentOpenCodeWorkspace(
    backend: OpenCodeServerBackend,
    connection: OpenCodeServerConnection,
    directory: String,
): Boolean =
    !isDisposed &&
        (backend !is OpenCodeSharedServiceBackend || backend.verified(this)) &&
        backend === OpenCodeServerBackendRegistry.getInstance().backendFor(this) &&
        OpenCodeHostPaths.connectedWorkspace(
                backend.backendId,
                connection,
                openCodeWorkspaceDirectory(),
            )
            ?.serverDirectory == directory &&
        !isDisposed &&
        TrustedProjects.isProjectTrusted(this) &&
        connection == backend.getConnection()

/** Resolve the project root and any sandbox working directory on the action's background thread. */
internal fun OpenCodePromptTargetSnapshot.workingDirectory(project: Project): String? =
    OpenCodeHostPaths.connectedWorkspace(
            backendId,
            connection,
            project.openCodeWorkspaceDirectory(),
        )
        ?.directory
        ?.toString()

/**
 * A captured prompt destination. Resolution and revalidation perform live filesystem checks off
 * EDT.
 */
internal data class OpenCodePromptTarget(
    val backendId: String,
    val connection: OpenCodeServerConnection,
    val sessionID: String,
    val hostIdentity: Path,
    val directory: String,
) {
    fun sameDirectory(first: String, second: String): Boolean =
        samePromptDirectory(backendId, first, second)

    fun accessTo(info: OpenCodeSessionInfo): OpenCodeSessionAccess =
        if (info.id != sessionID) OpenCodeSessionAccess.NONE
        else OpenCodeSessionApi.sessionAccess(connection, info, directory, ::sameDirectory)

    fun isCurrent(
        backendId: String,
        connection: OpenCodeServerConnection?,
        sessionID: String?,
        workspace: String?,
        trusted: Boolean,
        file: OpenCodeProjectFile? = null,
    ): Boolean {
        if (
            !trusted ||
                backendId != this.backendId ||
                connection != this.connection ||
                sessionID != this.sessionID
        ) {
            return false
        }
        val current =
            OpenCodeHostPaths.connectedWorkspace(backendId, connection, workspace) ?: return false
        return current.directory == hostIdentity &&
            current.serverDirectory == directory &&
            (file == null || file.isCurrent(hostIdentity, connection.sandboxShadowedRoots))
    }
}

internal fun resolveOpenCodePromptTarget(
    backendId: String,
    connection: OpenCodeServerConnection,
    sessionID: String,
    workspace: String?,
): OpenCodePromptTarget? {
    val current =
        OpenCodeHostPaths.connectedWorkspace(backendId, connection, workspace) ?: return null
    return OpenCodePromptTarget(
        backendId,
        connection,
        sessionID,
        current.directory,
        current.serverDirectory,
    )
}

/**
 * Validate the directory before inserting context, even with workspace warnings disabled. A draft
 * can have no session yet, or belong to a non-Git project with an exact directory. Only the worker
 * handling this delivery holds a connection.
 */
internal fun verifiedDraftDirectory(
    backendId: String,
    connection: OpenCodeServerConnection,
    route: OpenCodeServerProtocol.NavigationRoute,
    hostIdentity: Path?,
    workspace: String?,
    loadSession: (OpenCodeServerConnection, String) -> OpenCodeSessionInfo?,
): String? {
    fun current() = OpenCodeHostPaths.connectedWorkspace(backendId, connection, workspace)
    val initial = current() ?: return null
    if (initial.directory != hostIdentity) return null
    val mapped = initial.serverDirectory
    fun matches(path: String?) =
        !path.isNullOrBlank() && samePromptDirectory(backendId, mapped, path)
    if (route.directory != null && !matches(route.directory)) return null
    val id = route.sessionID
    if (id != null) {
        val info = loadSession(connection, id) ?: return null
        val access =
            OpenCodeSessionApi.sessionAccess(connection, info, mapped) { first, second ->
                samePromptDirectory(backendId, first, second)
            }
        if (info.id != id || access == OpenCodeSessionAccess.NONE || current() != initial)
            return null
    }
    return mapped
}

/** A prompt must use the current target of a host link, even when the routing cache is warm. */
internal fun samePromptDirectory(backendId: String, first: String, second: String): Boolean =
    if (OpenCodeServerBackend.isNative(backendId)) {
        runCatching { Files.isSameFile(Path.of(first), Path.of(second)) }.getOrDefault(false)
    } else {
        OpenCodeHostPaths.sameServerDirectory(backendId, first, second)
    }
