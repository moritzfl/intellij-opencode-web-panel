package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Mirrors @opencode/client/service's read-only discovery. `opencode api` can start or replace an
 * unresponsive service, even between a successful status check and pairing.
 */
internal class OpenCodeSharedServiceDiscovery(
    private val registration: Path = serviceFile("XDG_STATE_HOME", ".local/state"),
    private val config: Path = serviceFile("XDG_CONFIG_HOME", ".config"),
    private val installedVersion: (String) -> String? = {
        OpenCodeExecutableProbes.openCode(it).version
    },
    private val start: () -> Boolean = {
        val executable =
            OpenCodeServerProtocol.resolveExecutableForLaunch(
                OpenCodeSettingsState.getInstance().executablePath(),
            )
        SbxProcessRunner.run(listOf(executable, "service", "start"), emptyMap(), 30_000).exitCode ==
            0
    },
) {
    class Failure(val detail: String, val canStart: Boolean = false) : Exception(detail)

    data class Endpoint(
        val instance: String,
        val pid: Long,
        val url: String,
        val version: String,
        val token: String,
    ) {
        override fun toString() = "OpenCode service $version (pid $pid)"

        val auth
            get() = OpenCodeServerProtocol.buildBasicAuthHeader(token)
    }

    /** Read-only capability check. Authentication and availability are checked on connect. */
    fun supportsAutomaticSharing(executable: String): Boolean {
        if (!Files.notExists(config) && read(config)?.get("disabled")?.asBoolean == true)
            return false
        val registered =
            if (Files.notExists(registration)) null else read(registration)?.stringMember("version")
        if (registered != null && !supportsPairing(registered)) return false
        val version =
            installedVersion(executable)
                ?: registered?.takeIf { executable == OpenCodeSettingsState.DEFAULT_EXECUTABLE }
        return supportsPairing(version)
    }

    fun discover(previous: Endpoint?, startIfMissing: Boolean = false): Endpoint {
        if (!Files.notExists(config)) {
            val settings =
                read(config) ?: throw Failure("Cannot read the OpenCode service configuration.")
            if (settings.get("disabled")?.asBoolean == true)
                throw Failure(
                    "The OpenCode background service is disabled. Choose a dedicated server in Settings or enable the service in OpenCode.",
                )
        }
        if (Files.notExists(registration)) {
            if (!startIfMissing)
                throw Failure(
                    "No OpenCode background service is registered. Start OpenCode $MINIMUM_VERSION or later, then reconnect.",
                    true,
                )
            if (!start())
                throw Failure(
                    "Could not start the OpenCode background service. Check the OpenCode 2 executable in Settings.",
                )
        }
        val record = read(registration) ?: unavailable()
        val uri = URI(record.stringMember("url") ?: unavailable())
        if (
            uri.scheme != "http" ||
                !OpenCodeServerProtocol.isLoopbackServerUrl(uri.toString()) ||
                uri.port !in 1..65535 ||
                uri.rawUserInfo != null ||
                uri.rawPath !in listOf("", "/") ||
                uri.rawQuery != null ||
                uri.rawFragment != null
        )
            throw Failure("Shared connections require a local HTTP loopback service.")
        val url = uri.toString().trimEnd('/')
        val id = record.stringMember("id")?.takeIf { it.isNotBlank() } ?: unavailable()
        val pid = record.get("pid")?.toString()?.toLongOrNull()?.takeIf { it > 0 } ?: unavailable()
        val version = record.stringMember("version") ?: unavailable()
        if (!supportsPairing(version))
            throw Failure(
                "Shared connections require OpenCode $MINIMUM_VERSION or later in the 2.x series for pairing.",
            )

        fun verified(auth: String): Boolean {
            val info = get(url + OpenCodeApiContract.INFO_PATH, auth) ?: return false
            return info.get("pid")?.toString() == pid.toString() &&
                info.stringMember("version") == version
        }
        if (
            previous != null &&
                previous.instance == id &&
                previous.pid == pid &&
                previous.url == url &&
                previous.version == version &&
                verified(previous.auth)
        )
            return previous

        // Only a freshly paired client token reaches JCEF. Never log codes, credentials or
        // responses.
        val password = record.stringMember("password")?.takeIf { it.isNotBlank() } ?: unavailable()
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(password)
        if (!verified(auth)) unavailable()
        val result =
            OpenCodeHttpTransport.httpPostJsonResponse(
                "$url/api/pair",
                auth,
                "{}",
                2000,
                3000,
                8192,
            )
        val code =
            (result as? OpenCodeProtocolResult.Success)
                ?.value
                ?.let(::parse)
                ?.stringMember("code")
                ?.takeIf(OpenCodeApiContract::isOpenCodeRecordId)
                ?: throw Failure("OpenCode did not allow pairing. Check the service policy.")
        val token =
            get("$url/auth/connect/$code", null)?.stringMember("token")?.takeIf { it.isNotBlank() }
                ?: throw Failure("OpenCode pairing failed. Reconnect to try again.")
        return Endpoint(id, pid, url, version, token).also { if (!verified(it.auth)) unavailable() }
    }

    private fun get(url: String, auth: String?) =
        OpenCodeHttpTransport.httpGet(url, auth, 1500, 2500, 65536, followRedirects = false)
            ?.let(::parse)

    private fun parse(text: String): JsonObject? = runCatching {
        JsonParser.parseString(text).asJsonObject
    }
        .getOrNull()

    private fun read(path: Path) = runCatching {
        Files.newBufferedReader(path)
            .use { OpenCodeHttpTransport.readBounded(it, 1024 * 1024) }
            ?.let(::parse)
    }
        .getOrNull()

    private fun unavailable(): Nothing =
        throw Failure(
            "Cannot verify the registered OpenCode service. Check “opencode service status” and reconnect.",
        )

    companion object {
        // 2.0.16 has the service, but lacks both one-time pairing operations.
        const val MINIMUM_VERSION = "2.0.17"
        private val MINIMUM = OpenCodeServerProtocol.parseOpenCodeVersion(MINIMUM_VERSION)!!

        fun supportsPairing(version: String?): Boolean =
            OpenCodeServerProtocol.parseOpenCodeVersion(version)?.let {
                it.major == 2 && it >= MINIMUM
            } == true

        private fun serviceFile(variable: String, fallback: String): Path {
            val root =
                System.getenv(variable)?.takeIf(String::isNotBlank)?.let(Path::of)
                    ?: Path.of(System.getProperty("user.home"), fallback)
            return root.resolve("opencode/service.json")
        }
    }
}
