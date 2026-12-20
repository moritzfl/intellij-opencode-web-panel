package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Discover and pair without handing the CLI a running service to manage. Only a cold start spawns a
 * contender; `opencode api` and `service start` can replace an unresponsive service.
 */
internal class OpenCodeSharedServiceDiscovery(
    private val registration: Path = serviceFile("XDG_STATE_HOME", ".local/state"),
    private val config: Path =
        System.getenv("OPENCODE_CONFIG_DIR")?.takeIf(String::isNotBlank)?.let {
            Path.of(it, "service.json")
        } ?: serviceFile("XDG_CONFIG_HOME", ".config"),
    private val installedVersion: (String) -> String? = {
        OpenCodeExecutableProbes.openCode(it).version
    },
    private val launch: (ProcessBuilder) -> Process = ProcessBuilder::start,
) {
    class Failure(
        val detail: String,
        val canStart: Boolean = false,
        /** Only a transient /api/info failure with no evidence of a change of owner or policy. */
        val retryable: Boolean = false,
    ) : Exception(detail)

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
        if (!Files.notExists(config) && read(config)?.booleanMember("disabled") == true)
            return false
        val registered =
            if (Files.notExists(registration)) null else read(registration)?.stringMember("version")
        if (registered != null && !supportsPairing(registered)) return false
        val version =
            installedVersion(executable)
                ?: registered?.takeIf { executable == OpenCodeSettingsState.DEFAULT_EXECUTABLE }
        return supportsPairing(version)
    }

    /** Health checks and reconnects are read-only. Only a start request supplies [startWith]. */
    fun discover(previous: Endpoint?, startWith: (() -> String?)? = null): Endpoint {
        val settings = serviceSettings()
        val record = registrationOrNull()
        if (record != null)
            connect(record, previous)?.let {
                return it
            }
        val executable =
            startWith?.invoke()
                ?: throw Failure("The OpenCode background service is not running.", canStart = true)
        if (!supportsPairing(installedVersion(executable)))
            throw Failure(
                "Starting the shared service requires an OpenCode 2.x executable from $MINIMUM_VERSION. Check the executable in Settings.",
            )
        // Desktop may have won the race during the version probe, or the panel may have closed.
        if (
            registrationOrNull() != record ||
                serviceSettings() != settings ||
                startWith() != executable
        )
            return discover(null)
        val process =
            try {
                launch(OpenCodeServerProtocol.sharedServiceProcessBuilder(executable))
            } catch (_: IOException) {
                throw Failure(
                    "Could not launch OpenCode. Check the executable in Settings.",
                    canStart = true,
                )
            }
        // A launcher can exit before the daemon registers. Never retain or terminate the process.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            if (startWith() != executable) break
            val current = read(registration)
            if (current != null && current != record) {
                // The CLI can save a generated password on first launch. Revalidate the policy
                // instead of requiring a byte-for-byte match with the pre-launch configuration.
                serviceSettings()
                // OpenCode publishes service.json before /api/info becomes ready. Only a
                // starting service's 503 is retryable, within the original launch deadline.
                // Recheck the registration and owner on every attempt, never replay pairing.
                connect(current, null, awaitingStart = true)?.let {
                    return it
                }
                Thread.sleep(1000)
                continue
            }
            if (!process.isAlive && process.exitValue() != 0) break
            Thread.sleep(100)
        }
        throw Failure(
            "OpenCode did not register its background service. Check the service settings and try again.",
            canStart = true,
        )
    }

    private fun serviceSettings(): JsonObject {
        if (Files.notExists(config)) return JsonObject()
        val settings =
            read(config) ?: throw Failure("Cannot read the OpenCode service configuration.")
        if (settings.has("disabled") && settings.booleanMember("disabled") == null)
            throw Failure("Cannot read the OpenCode service configuration.")
        if (settings.booleanMember("disabled") == true)
            throw Failure(
                "The OpenCode background service is disabled. Choose a dedicated server in Settings or enable the service in OpenCode.",
            )
        if (
            settings.has("hostname") &&
                settings.stringMember("hostname") !in listOf("localhost", "127.0.0.1", "::1")
        )
            throw Failure("Shared connections require a local HTTP loopback service.")
        return settings
    }

    private fun registrationOrNull(): JsonObject? =
        if (Files.notExists(registration)) null else read(registration) ?: unavailable()

    /**
     * Only an obsolete registration allows a launch. During launch null also means still starting.
     */
    private fun connect(
        record: JsonObject,
        previous: Endpoint?,
        awaitingStart: Boolean = false,
    ): Endpoint? {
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

        val password = record.stringMember("password")?.takeIf { it.isNotBlank() } ?: unavailable()
        if (ownerGone(pid)) {
            // After a reboot the port may have been reassigned. Never send it the old credentials.
            try {
                Socket(Proxy.NO_PROXY).use {
                    it.connect(InetSocketAddress(uri.host, uri.port), 1000)
                }
            } catch (_: ConnectException) {
                return null
            }
            unavailable()
        }
        val infoUrl = url + OpenCodeApiContract.INFO_PATH
        fun verified(info: JsonObject?): Boolean {
            if (info == null) return false
            return info.get("pid")?.toString() == pid.toString() &&
                info.stringMember("version") == version
        }
        fun info(auth: String) =
            OpenCodeHttpTransport.httpGetResult(
                infoUrl,
                auth,
                1500,
                2500,
                65536,
                followRedirects = false,
            )
        if (
            previous != null &&
                previous.instance == id &&
                previous.pid == pid &&
                previous.url == url &&
                previous.version == version
        ) {
            // A busy service has not revoked our token. Falling through on a timeout used to
            // send the registration password, pair again and reload every project's web client.
            when (val probe = info(previous.auth)) {
                is OpenCodeProtocolResult.Success ->
                    if (verified(parse(probe.value))) return previous else unavailable()
                is OpenCodeProtocolResult.Failure ->
                    if (probe.statusCode != 401 && probe.statusCode != 403)
                        unavailable(retryable = probe.isTemporary())
            }
        }

        // Only a freshly paired client token reaches JCEF. Never log codes, credentials or
        // responses.
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader(password)
        val response = info(auth)
        if (response is OpenCodeProtocolResult.Failure) {
            if (awaitingStart && response.statusCode == 503) return null
            // A different registration or a rejected client token invalidates the old connection
            // immediately, even if the new owner's readiness check also times out.
            unavailable(retryable = previous == null && !awaitingStart && response.isTemporary())
        }
        if (!verified(parse((response as OpenCodeProtocolResult.Success).value))) unavailable()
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
        return Endpoint(id, pid, url, version, token).also {
            if (!verified(get(infoUrl, it.auth))) unavailable()
        }
    }

    private fun ownerGone(pid: Long): Boolean {
        val process = ProcessHandle.of(pid).orElse(null) ?: return true
        // PIDs can be reused across boots. Allow for coarse filesystem timestamps.
        val started = process.info().startInstant().orElse(null) ?: return false
        return started.isAfter(Files.getLastModifiedTime(registration).toInstant().plusSeconds(2))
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

    private fun OpenCodeProtocolResult.Failure.isTemporary() =
        when (kind) {
            OpenCodeProtocolResult.Failure.Kind.TIMEOUT,
            OpenCodeProtocolResult.Failure.Kind.IO -> true
            OpenCodeProtocolResult.Failure.Kind.HTTP ->
                statusCode == 408 || statusCode == 429 || (statusCode ?: 0) in 500..599
            else -> false
        }

    private fun unavailable(retryable: Boolean = false): Nothing =
        throw Failure(
            if (retryable)
                "OpenCode is not responding. The panel will keep trying to reconnect automatically."
            else
                "Cannot verify the registered OpenCode service. Check “opencode service status”. The panel will check again automatically.",
            retryable = retryable,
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
