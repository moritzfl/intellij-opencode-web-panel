package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject

internal sealed interface OpenCodeSessionCommandResult {
    data object Sent : OpenCodeSessionCommandResult

    enum class Failure : OpenCodeSessionCommandResult {
        INVALID_REQUEST,
        UNSUPPORTED_SERVER,
        WORKSPACE_CHANGED,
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
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeSessionCommandResult {
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) {
            return OpenCodeSessionCommandResult.Failure.UNSUPPORTED_SERVER
        }
        if (
            !OpenCodeApiContract.isSessionId(sessionID) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                commandName.isBlank() ||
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
        if (
            info == null ||
                !sameDirectory(info.directory.orEmpty(), directory) ||
                info.projectID.isNullOrBlank() ||
                info.projectID == "global" ||
                (connection.locationDirectory == null ||
                    !sameDirectory(info.directory!!, connection.locationDirectory)) ||
                (connection.projectID != null && info.projectID != connection.projectID)
        ) {
            return OpenCodeSessionCommandResult.Failure.SESSION_NOT_VERIFIED
        }
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED
        when (commandRegistration(connection, auth, directory, commandName, sameDirectory)) {
            CommandRegistration.AVAILABLE -> Unit
            CommandRegistration.NOT_FOUND ->
                return OpenCodeSessionCommandResult.Failure.COMMAND_NOT_REGISTERED
            CommandRegistration.CHECK_FAILED ->
                return OpenCodeSessionCommandResult.Failure.COMMAND_CHECK_FAILED
        }
        if (!stillCurrent()) return OpenCodeSessionCommandResult.Failure.WORKSPACE_CHANGED

        val body =
            JsonObject().apply {
                addProperty("name", commandName)
                addProperty("text", arguments)
            }
        val submitted =
            OpenCodeHttpTransport.httpPostResult(
                "${OpenCodeApiContract.buildServerRootUrl(connection.url)}/api/session/$sessionID/command",
                auth,
                body.toString(),
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
            )
        return if (submitted is OpenCodeProtocolResult.Success) {
            OpenCodeSessionCommandResult.Sent
        } else {
            OpenCodeSessionCommandResult.Failure.PROMPT_NOT_CONFIRMED
        }
    }

    private enum class CommandRegistration {
        AVAILABLE,
        NOT_FOUND,
        CHECK_FAILED,
    }

    private fun commandRegistration(
        connection: OpenCodeServerConnection,
        auth: String,
        directory: String,
        commandName: String,
        sameDirectory: (String, String) -> Boolean,
    ): CommandRegistration {
        val url =
            "${OpenCodeApiContract.buildServerRootUrl(connection.url)}/api/command?" +
                OpenCodeApiContract.locationQuery(directory)
        val body =
            OpenCodeHttpTransport.httpGet(
                url,
                auth,
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
            ) ?: return CommandRegistration.CHECK_FAILED
        val root = parseJsonObject(body) ?: return CommandRegistration.CHECK_FAILED
        val responseDirectory =
            root.objectMember("location")?.stringMember("directory")
                ?: return CommandRegistration.CHECK_FAILED
        if (!sameDirectory(responseDirectory, directory)) return CommandRegistration.CHECK_FAILED
        val commands =
            root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return CommandRegistration.CHECK_FAILED
        return if (
            commands.any { it.isJsonObject && it.asJsonObject.stringMember("name") == commandName }
        ) {
            CommandRegistration.AVAILABLE
        } else {
            CommandRegistration.NOT_FOUND
        }
    }
}
