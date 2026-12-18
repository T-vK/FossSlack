package io.github.tvk.fossslack

/** Project only for display. Archive, read markers and alert cursors always use the full room. */
internal fun Room.regular(): Room? = when (notifyMode) {
    NotifyMode.ALL -> this
    NotifyMode.MUTED -> null
    NotifyMode.MENTIONS -> copy(
        unread = mentions, unreadExact = mentionsKnown,
        latest = mentionOrder ?: lastMention.takeUnless { it == "0" } ?: if (mentions > 0) latest else "0",
    )
}

internal data class RoomPreference(
    val mode: NotifyMode? = null, val order: String? = null, val mentions: Int = 0,
    val pendingAfter: String? = null,
)

/** Remember a separate timestamp for Home so ordinary traffic can still sort Archive.
 * A Slack count increase is a fallback when a snapshot omits the mention timestamp.
 * Save the count with it so an app restart cannot promote the same mention twice. */
internal class Archive(
    private val load: (Account, String) -> RoomPreference = { _, _ -> RoomPreference() },
    private val save: (Account, String, RoomPreference) -> Unit = { _, _, _ -> },
) {
    private val settings = mutableMapOf<String, RoomPreference>()
    fun clear() = settings.clear()

    private fun get(account: Account, id: String) = settings.getOrPut(id) { load(account, id) }

    fun apply(account: Account, room: Room, previous: Room?): Room =
        update(account, room, previous, get(account, room.id).mode)

    fun update(account: Account, room: Room, previous: Room?, mode: NotifyMode?): Room {
        val saved = get(account, room.id)
        val current = room.copy(notifyOverride = mode)
        val pref = if (current.notifyMode != NotifyMode.MENTIONS) RoomPreference(mode) else {
            val base = saved.order ?: previous?.latest ?: "0"
            // A history preview may resolve a count-only poll to a precise, earlier
            // mention followed by uninteresting traffic in that same poll.
            val after = saved.pendingAfter ?: base
            when {
                current.lastMention.toBigDecimal() > after.toBigDecimal() ->
                    RoomPreference(mode, current.lastMention, current.mentions)
                current.mentions > saved.mentions && current.latest.toBigDecimal() > base.toBigDecimal() ->
                    RoomPreference(mode, current.latest, current.mentions, after)
                else -> RoomPreference(mode, base, current.mentions, saved.pendingAfter.takeIf { current.mentions > 0 })
            }
        }
        if (saved != pref) {
            settings[room.id] = pref
            save(account, room.id, pref)
        }
        return current.copy(mentionOrder = pref.order)
    }
}
