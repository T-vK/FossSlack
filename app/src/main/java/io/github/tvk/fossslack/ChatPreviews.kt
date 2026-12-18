package io.github.tvk.fossslack

import kotlinx.coroutines.*

/**
 * Slack's unread summary often omits message text or even the latest timestamp.
 * Fill gaps progressively while visible. Bound parallel requests, coalesce work
 * and keep it independent of notification delivery and opening a conversation.
 */
internal class ChatPreviews(
    private val scope: CoroutineScope,
    private val client: Slack,
    private val now: () -> Long,
    private val pausedUntil: () -> Long,
    private val error: suspend (SlackError) -> Unit,
    private val update: (Room) -> Unit,
) {
    private val queue = linkedSetOf<String>()
    private val lastCheck = mutableMapOf<String, Long>()
    private val workers = mutableListOf<Job>()
    private val dirty = mutableSetOf<String>()

    fun invalidate(id: String) { dirty.add(id) }

    fun stop() {
        workers.forEach { it.cancel() }
        workers.clear()
        queue.clear()
    }

    fun enqueue(rooms: List<Room>, force: Boolean) {
        val ids = rooms.mapTo(mutableSetOf(), Room::id)
        queue.retainAll(ids)
        lastCheck.keys.retainAll(ids)
        dirty.retainAll(ids)
        val sorted = rooms.sortedWith(
            compareByDescending<Room> { it.id in dirty }.thenByDescending { it.unread > 0 }
                .thenByDescending { maxOf(it.latest.toBigDecimal(), it.lastRead.toBigDecimal()) }
        )
        val tasks = linkedSetOf<String>()
        for (room in sorted) {
            val age = lastCheck[room.id]?.let { now() - it } ?: Long.MAX_VALUE
            val needsText = !room.hasPreview || room.latest == "0"
            val needsCount = room.unread > 0 && !room.unreadExact
            val checkMention = room.notifyMode == NotifyMode.MENTIONS && !room.mentionsKnown && room.unread > 0
            if (room.id in dirty || force || (needsText && age >= 180_000) || (checkMention && age >= 30_000) ||
                (needsCount && age >= 30_000)) tasks.add(room.id)
        }
        dirty.clear()
        if (tasks.isEmpty()) return
        // New events should jump the queue on large workspaces.
        tasks.addAll(queue)
        queue.clear()
        queue.addAll(tasks)
        workers.removeAll { !it.isActive }
        repeat(minOf(2 - workers.size, queue.size)) {
            workers.add(scope.launch {
                while (isActive && queue.isNotEmpty()) {
                    val wait = pausedUntil() - now()
                    if (wait > 0) { delay(wait); continue }
                    val id = queue.firstOrNull() ?: break
                    queue.remove(id)
                    try {
                        val room = client.preview(id)
                        ensureActive()
                        lastCheck[id] = now()
                        if (room != null) update(room)
                    } catch (e: SlackError) {
                        ensureActive()
                        if (e.code == "ratelimited") queue.add(id)
                        else if (e.code == "offline") { dirty.add(id); break }
                        else lastCheck[id] = now()
                        if (e.code in setOf("ratelimited", "invalid_auth", "account_inactive", "token_revoked", "token_expired")) {
                            error(e)
                        }
                    }
                    // Avoid a burst of history requests from a fast connection.
                    if (queue.isNotEmpty()) delay(300)
                }
            })
        }
    }
}

internal fun Room.withRecent(previous: Room?): Room {
    if (previous == null) return this
    val newer = previous.latest.toBigDecimal() > latest.toBigDecimal()
    val fresh = previous.lastMention.toBigDecimal() > lastRead.toBigDecimal() &&
        previous.lastMention.toBigDecimal() > lastMention.toBigDecimal() &&
        (!mentionsKnown || previous.lastMention.toBigDecimal() > latest.toBigDecimal())
    val merged = if (!fresh) this else copy(
        lastMention = previous.lastMention, mentions = maxOf(mentions, previous.mentions),
    )
    if (!newer && previous.latest != latest) return merged
    return merged.copy(
        latest = if (newer) previous.latest else latest,
        preview = if (newer || !hasPreview) previous.preview else preview,
        previewParts = if (newer || !hasPreview) previous.previewParts else previewParts,
    )
}
