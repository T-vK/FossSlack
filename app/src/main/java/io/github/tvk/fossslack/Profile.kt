package io.github.tvk.fossslack

import kotlinx.serialization.json.*

internal interface StatusSchedule {
    fun read(): ScheduledStatus?
    fun replace(value: ScheduledStatus?)
}

internal fun ProfileStatus.payload() = buildJsonObject {
    put("status_text", text)
    put("status_emoji", emoji)
    put("status_expiration", expiresAt)
}

internal fun JsonObject.toStatus(): ProfileStatus {
    fun field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
    return ProfileStatus(field("status_text"), field("status_emoji"), field("status_expiration").toLongOrNull() ?: 0)
}

internal fun ProfileStatus.validate() {
    if (text.codePointCount(0, text.length) > 100 ||
        emoji.isNotEmpty() && !Regex(":[a-zA-Z0-9_+-]{1,100}:(:skin-tone-[2-6]:){0,2}").matches(emoji)
    ) throw SlackError("invalid_status")
}

private val unsupportedPreferences = setOf(
    "unknown_method", "deprecated_endpoint", "method_deprecated", "not_allowed_token_type", "missing_scope", "http_404",
)

internal class Profile(private val rpc: Rpc) {
    suspend fun get() = read(rpc.call("users.profile.get", emptyMap()))

    suspend fun presets(): List<StatusPreset> {
        // Prefer just the workspace settings. Some Slack clients only receive
        // these with userBoot, whose top-level prefs describe the individual.
        val settings = try {
            rpc.call("team.prefs.get", emptyMap())
        } catch (e: SlackError) {
            if (e.code !in unsupportedPreferences) throw e
            null
        }
        (settings?.get("prefs") as? JsonObject)?.statusPresets()?.let { return it }
        settings?.teamPreferences()?.statusPresets()?.let { return it }
        settings?.statusPresets()?.let { return it }
        return rpc.call("client.userBoot", emptyMap()).teamPreferences()?.statusPresets().orEmpty()
    }

    private fun JsonObject.teamPreferences() = (this["team"] as? JsonObject)?.get("prefs") as? JsonObject

    suspend fun set(status: ProfileStatus): ProfileStatus {
        status.validate()
        return read(rpc.call("users.profile.set", mapOf("profile" to status.payload().toString())))
    }

    private fun read(result: JsonObject): ProfileStatus =
        (result["profile"] as? JsonObject)?.toStatus() ?: throw SlackError("invalid_response")
}
