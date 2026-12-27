package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.configuration.OpenCodePortMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.SbxApplyEffect
import de.moritzf.opencodewebpanel.server.SbxApplyPreview
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecInspection
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecSnapshot

internal data class OpenCodeProjectSettingsValues(
    val directoryMode: OpenCodeProjectDirectoryMode,
    val customDirectory: String,
    val effectiveDirectory: String?,
    val portMode: OpenCodePortMode,
    val fixedPort: Int,
) {
    fun saveTo(settings: OpenCodeProjectSettingsState) {
        settings.projectDirectoryMode = directoryMode.name
        settings.openCodeProjectDirectory = customDirectory
        settings.portMode = portMode.name
        settings.fixedPort = fixedPort
    }

    /** A project file owns the port. Only a missing file falls back to the project's XML. */
    fun baseline(destination: SbxLaunchSpecSnapshot): SbxLaunchSpec =
        destination.spec
            ?: SbxLaunchSpec.defaults(
                    destination.directory,
                    fixedPort.takeIf { portMode == OpenCodePortMode.FIXED },
                )
                .copy(useSandbox = destination.inspection is SbxLaunchSpecInspection.Invalid)

    companion object {
        fun saved(project: Project): OpenCodeProjectSettingsValues {
            val settings = OpenCodeProjectSettingsState.getInstance(project)
            return OpenCodeProjectSettingsValues(
                settings.projectDirectoryModeValue(),
                settings.openCodeProjectDirectory,
                settings.effectiveProjectDirectory(project.basePath),
                settings.portModeValue(),
                settings.fixedPort,
            )
        }
    }
}

/** Immutable decision made before confirmation or persistence; no Swing or backend access. */
internal data class OpenCodeProjectSettingsApplyPlan(
    val values: OpenCodeProjectSettingsValues,
    val spec: SbxLaunchSpec,
    val preview: SbxApplyPreview,
    val backendChanged: Boolean,
) {
    val recreate: Boolean
        get() = spec.useSandbox && preview.effect == SbxApplyEffect.RECREATE

    val requiresStop: Boolean
        get() = backendChanged || preview.effect >= SbxApplyEffect.RESTART

    /**
     * Ask only when Apply costs something: it recreates the VM, interrupts a server or a start in
     * progress, starts a server the user stopped, or grants the sandbox access the user has not
     * acknowledged. Retrying a failed server and live or deferred changes need no prompt; the page
     * shows what waits for Reset.
     */
    fun needsConfirmation(
        serverState: OpenCodeServerLifecycleState,
        exposureUnacknowledged: Boolean,
    ): Boolean =
        exposureUnacknowledged ||
            recreate ||
            (requiresStop && serverState != OpenCodeServerLifecycleState.FAILED)

    /** Stop completion, not STOPPED publication, releases a fixed port for the next backend. */
    fun applyRuntime(
        leavingSharedBackend: Boolean,
        stop: (() -> Unit) -> Unit,
        restart: () -> Unit,
        resetSandbox: () -> Unit,
        applyLive: () -> Unit,
    ) {
        val afterStop = if (recreate) resetSandbox else restart
        when {
            requiresStop && !leavingSharedBackend -> stop(afterStop)
            requiresStop -> afterStop()
            preview.effect == SbxApplyEffect.LIVE -> applyLive()
        }
    }

    companion object {
        fun build(
            values: OpenCodeProjectSettingsValues,
            spec: SbxLaunchSpec,
            baselineSpec: SbxLaunchSpec,
            canonicalOldDirectory: String?,
            oldUsesSandbox: Boolean,
            hasVm: Boolean,
            historyNote: String,
        ): OpenCodeProjectSettingsApplyPlan =
            OpenCodeProjectSettingsApplyPlan(
                values,
                spec,
                SbxApplyPreview.build(
                    directory = spec.canonicalDirectory,
                    oldSpec = baselineSpec,
                    newSpec = spec,
                    directoryChanged =
                        canonicalOldDirectory != null &&
                            canonicalOldDirectory != spec.canonicalDirectory,
                    portChanged = baselineSpec.hostPort != spec.hostPort,
                    historyNote = historyNote,
                    hasVm = hasVm,
                ),
                // Canonical: another spelling of the same folder is not a switch.
                backendChanged =
                    canonicalOldDirectory != spec.canonicalDirectory ||
                        oldUsesSandbox != spec.useSandbox,
            )
    }
}
