package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource

internal sealed interface OpenCodeSessionCommandResult {
    data object Sent : OpenCodeSessionCommandResult

    enum class Failure : OpenCodeSessionCommandResult {
        INVALID_REQUEST,
        UNSUPPORTED_SERVER,
        WORKSPACE_CHANGED,
        SOURCE_CHANGED,
        APPROVAL_REQUIRED,
        SESSION_NOT_VERIFIED,
        COMMAND_NOT_REGISTERED,
        COMMAND_CHECK_FAILED,
        PROMPT_NOT_CONFIRMED,
    }
}

/**
 * Sends one command after verifying the captured session and OpenCode's exact-Location registry.
 */
internal object OpenCodeSessionCommand {
    private const val TIMEOUT_MILLIS = 5_000
    const val MAX_ARGUMENT_CHARS = 100_000

    /**
     * A reviewed template can execute a shell block. Pasted or selected arguments cannot add one.
     */
    fun validArguments(arguments: String): Boolean =
        arguments.length <= MAX_ARGUMENT_CHARS && '\u0000' !in arguments && "!`" !in arguments

    fun send(
        sources: OpenCodeCommandSources,
        sessionID: String,
        directory: String,
        commandName: String,
        arguments: String,
        stillCurrent: () -> Boolean,
        isApproved: () -> Boolean,
        verifySource: (OpenCodeCustomCommand) -> OpenCodeSessionCommandResult.Failure?,
        shellConfirmed: Boolean = false,
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeSessionCommandResult {
        val connection = sources.connection
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) {
            return OpenCodeSessionCommandResult.Failure.UNSUPPORTED_SERVER
        }
        if (
            !OpenCodeApiContract.isSessionId(sessionID) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                !OpenCodeCustomCommandSource.validName(commandName) ||
                !validArguments(arguments)
        ) {
            return OpenCodeSessionCommandResult.Failure.INVALID_REQUEST
        }
        fun invalidated(): OpenCodeSessionCommandResult.Failure? =
            when {
                !stillCurrent() -> OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
                !isApproved() -> OpenCodeSessionCommandResult.Failure.APPROVAL_REQUIRED
                else -> null
            }
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        fun verifiedProject() =
            OpenCodeSessionApi.fetchSessionInfo(
                    connection.url,
                    auth,
                    directory,
                    sessionID,
                    connectTimeoutMillis = TIMEOUT_MILLIS,
                    readTimeoutMillis = TIMEOUT_MILLIS,
                    wireProtocol = connection.wireProtocol,
                )
                ?.takeIf {
                    OpenCodeSessionApi.verifiedLocation(connection, it, directory, sameDirectory)
                }
                ?.projectID

        invalidated()?.let {
            return it
        }
        val projectID =
            verifiedProject() ?: return OpenCodeSessionCommandResult.Failure.SESSION_NOT_VERIFIED
        invalidated()?.let {
            return it
        }
        val registered =
            OpenCodeCommandApi.registered(connection)
                ?: return OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED
        if (commandName !in registered)
            return OpenCodeSessionCommandResult.Failure.COMMAND_NOT_REGISTERED
        invalidated()?.let {
            return it
        }
        val readSource =
            sources.prepareRegistered(commandName, registered[commandName])
                ?: return OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED
        val body =
            JsonObject()
                .apply {
                    addProperty("name", commandName)
                    addProperty("text", arguments)
                }
                .toString()
        // The command endpoint follows the session's current Location. A move during either
        // registry read can precede its event, even when the displayed URL never changes.
        invalidated()?.let {
            return it
        }
        if (verifiedProject() != projectID) {
            return OpenCodeSessionCommandResult.Failure.SESSION_NOT_VERIFIED
        }
        invalidated()?.let {
            return it
        }
        val source = readSource() ?: return OpenCodeSessionCommandResult.Failure.SOURCE_CHANGED
        verifySource(source)?.let {
            return it
        }
        if (!shellConfirmed && source.shell.requiresConfirmation(arguments))
            return OpenCodeSessionCommandResult.Failure.INVALID_REQUEST
        invalidated()?.let {
            return it
        }
        val submitted =
            OpenCodeHttpTransport.httpPostResult(
                "${OpenCodeApiContract.buildServerRootUrl(connection.url)}/api/session/$sessionID/command",
                auth,
                body,
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
            )
        return if (submitted is OpenCodeProtocolResult.Success) {
            OpenCodeSessionCommandResult.Sent
        } else {
            OpenCodeSessionCommandResult.Failure.PROMPT_NOT_CONFIRMED
        }
    }
}
