package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.intellij.util.messages.Topic

/**
 * One parsed event from the OpenCode SSE stream. 1.18 `/global/event` is `{"directory": "...",
 * "payload": {"id": "...", "type": "...", "properties": {...}}}`. CLI 2.x `/api/event` is
 * `{id,type,data,location?}` and is normalized here (directory from `location` or the backend cwd;
 * execution.* → `session.status`).
 */
data class OpenCodeGlobalEvent(
    val directory: String,
    val type: String,
    val recordId: String,
    val properties: JsonObject,
    val backendId: String = OpenCodeServerBackend.NATIVE_ID,
) {
    internal val sessionID: String?
        get() = sessionID(properties)

    internal val changesCommands: Boolean
        get() = type == "command.updated" || type == "config.updated"

    /** A terminal execution always clears the busy badge. Only success merits a ready alert. */
    internal enum class Activity {
        BUSY,
        IDLE,
        FAILED,
        INTERRUPTED,
    }

    internal val activity: Activity?
        get() =
            when (type) {
                "session.idle" -> Activity.IDLE
                "session.error" ->
                    if (
                        properties.objectMember("error")?.stringMember("name") ==
                            "MessageAbortedError"
                    )
                        Activity.INTERRUPTED
                    else Activity.FAILED
                "session.status" ->
                    when (properties.objectMember("status")?.stringMember("type")) {
                        "busy",
                        "retry" -> Activity.BUSY
                        "idle" ->
                            when (properties.stringMember("outcome")) {
                                null,
                                "succeeded" -> Activity.IDLE
                                "failed" -> Activity.FAILED
                                "interrupted" -> Activity.INTERRUPTED
                                else -> null
                            }
                        else -> null
                    }
                else -> null
            }

    internal val invalidatesSession: Boolean
        get() = invalidatesSession(type, properties)

    internal companion object {
        /** The displayed URL can stay unchanged through any of these transitions. */
        fun invalidatesSession(type: String, data: JsonObject): Boolean =
            when (type) {
                "session.moved",
                "session.deleted",
                "session.archived",
                "session.unarchived" -> true
                // Classic sends full session snapshots for title changes and normal turns too.
                "session.updated" -> OpenCodeSessionApi.isArchived(data.objectMember("info"))
                else -> false
            }

        /** CLI events, unnormalized form requests, and 1.x session lifecycle payloads. */
        fun sessionID(data: JsonObject): String? =
            (data.stringMember("sessionID")
                    ?: data.objectMember("form")?.stringMember("sessionID")
                    ?: data.objectMember("info")?.stringMember("id"))
                ?.takeIf(OpenCodeApiContract::isSessionId)
    }
}

/**
 * Application-level stream of OpenCode server events, read from `/global/event` or `/api/event` on
 * the JVM by [OpenCodeGlobalEventStream] and published on the application message bus. All
 * callbacks run on the stream's reader thread; implementations must dispatch to the EDT themselves
 * and return quickly, or they stall event delivery to every other subscriber.
 */
interface OpenCodeGlobalEventListener {
    /**
     * Fired after each successful (re)connect to the event stream. Events that occurred while
     * disconnected are lost, so consumers holding reduced state must re-seed it from the REST API
     * when this fires.
     */
    fun connected(backendId: String) {}

    /** A session can be displayed outside its Location. Invalidate access by ID only. */
    fun sessionInvalidated(backendId: String, sessionID: String) {}

    fun eventReceived(event: OpenCodeGlobalEvent)

    companion object {
        val TOPIC: Topic<OpenCodeGlobalEventListener> =
            Topic.create(
                "OpenCode Web Panel global events",
                OpenCodeGlobalEventListener::class.java,
            )
    }
}
