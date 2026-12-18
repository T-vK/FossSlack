package io.github.tvk.fossslack

import kotlinx.serialization.json.*

/** Duration in seconds, zero for no expiry, or [ALL_DAY] for the end of the local start day. */
data class StatusPreset(val text: String, val emoji: String, val duration: Long) {
    companion object {
        const val ALL_DAY = -1L
    }
}

private val relativeDuration = Regex("""([1-9][0-9]{0,4})_(minute|hour|day|week)s?""")

private fun String.durationSeconds(): Long? = when (this) {
    "all_day" -> StatusPreset.ALL_DAY
    "no_expiration" -> 0L
    else -> relativeDuration.matchEntire(this)?.let { match ->
        val (amount, unit) = match.destructured
        amount.toLong() * when (unit) {
            "minute" -> 60L
            "hour" -> 3600L
            "day" -> 86_400L
            else -> 604_800L
        }
    }
}

private fun JsonArray.string(index: Int) =
    (getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

// Slack sends [emoji, text, alternate text, expiration]. Don't turn a new or
// malformed expiration into a permanent status. Other rows can still be used.
private fun JsonArray.preset(): StatusPreset? {
    val emoji = string(0) ?: return null
    val text = string(1).orEmpty().ifBlank { string(2).orEmpty() }
    val duration = string(3)?.durationSeconds() ?: return null
    if (text.isBlank() && emoji.isBlank()) return null
    try {
        ProfileStatus(text, emoji).validate()
    } catch (_: SlackError) {
        return null
    }
    return StatusPreset(text, emoji, duration)
}

/** Null means the response omitted this preference. An empty list is authoritative. */
internal fun JsonObject.statusPresets(): List<StatusPreset>? {
    val customized = this["uses_customized_custom_status_presets"] as? JsonPrimitive
    if (customized?.booleanOrNull == false) return emptyList()
    val rows = this["custom_status_presets"] as? JsonArray ?: return null
    return rows.mapNotNull { (it as? JsonArray)?.preset() }.distinct()
}
