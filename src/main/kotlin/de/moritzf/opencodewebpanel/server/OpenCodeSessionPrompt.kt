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

/** Explicit prompts and automatic continuations must write to the panel's own message store. */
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
        if (!OpenCodeSessionApi.verifiedLocation(connection, info, directory, sameDirectory)) {
            return OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED
        }
        // A route, Location, project, or server generation change invalidates the captured target.
        if (!stillCurrent()) return OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED

        val submitted = post(connection, auth, sessionID, directory, prompt, resume = false)
        return if (submitted is OpenCodeProtocolResult.Success) {
            OpenCodeSessionPromptResult.Sent
        } else {
            OpenCodeSessionPromptResult.Failure.PROMPT_NOT_CONFIRMED
        }
    }

    /** Recovery verifies ownership and claims the interrupted turn immediately before this call. */
    fun continueInterrupted(
        connection: OpenCodeServerConnection,
        auth: String,
        sessionID: String,
        directory: String,
    ): OpenCodeProtocolResult<Unit> {
        if (connection.wireProtocol == OpenCodeWireProtocol.UNKNOWN)
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        if (
            !OpenCodeApiContract.isSessionId(sessionID) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory)
        )
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        return post(connection, auth, sessionID, directory, "Continue", resume = true)
    }

    private fun post(
        connection: OpenCodeServerConnection,
        auth: String,
        sessionID: String,
        directory: String,
        prompt: String,
        resume: Boolean,
    ): OpenCodeProtocolResult<Unit> {
        val cli = OpenCodeApiContract.usesCliHttpApi(connection.wireProtocol)
        val root = OpenCodeApiContract.buildServerRootUrl(connection.url)
        val url =
            if (cli) "$root/api/session/$sessionID/prompt"
            else
                "$root/session/$sessionID/prompt_async?directory=" +
                    URLEncoder.encode(directory, StandardCharsets.UTF_8)
        val body =
            JsonObject().apply {
                if (cli) {
                    addProperty("text", prompt)
                    if (resume) addProperty("resume", true)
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
        return OpenCodeHttpTransport.httpPostResult(
            url,
            auth,
            body.toString(),
            TIMEOUT_MILLIS,
            TIMEOUT_MILLIS,
        )
    }
}
