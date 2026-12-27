package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.booleanMember
import de.moritzf.opencodewebpanel.server.objectMember
import de.moritzf.opencodewebpanel.server.parseJsonObject
import de.moritzf.opencodewebpanel.server.stringMember
import java.util.Locale

/** Solid's bare `settings.v3`. Questions have their own cue from 2.2.3 onward. */
internal data class OpenCodeSoundSettings(
    val agentEnabled: Boolean = true,
    val agent: String = DEFAULT_AGENT,
    val permissionsEnabled: Boolean = true,
    val permissions: String = DEFAULT_PERMISSIONS,
    val questionsEnabled: Boolean = false,
    val questions: String = DEFAULT_QUESTIONS,
    val errorsEnabled: Boolean = true,
    val errors: String = DEFAULT_ERRORS,
) {
    companion object {
        const val DEFAULT_AGENT = "staplebops-01"
        const val DEFAULT_PERMISSIONS = "staplebops-02"
        const val DEFAULT_QUESTIONS = "staplebops-05"
        const val DEFAULT_ERRORS = "nope-03"

        val KNOWN_SOUND_IDS: Set<String> = buildSet {
            for (i in 1..10) add("alert-%02d".format(Locale.ROOT, i))
            for (i in 1..10) add("bip-bop-%02d".format(Locale.ROOT, i))
            for (i in 1..7) add("staplebops-%02d".format(Locale.ROOT, i))
            for (i in 1..12) add("nope-%02d".format(Locale.ROOT, i))
            for (i in 1..6) add("yup-%02d".format(Locale.ROOT, i))
        }

        fun parse(sounds: JsonObject): OpenCodeSoundSettings =
            OpenCodeSoundSettings(
                agentEnabled = sounds.booleanMember("agentEnabled") != false,
                agent = normalizeSoundId(sounds.stringMember("agent"), DEFAULT_AGENT),
                permissionsEnabled = sounds.booleanMember("permissionsEnabled") != false,
                permissions =
                    normalizeSoundId(sounds.stringMember("permissions"), DEFAULT_PERMISSIONS),
                questionsEnabled = sounds.booleanMember("questionsEnabled") == true,
                questions = normalizeSoundId(sounds.stringMember("questions"), DEFAULT_QUESTIONS),
                errorsEnabled = sounds.booleanMember("errorsEnabled") != false,
                errors = normalizeSoundId(sounds.stringMember("errors"), DEFAULT_ERRORS),
            )
    }
}

/** A document-local hint for presentation only. Never persist it or authorize a reply with it. */
internal class OpenCodeAlertPreferences(
    val sounds: OpenCodeSoundSettings?,
    val muted: Set<String> = emptySet(),
    val open: Set<String> = emptySet(),
    val hidden: Boolean = false,
    private val automatic: Boolean = false,
) {
    fun silences(alert: OpenCodeNotificationEventProcessor.Outcome.Notify): Boolean =
        hidden || alert.payload.sessionID in muted || alert.rootID in muted

    fun soundId(
        alert: OpenCodeNotificationEventProcessor.Outcome.Notify,
        identity: OpenCodeNotificationServerIdentity,
        legacyAutoAccept: (String) -> Boolean = { false },
    ): String? {
        if (sounds == null || !alert.live || !identity.useIdeSounds || silences(alert)) return null
        if (
            identity.wireProtocol == OpenCodeWireProtocol.V2_CLI &&
                (alert.rootID == null || alert.rootID !in open && alert.payload.sessionID !in open)
        )
            return null
        return when (alert.payload.kind) {
            "permission" ->
                sounds.permissions.takeIf {
                    sounds.permissionsEnabled &&
                        (!automatic || alert.required) &&
                        (identity.wireProtocol == OpenCodeWireProtocol.V2_CLI ||
                            !legacyAutoAccept(alert.payload.sessionID))
                }
            "question" ->
                when (alert.formKind) {
                    "question",
                    "mcp-elicitation" -> sounds.questions.takeIf { sounds.questionsEnabled }
                    // Choosing a search provider is a form. It cannot grant permissions.
                    "websearch.provider" -> sounds.permissions.takeIf { sounds.permissionsEnabled }
                    else -> null
                }
            "error" -> sounds.errors.takeIf { sounds.errorsEnabled }
            "session" -> sounds.agent.takeIf { sounds.agentEnabled }
            else -> null
        }
    }

    companion object {
        fun parse(report: String): OpenCodeAlertPreferences? {
            if (report.length > 131072) return null
            val data = parseJsonObject(report) ?: return null
            fun sessions(key: String) =
                data
                    .get(key)
                    ?.takeIf { it.isJsonArray }
                    ?.asJsonArray
                    ?.mapNotNullTo(mutableSetOf()) {
                        it.takeIf { value ->
                                value.isJsonPrimitive && value.asJsonPrimitive.isString
                            }
                            ?.asString
                            ?.takeIf(OpenCodeServerProtocol::isSessionId)
                    }
                    .orEmpty()
            return OpenCodeAlertPreferences(
                sounds = data.objectMember("sounds")?.let(OpenCodeSoundSettings::parse),
                muted = sessions("muted"),
                open = sessions("open"),
                hidden = data.booleanMember("hidden") == true,
                automatic = data.booleanMember("auto") == true,
            )
        }
    }
}

private fun normalizeSoundId(id: String?, fallback: String): String {
    val value = id?.trim().orEmpty()
    if (value.isEmpty()) return fallback
    return if (value in OpenCodeSoundSettings.KNOWN_SOUND_IDS) value else fallback
}
