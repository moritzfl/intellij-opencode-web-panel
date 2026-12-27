package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ThrowableComputable
import de.moritzf.opencodewebpanel.configuration.OpenCodeRestartScope
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend
import de.moritzf.opencodewebpanel.server.SharedOpenCodeServerManager
import de.moritzf.opencodewebpanel.ui.confirmOpenCodeServerRestart

/** Apply or a manual Start can beat the background probe for Automatic. */
internal fun resolveHostSelection(shared: Boolean?, executable: String): Boolean {
    if (shared != null) return shared
    val choice = OpenCodeServerBackendRegistry.getInstance().detectSharedService(executable)
    if (choice.isDone) return choice.join()
    return ProgressManager.getInstance()
        .runProcessWithProgressSynchronously(
            ThrowableComputable<Boolean, Exception> { choice.join() },
            "Checking OpenCode Version",
            false,
            null,
        )
}

/** Bind the confirmation to the resolved host, including when no panel has opened yet. */
internal fun requestOpenCodeServerRestart(project: Project) {
    if (project.isDisposed) return
    val registry = OpenCodeServerBackendRegistry.getInstance()
    val initial = registry.backendFor(project)
    val settings = OpenCodeSettingsState.getInstance()
    val backend =
        if (initial is SharedOpenCodeServerManager && settings.useSharedService == null) {
            val saved = OpenCodeProjectSettingsValues.saved(project)
            val executable = settings.executablePath()
            val shared = resolveHostSelection(null, executable)
            if (
                project.isDisposed ||
                    settings.useSharedService != null ||
                    executable != settings.executablePath() ||
                    saved != OpenCodeProjectSettingsValues.saved(project)
            )
                return
            val resolved = registry.backendFor(project)
            if (shared) resolved as? OpenCodeSharedServiceBackend ?: return
            else initial.takeIf { it === resolved } ?: return
        } else initial
    if (
        !backend.getLifecycleState().starting &&
            confirmOpenCodeServerRestart(project, backend) &&
            !project.isDisposed
    ) {
        OpenCodeProjectRuntime.getInstance(project).restart(backend)
    }
}

/**
 * Which servers an application-settings Apply restarts: the password reaches every server; an
 * executable or proxy change only the runtime that launches with it. Null: none.
 */
internal fun appRestartScope(
    passwordChanged: Boolean,
    hostChanged: Boolean,
    sandboxChanged: Boolean,
): OpenCodeRestartScope? =
    when {
        passwordChanged || (hostChanged && sandboxChanged) -> OpenCodeRestartScope.ALL
        hostChanged -> OpenCodeRestartScope.NATIVE
        sandboxChanged -> OpenCodeRestartScope.SBX
        else -> null
    }

internal fun OpenCodeRestartScope.covers(backendId: String): Boolean =
    when (this) {
        OpenCodeRestartScope.ALL -> true
        OpenCodeRestartScope.NATIVE -> OpenCodeServerBackend.isNative(backendId)
        OpenCodeRestartScope.SBX -> !OpenCodeServerBackend.isNative(backendId)
    }

/** Restarting in these states interrupts agent work or a start in progress. */
internal fun OpenCodeServerLifecycleState.isInterruptible(): Boolean =
    this == OpenCodeServerLifecycleState.RUNNING ||
        this == OpenCodeServerLifecycleState.STARTING ||
        this == OpenCodeServerLifecycleState.RESTARTING
