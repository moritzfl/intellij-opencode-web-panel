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

    /** Called on the reader thread, before execution events are normalized to session.status. */
    fun resolveLocation(type: String, data: JsonObject): String? {
        val id = OpenCodeGlobalEvent.sessionID(data) ?: return null
        if (type == "session.moved" || type == "session.deleted") {
            // An unlocated event with no cached binding will never reach eventReceived.
            return sessions.remove(id)
                ?: run {
                    invalidate(id)
                    null
                }
        }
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

    override fun sessionInvalidated(backendId: String, sessionID: String) {
        invalidate(sessionID)
    }

    private fun invalidate(id: String) {
        sessions.remove(id)
        targets().values.forEach { publish().sessionInvalidated(it, id) }
    }

    override fun eventReceived(event: OpenCodeGlobalEvent) {
        event.sessionID?.let { id ->
            when (event.type) {
                "session.deleted",
                "session.moved" -> {
                    // CLI 2.5 sends only data.location (the destination). The old panel can
                    // still be showing the session, even with no binding for the new Location.
                    invalidate(id)
                }
                "session.created",
                "session.status",
                "permission.asked",
                "question.asked" -> sessions[id] = event.directory
            }
        }
        // The service already reports a Location. Do not look up an alias on each streaming
        // event: the link could change while that conversation is still open.
        val key = OpenCodeServerProtocol.directoryKey(event.directory)
        val target = targets()[key] ?: return
        publish().eventReceived(event.copy(backendId = target))
    }
}
