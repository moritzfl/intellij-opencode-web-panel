package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray

/** Fill unrelated fields for classification tests. Wire tests use the unmodified responses. */
internal fun recoveryMessageFixture(json: String): OpenCodeRecoveryMessage? {
    val message = parseJsonObject(json) ?: return null
    if (!message.has("id")) message.addProperty("id", "msg_fixture")
    when (message.stringMember("type")) {
        "assistant" -> if (!message.has("content")) message.add("content", JsonArray())
        "user" -> if (!message.has("text")) message.addProperty("text", "Hello")
    }
    return OpenCodeRecoveryClassifier.message(message, cli = true, sessionID = "ses_fixture")
}
