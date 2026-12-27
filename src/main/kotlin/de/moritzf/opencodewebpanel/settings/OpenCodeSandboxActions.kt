package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.SbxLaunchSpecSnapshot
import de.moritzf.opencodewebpanel.server.SbxOpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.SbxSandboxAction
import de.moritzf.opencodewebpanel.server.SbxSandboxTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SANDBOX_CHANGED =
    "The project settings or sandbox changed. Review Docker Sandbox in This Project and try again."

/** Menu, Settings, startup recovery and update notices share one confirmation boundary. */
internal fun requestOpenCodeSandboxAction(
    project: Project,
    backend: SbxOpenCodeServerBackend,
    expected: SbxLaunchSpecSnapshot? = null,
    choose: (SbxSandboxTarget) -> SbxSandboxAction?,
) {
    if (project.isDisposed) return
    fun read() =
        runWithModalProgressBlocking(
            ModalTaskOwner.project(project),
            "Checking Docker Sandbox",
            TaskCancellation.cancellable(),
        ) {
            withContext(Dispatchers.IO) {
                if (OpenCodeServerBackendRegistry.getInstance().backendFor(project) === backend)
                    backend.managementTarget(project)
                else null
            }
        }
    val target = read()
    if (project.isDisposed) return
    if (target != null && (expected == null || target.destination == expected)) {
        val action = choose(target) ?: return
        if (project.isDisposed) return
        if (read() == target && submitOpenCodeSandboxAction(project, target, action)) return
    }
    if (!project.isDisposed)
        Messages.showWarningDialog(project, SANDBOX_CHANGED, "Docker Sandbox Changed")
}

/** Apply already confirmed its immutable plan. Both paths can lose the target on the worker. */
internal fun submitOpenCodeSandboxAction(
    project: Project,
    target: SbxSandboxTarget,
    action: SbxSandboxAction,
    backendChanged: Boolean = false,
): Boolean {
    if (project.isDisposed) return false
    return OpenCodeProjectRuntime.getInstance(project).performSandboxAction(
        target,
        action,
        backendChanged,
    ) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val title =
                when (action) {
                    SbxSandboxAction.RESET -> "Sandbox reset skipped"
                    SbxSandboxAction.UPGRADE -> "OpenCode upgrade skipped"
                }
            warnOpenCodeProjectSettings(project, title, SANDBOX_CHANGED)
        }
    }
}
