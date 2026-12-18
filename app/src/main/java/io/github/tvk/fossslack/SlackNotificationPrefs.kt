package io.github.tvk.fossslack

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

/** Per-session snapshot. The caller serializes reads and refreshes under the roster lock. */
internal class SlackNotificationPrefs(private val rpc: Rpc) {
    private var modes = emptyMap<String, NotifyMode>()
    private var refreshAt = Long.MIN_VALUE
    private var retryAt = Long.MIN_VALUE

    suspend fun refresh(now: Long, force: Boolean = false) {
        if (now < retryAt || (!force && now < refreshAt)) return
        try {
            val prefs = rpc.call("users.prefs.get", emptyMap())["prefs"] as? JsonObject
            // Preserve the last known mutes if Slack omits or corrupts the preference.
            modes = prefs?.notificationModes() ?: throw SlackError("invalid_response")
            refreshAt = now + 180_000
        } catch (e: SlackError) {
            refreshAt = Long.MIN_VALUE
            retryAt = now + (e.retrySeconds ?: 60).coerceIn(1, 3600) * 1000L
        }
    }

    fun mode(room: Room, userId: String?): NotifyMode {
        val mode = modes[room.id] ?: userId?.let(modes::get) ?: room.slackNotifyMode
        // Slack's mentions_dms policy already includes all direct messages.
        return if (room.direct && mode == NotifyMode.MENTIONS) NotifyMode.ALL else mode
    }
}

private val target = Regex("[CDGUW][A-Z0-9]+")

// Only explicit conversation overrides belong in Archive. A global default of
// mentions_dms is common and must not hide an entire workspace.
internal fun JsonObject.notificationModes(): Map<String, NotifyMode>? {
    val result = mutableMapOf<String, NotifyMode>()
    var recognized = false
    for (field in listOf("muted_channels", "muted_users")) {
        val ids = when (val value = this[field]) {
            is JsonPrimitive -> value.takeIf { it.isString }?.content?.split(',') ?: continue
            is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> continue
        }
        recognized = true
        for (id in ids.map(String::trim).filter(target::matches)) result[id] = NotifyMode.MUTED
    }
    // The web API usually returns a JSON string inside the enclosing JSON response.
    val notifications = when (val raw = this["all_notifications_prefs"]) {
        null -> return result.takeIf { recognized }
        is JsonObject -> raw
        is JsonPrimitive -> try {
            Json.parseToJsonElement(raw.content) as? JsonObject
        } catch (_: SerializationException) { null }
        else -> null
    }
    val channels = notifications?.get("channels") as? JsonObject ?: return null
    for ((id, item) in channels) {
        if (!target.matches(id) || item !is JsonObject) continue
        if ((item["muted"] as? JsonPrimitive)?.booleanOrNull == true) {
            result[id] = NotifyMode.MUTED
            continue
        }
        if (id in result) continue
        val mode = listOf("mobile", "desktop").firstNotNullOfOrNull { field ->
            when ((item[field] as? JsonPrimitive)?.contentOrNull) {
                "nothing", "none" -> NotifyMode.MUTED
                "mentions_dms", "mentions" -> NotifyMode.MENTIONS
                "everything", "all" -> NotifyMode.ALL
                else -> null
            }
        }
        if (mode != null) result[id] = mode
    }
    return result
}
