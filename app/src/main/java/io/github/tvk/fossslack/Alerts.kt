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
        current: () -> Boolean = { true },
        hints: List<PushHint> = emptyList(),
        visibleThread: () -> String? = { null },
        post: (Room, Message) -> Unit,
    ) {
        // A push can beat client.counts. Read only authenticated, joined rooms
        // and ignore hints for muted conversations or an unknown workspace.
        val priority = hints.take(8).mapNotNull { hint ->
            val room = rooms.find { it.id == hint.room && it.notifyMode != NotifyMode.MUTED }
            room?.let { it to hint.thread }
        }.distinct()
        val checked = priority.filter { it.second == null }.map { it.first.id }.toSet()
        // Bound fan-out even when joining a workspace with many unread DMs.
        val interesting = rooms.filter { room ->
            if (room.notifyMode == NotifyMode.MUTED) {
                read(room.id, room.latest)
                return@filter false
            }
            if (room.id in checked || room.unread == 0 || (!room.direct && room.mentionsKnown && room.mentions == 0)) return@filter false
            val after = maxOf(cursor(room.id), room.lastRead, compareBy { it.toBigDecimal() })
            room.latest == "0" || room.latest.toBigDecimal() > after.toBigDecimal()
        }
        val regular = List(minOf(4, interesting.size)) {
            next %= interesting.size
            interesting[next++] to null
        }
        for ((room, thread) in priority + regular) {
            if (!current()) return
            val after = maxOf(cursor(room.id), room.lastRead, compareBy { it.toBigDecimal() })
            val messages = try {
                if (thread == null) slack.history(room.id, after)
                else slack.replies(room.id, thread, after).filter { it.id != thread }
            } catch (e: SlackError) {
                if (e.code == "channel_not_found" || e.code == "not_in_channel" ||
                    (thread != null && e.code == "thread_not_found")) continue
                throw e
            }
            if (!current()) return
            val cursor = maxOf(after.toBigDecimal(), cursor(room.id).toBigDecimal())
            val fresh = messages.filter { it.id.toBigDecimal() > cursor }
            val alert = fresh.lastOrNull { !it.mine && (room.direct || it.mentionsMe) }
            val showing = if (thread == null) visibleRoom() == room.id else visibleThread() == thread
            if (alert != null && !showing) post(room, alert)
            fresh.lastOrNull()?.let { message -> read(room.id, message.id) }
        }
    }
}
