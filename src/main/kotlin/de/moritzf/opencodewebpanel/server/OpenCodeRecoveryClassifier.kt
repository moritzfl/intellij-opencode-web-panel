package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import java.security.MessageDigest
import java.util.HexFormat

/** Pin the complete message across retries without retaining conversation text or tool output. */
internal data class OpenCodeRecoveryMessage(
    val id: String,
    val createdMillis: Long,
    val completedMillis: Long?,
    val state: State,
    private val revision: String,
) {
    enum class State {
        UNANSWERED,
        STREAMING,
        PENDING_TOOL,
        FAILED,
        SETTLED,
    }

    fun interruptedByRestart(startedAt: Long): Boolean =
        createdMillis < startedAt &&
            (completedMillis == null || completedMillis < startedAt) &&
            (state == State.UNANSWERED || state == State.STREAMING || state == State.PENDING_TOOL)

    fun severedBySuspend(createdBefore: Long, completedAfter: Long): Boolean =
        state == State.FAILED &&
            createdMillis <= createdBefore &&
            completedMillis != null &&
            completedMillis >= completedAfter

    fun streamingBefore(createdBefore: Long): Boolean =
        state == State.STREAMING && createdMillis <= createdBefore

    fun recent(now: Long, window: Long): Boolean =
        createdMillis in (now - window)..now && (completedMillis == null || completedMillis <= now)

    /** A pre-sleep stream can still settle. An already eligible message must remain unchanged. */
    fun matchesRetry(previous: OpenCodeRecoveryMessage, polling: Boolean): Boolean =
        this == previous ||
            (polling &&
                previous.state == State.STREAMING &&
                id == previous.id &&
                createdMillis == previous.createdMillis &&
                (state == State.STREAMING || state == State.FAILED))

    override fun toString(): String = "OpenCodeRecoveryMessage(id=$id, state=$state)"
}

/** Classifies a single turn from the web client's message store. */
internal object OpenCodeRecoveryClassifier {
    private const val SUSPEND_DETECTION_SLACK_MILLIS = 60_000L

    /**
     * Returns the wall-clock gap between two periodic-check runs when it is too large to be
     * scheduler jitter — i.e. the machine was suspended (sleep, hibernate) in between — or null
     * otherwise. On Apple Silicon the JVM's monotonic clock advances during sleep, so the overdue
     * tick fires right on wake and the gap approximates the sleep duration; on platforms where it
     * pauses, the tick fires up to one interval after wake instead.
     */
    fun detectSuspendGapMillis(
        previousRunMillis: Long,
        nowMillis: Long,
        intervalMillis: Long,
    ): Long? {
        if (previousRunMillis <= 0L) return null
        val gap = nowMillis - previousRunMillis
        return gap.takeIf { it > intervalMillis + SUSPEND_DETECTION_SLACK_MILLIS }
    }

    /** CLI 2.x has flat messages. Classic has `{info, parts}` and always names the owner. */
    fun message(source: JsonObject, cli: Boolean, sessionID: String): OpenCodeRecoveryMessage? {
        val info = if (cli) source else source.objectMember("info") ?: return null
        if (!cli && source.has("type")) return null
        if ((!cli || info.has("sessionID")) && info.stringMember("sessionID") != sessionID)
            return null
        val id = info.stringMember("id")?.takeIf(OpenCodeApiContract::isMessageId) ?: return null
        val role = info.stringMember(if (cli) "type" else "role") ?: return null
        val time = info.objectMember("time") ?: return null
        val created = time.longMember("created")?.takeIf { it > 0L } ?: return null
        val completed =
            if (!time.has("completed")) null
            else time.longMember("completed")?.takeIf { it >= created } ?: return null
        if (cli && role == "user" && info.stringMember("text") == null) return null
        var pendingTool = false
        if (!cli || role == "assistant") {
            val parts =
                source.get(if (cli) "content" else "parts")?.takeIf { it.isJsonArray }
                    ?: return null
            for (item in parts.asJsonArray) {
                val part = item.takeIf { it.isJsonObject }?.asJsonObject ?: return null
                if (part.has("sessionID") && part.stringMember("sessionID") != sessionID)
                    return null
                if (part.has("messageID") && part.stringMember("messageID") != id) return null
                val type = part.stringMember("type") ?: return null
                if (
                    type == "tool" &&
                        part.objectMember("state")?.stringMember("status") in
                            listOf("pending", "running")
                )
                    pendingTool = true
            }
        }
        val finish = info.stringMember("finish")
        val state =
            when {
                info.has("outcome") || info.has("retry") -> OpenCodeRecoveryMessage.State.SETTLED
                info.get("error")?.isJsonNull == false ->
                    if (
                        role == "assistant" &&
                            completed != null &&
                            (!info.has("finish") || finish == "error") &&
                            isProviderFailure(info.objectMember("error"))
                    )
                        OpenCodeRecoveryMessage.State.FAILED
                    else OpenCodeRecoveryMessage.State.SETTLED
                role == "user" && completed == null && !info.has("finish") ->
                    OpenCodeRecoveryMessage.State.UNANSWERED
                role != "assistant" || (info.has("finish") && finish != "tool-calls") ->
                    OpenCodeRecoveryMessage.State.SETTLED
                completed == null -> OpenCodeRecoveryMessage.State.STREAMING
                pendingTool -> OpenCodeRecoveryMessage.State.PENDING_TOOL
                else -> OpenCodeRecoveryMessage.State.SETTLED
            }
        val revision =
            if (state == OpenCodeRecoveryMessage.State.SETTLED) ""
            else
                HexFormat.of()
                    .formatHex(
                        MessageDigest.getInstance("SHA-256")
                            .digest(source.toString().toByteArray()),
                    )
        return OpenCodeRecoveryMessage(id, created, completed, state, revision)
    }

    /** A user can stop a turn as soon as the machine wakes. Never undo that decision. */
    private fun isProviderFailure(error: JsonObject?): Boolean {
        if (error == null) return false
        val type = error.stringMember("type") ?: error.stringMember("name") ?: return false
        return type.isNotBlank() &&
            type !in setOf("aborted", "interrupted", "MessageAbortedError") &&
            error.stringMember("name") != "MessageAbortedError" &&
            error.stringMember("message") != "Provider turn interrupted" &&
            error.objectMember("data")?.stringMember("message") != "Provider turn interrupted"
    }
}
