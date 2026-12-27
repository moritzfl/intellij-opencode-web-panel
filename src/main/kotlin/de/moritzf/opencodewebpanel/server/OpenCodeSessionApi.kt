package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.google.gson.JsonObject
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
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** A global 2.x conversation can receive unsent context when its directory is verified. */
internal enum class OpenCodeSessionAccess {
    NONE,
    DRAFT_ONLY,
    PROMPT,
}

/** Dual-version session REST operations and their loose JSON envelopes. */
internal object OpenCodeSessionApi {
    const val RECENT_SESSION_WINDOW_MILLIS = 5 * 60 * 1000L
    private const val CHILD_PAGE_LIMIT = 50
    private const val MAX_CHILD_PAGES = 10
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
    ): OpenCodeSessionInfo? =
        (fetchSessionInfoResult(
                serverUrl,
                basicAuthHeader,
                directory,
                sessionID,
                connectTimeoutMillis,
                readTimeoutMillis,
                wireProtocol,
            )
                as? OpenCodeProtocolResult.Success)
            ?.value

    /** A contradictory response must never be treated as a not-yet-visible child session. */
    fun fetchSessionInfoResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<OpenCodeSessionInfo> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN || !isSessionId(sessionID))
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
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
            httpGetResult(
                url,
                basicAuthHeader,
                connectTimeoutMillis,
                readTimeoutMillis,
                followRedirects = false,
            )
        if (body is OpenCodeProtocolResult.Failure) return body
        val info = parseSessionInfo((body as OpenCodeProtocolResult.Success).value, wireProtocol)
        if (info == null || info.id != sessionID)
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        return OpenCodeProtocolResult.Success(info)
    }

    /** Direct prompts and commands must target the displayed project and working directory. */
    fun verifiedLocation(
        connection: OpenCodeServerConnection,
        info: OpenCodeSessionInfo?,
        directory: String,
        sameDirectory: (String, String) -> Boolean,
    ): Boolean =
        sessionAccess(connection, info, directory, sameDirectory) == OpenCodeSessionAccess.PROMPT

    fun sessionAccess(
        connection: OpenCodeServerConnection,
        info: OpenCodeSessionInfo?,
        directory: String,
        sameDirectory: (String, String) -> Boolean,
    ): OpenCodeSessionAccess {
        val path = info?.directory?.takeIf { it.isNotBlank() } ?: return OpenCodeSessionAccess.NONE
        if (info.archived || !sameDirectory(path, directory)) return OpenCodeSessionAccess.NONE
        when (connection.wireProtocol) {
            OpenCodeWireProtocol.UNKNOWN -> return OpenCodeSessionAccess.NONE
            OpenCodeWireProtocol.V1_18,
            OpenCodeWireProtocol.V1_18_EMBEDDED_V2 -> return OpenCodeSessionAccess.PROMPT
            OpenCodeWireProtocol.V2_CLI -> {
                val location = connection.locationDirectory ?: return OpenCodeSessionAccess.NONE
                if (!sameDirectory(path, location)) return OpenCodeSessionAccess.NONE
                if (connection.projectID != null && connection.projectID != info.projectID)
                    return OpenCodeSessionAccess.NONE
                return when {
                    info.hasProject -> OpenCodeSessionAccess.PROMPT
                    info.projectID == "global" -> OpenCodeSessionAccess.DRAFT_ONLY
                    else -> OpenCodeSessionAccess.NONE
                }
            }
        }
    }

    fun fetchSessionChildren(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
        stillCurrent: () -> Boolean = { true },
        nanoTime: () -> Long = System::nanoTime,
    ): Sequence<OpenCodeSessionInfo> = sequence {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN || !isSessionId(sessionID)) return@sequence
        val root = buildServerRootUrl(serverUrl)
        val encodedDirectory = java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8)
        if (!usesCliHttpApi(wireProtocol)) {
            if (!stillCurrent()) return@sequence
            val url = "$root/session/$sessionID/children?directory=$encodedDirectory"
            val body =
                httpGet(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
                    ?: return@sequence
            yieldAll(parseClassicSessionChildren(body))
            return@sequence
        }

        // A running child can be older than the newest 50 sessions. Keep the parent and
        // directory filters on every page, and stop reading as soon as the caller finds a match.
        val query =
            "$root/api/session?directory=$encodedDirectory&parentID=$sessionID&limit=$CHILD_PAGE_LIMIT"
        var url = query
        val seen = mutableSetOf<String>()
        // All notifications share one ordered worker. Do not give each page a fresh timeout.
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(readTimeoutMillis.toLong())
        repeat(MAX_CHILD_PAGES) {
            if (!stillCurrent()) return@sequence
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - nanoTime())
            if (remaining <= 0) return@sequence
            val timeout = remaining.toInt()
            val body =
                httpGet(url, basicAuthHeader, minOf(connectTimeoutMillis, timeout), timeout)
                    ?: return@sequence
            val page = parseJsonObject(body) ?: return@sequence
            val children = page.dataArray() ?: return@sequence
            if (children.size() > CHILD_PAGE_LIMIT) return@sequence
            yieldAll(parseSessionChildren(children, wireProtocol))
            // The CLI supplies cursor.next for every nonempty page, even the final short one.
            if (children.size() < CHILD_PAGE_LIMIT) return@sequence
            val cursor = page.objectMember("cursor")?.stringMember("next") ?: return@sequence
            if (cursor.length > 16 * 1024 || cursor.isBlank() || !seen.add(cursor)) return@sequence
            url = query + "&cursor=" + java.net.URLEncoder.encode(cursor, StandardCharsets.UTF_8)
        }
    }

    private fun responseObject(json: String): JsonObject? {
        val root = parseJsonObject(json) ?: return null
        return if (root.has("data")) root.objectMember("data") else root
    }

    /** session.get and session.create share one response shape per protocol. */
    fun parseSessionInfo(
        json: String,
        protocol: OpenCodeWireProtocol,
        accept: (JsonObject) -> Boolean = { true },
    ): OpenCodeSessionInfo? {
        val root = parseJsonObject(json) ?: return null
        val session =
            if (usesCliHttpApi(protocol)) {
                // A session record and a response envelope cannot both own the same response.
                if (
                    root.has("id") ||
                        root.has("projectID") ||
                        root.has("location") ||
                        root.has("directory")
                )
                    return null
                root.objectMember("data") ?: return null
            } else root
        return parseSessionRecord(session, protocol)?.takeIf { accept(session) }
    }

    /** Never substitute a legacy directory for a 2.x Location, or vice versa. */
    fun parseSessionRecord(
        session: JsonObject,
        protocol: OpenCodeWireProtocol,
    ): OpenCodeSessionInfo? {
        if (protocol == OpenCodeWireProtocol.UNKNOWN || session.has("data")) return null
        if (session.has("location") != usesCliHttpApi(protocol)) return null
        return parseSessionInfoObject(session)?.takeIf { it.directory != null }
    }

    fun parseClassicSessionChildren(json: String): List<OpenCodeSessionInfo> =
        responseArray(json)?.let { parseSessionChildren(it, OpenCodeWireProtocol.V1_18) }.orEmpty()

    private fun parseSessionChildren(
        array: JsonArray,
        protocol: OpenCodeWireProtocol,
    ): List<OpenCodeSessionInfo> = array.mapNotNull { element ->
        if (!element.isJsonObject) return@mapNotNull null
        parseSessionRecord(element.asJsonObject, protocol)
    }

    fun isArchived(session: JsonObject?): Boolean =
        session?.objectMember("time")?.get("archived")?.isJsonNull == false

    private fun parseSessionInfoObject(session: JsonObject): OpenCodeSessionInfo? {
        val id = session.stringMember("id")?.takeIf(::isSessionId) ?: return null
        val parent = session.stringMember("parentID")?.takeIf(::isSessionId)
        if (session.get("parentID")?.isJsonNull == false && parent == null) return null
        if (session.has("time") && session.objectMember("time") == null) return null
        return OpenCodeSessionInfo(
            title = session.stringMember("title").orEmpty(),
            parentID = parent,
            id = id,
            directory = sessionDirectory(session),
            projectID =
                session.stringMember("projectID")?.takeIf {
                    it.isNotEmpty() && it == it.trim() && it.none(Char::isISOControl)
                },
            archived = isArchived(session),
            hasRevert = session.get("revert")?.isJsonNull == false,
            interruptedByUser = session.stringMember("outcome") == "interrupted",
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
        if (messageID != null && !isMessageId(messageID)) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val url =
            if (usesCliHttpApi(wireProtocol)) {
                val fromParam =
                    messageID
                        ?.let { "?from=" + java.net.URLEncoder.encode(it, StandardCharsets.UTF_8) }
                        .orEmpty()
                buildServerRootUrl(serverUrl) + "/api/session/$sessionID/diff" + fromParam
            } else {
                val messageParam =
                    messageID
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
        return OpenCodeProtocolResult.Success(parseSessionDiffArray(array, cli) ?: return invalid)
    }

    fun parseSessionDiff(
        json: String,
        wireProtocol: OpenCodeWireProtocol,
    ): List<OpenCodeSnapshotFileDiff> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) return emptyList()
        val array = responseArray(json) ?: return emptyList()
        return parseSessionDiffArray(array, usesCliHttpApi(wireProtocol)).orEmpty()
    }

    private fun responseArray(json: String): JsonArray? {
        val parsed = parseWireJson(json) ?: return null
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

    private fun parseSessionDiffArray(
        array: JsonArray,
        cli: Boolean,
    ): List<OpenCodeSnapshotFileDiff>? = array.map { element ->
        if (!element.isJsonObject) return null
        fileDiff(element.asJsonObject, restCli = cli) ?: return null
    }

    /**
     * A call ID can recur in a later assistant message. Never accept that newer call or a partial
     * group. Keep multi-message reads to one bounded page walk.
     */
    fun fetchToolPartChanges(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        selection: OpenCodeToolSelection,
        connectTimeoutMillis: Int = 5000,
        readTimeoutMillis: Int = 5000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<List<OpenCodeToolPartChange>> {
        val (messageByPart, scriptFiles) = selection
        val requested = messageByPart.keys
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        val cli = usesCliHttpApi(wireProtocol)
        val validParts = requested.all { partID ->
            if (cli) OpenCodeApiContract.isCliCallId(partID) else isPartId(partID)
        }
        if (
            !isSessionId(sessionID) ||
                requested.isEmpty() ||
                !validParts ||
                !messageByPart.values.all(::isMessageId) ||
                !OpenCodeApiContract.isAbsoluteDirectory(directory) ||
                (!cli && scriptFiles.isNotEmpty()) ||
                scriptFiles.any { (id, files) -> id !in messageByPart || files.isEmpty() }
        ) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val root = buildServerRootUrl(serverUrl)
        val found = mutableMapOf<String, OpenCodeToolPartChange>()
        val owners = messageByPart.values.toSet()
        val seenOwners = mutableSetOf<String>()
        val invalidBody =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)

        fun collect(array: JsonArray): Boolean {
            for (element in array) {
                val message = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val info = if (cli) message else message.objectMember("info")
                val messageID = info?.stringMember("id") ?: continue
                if (messageID !in owners) continue
                // Two partial copies of the same assistant must not combine into one group.
                if (
                    !seenOwners.add(messageID) ||
                        info.stringMember(if (cli) "type" else "role") != "assistant" ||
                        (!cli || info.has("sessionID")) &&
                            info.stringMember("sessionID") != sessionID ||
                        message.has(if (cli) "parts" else "content")
                )
                    return false
                val parts =
                    message
                        .get(if (cli) "content" else "parts")
                        ?.takeIf { it.isJsonArray }
                        ?.asJsonArray ?: return false
                for (partElement in parts) {
                    val part = partElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val id = part.stringMember("id") ?: continue
                    if (messageByPart[id] != messageID) continue
                    if (
                        id in found ||
                            part.stringMember("type") != "tool" ||
                            part.has(if (cli) "tool" else "name") ||
                            (!cli || part.has("sessionID")) &&
                                part.stringMember("sessionID") != sessionID ||
                            (!cli || part.has("messageID")) &&
                                part.stringMember("messageID") != messageID
                    )
                        return false
                    val recorded = scriptFiles[id]
                    found[id] =
                        if (recorded != null) recordedScriptChanges(part, recorded) ?: return false
                        else ordinaryToolChanges(part, cli) ?: return false
                }
            }
            return true
        }

        fun result(): OpenCodeProtocolResult<List<OpenCodeToolPartChange>> {
            if (found.size != requested.size) return invalidBody
            return OpenCodeProtocolResult.Success(requested.map(found::getValue))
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
                        if (seenOwners.size == owners.size) return result()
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
                    if (seenOwners.size == owners.size) return result()
                    before = page.value.second?.takeIf { it.isNotBlank() }
                    val next = before ?: return result()
                    if (array.isEmpty || !cursors.add(next)) return invalidBody
                }
            }
        }
        return result()
    }

    fun parseToolPartChange(json: String): OpenCodeToolPartChange {
        val part = parseJsonObject(json) ?: return OpenCodeToolPartChange(emptyList())
        return ordinaryToolChanges(part, part.has("name")) ?: OpenCodeToolPartChange(emptyList())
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
            if (!file.has("status") || file.stringMember("file") != paths[index]) return null
            fileDiff(file) ?: return null
        }
        return OpenCodeToolPartChange(diffs, recordedScript = true)
    }

    /** A malformed list cannot become a partial change or fall through to a tool input path. */
    private fun ordinaryToolChanges(part: JsonObject, cli: Boolean): OpenCodeToolPartChange? {
        val name = part.stringMember(if (cli) "name" else "tool")
        if (part.stringMember("type") != "tool" || name !in fileTools) return null
        val state = part.objectMember("state") ?: return null
        if (state.stringMember("status") != "completed") return null
        val metadata = state.objectMember("metadata")
        if (state.has("metadata") && metadata == null) return null
        if (metadata?.has("files") == true) {
            if (metadata.has("filediff")) return null
            val files = metadata.get("files").takeIf { it.isJsonArray }?.asJsonArray ?: return null
            if (files.isEmpty) return null
            return OpenCodeToolPartChange(
                files.map {
                    if (!it.isJsonObject) return null
                    fileDiff(it.asJsonObject, classicTool = !cli) ?: return null
                },
            )
        }
        if (metadata?.has("filediff") == true) {
            val file = metadata.objectMember("filediff") ?: return null
            // Unlike apply_patch's files array, filediff.file is the displayed destination.
            // A relativePath alias must not redirect this patch to another file.
            return OpenCodeToolPartChange(listOf(fileDiff(file) ?: return null))
        }
        // A completed write may have no inline patch. Its one destination can be matched
        // against the owning turn. Patch tool input alone is never evidence of a change.
        if (name != "write") return null
        val input = state.objectMember("input")
        val path =
            when {
                input?.has("path") == true -> input.stringMember("path")
                input?.has("filePath") == true -> input.stringMember("filePath")
                else -> metadata?.stringMember("filepath")
            }
        if (
            path.isNullOrEmpty() ||
                '\u0000' in path ||
                input?.has("filePath") == true && input.stringMember("filePath") != path
        )
            return null
        return OpenCodeToolPartChange(emptyList(), fileHint = path)
    }

    private fun fileDiff(
        file: JsonObject,
        classicTool: Boolean = false,
        restCli: Boolean? = null,
    ): OpenCodeSnapshotFileDiff? {
        if (
            restCli == true &&
                listOf("file", "patch", "additions", "deletions", "status").any { !file.has(it) }
        )
            return null
        // 1.x requires file and counts, but legitimately omits patch and status on some turns.
        if (restCli == false && listOf("file", "additions", "deletions").any { !file.has(it) })
            return null
        // Classic apply_patch supplies relativePath alongside an absolute filePath. CLI 2.x
        // renders file; an unrelated relativePath must never override that destination.
        val path =
            when {
                classicTool && file.has("relativePath") -> file.stringMember("relativePath")
                classicTool && !file.has("file") -> file.stringMember("filePath")
                else -> file.stringMember("file")
            }
        if (path.isNullOrEmpty() || '\u0000' in path) return null
        val patchKey = if (classicTool && !file.has("patch")) "diff" else "patch"
        val patch = file.stringMember(patchKey)
        if (file.has(patchKey) && patch == null) return null
        val status =
            when {
                file.has("status") -> file.stringMember("status") ?: return null
                classicTool && file.has("type") ->
                    when (file.stringMember("type")) {
                        "add" -> "added"
                        "delete" -> "deleted"
                        "update",
                        "move" -> "modified"
                        else -> return null
                    }
                restCli == false && !file.has("status") -> null
                else -> "modified"
            }
        if (status != null && status !in setOf("added", "modified", "deleted")) return null
        // Keep the browser's safe integer range; Gson's asLong truncates fractions.
        fun count(key: String): Long? {
            val value = file.get(key) ?: return 0L
            if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
            return runCatching { value.asBigDecimal.longValueExact() }
                .getOrNull()
                ?.takeIf { it in 0..9_007_199_254_740_991L }
        }
        return OpenCodeSnapshotFileDiff(
            path,
            patch,
            count("additions") ?: return null,
            count("deletions") ?: return null,
            status,
        )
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
                    cli = usesCliHttpApi(wireProtocol),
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
        cli: Boolean? = null,
    ): OpenCodeProtocolResult<List<OpenCodePendingRequestSummary>> {
        val parsed =
            parsePendingRequestsBody(json, allowGlobalForms, directory, cli)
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
        cli: Boolean? = null,
    ): ParsedPendingRequests? {
        val requests =
            (if (directory == null) responseArray(json)
            else parseJsonObject(json)?.dataArray(directory)) ?: return null
        val seen = mutableMapOf<String, OpenCodePendingRequestSummary>()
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
            val permission = isPermissionId(id)
            val summary =
                OpenCodePendingRequestSummary(
                    id,
                    sessionID,
                    if (permission) permissionScope(value, cli) else null,
                    required =
                        permission &&
                            value.objectMember("metadata")?.booleanMember("required") == true,
                )
            val previous = seen.putIfAbsent(id, summary)
            if (previous != null) {
                if (previous != summary) malformedEntry = true
                return@mapNotNull null
            }
            // MCP elicitation owns the literal global sentinel, not a conversation.
            if (sessionID == "global") return@mapNotNull null
            summary
        }
        return ParsedPendingRequests(summaries, malformedEntry)
    }

    /** Keep unreviewable requests available for navigation. Never truncate a scope for approval. */
    fun permissionScope(request: JsonObject, cli: Boolean?): OpenCodePermissionScope? {
        val modern = cli ?: request.has("action")
        val other =
            if (modern) listOf("permission", "patterns", "always")
            else listOf("action", "resources", "save")
        if (other.any(request::has)) return null
        val action = request.stringMember(if (modern) "action" else "permission") ?: return null
        if (action.isBlank() || action.length > 256 || '\u0000' in action) return null
        var remaining = 16 * 1024
        fun patterns(name: String): List<String>? {
            val array = request.get(name)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            if (array.size() > 128) return null
            return array.map {
                if (!it.isJsonPrimitive || !it.asJsonPrimitive.isString) return null
                val value = it.asString
                if (value.length > remaining || value.isBlank() || '\u0000' in value) return null
                remaining -= value.toByteArray().size
                if (remaining < 0) return null
                value
            }
        }
        val resources = patterns(if (modern) "resources" else "patterns") ?: return null
        if (resources.isEmpty()) return null
        val saved = if (modern) "save" else "always"
        val save = if (request.has(saved)) patterns(saved) ?: return null else emptyList()
        return OpenCodePermissionScope(action, resources, save)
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

    private fun sessionDirectory(session: JsonObject): String? {
        // A malformed Location is not permission to use a possibly stale legacy directory.
        val owner = if (session.has("location")) session.objectMember("location") else session
        return owner?.stringMember("directory")?.takeIf(OpenCodeApiContract::isAbsoluteDirectory)
    }

    private fun parseSessionPage(json: String, maxAgeMillis: Long, nowMillis: Long): SessionPage? {
        // Both CLI generations expose the same session list, with different message stores.
        val root = parseJsonObject(json) ?: return null
        val data = root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val results = mutableListOf<OpenCodeSessionSummary>()
        for (element in data) {
            val session = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val updated = session.objectMember("time")?.longMember("updated") ?: continue
            if (updated !in 1..nowMillis || nowMillis - updated > maxAgeMillis) continue
            val info = parseSessionInfoObject(session) ?: continue
            if (info.archived || info.hasRevert || info.interruptedByUser) continue
            results.add(
                OpenCodeSessionSummary(info.id, updated, info.parentID, info.directory, info.title),
            )
        }
        val cursor = root.objectMember("cursor")?.stringMember("next")?.takeIf { it.isNotBlank() }
        return SessionPage(results.distinctBy { it.id }, cursor)
    }

    fun fetchLastMessageResult(
        serverUrl: String,
        basicAuthHeader: String,
        directory: String,
        sessionID: String,
        connectTimeoutMillis: Int = 3000,
        readTimeoutMillis: Int = 3000,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V1_18,
    ): OpenCodeProtocolResult<OpenCodeRecoveryMessage?> {
        if (wireProtocol == OpenCodeWireProtocol.UNKNOWN) {
            return OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        }
        if (!isSessionId(sessionID) || !OpenCodeApiContract.isAbsoluteDirectory(directory)) {
            return OpenCodeProtocolResult.Failure(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            )
        }
        val root = buildServerRootUrl(serverUrl)
        val cli = usesCliHttpApi(wireProtocol)
        val url =
            if (cli) "$root/api/session/$sessionID/message?order=desc&limit=1"
            else
                "$root/session/$sessionID/message" +
                    "?directory=" +
                    java.net.URLEncoder.encode(directory, StandardCharsets.UTF_8) +
                    "&limit=1"
        return when (
            val result =
                httpGetResult(url, basicAuthHeader, connectTimeoutMillis, readTimeoutMillis)
        ) {
            is OpenCodeProtocolResult.Failure -> result
            is OpenCodeProtocolResult.Success ->
                parseLastMessageResponse(result.value, cli, sessionID)
        }
    }

    internal fun parseLastMessageResponse(
        body: String,
        cli: Boolean,
        sessionID: String,
    ): OpenCodeProtocolResult<OpenCodeRecoveryMessage?> {
        val invalid =
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_BODY)
        val messages =
            (if (cli) parseJsonObject(body)?.dataArray() else parseJsonArray(body))
                ?: return invalid
        if (messages.isEmpty) return OpenCodeProtocolResult.Success(null)
        val first =
            messages.singleOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return invalid
        val message = OpenCodeRecoveryClassifier.message(first, cli, sessionID) ?: return invalid
        return OpenCodeProtocolResult.Success(message)
    }
}
