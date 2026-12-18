package io.github.tvk.fossslack

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val conversationId = Regex("[CGD][A-Z0-9]+")
private val userIdPattern = Regex("[UW][A-Z0-9]+")
private val unavailableContactFlags = listOf(
    "deleted", "is_bot", "is_app_user", "is_restricted", "is_ultra_restricted", "is_invited_user",
)
private val slackTimestamp = Regex("[0-9]{1,14}(?:\\.[0-9]{1,9})?")
private val unavailable = setOf(
    "unknown_method", "method_deprecated", "deprecated_endpoint", "not_allowed_token_type",
    "missing_scope", "no_permission", "team_is_restricted", "enterprise_is_restricted",
    "access_denied", "restricted_action", "feature_not_enabled", "http_403", "http_404",
)
private val unsupportedCounts = unavailable + setOf("invalid_arguments", "missing_argument", "invalid_response")
private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.flag(key: String) = str(key).toBooleanStrictOrNull()
private fun JsonObject.count(key: String) = str(key).toIntOrNull()?.coerceAtLeast(0)
private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.objects(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>()
private fun JsonObject.cursor() = obj("response_metadata")?.str("next_cursor").orEmpty().trim()
private fun invalid(): Nothing = throw SlackError("invalid_response")

/** One instance per authenticated workspace. No user or room data is persisted. */
class SlackClient(
    private val rpc: Rpc,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) : Slack {
    private val accountLock = Mutex()
    private var identity: Account? = null
    private val refreshLock = Mutex()
    @Volatile private var names: Map<String, String> = emptyMap()
    @Volatile private var directory: Map<String, Room> = emptyMap()
    private var contacts = emptyList<Contact>()
    private var selfDm: String? = null
    private var namesUntil = Long.MIN_VALUE
    private var roomsUntil = Long.MIN_VALUE
    private var presenceUntil = Long.MIN_VALUE
    private var manualAway = false
    private var active = false
    private var countsAvailable = true
    private var missingRooms = emptySet<String>()
    private val fallback = mutableMapOf<String, Room>()
    private var scanIndex = 0

    override suspend fun account(): Account = accountLock.withLock {
        identity ?: run {
            val result = rpc.call("auth.test", emptyMap())
            val team = result.str("team_id")
            val user = result.str("user_id")
            if (!team.matches(Regex("T[A-Z0-9]+")) || !userIdPattern.matches(user)) invalid()
            if (result.str("bot_id").isNotBlank()) throw SlackError("not_allowed_token_type")
            Account(result.str("team").ifBlank { team }, team, result.str("user").ifBlank { user }, user)
                .also { identity = it }
        }
    }

    override suspend fun inbox(): Inbox = refreshLock.withLock {
        val me = account()
        if (now() >= namesUntil) refreshNames(me)
        val refresh = now() >= roomsUntil
        if (refresh) refreshRooms(me)
        val counts = counts()
        val rooms = if (counts == null) {
            scanRooms()
        } else {
            // Pick up new DMs promptly. A stale unread for an archived channel
            // must not force a full membership refresh on every subsequent tick.
            val newRooms = counts.filter { (id, row) -> id !in directory && row.isUnread() }.keys
            if (!refresh && newRooms.any { it !in missingRooms }) refreshRooms(me)
            missingRooms = newRooms - directory.keys
            directory.values.map { room ->
                val info = counts[room.id]
                if (info == null) room.copy(unread = 0, mentions = 0)
                else room.withActivity(info)
            }
        }
        if (now() >= presenceUntil) {
            val result = rpc.call("users.getPresence", emptyMap())
            manualAway = result.flag("manual_away") == true
            active = result.str("presence") == "active"
            presenceUntil = now() + 30_000
        }
        Inbox(rooms, if (manualAway) Presence.AWAY else Presence.AUTO, active, contacts)
    }

    private suspend fun refreshNames(me: Account) {
        val users = linkedMapOf(me.userId to me.user)
        val eligible = mutableSetOf<String>()
        try {
            forEachPage("users.list", "members", emptyMap()) { member ->
                val id = member.str("id")
                val profile = member.obj("profile")
                val label = profile?.str("display_name").orEmpty()
                    .ifBlank { profile?.str("real_name").orEmpty() }
                    .ifBlank { member.str("real_name") }
                    .ifBlank { member.str("name") }
                if (id.isNotBlank() && label.isNotBlank()) users[id] = label
                // Preserve display names in old conversations even for people who
                // are no longer available as recipients for a new message.
                if (userIdPattern.matches(id) && id != "USLACKBOT" && label.isNotBlank() &&
                    unavailableContactFlags.none { member.flag(it) == true }
                ) eligible.add(id)
            }
        } catch (e: SlackError) {
            if (e.code !in unavailable) throw e
            eligible.clear()
        }
        names = users
        eligible.add(me.userId)
        contacts = eligible.map { Contact(it, users.getValue(it)) }.sortedWith(
            compareBy<Contact> { it.id != me.userId }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
        )
        namesUntil = now() + 30 * 60_000
        roomsUntil = Long.MIN_VALUE
    }

    private suspend fun refreshRooms(me: Account) {
        val rooms = linkedMapOf<String, Room>()
        var notes: String? = null
        val args = mapOf("types" to "public_channel,private_channel,im,mpim", "exclude_archived" to "true")
        forEachPage("users.conversations", "channels", args) { entry ->
            val id = entry.str("id")
            if (!conversationId.matches(id) || entry.flag("is_archived") == true) return@forEachPage
            val im = entry.flag("is_im") == true || id.startsWith('D')
            val groupDm = entry.flag("is_mpim") == true
            if (im && entry.str("user") == me.userId) notes = id
            val title = when {
                im -> entry.str("user").let { names[it] ?: it }
                groupDm -> {
                    val members = (entry["members"] as? JsonArray).orEmpty().mapNotNull {
                        (it as? JsonPrimitive)?.contentOrNull
                    }.filterNot { it == me.userId }
                    members.joinToString { names[it] ?: it }.ifBlank {
                        entry.str("name").removePrefix("mpdm-").replace(Regex("-[0-9]+$"), "").replace("--", ", ")
                    }
                }
                else -> entry.str("name")
            }
            rooms[id] = Room(id, title.ifBlank { id }, im || groupDm).withActivity(entry)
        }
        directory = rooms
        selfDm = notes
        fallback.keys.retainAll(rooms.keys)
        roomsUntil = now() + 3 * 60_000
    }

    override suspend fun openDirect(userId: String): Room = refreshLock.withLock {
        if (!userIdPattern.matches(userId)) throw SlackError("invalid_user")
        val me = account()
        if (userId == me.userId) selfDm?.let { directory[it] }?.let { return@withLock it }
        val title = if (userId == me.userId) names[userId] ?: me.user else {
            if (now() >= namesUntil) refreshNames(me)
            contacts.find { it.id == userId }?.name ?: throw SlackError("user_not_found")
        }
        val args = mapOf("users" to userId, "return_im" to "true")
        val channel = rpc.call("conversations.open", args).obj("channel") ?: invalid()
        val id = channel.str("id")
        if (!id.startsWith('D') || !conversationId.matches(id) || channel.flag("is_im") == false ||
            channel.str("user").let { it.isNotBlank() && it != userId }
        ) invalid()
        roomsUntil = Long.MIN_VALUE
        val room = Room(id, title, direct = true).withActivity(channel)
        directory = directory + (id to room)
        if (userId == me.userId) selfDm = id
        room
    }

    private suspend fun forEachPage(
        method: String,
        field: String,
        args: Map<String, String>,
        consume: (JsonObject) -> Unit,
    ) {
        val params = args + ("limit" to "200")
        var cursor = ""
        val visited = mutableSetOf<String>()
        do {
            val page = rpc.call(method, if (cursor.isEmpty()) params else params + ("cursor" to cursor))
            (page.objects(field) ?: invalid()).forEach(consume)
            // Filtering may yield an empty page with a perfectly valid next cursor.
            cursor = page.cursor()
            if (!visited.add(cursor)) invalid()
        } while (cursor.isNotEmpty())
    }

    /**
     * Slack's web client has a single, undocumented unread summary endpoint.
     * Keep it isolated. When unavailable, use a small rotating Web API budget
     * independent of the number of joined conversations.
     */
    private suspend fun counts(): Map<String, JsonObject>? {
        if (!countsAvailable) return null
        val data = try {
            rpc.call("client.counts", emptyMap())
        } catch (e: SlackError) {
            if (e.code !in unsupportedCounts) throw e
            countsAvailable = false
            return null
        }
        val sections = listOf("channels", "groups", "ims", "mpims").mapNotNull { data.objects(it) }
        if (sections.isEmpty()) {
            countsAvailable = false
            return null
        }
        return sections.asSequence().flatten().filter { conversationId.matches(it.str("id")) }
            .associateBy { it.str("id") }
    }

    private suspend fun scanRooms(): List<Room> {
        val rooms = directory.values.toList()
        repeat(minOf(3, rooms.size)) {
            scanIndex %= rooms.size
            val room = rooms[scanIndex++]
            val args = mapOf("channel" to room.id)
            try {
                val detail = rpc.call("conversations.info", args).obj("channel") ?: invalid()
                var activity = room.withActivity(detail)
                // Unlike DMs, channel info may lack both latest and unread_count.
                if ("latest" !in detail && detail.count("unread_count") == null) {
                    val last = rpc.call("conversations.history", args + ("limit" to "1"))
                        .objects("messages")?.firstOrNull()
                    if (last != null) activity = room.withActivity(JsonObject(detail + ("latest" to last)))
                }
                fallback[room.id] = activity
            } catch (e: SlackError) {
                if (e.code != "channel_not_found" && e.code != "not_in_channel") throw e
                roomsUntil = Long.MIN_VALUE
                fallback.remove(room.id)
            }
        }
        return rooms.map { room -> fallback[room.id]?.copy(title = room.title) ?: room }
    }

    private fun JsonObject.isUnread() = flag("has_unreads") == true ||
        (count("mention_count") ?: 0) > 0 || (count("unread_count_display") ?: count("unread_count") ?: 0) > 0

    private fun Room.withActivity(info: JsonObject): Room {
        val read = info.str("last_read").takeIf(slackTimestamp::matches) ?: lastRead
        val end = (info.obj("latest")?.str("ts") ?: info.str("latest")).takeIf(slackTimestamp::matches) ?: latest
        val mentions = info.count("mention_count") ?: info.count("mention_count_display")
        val n = info.count("unread_count_display") ?: info.count("unread_count")
        // The web summary often has just a boolean. In this case 1 is a lower
        // bound, and latest (not the badge number) detects subsequent messages.
        val unreadFlag = info.flag("has_unreads") ?: n?.let { it > 0 } ?: (end.toBigDecimal() > read.toBigDecimal())
        return copy(
            unread = maxOf(n ?: 0, mentions ?: 0, if (unreadFlag) 1 else 0),
            lastRead = read,
            latest = end,
            mentions = mentions ?: 0,
            mentionsKnown = mentions != null,
        )
    }

    override suspend fun history(roomId: String, after: String?): List<Message> {
        val args = channel(roomId) + ("limit" to "100")
        val since = after?.takeUnless { it == "0" }
        if (since != null && !slackTimestamp.matches(since)) throw SlackError("invalid_ts")
        val boundary = since?.toBigDecimal()
        val me = account().userId
        val messages = linkedMapOf<String, Message>()
        val visited = mutableSetOf<String>()
        var params = if (since != null) args + ("oldest" to since) else args
        var pages = 0
        do {
            val page = rpc.call("conversations.history", params)
            val rows = page.objects("messages") ?: invalid()
            for (row in rows) {
                val ts = row.str("ts")
                if (!slackTimestamp.matches(ts) || row.flag("hidden") == true || row.str("subtype") == "message_deleted") continue
                if (boundary != null && ts.toBigDecimal() <= boundary) continue
                messages.getOrPut(ts) { message(row, ts, me) }
            }
            // Initial room view and catch-up are both bounded, even after long offline periods.
            if (since == null || ++pages >= 5) break
            val cursor = page.cursor()
            val oldest = rows.lastOrNull()?.str("ts")
            params = when {
                cursor.isNotEmpty() -> params + ("cursor" to cursor)
                page.flag("has_more") == true && oldest != null && slackTimestamp.matches(oldest) ->
                    (params - "cursor") + ("latest" to oldest)
                else -> break
            }
            if (!visited.add(cursor.ifEmpty { oldest.orEmpty() })) invalid()
        } while (true)
        return messages.values.sortedBy { it.id.toBigDecimal() }
    }

    private fun message(row: JsonObject, ts: String, me: String): Message {
        val user = row.str("user")
        val author = names[user] ?: row.str("username").ifBlank { row.obj("bot_profile")?.str("name").orEmpty() }
            .ifBlank { user }.ifBlank { "Slack" }
        val raw = row.str("text").ifBlank {
            row.objects("files")?.joinToString { it.str("name") }.orEmpty()
        }.ifBlank { row.objects("attachments")?.firstOrNull()?.str("fallback").orEmpty() }
            .ifBlank { "[Attachment]" }
        val (body, mentioned) = renderSlack(raw, me, names, directory)
        return Message(ts, author, body, user == me, mentioned)
    }

    private fun channel(id: String): Map<String, String> {
        if (!conversationId.matches(id)) throw SlackError("invalid_channel")
        return mapOf("channel" to id)
    }

    override suspend fun send(roomId: String, text: String) {
        if (text.isBlank()) throw SlackError("no_text")
        val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        rpc.call("chat.postMessage", channel(roomId) + mapOf(
            "text" to escaped, "unfurl_links" to "false", "unfurl_media" to "false",
        ))
    }

    override suspend fun mark(roomId: String, timestamp: String) {
        if (!slackTimestamp.matches(timestamp)) throw SlackError("invalid_ts")
        rpc.call("conversations.mark", channel(roomId) + ("ts" to timestamp))
    }

    override suspend fun presence(value: Presence) = refreshLock.withLock {
        val mode = if (value == Presence.AWAY) "away" else "auto"
        rpc.call("users.setPresence", mapOf("presence" to mode))
        presenceUntil = Long.MIN_VALUE
    }
}

private val slackEntity = Regex("<([^|<>]+)(?:\\|([^<>]*))?>")

/** Decode Slack entity markup exactly once. Escaped user input must never become a mention. */
internal fun renderSlack(
    text: String,
    me: String,
    users: Map<String, String>,
    rooms: Map<String, Room>,
): Pair<String, Boolean> {
    var mentioned = false
    val body = slackEntity.replace(text) { match ->
        val key = match.groupValues[1]
        val label = match.groupValues[2]
        val id = key.drop(1)
        when {
            key.startsWith('@') -> {
                if (id == me) mentioned = true
                "@" + (users[id] ?: label.ifBlank { id })
            }
            key.startsWith('#') -> "#" + (rooms[id]?.title ?: label.ifBlank { id })
            key == "!here" || key == "!channel" || key == "!everyone" -> {
                mentioned = true
                "@$id"
            }
            key.startsWith("!date^") || key.startsWith("!subteam^") -> label.ifBlank { id }
            key.startsWith("https://") || key.startsWith("http://") || key.startsWith("mailto:") ->
                label.ifBlank { key.removePrefix("mailto:") }
            else -> match.value
        }
    }
    return body.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&") to mentioned
}
