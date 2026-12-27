package de.moritzf.opencodewebpanel.settings

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartup
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend
import de.moritzf.opencodewebpanel.server.SbxExposure
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecInspection
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecSnapshot
import de.moritzf.opencodewebpanel.server.SbxOpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.SbxSandboxAction
import de.moritzf.opencodewebpanel.server.SbxSandboxRecord
import de.moritzf.opencodewebpanel.server.SbxSandboxRecordStore
import de.moritzf.opencodewebpanel.server.SbxSandboxTarget
import de.moritzf.opencodewebpanel.server.SbxSessionStore
import de.moritzf.opencodewebpanel.ui.sandboxSessionRetentionSummary
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Filesystem and runtime side effects of Apply. The configurable owns form binding and dialogs. */
internal class OpenCodeProjectSettingsApplier(
    private val project: Project,
    private val intellijMcpStatus: () -> IntellijMcpServerStartupStatus =
        IntellijMcpServerStartup::currentStatus,
) {
    data class Prepared(
        val plan: OpenCodeProjectSettingsApplyPlan,
        val destination: SbxLaunchSpecSnapshot,
        val saved: OpenCodeProjectSettingsValues,
        val workingDirectory: Path,
        val backend: OpenCodeServerBackend,
        val serverState: OpenCodeServerLifecycleState,
        val sandbox: SbxSandboxRecord?,
        val exposure: SbxExposure,
        val exposureUnacknowledged: Boolean,
    )

    fun read(directory: String?): SbxLaunchSpecSnapshot? {
        if (directory.isNullOrBlank() || buildingSearchIndex()) return null
        return project.withSettingsProgress("Loading OpenCode Project Settings") {
            SbxLaunchSpecSnapshot.read(directory)
        }
    }

    fun prepare(
        values: OpenCodeProjectSettingsValues,
        spec: SbxLaunchSpec,
        destination: SbxLaunchSpecSnapshot,
        saved: OpenCodeProjectSettingsValues,
    ): Prepared =
        project.withSettingsProgress("Checking OpenCode Project Settings", cancellable = true) {
            prepareOnWorker(values, spec, destination, saved)
        }

    private fun prepareOnWorker(
        values: OpenCodeProjectSettingsValues,
        proposed: SbxLaunchSpec,
        destination: SbxLaunchSpecSnapshot,
        saved: OpenCodeProjectSettingsValues,
    ): Prepared {
        if (
            project.isDisposed ||
                proposed.canonicalDirectory != destination.directory ||
                saved != OpenCodeProjectSettingsValues.saved(project) ||
                SbxLaunchSpecSnapshot.read(values.effectiveDirectory) != destination
        )
            throw changed()
        destination.routingProblem(project, values.effectiveDirectory)?.let {
            throw ConfigurationException(it)
        }
        val inspection = destination.inspection
        if (inspection is SbxLaunchSpecInspection.Invalid && inspection.revision == null) {
            throw ConfigurationException(
                "${inspection.reason} Check ${inspection.path} and reset this page.",
            )
        }
        val baseline = saved.baseline(destination)
        val spec = proposed.adoptStoredName(baseline)
        try {
            SbxLaunchSpec.projectYaml(spec, inspection) ?: throw changed()
        } catch (_: IOException) {
            throw changed()
        } catch (error: IllegalArgumentException) {
            throw ConfigurationException(error.message ?: "Check the sandbox settings.")
        }
        val workingDirectory = runCatching {
            OpenCodeHostPaths.workingDirectory(
                Path.of(destination.directory),
                spec.workingDirectory,
            )
        }
            .getOrNull()
        if (workingDirectory == null) {
            throw ConfigurationException(
                "OpenCode working directory must be an existing folder inside the mounted repository.",
            )
        }
        val store = SbxSandboxRecordStore.getInstance()
        val record = store.recordFor(destination.directory)
        val exposure =
            try {
                if (spec.useSandbox)
                    SbxExposure.of(
                        spec,
                        spec.canonicalDirectory,
                        activeStore = record?.let { SbxSessionStore.installed(it) },
                        mcpStatus = intellijMcpStatus,
                    )
                else SbxExposure(emptyList(), "")
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (error: Exception) {
                throw ConfigurationException(
                    "Could not verify sandbox kit contents or mounts: ${error.message}",
                )
            }
        val oldDirectory = saved.effectiveDirectory
        val registry = OpenCodeServerBackendRegistry.getInstance()
        val backend = registry.backendFor(project)
        val plan =
            OpenCodeProjectSettingsApplyPlan.build(
                values = values,
                spec = spec,
                baselineSpec = baseline,
                canonicalOldDirectory =
                    registry.pinnedDirectory(project, oldDirectory) ?: oldDirectory,
                oldUsesSandbox = backend is SbxOpenCodeServerBackend,
                hasVm = record != null,
                historyNote = sandboxSessionRetentionSummary(record, spec),
            )
        return Prepared(
            plan,
            destination,
            saved,
            workingDirectory,
            backend,
            backend.getLifecycleState(),
            record,
            exposure,
            !store.isExposureAcknowledged(destination.directory, exposure.fingerprint),
        )
    }

    fun apply(prepared: Prepared): SbxLaunchSpecSnapshot {
        val plan = prepared.plan
        val registry = OpenCodeServerBackendRegistry.getInstance()
        val (saved, backend) =
            project.withSettingsProgress("Saving OpenCode Project Settings") {
                // Confirmation and command approval can keep the form open across external edits.
                if (
                    prepareOnWorker(plan.values, plan.spec, prepared.destination, prepared.saved) !=
                        prepared
                )
                    throw changed()
                if (SbxLaunchSpec.persist(plan.spec, prepared.destination.inspection) == null) {
                    if (
                        SbxLaunchSpecSnapshot.read(plan.values.effectiveDirectory) !=
                            prepared.destination
                    )
                        throw changed()
                    throw ConfigurationException(
                        "Could not save ${SbxLaunchSpec.PROJECT_SPEC_NAME}. Check the project directory permissions and IDE log.",
                    )
                }
                val written =
                    SbxLaunchSpecSnapshot.read(plan.values.effectiveDirectory)?.takeIf {
                        it.spec == plan.spec
                    } ?: throw changed()
                written to registry.backendForCanonicalDirectory(written.directory)
            }
        if (project.isDisposed || OpenCodeProjectSettingsValues.saved(project) != prepared.saved)
            throw changed()
        // The registry now selects the new runtime. Stop the one captured before saving.
        val oldBackend = prepared.backend
        val sandbox =
            if (
                backend is SbxOpenCodeServerBackend &&
                    prepared.sandbox != null &&
                    saved.spec?.useSandbox == true
            )
                SbxSandboxTarget(backend, saved, prepared.sandbox)
            else null
        if (plan.spec.useSandbox) {
            SbxSandboxRecordStore.getInstance()
                .acknowledgeExposure(plan.spec.canonicalDirectory, prepared.exposure.fingerprint)
        }
        plan.values.saveTo(OpenCodeProjectSettingsState.getInstance(project))
        registry.rememberSelection(
            project,
            checkNotNull(plan.values.effectiveDirectory),
            saved.directory,
        )
        val modality = ModalityState.defaultModalityState()
        fun onUi(action: () -> Unit) {
            ApplicationManager.getApplication()
                .invokeLater(
                    { if (!project.isDisposed) action() },
                    modality,
                )
        }
        fun afterStop(recreate: Boolean) {
            // Stopping the previous VM may take a minute. Never redirect a reviewed operation
            // to whatever directory or sandbox is selected when that worker finishes.
            ApplicationManager.getApplication().executeOnPooledThread {
                if (project.isDisposed) return@executeOnPooledThread
                val unchanged =
                    SbxLaunchSpecSnapshot.read(plan.values.effectiveDirectory) == saved &&
                        registry.backendFor(project) === backend
                onUi {
                    if (OpenCodeProjectSettingsValues.saved(project) != plan.values) return@onUi
                    if (
                        unchanged &&
                            registry.backendFor(project) === backend &&
                            (!plan.spec.useSandbox ||
                                SbxSandboxRecordStore.getInstance().recordFor(saved.directory) ==
                                    prepared.sandbox)
                    ) {
                        if (!recreate) {
                            OpenCodeProjectRuntime.getInstance(project).restart(backend)
                            return@onUi
                        }
                        if (
                            sandbox != null &&
                                submitOpenCodeSandboxAction(
                                    project,
                                    sandbox,
                                    SbxSandboxAction.RESET,
                                    plan.backendChanged,
                                )
                        )
                            return@onUi
                    }
                    warnOpenCodeProjectSettings(
                        project,
                        "OpenCode settings saved",
                        "The server, project file or sandbox changed before OpenCode could restart. Review This Project and try again.",
                    )
                }
            }
        }
        val shared =
            plan.backendChanged &&
                ProjectManager.getInstance().openProjects.any { other ->
                    other !== project &&
                        !other.isDisposed &&
                        registry.backendFor(other) === oldBackend
                }
        if (plan.backendChanged && oldBackend is OpenCodeSharedServiceBackend) {
            oldBackend.release(project)
        }
        plan.applyRuntime(
            leavingSharedBackend = shared,
            stop = oldBackend::stopServer,
            restart = { afterStop(recreate = false) },
            resetSandbox = { afterStop(recreate = true) },
            applyLive = {
                if (sandbox != null && sandbox.backend === oldBackend) {
                    sandbox.backend.applyLiveSettings(project, sandbox) { error ->
                        if (error == null) return@applyLiveSettings
                        onUi {
                            if (
                                OpenCodeProjectSettingsValues.saved(project) != plan.values ||
                                    registry.backendFor(project) !== oldBackend
                            )
                                return@onUi
                            warnOpenCodeProjectSettings(project, "Check sandbox settings", error)
                        }
                    }
                }
            },
        )
        return saved
    }

    private fun changed() =
        ConfigurationException(
            "The OpenCode project directory, settings or sandbox changed. Reset this page and review the current values before applying.",
        )
}

/** The path selected in Settings and the physical folder whose settings the form displays. */
internal data class OpenCodeSettingsWorkspace(val selected: String, val root: Path) {
    fun isCurrent() =
        try {
            Path.of(selected).toRealPath() == root && Files.isDirectory(root)
        } catch (_: IOException) {
            false
        } catch (_: java.nio.file.InvalidPathException) {
            false
        }

    fun checkCurrent() {
        if (!isCurrent())
            throw ConfigurationException(
                "The OpenCode directory changed. Reset this page and check the directory.",
            )
    }
}

/** Only a selection already in use by this project can disagree with the loaded folder. */
internal fun SbxLaunchSpecSnapshot.routingProblem(project: Project, selected: String?): String? {
    val pinned = OpenCodeServerBackendRegistry.getInstance().pinnedDirectory(project, selected)
    if (pinned == null || pinned == directory) return null
    return if (selected == directory)
        "The OpenCode directory link changed. Reopen the project to use this folder: $directory"
    else
        "The OpenCode directory link changed. Select Custom directory and use this path: $directory"
}

/** Keep Settings modal while disk work runs off the EDT. Capture form values before calling. */
internal fun <T> Project.withSettingsProgress(
    title: String,
    cancellable: Boolean = false,
    action: () -> T,
): T {
    if (!ApplicationManager.getApplication().isDispatchThread) return action()
    return runWithModalProgressBlocking(
        ModalTaskOwner.project(this),
        title,
        if (cancellable) TaskCancellation.cancellable() else TaskCancellation.nonCancellable(),
    ) {
        withContext(Dispatchers.IO) { action() }
    }
}

internal fun warnOpenCodeProjectSettings(project: Project, title: String, message: String) {
    Notification(
            OpenCodeServerProtocol.NOTIFICATION_GROUP_ID,
            title,
            StringUtil.escapeXmlEntities(message).replace("\n", "<br>"),
            NotificationType.WARNING,
        )
        .addAction(
            NotificationAction.createSimpleExpiring("Open project settings") {
                if (!project.isDisposed)
                    ShowSettingsUtil.getInstance()
                        .showSettingsDialog(
                            project,
                            OpenCodeProjectSettingsConfigurable::class.java,
                        )
            },
        )
        .notify(project)
}
