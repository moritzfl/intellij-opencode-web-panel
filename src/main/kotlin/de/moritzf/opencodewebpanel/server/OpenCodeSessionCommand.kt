package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult.Failure
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource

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
        verifySource: (OpenCodeCustomCommand) -> Failure?,
        shellConfirmed: Boolean = false,
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeCustomCommandSendResult {
        val connection = sources.connection
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) {
            return Failure.UNSUPPORTED_SERVER
        }
        if (
            !OpenCodeApiContract.isSessionId(sessionID) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                !OpenCodeCustomCommandSource.validName(commandName) ||
                !validArguments(arguments)
        ) {
            return Failure.INVALID_REQUEST
        }
        fun invalidated(): Failure? =
            when {
                !stillCurrent() -> Failure.WORKSPACE_CHANGED
                !isApproved() -> Failure.APPROVAL_REQUIRED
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
        val projectID = verifiedProject() ?: return Failure.SESSION_NOT_VERIFIED
        invalidated()?.let {
            return it
        }
        val registered =
            OpenCodeCommandApi.registered(connection) ?: return Failure.COMMAND_CHECK_FAILED
        if (commandName !in registered) return Failure.NOT_DISCOVERED
        invalidated()?.let {
            return it
        }
        val readSource =
            sources.prepareRegistered(commandName, registered[commandName])
                ?: return Failure.COMMAND_CHECK_FAILED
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
            return Failure.SESSION_NOT_VERIFIED
        }
        invalidated()?.let {
            return it
        }
        val source = readSource() ?: return Failure.SOURCE_CHANGED
        verifySource(source)?.let {
            return it
        }
        if (!shellConfirmed && source.shell.requiresConfirmation(arguments))
            return Failure.INVALID_REQUEST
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
            OpenCodeCustomCommandSendResult.Sent
        } else {
            Failure.PROMPT_NOT_CONFIRMED
        }
    }
}
