package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager

/**
 * Browser origin and credential from a single verified launch. Never include the password in logs.
 */
class OpenCodeBrowserAuth
internal constructor(
    val url: String,
    val password: String,
    internal val sandboxId: String? = null,
    /** A parked document still resolves local draft links against its own VM. */
    internal val sandboxPaths: SbxMountedPaths? = null,
)

/** A single lock-consistent view of one running process. Never log its credentials. */
data class OpenCodeServerConnection(
    val url: String,
    val password: String,
    val version: String?,
    val wireProtocol: OpenCodeWireProtocol,
    val generation: Long,
    val startedAtMillis: Long,
    val locationDirectory: String? = null,
    val projectID: String? = null,
    val projectRoot: String? = null,
    val browserUrl: String = url,
    /** Host directory actually mounted for this serve, independently of pending YAML edits. */
    val sandboxSharedConfig: String? = null,
    /** Host trees hidden by guest mounts at startup. Never infer them from later YAML edits. */
    val sandboxShadowedRoots: List<java.nio.file.Path> = emptyList(),
    /** Host working directory pinned for this serve. CLI 1.x has no Location endpoint. */
    val ownedHostDirectory: String? = null,
    /** Guest → host roots including identity binds. Null for native connections. */
    val sandboxMounts: List<Pair<String, String>>? = null,
) {
    internal val location: OpenCodeServerProtocol.ServerLocation?
        get() = locationDirectory?.let {
            OpenCodeServerProtocol.ServerLocation(it, projectID, projectRoot)
        }

    internal val needsLocation: Boolean
        get() = wireProtocol == OpenCodeWireProtocol.V2_CLI && locationDirectory == null

    /** A retry cannot reclassify a known server or fall back to a guessed directory. */
    internal fun fetchMissingLocation(): OpenCodeServerProtocol.ServerLocation? {
        if (!needsLocation) return null
        return OpenCodeServerProtocol.fetchLocation(
            url,
            OpenCodeServerProtocol.buildBasicAuthHeader(password),
        )
    }

    internal fun matchesHostDirectory(real: java.nio.file.Path): Boolean =
        ownedHostDirectory == null || real.toString() == ownedHostDirectory

    fun sameProcess(other: OpenCodeServerConnection?): Boolean =
        other != null &&
            url == other.url &&
            password == other.password &&
            generation == other.generation

    override fun toString(): String =
        "OpenCodeServerConnection(url=$url, version=$version, wireProtocol=$wireProtocol, generation=$generation)"
}

/** Backend-local warning history. Call under the backend's existing lifecycle lock. */
internal class OpenCodeBackendWarnings {
    private var unsupportedVersion: String? = null
    private var embeddedV2Shown = false

    fun consumeUnsupportedVersion(reportedVersion: String?): String? {
        val version = reportedVersion?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (
            !OpenCodeServerProtocol.isOpenCodeVersionUnsupported(version) ||
                unsupportedVersion == version
        )
            return null
        unsupportedVersion = version
        return version
    }

    fun consumeEmbeddedV2(protocol: OpenCodeWireProtocol): Boolean {
        if (embeddedV2Shown || protocol != OpenCodeWireProtocol.V1_18_EMBEDDED_V2) return false
        embeddedV2Shown = true
        return true
    }
}

internal data class OpenCodeStartCallback(
    val isActive: () -> Boolean,
    val onStarted: () -> Unit,
    val onFailed: () -> Unit,
)

/**
 * A panel may close or a server may stop while completion waits on the EDT. Check each subscriber
 * separately: an earlier callback can itself stop or restart the server.
 */
internal fun notifyOpenCodeStartCallbacks(
    callbacks: List<OpenCodeStartCallback>,
    success: Boolean,
    stillRunning: () -> Boolean = { true },
    dispatch: (() -> Unit) -> Unit = { ApplicationManager.getApplication().invokeLater(it) },
) {
    if (callbacks.isEmpty()) return
    dispatch {
        callbacks.forEach { callback ->
            if (callback.isActive()) {
                if (success && stillRunning()) callback.onStarted() else callback.onFailed()
            }
        }
    }
}
