package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.nio.file.Files
import java.nio.file.Path

/**
 * A captured prompt destination. Resolution and revalidation perform live filesystem checks off
 * EDT.
 */
internal data class OpenCodePromptTarget(
    val backendId: String,
    val connection: OpenCodeServerConnection,
    val sessionID: String,
    val hostIdentity: Path,
    val mappedDirectory: String,
    val directory: String,
) {
    fun sameDirectory(first: String, second: String): Boolean =
        sameServerDirectory(backendId, first, second)

    fun isCurrent(
        backendId: String,
        connection: OpenCodeServerConnection?,
        sessionID: String?,
        hostDirectory: String?,
        trusted: Boolean,
        file: OpenCodeProjectFile? = null,
    ): Boolean {
        if (
            !trusted ||
                backendId != this.backendId ||
                connection != this.connection ||
                sessionID != this.sessionID ||
                hostDirectory.isNullOrBlank()
        ) {
            return false
        }
        val currentIdentity = realDirectory(hostDirectory) ?: return false
        if (currentIdentity != hostIdentity) return false
        if (file != null && !file.isCurrent(currentIdentity, connection.sandboxShadowedRoots))
            return false
        val currentMapped =
            OpenCodeHostPaths.serverDirectory(backendId, currentIdentity.toString()) ?: return false
        if (currentMapped != mappedDirectory) return false
        val location =
            connection.locationDirectory
                ?: return connection.wireProtocol != OpenCodeWireProtocol.V2_CLI
        return sameDirectory(mappedDirectory, location)
    }
}

internal fun resolveOpenCodePromptTarget(
    backendId: String,
    connection: OpenCodeServerConnection,
    sessionID: String,
    hostDirectory: String?,
): OpenCodePromptTarget? {
    if (hostDirectory.isNullOrBlank()) return null
    val hostIdentity = realDirectory(hostDirectory) ?: return null
    if (OpenCodeHostPaths.isShadowed(hostIdentity, connection.sandboxShadowedRoots)) return null
    val mappedDirectory =
        OpenCodeHostPaths.serverDirectory(backendId, hostIdentity.toString()) ?: return null
    val location = connection.locationDirectory
    if (connection.wireProtocol == OpenCodeWireProtocol.V2_CLI && location == null) return null
    val target =
        OpenCodePromptTarget(
            backendId,
            connection,
            sessionID,
            hostIdentity,
            mappedDirectory,
            location ?: mappedDirectory,
        )
    if (location != null && !target.sameDirectory(mappedDirectory, location)) return null
    return target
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
    currentDirectory: String?,
    loadSession: (OpenCodeServerConnection, String) -> OpenCodeSessionInfo?,
): String? {
    if (
        hostIdentity == null ||
            currentDirectory == null ||
            realDirectory(currentDirectory) != hostIdentity ||
            OpenCodeHostPaths.isShadowed(hostIdentity, connection.sandboxShadowedRoots)
    )
        return null
    val mapped =
        OpenCodeHostPaths.serverDirectory(backendId, hostIdentity.toString()) ?: return null
    fun matches(path: String?) =
        !path.isNullOrBlank() && sameServerDirectory(backendId, mapped, path)
    if (
        connection.wireProtocol == OpenCodeWireProtocol.UNKNOWN ||
            connection.wireProtocol == OpenCodeWireProtocol.V2_CLI &&
                !matches(connection.locationDirectory) ||
            route.directory != null && !matches(route.directory)
    )
        return null
    val id = route.sessionID
    if (id != null) {
        val info = loadSession(connection, id) ?: return null
        if (
            info.id != id ||
                !matches(info.directory) ||
                connection.projectID != null && connection.projectID != info.projectID
        )
            return null
    }
    return connection.locationDirectory ?: mapped
}

private fun realDirectory(path: String): Path? = runCatching {
    Path.of(path).toRealPath().takeIf(Files::isDirectory)
}
    .getOrNull()

private fun sameServerDirectory(backendId: String, first: String, second: String): Boolean =
    if (OpenCodeServerBackend.isNative(backendId)) {
        runCatching { Files.isSameFile(Path.of(first), Path.of(second)) }.getOrDefault(false)
    } else {
        first.replace('\\', '/').trimEnd('/') == second.replace('\\', '/').trimEnd('/')
    }
