package io.github.tvk.fossslack

/** One cursor per conversation. Never alert on the existing backlog when switching alerts on. */
internal class Alerts(
    private val since: String,
    private val load: (String) -> String? = { null },
    private val save: (String, String) -> Unit = { _, _ -> },
) {
    private val seen = mutableMapOf<String, String>()
    private var next = 0

    private fun cursor(id: String) = seen.getOrPut(id) {
        load(id)?.takeIf { (it.toBigDecimalOrNull() ?: return@takeIf false) > since.toBigDecimal() } ?: since
    }

    fun read(id: String, ts: String) {
        if (ts.toBigDecimal() > cursor(id).toBigDecimal()) {
            seen[id] = ts
            save(id, ts)
        }
    }

    // WebSocket and polling share the same cursor. A concurrent history request
    // rechecks it after network I/O, so a live delivery cannot be posted twice.
    fun live(room: Room, message: Message, visible: Boolean, post: (Room, Message) -> Unit) {
        if (room.notifyMode == NotifyMode.MUTED) {
            read(room.id, message.id)
            return
        }
        val ts = message.id.toBigDecimal()
        if (message.mine || (!room.direct && !message.mentionsMe) ||
            ts <= room.lastRead.toBigDecimal() || ts <= cursor(room.id).toBigDecimal()) return
        if (!visible) post(room, message)
        read(room.id, message.id)
    }

    suspend fun poll(
        rooms: List<Room>,
        slack: Slack,
        visibleRoom: () -> String?,
        post: (Room, Message) -> Unit,
    ) {
        // Bound fan-out even when joining a workspace with many unread DMs.
        val interesting = rooms.filter { room ->
            if (room.notifyMode == NotifyMode.MUTED) {
                read(room.id, room.latest)
                return@filter false
            }
            if (room.unread == 0 || (!room.direct && room.mentionsKnown && room.mentions == 0)) return@filter false
            val after = maxOf(cursor(room.id), room.lastRead, compareBy { it.toBigDecimal() })
            room.latest == "0" || room.latest.toBigDecimal() > after.toBigDecimal()
        }
        repeat(minOf(4, interesting.size)) {
            next %= interesting.size
            val room = interesting[next++]
            val after = maxOf(cursor(room.id), room.lastRead, compareBy { it.toBigDecimal() })
            val messages = try {
                slack.history(room.id, after)
            } catch (e: SlackError) {
                if (e.code == "channel_not_found" || e.code == "not_in_channel") return@repeat
                throw e
            }
            val cursor = maxOf(after.toBigDecimal(), cursor(room.id).toBigDecimal())
            val fresh = messages.filter { it.id.toBigDecimal() > cursor }
            val alert = fresh.lastOrNull { !it.mine && (room.direct || it.mentionsMe) }
            if (alert != null && visibleRoom() != room.id) post(room, alert)
            fresh.lastOrNull()?.let { message -> read(room.id, message.id) }
        }
    }
}
