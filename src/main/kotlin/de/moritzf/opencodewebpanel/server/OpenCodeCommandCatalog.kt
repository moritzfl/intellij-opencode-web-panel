package de.moritzf.opencodewebpanel.server

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.util.Alarm
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandPreview
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * One metadata snapshot per project. Menu updates never wait for HTTP. Settings, confirmation and
 * dispatch always read fresh definitions; no cached entry authorizes a command.
 */
internal class OpenCodeCommandCatalog(
    private val project: Project,
    parent: Disposable,
    private val globalConfig: () -> Path,
    private val backend: () -> OpenCodeServerBackend,
) {
    private data class Snapshot(
        val key: OpenCodeCommandSources.Key,
        val previews: Map<String, OpenCodeCustomCommandPreview>,
        val refreshed: Long = System.nanoTime(),
    )

    @Suppress("UnstableApiUsage") private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, parent)
    private var revision = 0L
    private var invalidated = 0L
    private var warming = false
    @Volatile private var snapshot: Snapshot? = null

    /** A connected but unverifiable Location must never fall back to local discovery. */
    fun isOffline(): Boolean =
        !alarm.isDisposed &&
            !project.isDisposed &&
            TrustedProjects.isProjectTrusted(project) &&
            backend().getConnection() == null

    /** Resolve the saved runtime and its mounted directory off the EDT, without starting it. */
    fun current(): OpenCodeCommandSources? {
        if (alarm.isDisposed || project.isDisposed || !TrustedProjects.isProjectTrusted(project))
            return null
        val server = backend()
        val connection = server.getConnection() ?: return null
        val directory =
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath) ?: return null
        val sandbox = !OpenCodeServerBackend.isNative(server.backendId)
        val spec =
            if (sandbox) SbxLaunchSpec.load(directory)?.takeIf { it.useSandbox } ?: return null
            else null
        return runCatching {
            val root = Path.of(directory).toRealPath()
            val cwd = spec?.let { Path.of(it.hostWorkingDirectory()).toRealPath() } ?: root
            if (
                !cwd.startsWith(root) ||
                    OpenCodeHostPaths.isShadowed(cwd, connection.sandboxShadowedRoots) ||
                    (connection.wireProtocol == OpenCodeWireProtocol.V2_CLI &&
                        OpenCodeHostPaths.serverDirectory(server.backendId, cwd.toString()) !=
                            connection.locationDirectory)
            )
                return null
            val global =
                when {
                    !sandbox -> globalConfig()
                    spec?.shareHostOpencodeConfig == true ->
                        connection.sandboxSharedConfig?.let { Path.of(it) }
                    else -> null
                }
            OpenCodeCommandSources(
                server.backendId,
                connection,
                cwd,
                root.takeIf { sandbox },
                global,
                connection.sandboxShadowedRoots,
            )
        }
            .getOrNull()
    }

    fun refresh(
        sources: OpenCodeCommandSources,
        only: Set<String>? = null,
    ): Map<String, OpenCodeCustomCommandPreview>? {
        val ticket = synchronized(this) { ++revision }
        if (current() != sources) return null
        val result = sources.discover(only)
        if (current() != sources) return null
        synchronized(this) {
            if (ticket <= invalidated || alarm.isDisposed) return null
            if (ticket == revision) snapshot = Snapshot(sources.key, result.orEmpty())
        }
        return result
    }

    fun forMenu(
        backendId: String,
        connection: OpenCodeServerConnection,
    ): Map<String, OpenCodeCustomCommandPreview> {
        if (alarm.isDisposed || project.isDisposed) return emptyMap()
        val key = OpenCodeCommandSources.Key(backendId, connection)
        snapshot
            ?.takeIf { it.key == key }
            ?.let {
                // Older CLI versions do not broadcast command changes. Refresh on demand there too.
                if (System.nanoTime() - it.refreshed > TimeUnit.SECONDS.toNanos(30)) warm()
                return it.previews
            }
        warm()
        return emptyMap()
    }

    /** The registry is populated asynchronously, often in several command.updated events. */
    @Synchronized
    fun warm(invalidate: Boolean = false) {
        if (invalidate) {
            invalidated = ++revision
            snapshot = null
        }
        if (
            warming ||
                project.isDisposed ||
                !OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals()
        )
            return
        schedule(0)
    }

    // Called under the catalog lock. Alarm.isEmpty includes the running request, so it cannot
    // distinguish a duplicate menu update from a retry requested by that same worker.
    private fun schedule(attempt: Int) {
        if (alarm.isDisposed || attempt >= REFRESH_DELAYS.size) return
        warming = true
        alarm.addRequest(
            {
                val before = synchronized(this) { invalidated }
                var incomplete = false
                try {
                    incomplete = !refreshApproved()
                } finally {
                    synchronized(this) {
                        warming = false
                        if (before != invalidated) schedule(0)
                        else if (incomplete) schedule(attempt + 1)
                    }
                }
            },
            REFRESH_DELAYS[attempt],
        )
    }

    private fun refreshApproved(): Boolean {
        val sources = current() ?: return true
        if (sources.connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) return true
        val location =
            OpenCodeCustomCommandSource.locationKey(sources.directory.toString()) ?: return true
        val names =
            OpenCodeCustomCommandApprovalStore.getInstance().approvedAt(location).mapTo(
                mutableSetOf(),
            ) {
                it.name
            }
        return names.isEmpty() || refresh(sources, names)?.size == names.size
    }

    private companion object {
        val REFRESH_DELAYS = intArrayOf(200, 600, 1_500, 3_000)
    }
}
