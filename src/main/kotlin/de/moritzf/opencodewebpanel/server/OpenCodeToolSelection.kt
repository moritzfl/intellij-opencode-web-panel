package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject

/** A tool row and its source icon must resolve the same ordered calls and assistant messages. */
internal data class OpenCodeToolSelection(
    val messageByPart: Map<String, String>,
    val scriptFiles: Map<String, List<String>>,
) {
    companion object {
        fun parse(data: JsonObject, partID: String): OpenCodeToolSelection? {
            val ids = partID.split(',')
            if (ids.any { it.isEmpty() || it.any { c -> c.isISOControl() || c.isWhitespace() } })
                return null
            val messages = data.objectMember("messageByPart") ?: return null
            val owners = ids.associateWith { id ->
                messages.stringMember(id)?.takeIf(OpenCodeApiContract::isMessageId) ?: return null
            }
            if (messages.size() != ids.size || owners.size != ids.size) return null
            val scripts = mutableMapOf<String, List<String>>()
            if (data.has("scriptFiles")) {
                val files = data.objectMember("scriptFiles") ?: return null
                if (files.size() == 0) return null
                for ((id, paths) in files.entrySet()) {
                    if (id !in owners || !paths.isJsonArray || paths.asJsonArray.isEmpty)
                        return null
                    scripts[id] =
                        paths.asJsonArray.map { path ->
                            if (!path.isJsonPrimitive || !path.asJsonPrimitive.isString) return null
                            path.asString.takeIf { it.isNotEmpty() && '\u0000' !in it }
                                ?: return null
                        }
                }
            }
            return OpenCodeToolSelection(owners, scripts)
        }
    }
}
