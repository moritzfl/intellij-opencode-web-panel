package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult.Failure
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.server.OpenCodeCommandSources
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand

/**
 * Trust boundary for explicit project commands; OpenCode owns command loading and source
 * precedence.
 */
internal object OpenCodeCustomCommandService {
    fun send(
        target: OpenCodePromptTarget,
        command: ApprovedCustomCommand,
        arguments: String,
        approvals: OpenCodeCustomCommandApprovalStore,
        sources: OpenCodeCommandSources,
        shellConfirmed: Boolean = false,
        stillCurrent: () -> Boolean,
    ): OpenCodeCustomCommandSendResult {
        val approval = command.approval
        val commandName = approval.name
        val directory = target.hostIdentity.toString()
        val locationKey = OpenCodeCustomCommandSource.locationKey(directory)
        fun audit(
            result: OpenCodeCustomCommandSendResult,
            reviewed: OpenCodeCustomCommandApproval? = approval,
        ): OpenCodeCustomCommandSendResult {
            if (locationKey != null && OpenCodeCustomCommandSource.validName(commandName)) {
                approvals.recordAudit(reviewed, locationKey, commandName, result)
            }
            return result
        }
        if (
            !stillCurrent() ||
                target.backendId != sources.backendId ||
                target.connection != sources.connection ||
                target.hostIdentity != sources.directory
        ) {
            return audit(Failure.WORKSPACE_CHANGED)
        }
        if (
            locationKey == null ||
                approval.locationKey != locationKey ||
                !OpenCodeCustomCommandSource.validName(commandName) ||
                !OpenCodeSessionCommand.validArguments(arguments)
        ) {
            return audit(Failure.INVALID_REQUEST, reviewed = null)
        }
        fun verifySource(source: OpenCodeCustomCommand?): Failure? {
            return when {
                source?.origin != command.origin || source.fingerprint != approval.fingerprint ->
                    Failure.SOURCE_CHANGED
                !source.presentation.visibleIn(command.context) -> Failure.WORKSPACE_CHANGED
                !shellConfirmed && source.shell.requiresConfirmation(arguments) ->
                    Failure.INVALID_REQUEST
                else -> null
            }
        }

        // An edited Markdown file or a revoked approval needs no server round trip. JSON
        // definitions come from the server and are checked with the effective source order.
        val preflight =
            when {
                !approvals.isApproved(approval) -> Failure.APPROVAL_REQUIRED
                command.origin.markdown ->
                    verifySource(sources.rereadMarkdown(commandName, command.origin))
                else -> null
            }
        val result =
            preflight
                ?: OpenCodeSessionCommand.send(
                    sources,
                    target.sessionID,
                    target.directory,
                    commandName,
                    arguments,
                    stillCurrent,
                    { approvals.isApproved(approval) },
                    ::verifySource,
                    shellConfirmed,
                    target::sameDirectory,
                )
        return audit(result)
    }
}
