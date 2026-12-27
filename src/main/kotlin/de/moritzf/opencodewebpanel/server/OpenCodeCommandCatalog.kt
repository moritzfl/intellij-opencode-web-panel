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
    private val backend: (OpenCodeHostPaths.Workspace?) -> OpenCodeServerBackend,
) {
    private data class Snapshot(
        val key: OpenCodeCommandSources.Key,
        val previews: Map<String, OpenCodeCustomCommandPreview>,
        val incomplete: Boolean,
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
            backend(null).getConnection() == null

    /** Resolve the saved runtime and its mounted directory off the EDT, without starting it. */
    fun current(menu: OpenCodeHostPaths.Workspace? = null): OpenCodeCommandSources? {
        if (alarm.isDisposed || project.isDisposed || !TrustedProjects.isProjectTrusted(project))
            return null
        val directory =
            OpenCodeProjectSettingsState.getInstance(project)
                .effectiveProjectDirectory(project.basePath) ?: return null
        if (menu != null && menu.selected != directory) return null
        val server = backend(menu)
        val connection = server.getConnection() ?: return null
        val workspace =
            menu
                ?: OpenCodeHostPaths.configuredWorkspace(directory, connection.sandboxShadowedRoots)
                ?: return null
        if (!workspace.matches(server.backendId, connection)) return null
        return runCatching {
            val global =
                when {
                    workspace.sandbox == null -> globalConfig()
                    workspace.sandbox.shareHostOpencodeConfig ->
                        connection.sandboxSharedConfig?.let { Path.of(it) }
                    else -> null
                }
            OpenCodeCommandSources(
                server.backendId,
                connection,
                workspace.directory,
                workspace.root.takeIf { workspace.sandbox != null },
                global?.let(::OpenCodeCommandConfig),
                connection.sandboxShadowedRoots,
            )
        }
            .getOrNull()
    }

    fun refresh(
        sources: OpenCodeCommandSources,
        only: Set<String>? = null,
        stillCurrent: () -> Boolean = { true },
    ): Map<String, OpenCodeCustomCommandPreview>? {
        val ticket = synchronized(this) { ++revision }
        fun valid() =
            stillCurrent() && synchronized(this) { ticket > invalidated } && current() == sources
        if (!valid()) return null
        val result = sources.discover(only, ::valid)
        if (!valid()) return null
        synchronized(this) {
            if (ticket <= invalidated || alarm.isDisposed) return null
            if (ticket == revision) {
                val incomplete = result == null || (only != null && result.size < only.size)
                snapshot = Snapshot(sources.key, result.orEmpty(), incomplete)
                // A failed Settings or confirmation read also hides stale shortcuts.
                if (incomplete) warm()
            }
        }
        return result
    }

    /** Use the current roots before opening a cached Markdown path or its placement sidecar. */
    fun forMenu(key: OpenCodeCommandSources.Key): Map<String, OpenCodeCustomCommandPreview> {
        if (alarm.isDisposed || project.isDisposed) return emptyMap()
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
                try {
                    refreshApproved()
                } finally {
                    synchronized(this) {
                        warming = false
                        // A newer confirmation can finish while this worker is still reading.
                        // Only the latest snapshot determines whether another read is needed.
                        if (before != invalidated) schedule(0)
                        else if (snapshot?.incomplete == true) schedule(attempt + 1)
                    }
                }
            },
            REFRESH_DELAYS[attempt],
        )
    }

    private fun refreshApproved() {
        val sources = current() ?: return
        if (sources.connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) return
        val location =
            OpenCodeCustomCommandSource.locationKey(sources.directory.toString()) ?: return
        val names =
            OpenCodeCustomCommandApprovalStore.getInstance().approvedAt(location).mapTo(
                mutableSetOf(),
            ) {
                it.name
            }
        if (names.isNotEmpty()) refresh(sources, names)
    }

    private companion object {
        val REFRESH_DELAYS = intArrayOf(200, 600, 1_500, 3_000)
    }
}
