package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject

/** One per physical SSE reader. Never guess a project from the active panel or the service cwd. */
internal class OpenCodeServiceEventRouter(
    private val targets: () -> Map<String, String>,
    private val sessionDirectory: (String) -> String?,
    private val publish: () -> OpenCodeGlobalEventListener,
) : OpenCodeGlobalEventListener {
    private val sessions =
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) =
                size > 512
        }

    override fun connected(backendId: String) {
        sessions.clear()
        targets().values.forEach { publish().connected(it) }
    }

    private fun sessionID(data: JsonObject): String? =
        (data.stringMember("sessionID")
                ?: data.objectMember("form")?.stringMember("sessionID")
                ?: data.objectMember("info")?.stringMember("id"))
            ?.takeIf(OpenCodeApiContract::isSessionId)

    /** Called on the reader thread, before execution events are normalized to session.status. */
    fun resolveLocation(type: String, data: JsonObject): String? {
        val id = sessionID(data) ?: return null
        if (type == "session.moved" || type == "session.deleted") return sessions.remove(id)
        // Never issue a REST lookup for every streaming token or sync wrapper.
        if (
            !type.startsWith("session.execution.") &&
                !type.startsWith("permission.") &&
                !type.startsWith("form.") &&
                type !in setOf("session.status", "session.error", "session.idle", "file.edited")
        )
            return null
        return sessions[id] ?: sessionDirectory(id)?.also { sessions[id] = it }
    }

    override fun eventReceived(event: OpenCodeGlobalEvent) {
        sessionID(event.properties)?.let { id ->
            when (event.type) {
                "session.deleted" -> sessions.remove(id)
                "session.moved" -> {
                    sessions.remove(id)
                    // CLI 2.5 sends only data.location (the destination). The old panel can
                    // still be showing the session, even with no binding for the new Location.
                    targets().values.forEach { publish().sessionMoved(it, id) }
                }
                "session.created",
                "session.status",
                "permission.asked",
                "question.asked" -> sessions[id] = event.directory
            }
        }
        val key = OpenCodeServerProtocol.filesystemPathKey(event.directory) ?: return
        val target = targets()[key] ?: return
        publish().eventReceived(event.copy(backendId = target))
    }
}
