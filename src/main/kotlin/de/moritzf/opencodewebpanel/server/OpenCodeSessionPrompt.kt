package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal sealed interface OpenCodeSessionPromptResult {
    data object Sent : OpenCodeSessionPromptResult

    enum class Failure : OpenCodeSessionPromptResult {
        INVALID_REQUEST,
        UNSUPPORTED_SERVER,
        WORKSPACE_CHANGED,
        SESSION_NOT_VERIFIED,
        PROMPT_NOT_CONFIRMED,
    }
}

/** Sends one explicit prompt only after re-verifying the displayed session and its Location. */
internal object OpenCodeSessionPrompt {
    const val MAX_PROMPT_CHARS = 100_000
    private const val TIMEOUT_MILLIS = 5_000

    fun send(
        connection: OpenCodeServerConnection,
        auth: String,
        sessionID: String,
        directory: String,
        prompt: String,
        stillCurrent: () -> Boolean,
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeSessionPromptResult {
        val cli = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        if (
            !cli &&
                connection.wireProtocol != OpenCodeWireProtocol.V1_18 &&
                connection.wireProtocol != OpenCodeWireProtocol.V1_18_EMBEDDED_V2
        ) {
            return OpenCodeSessionPromptResult.Failure.UNSUPPORTED_SERVER
        }
        if (
            !OpenCodeApiContract.isSessionId(sessionID) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                prompt.isBlank() ||
                prompt.length > MAX_PROMPT_CHARS
        ) {
            return OpenCodeSessionPromptResult.Failure.INVALID_REQUEST
        }
        if (!stillCurrent()) return OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED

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
        if (!stillCurrent()) return OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED
        if (!verifiedLocation(connection, info, directory, cli, sameDirectory)) {
            return OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED
        }
        // A route, Location, project, or server generation change invalidates the captured target.
        if (!stillCurrent()) return OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED

        val root = OpenCodeApiContract.buildServerRootUrl(connection.url)
        val query = "?directory=" + URLEncoder.encode(directory, StandardCharsets.UTF_8)
        val body =
            JsonObject().apply {
                if (cli) {
                    addProperty("text", prompt)
                } else {
                    add(
                        "parts",
                        JsonArray().apply {
                            add(
                                JsonObject().apply {
                                    addProperty("type", "text")
                                    addProperty("text", prompt)
                                },
                            )
                        },
                    )
                }
            }
        val submitted =
            OpenCodeHttpTransport.httpPostResult(
                if (cli) "$root/api/session/$sessionID/prompt"
                else "$root/session/$sessionID/prompt_async$query",
                auth,
                body.toString(),
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
            )
        return if (submitted is OpenCodeProtocolResult.Success) {
            OpenCodeSessionPromptResult.Sent
        } else {
            OpenCodeSessionPromptResult.Failure.PROMPT_NOT_CONFIRMED
        }
    }

    private fun verifiedLocation(
        connection: OpenCodeServerConnection,
        info: OpenCodeSessionInfo?,
        directory: String,
        cli: Boolean,
        sameDirectory: (String, String) -> Boolean,
    ): Boolean {
        val sessionDirectory = info?.directory?.takeIf { it.isNotBlank() } ?: return false
        if (!sameDirectory(sessionDirectory, directory)) return false
        if (!cli) return true
        val connectionDirectory = connection.locationDirectory ?: return false
        if (!sameDirectory(sessionDirectory, connectionDirectory)) return false
        val projectID = info.projectID?.takeIf { it.isNotBlank() && it != "global" } ?: return false
        return connection.projectID.isNullOrBlank() || info.projectID == connection.projectID
    }
}
