package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandAuditOutcome
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.server.OpenCodeCommandSources
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommandResult

internal sealed interface OpenCodeCustomCommandSendResult {
    data object Sent : OpenCodeCustomCommandSendResult

    enum class Failure : OpenCodeCustomCommandSendResult {
        NOT_DISCOVERED,
        SOURCE_CHANGED,
        APPROVAL_REQUIRED,
        WORKSPACE_CHANGED,
        INVALID_REQUEST,
        UNSUPPORTED_SERVER,
        SESSION_NOT_VERIFIED,
        PROMPT_NOT_CONFIRMED,
    }
}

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
        stillCurrent: () -> Boolean,
    ): OpenCodeCustomCommandSendResult {
        val approval = command.approval
        val commandName = approval.name
        val directory = target.hostIdentity.toString()
        val locationKey = OpenCodeCustomCommandSource.locationKey(directory)
        if (
            !stillCurrent() ||
                target.backendId != sources.backendId ||
                target.connection != sources.connection ||
                target.hostIdentity != sources.directory
        ) {
            return failure(
                approvals,
                locationKey,
                commandName,
                approval,
                OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED,
            )
        }
        if (
            locationKey == null ||
                approval.locationKey != locationKey ||
                !OpenCodeCustomCommandSource.validName(commandName) ||
                arguments.length > OpenCodeSessionCommand.MAX_ARGUMENT_CHARS
        ) {
            return failure(
                approvals,
                locationKey,
                commandName,
                null,
                OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST,
            )
        }
        fun verifySource(source: OpenCodeCustomCommand?): OpenCodeSessionCommandResult.Failure? {
            return when {
                source?.origin != command.origin || source.fingerprint != approval.fingerprint ->
                    OpenCodeSessionCommandResult.Failure.SOURCE_CHANGED
                !source.presentation.visibleIn(command.context) ->
                    OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
                !approvals.isApproved(approval) ->
                    OpenCodeSessionCommandResult.Failure.APPROVAL_REQUIRED
                else -> null
            }
        }

        // An edited Markdown file or a revoked approval needs no server round trip. JSON
        // definitions come from the server and are checked with the effective source order.
        val preflight =
            when {
                !approvals.isApproved(approval) ->
                    OpenCodeSessionCommandResult.Failure.APPROVAL_REQUIRED
                command.origin.markdown ->
                    verifySource(
                        OpenCodeCustomCommandSource.readMarkdown(commandName, command.origin),
                    )
                else -> null
            }
        val result =
            preflight
                ?: OpenCodeSessionCommand.send(
                    target.connection,
                    target.sessionID,
                    target.directory,
                    commandName,
                    arguments,
                    stillCurrent,
                    { description ->
                        if (!approvals.isApproved(approval))
                            OpenCodeSessionCommandResult.Failure.APPROVAL_REQUIRED
                        else verifySource(sources.readRegistered(commandName, description))
                    },
                    target::sameDirectory,
                )
        val outcome =
            when (result) {
                OpenCodeSessionCommandResult.Sent -> {
                    approvals.recordAudit(
                        approval,
                        locationKey,
                        commandName,
                        OpenCodeCustomCommandAuditOutcome.SENT,
                    )
                    return OpenCodeCustomCommandSendResult.Sent
                }
                OpenCodeSessionCommandResult.Failure.INVALID_REQUEST ->
                    OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST
                OpenCodeSessionCommandResult.Failure.UNSUPPORTED_SERVER,
                OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED ->
                    OpenCodeCustomCommandSendResult.Failure.UNSUPPORTED_SERVER
                OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED ->
                    OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED
                OpenCodeSessionCommandResult.Failure.SOURCE_CHANGED ->
                    OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED
                OpenCodeSessionCommandResult.Failure.APPROVAL_REQUIRED ->
                    OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED
                OpenCodeSessionCommandResult.Failure.SESSION_NOT_VERIFIED ->
                    OpenCodeCustomCommandSendResult.Failure.SESSION_NOT_VERIFIED
                OpenCodeSessionCommandResult.Failure.COMMAND_NOT_REGISTERED ->
                    OpenCodeCustomCommandSendResult.Failure.NOT_DISCOVERED
                OpenCodeSessionCommandResult.Failure.PROMPT_NOT_CONFIRMED ->
                    OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED
            }
        return failure(approvals, locationKey, commandName, approval, outcome)
    }

    private fun failure(
        approvals: OpenCodeCustomCommandApprovalStore,
        locationKey: String?,
        commandName: String,
        approval: OpenCodeCustomCommandApproval?,
        result: OpenCodeCustomCommandSendResult.Failure,
    ): OpenCodeCustomCommandSendResult.Failure {
        if (locationKey != null && OpenCodeCustomCommandSource.validName(commandName)) {
            approvals.recordAudit(
                approval,
                locationKey,
                commandName,
                OpenCodeCustomCommandAuditOutcome.valueOf(result.name),
            )
        }
        return result
    }
}
