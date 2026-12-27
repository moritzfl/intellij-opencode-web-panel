package de.moritzf.opencodewebpanel.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.SANDBOX_RECREATION_WARNING
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxExposure
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxOpenCodeVersion
import de.moritzf.opencodewebpanel.server.SbxSandboxAction
import de.moritzf.opencodewebpanel.server.SbxSandboxRecord
import de.moritzf.opencodewebpanel.server.SbxSandboxRecordStore
import de.moritzf.opencodewebpanel.server.SbxSandboxTarget
import de.moritzf.opencodewebpanel.server.isOpenCodeServerStopEnabled
import java.awt.Component

/**
 * Restarting interrupts work on this project's server, so a running server requires explicit
 * confirmation. Restarting a stopped or failed server loses nothing and proceeds without a prompt.
 */
internal fun confirmOpenCodeServerRestart(
    project: Project,
    backend: OpenCodeServerBackend,
): Boolean {
    if (!backend.ownsProcess || backend.getLifecycleState() != OpenCodeServerLifecycleState.RUNNING)
        return true
    return MessageDialogBuilder.yesNo(
            "Restart OpenCode Server",
            "Restarting interrupts OpenCode work in this project only.",
        )
        .yesText("Restart")
        .noText("Cancel")
        .icon(Messages.getWarningIcon())
        .ask(project)
}

/**
 * Application settings change how every server of a runtime starts, so Apply restarts the running
 * ones in all open projects. Nothing is running: no prompt.
 */
internal fun confirmOpenCodeServersRestart(
    parent: Component?,
    hostServers: Int,
    sandboxServers: Int,
    sharedService: Boolean,
): Boolean {
    val switching = sharedService && hostServers > 0
    val message =
        if (switching) {
            val sandbox =
                if (sandboxServers > 0)
                    " It also restarts Docker Sandbox servers ($sandboxServers)."
                else ""
            "Apply stops dedicated servers ($hostServers) and connects open Host CLI panels to the OpenCode service.$sandbox " +
                "This interrupts work on the affected servers. Conversations are kept."
        } else openCodeServersRestartMessage(hostServers, sandboxServers) ?: return true
    return MessageDialogBuilder.yesNo(
            if (switching) "Switch to Shared Service" else "Restart OpenCode Servers",
            message,
        )
        .yesText(if (switching) "Apply and Switch" else "Apply and Restart")
        .noText("Cancel")
        .icon(Messages.getWarningIcon())
        .ask(parent)
}

internal fun openCodeServersRestartMessage(hostServers: Int, sandboxServers: Int): String? {
    val total = hostServers + sandboxServers
    if (total <= 0) return null
    val runtimes =
        listOfNotNull(
                hostServers.takeIf { it > 0 }?.let { "$it Dedicated Server" },
                sandboxServers.takeIf { it > 0 }?.let { "$it Docker Sandbox" },
            )
            .joinToString(", ")
    val servers =
        if (total == 1) "the running OpenCode server" else "$total running OpenCode servers"
    return "Applying restarts $servers ($runtimes) in all open projects. " +
        "Agent work in progress is interrupted; conversations are kept."
}

internal fun confirmOpenCodeServerStop(project: Project?): Boolean {
    val state = OpenCodeServerBackendRegistry.getInstance().backendFor(project).getLifecycleState()
    if (!isOpenCodeServerStopEnabled(state)) return true
    val consequence =
        when (state) {
            OpenCodeServerLifecycleState.RUNNING ->
                "Stopping it interrupts OpenCode work in this project only."
            OpenCodeServerLifecycleState.RESTARTING ->
                "Stopping cancels the restart that is currently in progress."
            else -> "Stopping cancels the start that is currently in progress."
        }
    return MessageDialogBuilder.yesNo(
            "Stop OpenCode Server",
            consequence,
        )
        .yesText("Stop")
        .noText("Cancel")
        .icon(Messages.getWarningIcon())
        .ask(project)
}

internal fun confirmOpenCodeSandboxBinaryUpgrade(
    project: Project,
    target: SbxSandboxTarget,
): SbxSandboxAction? {
    if (!target.canUpgrade) return null
    val message =
        if (target.spec.openCodeVersion == SbxOpenCodeVersion.V2) {
            "This installs the latest OpenCode 2 release inside the existing sandbox with " +
                "OpenCode's own installer and restarts OpenCode. The VM and sessions stay. " +
                "Reset Sandbox later returns to Docker's OpenCode image. Needs sandbox network " +
                "access to opencode.ai and registry.npmjs.org, which Docker's OpenCode kit allows."
        } else {
            "This runs opencode upgrade inside the existing sandbox and restarts serve. " +
                "The VM and sessions stay. Needs sandbox network access."
        }
    val approved =
        MessageDialogBuilder.yesNo("Upgrade OpenCode in Sandbox", message)
            .yesText("Upgrade")
            .noText("Cancel")
            .icon(Messages.getInformationIcon())
            .ask(project)
    return SbxSandboxAction.UPGRADE.takeIf { approved }
}

private const val UPGRADE_IN_SANDBOX = "Upgrade in Sandbox"
private const val RESET_SANDBOX = "Reset Sandbox"

internal fun openCodeSandboxUpdateButtons(
    dockerImage: String?,
    pinnedImage: String?,
    cancel: String,
) =
    if (dockerImage != null && pinnedImage == null)
        arrayOf(UPGRADE_IN_SANDBOX, RESET_SANDBOX, cancel)
    else arrayOf(UPGRADE_IN_SANDBOX, cancel)

/**
 * A 2.x sandbox can install [latest] inside the VM, or be recreated from Docker's image when that
 * image ([dockerImage]) is newer than [installed]. The project can pin a Docker image; Reset
 * returns to it, so it is never offered as an update. Choosing Reset is the destructive
 * confirmation; the text states what is dropped. Null when cancelled.
 */
internal fun chooseOpenCodeSandboxUpdate(
    project: Project,
    target: SbxSandboxTarget,
    installed: String,
    latest: String,
    dockerImage: String?,
): SbxSandboxAction? {
    val pinnedImage = target.spec.openCodeImage?.let(SbxCli::openCodeImageLabel)
    val retention = sandboxSessionRetentionSummary(target.record, target.spec)
    val buttons = openCodeSandboxUpdateButtons(dockerImage, pinnedImage, Messages.getCancelButton())
    // Messages.showDialog rather than MessageDialogBuilder.Message, which is experimental API.
    val chosen =
        Messages.showDialog(
            project,
            openCodeSandboxUpdateMessage(installed, latest, dockerImage, retention, pinnedImage),
            "OpenCode Update",
            buttons,
            0,
            Messages.getInformationIcon(),
        )
    return when (buttons.getOrNull(chosen)) {
        UPGRADE_IN_SANDBOX -> SbxSandboxAction.UPGRADE
        RESET_SANDBOX -> SbxSandboxAction.RESET
        else -> null
    }
}

internal fun openCodeSandboxUpdateMessage(
    installed: String,
    latest: String,
    dockerImage: String?,
    retention: String,
    pinnedImage: String? = null,
): String {
    val upgrade =
        "$UPGRADE_IN_SANDBOX installs OpenCode $latest inside this VM with OpenCode's own " +
            "installer and restarts OpenCode. The VM and sessions stay; a later Reset Sandbox " +
            "returns to Docker's image."
    val reset =
        when {
            pinnedImage != null ->
                "This project pins Docker's OpenCode image to $pinnedImage, so Reset Sandbox " +
                    "would not update OpenCode."
            dockerImage != null ->
                "$RESET_SANDBOX recreates the VM from Docker's OpenCode image, which has " +
                    "OpenCode $dockerImage. $SANDBOX_RECREATION_WARNING $retention"
            else ->
                "Docker's OpenCode image has no newer release yet, so Reset Sandbox would not " +
                    "update OpenCode."
        }
    return "OpenCode $latest is available. This sandbox runs $installed.\n\n$upgrade\n\n$reset"
}

internal fun confirmOpenCodeSandboxExposure(project: Project?, exposure: SbxExposure): Boolean {
    return Messages.showDialog(
        project,
        exposure.reviewMessage() +
            "\n\nAllow access only if you trust this project's opencode-sbx.yaml. You’ll be asked again when access changes.",
        "Allow Sandbox Access",
        arrayOf("Allow and Start", Messages.getCancelButton()),
        1,
        Messages.getWarningIcon(),
    ) == 0
}

internal fun confirmDiscardForeignSandbox(project: Project?, name: String): Boolean {
    // The existing VM was not created by this project. Enter must not approve its deletion.
    return Messages.showDialog(
        project,
        "Delete sandbox “$name” and create a new one for this project?\n\n" +
            "This stops any running work and permanently deletes sandbox-specific secrets, " +
            "conversations stored only in this VM and other VM-only data.",
        "Delete and Replace Sandbox",
        arrayOf("Delete and Replace", Messages.getCancelButton()),
        1,
        Messages.getWarningIcon(),
    ) == 0
}

internal fun confirmOpenCodeSandboxReset(
    project: Project,
    target: SbxSandboxTarget,
    reasons: List<String> = emptyList(),
): SbxSandboxAction? {
    val title = if (reasons.isEmpty()) RESET_SANDBOX else "Recreate Sandbox"
    val retention = sandboxSessionRetentionSummary(target.record, target.spec)
    val differences =
        if (reasons.isEmpty()) ""
        else
            "The sandbox differs from opencode-sbx.yaml:\n" +
                reasons.joinToString("\n") { "• $it" } +
                "\n\n"
    val confirmed =
        Messages.showDialog(
            project,
            differences +
                "Replace sandbox “${target.record.name}” using the saved settings for ${target.destination.directory}? " +
                "OpenCode will start at the version in Docker's selected image.\n\n" +
                "$SANDBOX_RECREATION_WARNING $retention Host CLI conversations are unaffected.",
            title,
            arrayOf(title, Messages.getCancelButton()),
            1,
            Messages.getWarningIcon(),
        ) == 0
    return SbxSandboxAction.RESET.takeIf { confirmed }
}

internal fun sandboxSessionRetentionSummary(canonicalDirectory: String): String =
    sandboxSessionRetentionSummary(
        SbxSandboxRecordStore.getInstance().recordFor(canonicalDirectory),
    )

internal fun sandboxSessionRetentionSummary(
    record: SbxSandboxRecord?,
    replacement: SbxLaunchSpec? = null,
): String {
    if (record == null) return "There is no plugin-owned sandbox yet."
    val persistHost = SbxCli.sandboxPersistDataHome(record.name)
    val renaming = replacement != null && replacement.name != record.name
    val retention =
        when (SbxCli.recordHasPersistMount(record, persistHost)) {
            true ->
                when {
                    replacement == null ->
                        "Conversations and sign-ins saved on this computer are kept. Reset deletes any stored only in the VM."
                    !replacement.persistSandboxSessions ->
                        "Conversations and sign-ins stay in $persistHost. New conversations and sign-ins are stored only in the new VM."
                    renaming ->
                        "Conversations and sign-ins stay in $persistHost. The new VM uses a different folder: ${SbxCli.sandboxPersistDataHome(replacement.name)}."
                    else ->
                        "The new VM reuses conversations and sign-ins saved on this computer. Reset deletes any stored only in the VM."
                }
            false -> "This VM's conversations and sign-ins will be deleted."
            null ->
                "Conversation storage is unknown. Conversations stored only in the VM will be deleted."
        }
    return if (renaming) "Reset replaces “${record.name}” with “${replacement.name}”. $retention"
    else retention
}
