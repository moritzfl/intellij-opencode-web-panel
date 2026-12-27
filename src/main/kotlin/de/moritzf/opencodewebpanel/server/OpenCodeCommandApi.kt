package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource

/** Read the registry for the connected Location only. An empty registry is valid during startup. */
internal object OpenCodeCommandApi {
    private const val TIMEOUT_MILLIS = 5_000
    private const val MAX_COMMANDS = 2_048

    fun registered(connection: OpenCodeServerConnection): Map<String, String?>? {
        val directory = connection.locationDirectory ?: return null
        val root = parseJsonObject(get(connection, "/api/command") ?: return null) ?: return null
        if (root.objectMember("location")?.stringMember("directory") != directory) return null
        val commands = root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (commands.size() > MAX_COMMANDS) return null
        val names = linkedMapOf<String, String?>()
        for (command in commands) {
            if (!command.isJsonObject) return null
            val name = command.asJsonObject.stringMember("name") ?: return null
            if (!OpenCodeCustomCommandSource.validName(name)) continue
            val description = command.asJsonObject.stringMember("description")
            if (name in names || (description == null && command.asJsonObject.has("description")))
                return null
            names[name] = description
        }
        return names
    }

    /** Ordered from lowest to highest priority. Never cache or log the full config response. */
    fun configuration(connection: OpenCodeServerConnection): JsonArray? =
        get(connection, "/api/config")?.let(::parseJsonArray)

    private fun get(connection: OpenCodeServerConnection, path: String): String? {
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) return null
        val directory =
            connection.locationDirectory?.takeIf(OpenCodeApiContract::isAbsoluteDirectory)
                ?: return null
        return OpenCodeHttpTransport.httpGet(
            OpenCodeApiContract.buildServerRootUrl(connection.url) +
                path +
                "?" +
                OpenCodeApiContract.locationQuery(directory),
            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
            TIMEOUT_MILLIS,
            TIMEOUT_MILLIS,
        )
    }
}
