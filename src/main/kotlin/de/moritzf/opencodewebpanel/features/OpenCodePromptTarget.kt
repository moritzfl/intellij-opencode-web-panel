package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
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
        if (OpenCodeServerBackend.isNative(backendId)) {
            sameNativeDirectory(first, second)
        } else {
            sameGuestDirectory(first, second)
        }

    fun isCurrent(
        backendId: String,
        connection: OpenCodeServerConnection?,
        sessionID: String?,
        hostDirectory: String?,
        trusted: Boolean,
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

private fun realDirectory(path: String): Path? = runCatching {
    Path.of(path).toRealPath().takeIf(Files::isDirectory)
}
    .getOrNull()

private fun sameNativeDirectory(first: String, second: String): Boolean = runCatching {
    Files.isSameFile(Path.of(first), Path.of(second))
}
    .getOrDefault(false)

private fun sameGuestDirectory(first: String, second: String): Boolean =
    first.replace('\\', '/').trimEnd('/') == second.replace('\\', '/').trimEnd('/')
