package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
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

    fun send(
        connection: OpenCodeServerConnection,
        sessionID: String,
        directory: String,
        commandName: String,
        arguments: String,
        stillCurrent: () -> Boolean,
        verifySource: (String?) -> OpenCodeSessionCommandResult.Failure?,
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeSessionCommandResult {
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) {
            return OpenCodeSessionCommandResult.Failure.UNSUPPORTED_SERVER
        }
        if (
            !OpenCodeApiContract.isSessionId(sessionID) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                !OpenCodeCustomCommandSource.validName(commandName) ||
                arguments.length > MAX_ARGUMENT_CHARS
        ) {
            return OpenCodeSessionCommandResult.Failure.INVALID_REQUEST
        }
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
        val info =
            OpenCodeSessionApi.fetchSessionInfo(
                connection.url,
                auth,
                directory,
                sessionID,
                connectTimeoutMillis = TIMEOUT_MILLIS,
                readTimeoutMillis = TIMEOUT_MILLIS,
                wireProtocol = connection.wireProtocol,
            )
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
        if (!OpenCodeSessionApi.verifiedLocation(connection, info, directory, sameDirectory)) {
            return OpenCodeSessionCommandResult.Failure.SESSION_NOT_VERIFIED
        }
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
        val registered =
            OpenCodeCommandApi.registered(connection)
                ?: return OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED
        if (commandName !in registered)
            return OpenCodeSessionCommandResult.Failure.COMMAND_NOT_REGISTERED
        val body =
            JsonObject()
                .apply {
                    addProperty("name", commandName)
                    addProperty("text", arguments)
                }
                .toString()
        // Recheck the winning definition, approval and live panel after the registry reply.
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
        verifySource(registered[commandName])?.let {
            return it
        }
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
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
