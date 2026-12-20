package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.CLI_FORM_LIST_PATH
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.CLI_FORM_REQUEST_LIST_PATH
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.CLI_PERMISSION_LIST_PATH
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.MESSAGE_PAGE_LIMIT
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.MESSAGE_PAGE_MAX
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.PERMISSION_LIST_PATH
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.QUESTION_LIST_PATH
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.buildServerRootUrl
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.isMessageId
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.isOpenCodeRecordId
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.isPartId
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.isPermissionId
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.isSessionId
import de.moritzf.opencodewebpanel.server.OpenCodeApiContract.usesCliHttpApi
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpGet
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpGetResult
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpGetResultAndHeader
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpPostJson
import de.moritzf.opencodewebpanel.server.OpenCodeHttpTransport.httpPostResult
import de.moritzf.opencodewebpanel.server.OpenCodeRecoveryClassifier.normalizeLastMessageForClassification
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets

/** Dual-version session REST operations and their loose JSON envelopes. */
internal object OpenCodeSessionApi {
    const val RECENT_SESSION_WINDOW_MILLIS = 5 * 60 * 1000L
    private val fileTools = setOf("write", "edit", "multiedit", "patch", "apply_patch")

    fun replyToPermission(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        permissionID: String,
        response: OpenCodePermissionResponse,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): Boolean {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) return false
        if (!isSessionId(sessionID) || !isPermissionId(permissionID)) return false
        val encodedDirectory = java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        val (url, body) =
            if (usesCliHttpApi(wireProtocol)) {
                buildServerRootUrl(serverUrl) +
                    "/api/session/$sessionID/permission/$permissionID/reply" to
                    "{\"decision\":\"${response.jsonValue}\"}"
            } else {
                buildServerRootUrl(serverUrl) +
                    "/permission/$permissionID/reply?directory=" +
                    encodedDirectory to "{\"reply\":\"${response.jsonValue}\"}"
            }
        return httpPostJson(url, basicAuthHeader, body, connectTimeoutMillis, readTimeoutMillis)
    }

    private data class SessionPage(
        val sessions: List<OpenCodeSessionSummary>,
        val nextCursor: String?,
    )

    private data class ParsedPendingRequests(
        val requests: List<OpenCodePendingRequestSummary>,
        val malformedEntry: Boolean,
    )

    fun fetchSessionInfo(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeSessionInfo? {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN || !isSessionId(sessionID)) return null
        val url =
            if (usesCliHttpApi(wireProtocol)) {
                // Session-by-ID routes use the session's own Location. The directory filter
                // belongs to session.list; it cannot scope or verify a session.get response.
                buildServerRootUrl(serverUrl) + "/api/session/" + sessionID
            } else {
                buildServerRootUrl(serverUrl) +
                    "/session/" +
                    sessionID +
                    "?directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
            }
        val body =
            httpGet(
                url,
                basicAuthHeader,
                connectTimeoutMillis,
                readTimeoutMillis,
                followRedirects = false,
            ) ?: return null
        return parseSessionInfo(body)?.takeIf { it.id == sessionID }
    }

    fun fetchSessionChildren(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): List<OpenCodeSessionInfo> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN || !isSessionId(sessionID))
            return emptyList()
        val encodedDirectory = java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        val url =
            if (usesCliHttpApi(wireProtocol)) {
                buildServerRootUrl(serverUrl) +
                    "/api/session?directory=" +
                    encodedDirectory +
                    "&parentID=" +
                    java.net.URLEncoder.encode(sessionID, StandardCharsets.UTF_8)
            } else {
                buildServerRootUrl(serverUrl) +
                    "/session/" +
                    sessionID +
                    "/children?directory=" +
                    encodedDirectory
            }
        val body =
            httpGet(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
                ?: return emptyList()
        return parseSessionChildren(body)
    }

    private fun responseObject(json: String): JsonObject? {
        val root = parseJsonObject(json) ?: return null
        return if (root.has("data")) root.objectMember("data") else root
    }

    fun parseSessionInfo(json: String): OpenCodeSessionInfo? =
        responseObject(json)?.let(::parseSessionInfoObject)

    fun parseSessionChildren(json: String): List<OpenCodeSessionInfo> {
        val array = responseArray(json) ?: return emptyList()
        return array.mapNotNull { element ->
            element.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseSessionInfoObject)
        }
    }

    private fun parseSessionInfoObject(session: JsonObject): OpenCodeSessionInfo? {
        val id = session.stringMember("id")?.takeIf(::isSessionId) ?: return null
        return OpenCodeSessionInfo(
            title = session.stringMember("title").orEmpty(),
            parentID = session.stringMember("parentID")?.takeIf { it.isNotBlank() },
            id = id,
            directory = sessionDirectory(session),
            projectID = session.stringMember("projectID")?.takeIf { it.isNotBlank() },
        )
    }

    fun fetchSessionDiffResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        messageID: String? = null,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<List<OpenCodeSnapshotFileDiff>> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        if (!isSessionId(sessionID)) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val normalizedMessageID = messageID?.takeIf { it.isNotBlank() }
        if (normalizedMessageID != null && !isMessageId(normalizedMessageID)) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val url =
            if (usesCliHttpApi(wireProtocol)) {
                val fromParam =
                    normalizedMessageID
                        ?.let { "?from=" + java.net.URLEncoder.encode(it, StandardCharsets.UTF_8) }
                        .orEmpty()
                buildServerRootUrl(serverUrl) + "/api/session/$sessionID/diff" + fromParam
            } else {
                val messageParam =
                    normalizedMessageID
                        ?.let {
                            "&messageID=" + java.net.URLEncoder.encode(it, StandardCharsets.UTF_8)
                        }
                        .orEmpty()
                buildServerRootUrl(serverUrl) +
                    "/session/" +
                    sessionID +
                    "/diff?directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8) +
                    messageParam
            }
        return fetchDiffResult(
            url,
            basicAuthHeader,
            connectTimeoutMillis,
            readTimeoutMillis,
            usesCliHttpApi(wireProtocol),
        )
    }

    fun fetchVcsDiffResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        mode: String,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<List<OpenCodeSnapshotFileDiff>> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        if (
            mode !in setOf("working", "branch") ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory)
        ) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val root = buildServerRootUrl(serverUrl)
        val cli = usesCliHttpApi(wireProtocol)
        val url =
            if (cli) {
                "$root/api/vcs/diff?mode=$mode&" + OpenCodeApiContract.locationQuery(directory)
            } else {
                val classicMode = if (mode == "working") "git" else "branch"
                "$root/vcs/diff?mode=$classicMode&directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
            }
        return fetchDiffResult(
            url,
            basicAuthHeader,
            connectTimeoutMillis,
            readTimeoutMillis,
            cli,
            directory,
        )
    }

    private fun fetchDiffResult(
        url: String,
        basicAuthHeader: String,
        connectTimeoutMillis: Int,
        readTimeoutMillis: Int,
        cli: Boolean,
        vcsDirectory: String? = null,
    ): OpenCodeProtocolResult<List<OpenCodeSnapshotFileDiff>> {
        val response = httpGetResult(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
        if (response is OpenCodeProtocolResult.Failure) return response
        val invalid =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        val body = (response as OpenCodeProtocolResult.Success).value
        val array =
            (if (cli) parseJsonObject(body)?.dataArray(vcsDirectory) else parseJsonArray(body))
                ?: return invalid
        // An empty working-tree result can open a source editor. Never turn discarded or
        // unaddressable entries into evidence that the clicked file was absent.
        val diffs = parseSessionDiffArray(array)
        if (diffs.size != array.size() || diffs.any { it.file == null || '\u0000' in it.file })
            return invalid
        return OpenCodeProtocolResult.Success(diffs)
    }

    fun parseSessionDiff(json: String): List<OpenCodeSnapshotFileDiff> {
        val array = responseArray(json) ?: return emptyList()
        return parseSessionDiffArray(array)
    }

    private fun responseArray(json: String): JsonArray? {
        val parsed = runCatching { JsonParser.parseString(json) }.getOrNull() ?: return null
        if (parsed.isJsonArray) return parsed.asJsonArray
        if (!parsed.isJsonObject) return null
        return parsed.asJsonObject.dataArray()
    }

    /** A Location-scoped response must confirm the exact requested directory, even when empty. */
    private fun JsonObject.dataArray(directory: String? = null): JsonArray? {
        if (directory != null && objectMember("location")?.stringMember("directory") != directory)
            return null
        return get("data")?.takeIf { it.isJsonArray }?.asJsonArray
    }

    private fun parseSessionDiffArray(array: JsonArray): List<OpenCodeSnapshotFileDiff> {
        val results = mutableListOf<OpenCodeSnapshotFileDiff>()
        for (element in array) {
            val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            results.add(
                OpenCodeSnapshotFileDiff(
                    file = entry.stringMember("file")?.takeIf { it.isNotEmpty() },
                    patch = entry.stringMember("patch"),
                    additions = entry.longMember("additions") ?: 0L,
                    deletions = entry.longMember("deletions") ?: 0L,
                    status = entry.stringMember("status"),
                ),
            )
        }
        return results
    }

    /**
     * A call ID can recur in a later assistant message. When the page identified the owner, never
     * accept that newer call or a partial group. Keep multi-message reads to one bounded page walk.
     */
    fun fetchToolPartChanges(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        partIDs: List<String>,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        messageByPart: Map<String, String> = emptyMap(),
        scriptFiles: Map<String, List<String>> = emptyMap(),
    ): OpenCodeProtocolResult<List<OpenCodeToolPartChange>> {
        val requested = partIDs.distinct()
        if (requested.isEmpty()) return OpenCodeProtocolResult.Success(emptyList())
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        val cli = usesCliHttpApi(wireProtocol)
        val validParts = requested.all { partID ->
            if (cli) partID.isNotBlank() else isPartId(partID)
        }
        val bound = messageByPart.isNotEmpty()
        val validOwners =
            !bound ||
                (messageByPart.keys == requested.toSet() && messageByPart.values.all(::isMessageId))
        if (
            !isSessionId(sessionID) ||
                !validParts ||
                !validOwners ||
                directory.isBlank() ||
                (!cli && scriptFiles.isNotEmpty()) ||
                scriptFiles.any { (id, files) -> id !in messageByPart || files.isEmpty() }
        ) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val root = buildServerRootUrl(serverUrl)
        val found = mutableMapOf<String, OpenCodeToolPartChange>()
        val remaining = requested.toMutableSet()
        val owners = messageByPart.values.toSet()
        val seenOwners = mutableSetOf<String>()
        val invalidBody =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)

        fun collect(array: JsonArray): Boolean {
            for (element in array) {
                val message = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val info = if (cli) message else message.objectMember("info")
                val messageID = info?.stringMember("id")
                if (bound) {
                    if (messageID == null || messageID !in owners) continue
                    // Two partial copies of the same assistant must not combine into one group.
                    if (
                        !seenOwners.add(messageID) ||
                            info.stringMember(if (cli) "type" else "role") != "assistant" ||
                            (!cli || info.has("sessionID")) &&
                                info.stringMember("sessionID") != sessionID ||
                            message.has(if (cli) "parts" else "content")
                    )
                        return false
                }
                val parts =
                    message.get("parts")?.takeIf { (!bound || !cli) && it.isJsonArray }?.asJsonArray
                        ?: message.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: continue
                for (partElement in parts) {
                    val part = partElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val id = part.stringMember("id") ?: continue
                    if (bound) {
                        if (messageByPart[id] != messageID) continue
                        if (
                            id in found ||
                                part.stringMember("type") != "tool" ||
                                (!cli || part.has("sessionID")) &&
                                    part.stringMember("sessionID") != sessionID ||
                                (!cli || part.has("messageID")) &&
                                    part.stringMember("messageID") != messageID
                        )
                            return false
                        val recorded = scriptFiles[id]
                        if (recorded != null) {
                            found[id] = recordedScriptChanges(part, recorded) ?: return false
                            remaining.remove(id)
                            continue
                        }
                        // Only ordinary edits can arrive without a script manifest. Never
                        // interpret a changed execute or a read tool as a completed edit.
                        if (
                            part.stringMember(if (cli) "name" else "tool") !in fileTools ||
                                part.objectMember("state")?.stringMember("status") != "completed"
                        )
                            return false
                    }
                    if (remaining.remove(id)) found[id] = parseToolPartChange(part)
                }
            }
            return true
        }

        fun result(): OpenCodeProtocolResult<List<OpenCodeToolPartChange>> {
            if (bound && remaining.isNotEmpty()) return invalidBody
            return OpenCodeProtocolResult.Success(
                requested.map { id -> found[id] ?: OpenCodeToolPartChange(emptyList()) },
            )
        }

        val directoryParam =
            "directory=" + java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        // A single row and most groups belong to one assistant message. A direct read avoids
        // transferring the entire intervening conversation a second time for an older click.
        val owner = owners.singleOrNull()
        if (owner != null) {
            val url =
                if (cli) "$root/api/session/$sessionID/message/$owner"
                else "$root/session/$sessionID/message/$owner?$directoryParam"
            val response =
                httpGetResult(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
            if (response is OpenCodeProtocolResult.Failure) return response
            val body =
                parseJsonObject((response as OpenCodeProtocolResult.Success).value)
                    ?: return invalidBody
            val message =
                if (body.has("data")) {
                    if (!cli || body.has("id") || body.has("content")) return invalidBody
                    body.objectMember("data") ?: return invalidBody
                } else body
            if (!collect(JsonArray().apply { add(message) })) return invalidBody
            return result()
        }
        if (cli) {
            var cursor: String? = null
            val cursors = mutableSetOf<String>()
            repeat(MESSAGE_PAGE_MAX) {
                val cursorParam =
                    cursor
                        ?.let {
                            "&cursor=" + java.net.URLEncoder.encode(it, StandardCharsets.UTF_8)
                        }
                        .orEmpty()
                val url =
                    "$root/api/session/$sessionID/message?limit=$MESSAGE_PAGE_LIMIT$cursorParam"
                when (
                    val page =
                        httpGetResult(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
                ) {
                    is OpenCodeProtocolResult.Failure -> return page
                    is OpenCodeProtocolResult.Success -> {
                        val parsed =
                            parseJsonObject(page.value)
                                ?: return OpenCodeProtocolResult.Failure(
                                    OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                                )
                        val array =
                            parsed.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
                                ?: return OpenCodeProtocolResult.Failure(
                                    OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                                )
                        if (!collect(array)) return invalidBody
                        if (remaining.isEmpty()) return result()
                        cursor =
                            parsed.objectMember("cursor")?.stringMember("next")?.takeIf {
                                it.isNotBlank()
                            }
                        val next = cursor ?: return result()
                        if (array.isEmpty || !cursors.add(next)) return invalidBody
                    }
                }
            }
            return result()
        }
        var before: String? = null
        val cursors = mutableSetOf<String>()
        repeat(MESSAGE_PAGE_MAX) {
            val beforeParam =
                before
                    ?.let { "&before=" + java.net.URLEncoder.encode(it, StandardCharsets.UTF_8) }
                    .orEmpty()
            val url =
                "$root/session/$sessionID/message?$directoryParam&limit=$MESSAGE_PAGE_LIMIT$beforeParam"
            val page =
                httpGetResultAndHeader(
                    url,
                    basicAuthHeader,
                    connectTimeoutMillis,
                    readTimeoutMillis,
                    headerName = "X-Next-Cursor",
                )
            when (page) {
                is OpenCodeProtocolResult.Failure -> return page
                is OpenCodeProtocolResult.Success -> {
                    val array =
                        parseJsonArray(page.value.first)
                            ?: return OpenCodeProtocolResult.Failure(
                                OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                            )
                    if (!collect(array)) return invalidBody
                    if (remaining.isEmpty()) return result()
                    before = page.value.second?.takeIf { it.isNotBlank() }
                    val next = before ?: return result()
                    if (array.isEmpty || !cursors.add(next)) return invalidBody
                }
            }
        }
        return result()
    }

    fun fetchToolPartChange(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        partID: String,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<OpenCodeToolPartChange> {
        val result =
            fetchToolPartChanges(
                serverUrl,
                basicAuthHeader,
                directory,
                sessionID,
                listOf(partID),
                connectTimeoutMillis,
                readTimeoutMillis,
                wireProtocol,
            )
        return when (result) {
            is OpenCodeProtocolResult.Failure -> result
            is OpenCodeProtocolResult.Success ->
                OpenCodeProtocolResult.Success(
                    result.value.firstOrNull() ?: OpenCodeToolPartChange(emptyList()),
                )
        }
    }

    fun parseToolPartChange(json: String): OpenCodeToolPartChange {
        val part = parseJsonObject(json) ?: return OpenCodeToolPartChange(emptyList())
        return parseToolPartChange(part)
    }

    /**
     * Foreground execute reports files it already changed, including on failure or cancellation.
     * Bind to the exact ordered file list the page observed. Only this record can authorize a
     * patchless script change; neither tool input nor an unrelated turn file proves ownership.
     */
    private fun recordedScriptChanges(
        part: JsonObject,
        paths: List<String>,
    ): OpenCodeToolPartChange? {
        if (part.stringMember("name") != "execute") return null
        val state = part.objectMember("state") ?: return null
        val status = state.stringMember("status")
        if (status !in setOf("completed", "error", "running")) return null
        val metadata = state.objectMember("metadata") ?: return null
        if (
            metadata.has("jobID") ||
                status == "completed" && metadata.booleanMember("background") == true
        )
            return null
        val files = metadata.get("files")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (files.size() != paths.size) return null
        val diffs = files.mapIndexed { index, element ->
            val file = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val path = file.stringMember("file") ?: return null
            if (path.isEmpty() || '\u0000' in path || paths[index] != path) return null
            val kind = file.stringMember("status")
            if (kind !in setOf("added", "modified", "deleted")) return null
            val patch = file.stringMember("patch")
            if (file.has("patch") && patch == null) return null
            // Keep the browser's safe integer range; Gson's asLong truncates fractions.
            fun count(key: String): Long? {
                val value = file.get(key) ?: return 0L
                if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
                return runCatching { value.asBigDecimal.longValueExact() }
                    .getOrNull()
                    ?.takeIf { it in 0..9_007_199_254_740_991L }
            }
            OpenCodeSnapshotFileDiff(
                path,
                patch,
                count("additions") ?: return null,
                count("deletions") ?: return null,
                kind,
            )
        }
        return OpenCodeToolPartChange(diffs, recordedScript = true)
    }

    private fun parseToolPartChange(part: JsonObject): OpenCodeToolPartChange {
        if (part.stringMember("type") != "tool") return OpenCodeToolPartChange(emptyList())
        val state = part.objectMember("state")
        if (state?.stringMember("status") in setOf("error", "failed", "pending", "running"))
            return OpenCodeToolPartChange(emptyList())
        val metadata = state?.objectMember("metadata")
        val input = state?.objectMember("input")
        val files = metadata?.get("files")?.takeIf { it.isJsonArray }?.asJsonArray
        if (files != null && files.size() > 0) {
            val diffs = files.mapNotNull { element ->
                val file =
                    element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val filePath =
                    file.stringMember("relativePath")?.takeIf { it.isNotEmpty() }
                        ?: file.stringMember("file")?.takeIf { it.isNotEmpty() }
                        ?: file.stringMember("filePath")?.takeIf { it.isNotEmpty() }
                        ?: input?.stringMember("path")?.takeIf { it.isNotEmpty() }
                        ?: input?.stringMember("filePath")?.takeIf { it.isNotEmpty() }
                OpenCodeSnapshotFileDiff(
                    file = filePath,
                    patch = file.stringMember("patch") ?: file.stringMember("diff"),
                    additions = file.longMember("additions") ?: 0L,
                    deletions = file.longMember("deletions") ?: 0L,
                    status =
                        when (file.stringMember("type") ?: file.stringMember("status")) {
                            "add",
                            "added" -> "added"
                            "delete",
                            "deleted" -> "deleted"
                            else -> file.stringMember("status") ?: "modified"
                        },
                )
            }
            if (diffs.isNotEmpty()) return OpenCodeToolPartChange(diffs)
        }
        val filediff = metadata?.objectMember("filediff")
        if (filediff != null) {
            val path =
                filediff.stringMember("file")?.takeIf { it.isNotEmpty() }
                    ?: input?.stringMember("filePath")?.takeIf { it.isNotEmpty() }
                    ?: input?.stringMember("path")?.takeIf { it.isNotEmpty() }
            return OpenCodeToolPartChange(
                listOf(
                    OpenCodeSnapshotFileDiff(
                        file = path,
                        patch = filediff.stringMember("patch"),
                        additions = filediff.longMember("additions") ?: 0L,
                        deletions = filediff.longMember("deletions") ?: 0L,
                        status = filediff.stringMember("status") ?: "modified",
                    ),
                ),
            )
        }
        val tool = part.stringMember("name") ?: part.stringMember("tool")
        if (tool !in fileTools) return OpenCodeToolPartChange(emptyList())
        val writePath =
            input?.stringMember("filePath")?.takeIf { it.isNotEmpty() }
                ?: input?.stringMember("path")?.takeIf { it.isNotEmpty() }
                ?: metadata?.stringMember("filepath")?.takeIf { it.isNotEmpty() }
        return OpenCodeToolPartChange(emptyList(), fileHint = writePath)
    }

    fun findToolPartInMessages(json: String, partID: String): String? {
        val array = parseJsonArray(json) ?: return null
        return toolPartFromMessages(array, partID)?.toString()
    }

    private fun toolPartFromMessages(array: JsonArray, partID: String): JsonObject? {
        for (element in array) {
            val message = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val parts =
                message.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: message.get("content")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: continue
            for (partElement in parts) {
                val part = partElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (part.stringMember("id") == partID) return part
            }
        }
        return null
    }

    fun fetchBusySessionIds(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): Set<String>? {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) return null
        val url =
            if (usesCliHttpApi(wireProtocol)) {
                buildServerRootUrl(serverUrl) + "/api/session/active"
            } else {
                buildServerRootUrl(serverUrl) +
                    "/session/status?directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
            }
        val body =
            httpGet(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis) ?: return null
        val root = parseJsonObject(body) ?: return null
        val statuses =
            if (usesCliHttpApi(wireProtocol)) root.objectMember("data") ?: return null else root
        return busySessionIds(statuses, wireProtocol)
    }

    fun parseBusySessionIds(json: String): Set<String> =
        responseObject(json)?.let { busySessionIds(it, null) }.orEmpty()

    // A malformed snapshot must not clear the last known activity. Only the generic parser
    // accepts both shapes: CLI session.active lists running sessions, 1.x reports statuses.
    private fun busySessionIds(
        statuses: JsonObject,
        protocol: OpenCodeWireProtocol?,
    ): Set<String>? {
        val active = mutableSetOf<String>()
        for ((sessionID, status) in statuses.entrySet()) {
            val type = status?.takeIf { it.isJsonObject }?.asJsonObject?.stringMember("type")
            if (!isSessionId(sessionID)) {
                if (protocol != null) return null
                continue
            }
            if (protocol != null && usesCliHttpApi(protocol) != (type == "running")) return null
            when (type) {
                "busy",
                "retry",
                "running" -> active.add(sessionID)
                "idle" -> Unit
                else -> if (protocol != null) return null
            }
        }
        return active
    }

    fun fetchPendingRequestIds(
        serverUrl: String,
        basicAuthHeader: String,
        listPath: String,
        directory: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        version: String? = null,
    ): List<String>? {
        return when (
            val result =
                fetchPendingRequestsResult(
                    serverUrl,
                    basicAuthHeader,
                    listPath,
                    directory,
                    connectTimeoutMillis,
                    readTimeoutMillis,
                    wireProtocol,
                    version,
                )
        ) {
            is OpenCodeProtocolResult.Success -> result.value.map { it.id }
            is OpenCodeProtocolResult.Failure -> null
        }
    }

    fun parsePendingRequestIds(json: String): List<String> {
        val requests = responseArray(json) ?: return emptyList()
        return requests.mapNotNull { request ->
            request
                .takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.stringMember("id")
                ?.takeIf { it.isNotBlank() }
        }
    }

    fun fetchPendingRequestsResult(
        serverUrl: String,
        basicAuthHeader: String,
        listPath: String,
        directory: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        version: String? = null,
    ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        val path =
            when {
                usesCliHttpApi(wireProtocol) && listPath == PERMISSION_LIST_PATH ->
                    CLI_PERMISSION_LIST_PATH
                usesCliHttpApi(wireProtocol) && listPath == QUESTION_LIST_PATH ->
                    OpenCodeApiContract.cliFormListPath(version)
                else -> listPath
            }
        val locationScoped =
            path == CLI_PERMISSION_LIST_PATH ||
                path == CLI_FORM_LIST_PATH ||
                path == CLI_FORM_REQUEST_LIST_PATH
        val query =
            if (locationScoped) {
                OpenCodeApiContract.locationQuery(directory)
            } else {
                "directory=" + java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
            }
        val url = buildServerRootUrl(serverUrl) + path + "?" + query
        return when (
            val response =
                httpGetResult(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
        ) {
            is OpenCodeProtocolResult.Failure -> response
            is OpenCodeProtocolResult.Success -> {
                parsePendingRequestsResult(
                    response.value,
                    allowGlobalForms = locationScoped && path != CLI_PERMISSION_LIST_PATH,
                    directory = directory.takeIf { locationScoped },
                )
            }
        }
    }

    fun parsePendingRequests(json: String): List<OpenCodePendingRequestSummary> =
        parsePendingRequestsBody(json)?.requests.orEmpty()

    fun parsePendingRequestsResult(
        json: String,
        allowGlobalForms: Boolean = false,
        directory: String? = null,
    ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> {
        val parsed =
            parsePendingRequestsBody(json, allowGlobalForms, directory)
                ?: return OpenCodeProtocolResult.Failure(
                    OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                )
        if (parsed.malformedEntry) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        return OpenCodeProtocolResult.Success(parsed.requests)
    }

    private fun parsePendingRequestsBody(
        json: String,
        allowGlobalForms: Boolean = false,
        directory: String? = null,
    ): ParsedPendingRequests? {
        val requests =
            (if (directory == null) responseArray(json)
            else parseJsonObject(json)?.dataArray(directory)) ?: return null
        val owners = mutableMapOf<String, String>()
        var malformedEntry = false
        val summaries = requests.mapNotNull { request ->
            val value = request.takeIf { it.isJsonObject }?.asJsonObject
            val id = value?.stringMember("id")?.takeIf(::isOpenCodeRecordId)
            val sessionID = value?.stringMember("sessionID")
            if (
                id == null ||
                    sessionID == null ||
                    !(isSessionId(sessionID) || allowGlobalForms && sessionID == "global")
            ) {
                malformedEntry = true
                return@mapNotNull null
            }
            val previous = owners.putIfAbsent(id, sessionID)
            if (previous != null) {
                if (previous != sessionID) malformedEntry = true
                return@mapNotNull null
            }
            // MCP elicitation owns the literal global sentinel, not a conversation.
            if (sessionID == "global") return@mapNotNull null
            OpenCodePendingRequestSummary(id, sessionID)
        }
        return ParsedPendingRequests(summaries, malformedEntry)
    }

    fun fetchRecentSessionsResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        maxAgeMillis: Long = RECENT_SESSION_WINDOW_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
        limit: Int = 20,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        maxPages: Int = 10,
    ): OpenCodeProtocolResult<List<OpenCodeSessionSummary>> {
        val rootUrl = buildServerRootUrl(serverUrl)
        var url =
            rootUrl +
                "/api/session?order=desc&limit=$limit&directory=" +
                java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        val sessions = linkedMapOf<String, OpenCodeSessionSummary>()
        val seenCursors = mutableSetOf<String>()
        repeat(maxPages.coerceAtLeast(1)) {
            val response =
                httpGetResult(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
            if (response is OpenCodeProtocolResult.Failure) return response
            val body = (response as OpenCodeProtocolResult.Success).value
            val page =
                parseSessionPage(body, maxAgeMillis, nowMillis)
                    ?: return OpenCodeProtocolResult.Failure(
                        OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                    )
            page.sessions.forEach { session -> sessions.putIfAbsent(session.id, session) }
            val cursor =
                page.nextCursor?.takeIf { it.isNotBlank() }
                    ?: return OpenCodeProtocolResult.Success(sessions.values.toList())
            if (!seenCursors.add(cursor)) {
                return OpenCodeProtocolResult.Failure(
                    OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                )
            }
            // Cursor pages still need directory (+ order). OpenCode scopes lists per project;
            // dropping directory lets page 2+ mix in other workspaces.
            url =
                rootUrl +
                    "/api/session?order=desc&limit=$limit&cursor=" +
                    java.net.URLEncoder.encode(cursor, StandardCharsets.UTF_8) +
                    "&directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        }
        return OpenCodeProtocolResult.Success(sessions.values.toList())
    }

    fun parseSessionList(
        json: String,
        maxAgeMillis: Long,
        nowMillis: Long,
    ): List<OpenCodeSessionSummary> {
        return parseSessionPage(json, maxAgeMillis, nowMillis)?.sessions.orEmpty()
    }

    fun parseSessionDirectory(json: String): String? = responseObject(json)?.let(::sessionDirectory)

    private fun sessionDirectory(session: JsonObject): String? {
        // A malformed Location is not permission to use a possibly stale legacy directory.
        val owner = if (session.has("location")) session.objectMember("location") else session
        return owner?.stringMember("directory")?.takeIf(OpenCodeApiContract::isAbsoluteDirectory)
    }

    private fun parseSessionPage(json: String, maxAgeMillis: Long, nowMillis: Long): SessionPage? {
        // Response shape (verified against opencode 1.17.13):
        // {"data":[SessionV2Info...],"cursor":{...}}
        // with each session carrying id ("ses_...") and time.{created,updated} epoch millis.
        val root = parseJsonObject(json) ?: return null
        val data = root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val results = mutableListOf<OpenCodeSessionSummary>()
        for (element in data) {
            val session = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = session.stringMember("id")?.takeIf { it.startsWith("ses_") } ?: continue
            val updated = session.objectMember("time")?.longMember("updated") ?: continue
            if (nowMillis - updated <= maxAgeMillis) {
                results.add(
                    OpenCodeSessionSummary(
                        id,
                        updated,
                        session.stringMember("parentID")?.takeIf { it.isNotBlank() },
                        sessionDirectory(session),
                        session.stringMember("title"),
                    ),
                )
            }
        }
        val cursor = root.objectMember("cursor")?.stringMember("next")?.takeIf { it.isNotBlank() }
        return SessionPage(results.distinctBy { it.id }, cursor)
    }

    fun fetchLastMessageJsonResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<String?> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        if (!isSessionId(sessionID) || directory.isBlank()) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val root = buildServerRootUrl(serverUrl)
        if (!usesCliHttpApi(wireProtocol)) {
            val v1Url =
                "$root/session/$sessionID/message" +
                    "?directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8) +
                    "&limit=1"
            when (
                val v1 =
                    httpGetResult(v1Url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
            ) {
                is OpenCodeProtocolResult.Success -> {
                    val message = parseLastMessageResponse(v1.value)
                    if (message !is OpenCodeProtocolResult.Success || message.value != null)
                        return message
                    // Empty v1 list → try v2 (session may have been created through the v2 API).
                }
                is OpenCodeProtocolResult.Failure -> {
                    // A missing v1 route falls through to v2; transport failures must surface so
                    // recovery can retry rather than pretend "no message".
                    if (v1.statusCode != HttpURLConnection.HTTP_NOT_FOUND) return v1
                }
            }
        }
        val v2Url =
            "$root/api/session/$sessionID/message?order=desc&limit=1" +
                if (usesCliHttpApi(wireProtocol)) ""
                else "&directory=" + java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        return when (
            val v2 = httpGetResult(v2Url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
        ) {
            is OpenCodeProtocolResult.Failure -> v2
            is OpenCodeProtocolResult.Success -> parseLastMessageResponse(v2.value)
        }
    }

    fun extractLastMessageRaw(body: String): String? =
        responseArray(body)?.firstOrNull { it.isJsonObject }?.toString()

    private fun parseLastMessageResponse(body: String): OpenCodeProtocolResult<String?> {
        val invalid =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        val messages = responseArray(body) ?: return invalid
        if (messages.isEmpty) return OpenCodeProtocolResult.Success(null)
        val first = messages.first().takeIf { it.isJsonObject } ?: return invalid
        val normalized = normalizeLastMessageForClassification(first.toString()) ?: return invalid
        return OpenCodeProtocolResult.Success(normalized)
    }

    fun sendContinuePromptResult(
        serverUrl: String,
        basicAuthHeader: String,
        sessionID: String,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<Unit> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        if (!isSessionId(sessionID)) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val url = buildServerRootUrl(serverUrl) + "/api/session/$sessionID/prompt"
        val body =
            if (usesCliHttpApi(wireProtocol)) {
                """{"text":"Continue","resume":true}"""
            } else {
                """{"prompt":{"text":"Continue"},"resume":true}"""
            }
        return httpPostResult(
            url,
            basicAuthHeader,
            body,
            connectTimeoutMillis,
            readTimeoutMillis,
        )
    }
}
