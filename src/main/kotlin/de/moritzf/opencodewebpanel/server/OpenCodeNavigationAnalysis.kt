package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.util.text.SemVer
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal sealed interface OpenCodeNavigationAnalysisResult {
    data class Started(val sessionID: String) : OpenCodeNavigationAnalysisResult

    enum class Failure : OpenCodeNavigationAnalysisResult {
        UNSUPPORTED_SERVER,
        SHARING_NOT_DISABLED,
        WORKSPACE_CHANGED,
        SESSION_NOT_VERIFIED,
        PROMPT_NOT_CONFIRMED,
    }
}

/** Start one restricted, top-level conversation on the already-running project server. */
internal object OpenCodeNavigationAnalysis {
    const val TITLE = "OpenCode Web Panel: Navigation Diagnostics"
    private const val TIMEOUT_MILLIS = 5_000
    private const val RESPONSE_LIMIT = 16_384
    private val sharingRemovedInV1 = SemVer.parseFromText("1.19.6")!!

    fun start(
        connection: OpenCodeServerConnection,
        auth: String,
        directory: String,
        prompt: String,
        stillCurrent: () -> Boolean,
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeNavigationAnalysisResult {
        val cli = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        if (!cli && connection.wireProtocol != OpenCodeWireProtocol.V1_18) {
            return OpenCodeNavigationAnalysisResult.Failure.UNSUPPORTED_SERVER
        }
        if (!stillCurrent()) return OpenCodeNavigationAnalysisResult.Failure.WORKSPACE_CHANGED
        val root = OpenCodeApiContract.buildServerRootUrl(connection.url)
        val query = "?directory=" + URLEncoder.encode(directory, StandardCharsets.UTF_8)
        if (!cli && !hasDiscontinuedSharing(connection.version)) {
            // Older 1.x servers can auto-share a top-level session even via OPENCODE_AUTO_SHARE.
            // Only explicit `share: disabled` reliably blocks both the flag and config sharing.
            val config =
                OpenCodeHttpTransport.httpGet(
                        "$root/config$query",
                        auth,
                        TIMEOUT_MILLIS,
                        TIMEOUT_MILLIS,
                    )
                    ?.let(::parseJsonObject)
            if (config?.stringMember("share") != "disabled") {
                return OpenCodeNavigationAnalysisResult.Failure.SHARING_NOT_DISABLED
            }
        }
        if (!stillCurrent()) return OpenCodeNavigationAnalysisResult.Failure.WORKSPACE_CHANGED
        val permissionKey = if (cli) "permissions" else "permission"
        val rules = searchPermissions(cli)
        val createBody =
            JsonObject().apply {
                addProperty("title", TITLE)
                add(permissionKey, rules)
                if (cli) add("location", JsonObject().apply { addProperty("directory", directory) })
            }
        val path = if (cli) "$root/api/session" else "$root/session"
        val created =
            OpenCodeHttpTransport.httpPostJsonResponse(
                if (cli) path else path + query,
                auth,
                createBody.toString(),
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
                RESPONSE_LIMIT,
            )
        val response = (created as? OpenCodeProtocolResult.Success)?.value?.let(::parseJsonObject)
        val session = if (cli) response?.objectMember("data") else response
        val sessionID = session?.stringMember("id")?.takeIf(OpenCodeApiContract::isSessionId)
        val location =
            if (cli) session?.objectMember("location")?.stringMember("directory")
            else session?.stringMember("directory")
        if (
            session == null ||
                sessionID == null ||
                location == null ||
                !sameDirectory(location, directory) ||
                (cli &&
                    connection.projectID != null &&
                    session.stringMember("projectID") != connection.projectID) ||
                session.get(permissionKey) != rules ||
                session.get("share")?.isJsonNull == false ||
                session.get("parentID")?.isJsonNull == false ||
                session.stringMember("title") != TITLE
        ) {
            return OpenCodeNavigationAnalysisResult.Failure.SESSION_NOT_VERIFIED
        }
        // Never send onto a replacement server/port or after the project changes.
        if (!stillCurrent()) return OpenCodeNavigationAnalysisResult.Failure.WORKSPACE_CHANGED
        val promptBody =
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
                if (cli) "$path/$sessionID/prompt" else "$path/$sessionID/prompt_async$query",
                auth,
                promptBody.toString(),
                TIMEOUT_MILLIS,
                TIMEOUT_MILLIS,
            )
        return if (submitted is OpenCodeProtocolResult.Success) {
            OpenCodeNavigationAnalysisResult.Started(sessionID)
        } else {
            OpenCodeNavigationAnalysisResult.Failure.PROMPT_NOT_CONFIRMED
        }
    }

    private fun hasDiscontinuedSharing(version: String?): Boolean {
        val parsed = version?.removePrefix("v")?.let(SemVer::parseFromText) ?: return false
        return parsed >= sharingRemovedInV1
    }

    private fun searchPermissions(cli: Boolean): JsonArray =
        JsonArray().apply {
            for (tool in listOf("*", "glob", "grep")) {
                add(
                    JsonObject().apply {
                        addProperty(if (cli) "action" else "permission", tool)
                        addProperty(if (cli) "resource" else "pattern", "*")
                        addProperty(
                            if (cli) "effect" else "action",
                            if (tool == "*") "deny" else "allow",
                        )
                    },
                )
            }
        }
}
