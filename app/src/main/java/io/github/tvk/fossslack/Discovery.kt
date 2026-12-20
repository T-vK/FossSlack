package io.github.tvk.fossslack

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

data class SearchHit(val room: Room, val message: Message)
data class SearchResults(val hits: List<SearchHit>, val more: Boolean = false)
data class PublicChannel(val id: String, val name: String, val purpose: String = "")

interface Discovery {
    suspend fun search(query: String, roomId: String?, page: Int): SearchResults
    suspend fun context(hit: SearchHit): List<Message>
    suspend fun channels(): List<PublicChannel>
    suspend fun join(channel: PublicChannel): Room
    suspend fun members(roomId: String): Set<String>
    suspend fun invite(roomId: String, users: List<String>)
}

internal class ScopedDiscovery(
    private val source: Discovery,
    private val active: () -> Boolean,
    private val joined: (Room) -> Unit,
) : Discovery {
    private suspend fun <T> scoped(block: suspend Discovery.() -> T): T {
        fun checkOwner() { if (!active()) throw CancellationException("Workspace closed") }
        currentCoroutineContext().ensureActive()
        checkOwner()
        val value = source.block()
        currentCoroutineContext().ensureActive()
        checkOwner()
        return value
    }

    override suspend fun search(query: String, roomId: String?, page: Int): SearchResults =
        scoped { this.search(query, roomId, page) }
    override suspend fun context(hit: SearchHit): List<Message> = scoped { this.context(hit) }
    override suspend fun channels(): List<PublicChannel> = scoped { this.channels() }
    override suspend fun join(channel: PublicChannel): Room = scoped { this.join(channel) }.also(joined)
    override suspend fun members(roomId: String): Set<String> = scoped { this.members(roomId) }
    override suspend fun invite(roomId: String, users: List<String>) = scoped { this.invite(roomId, users) }
}

private fun JsonObject.field(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.yes(name: String) = field(name) == "true"
private fun invalidDiscovery(): Nothing = throw SlackError("invalid_response")
private fun JsonObject.rows(name: String) = get(name) as? JsonArray ?: invalidDiscovery()
private val channelId = Regex("[CG][A-Z0-9]+")
private val personId = Regex("[UW][A-Z0-9]+")
private val searchName = Regex("""[\p{L}\p{N}_.-]+""")
private val permalinkThread = Regex("""[?&]thread_ts=([0-9.]+)(?:&|$)""")

internal class SlackDiscovery(
    private val rpc: Rpc,
    private val account: suspend () -> Account,
    private val rooms: () -> Map<String, Room>,
    private val contacts: () -> List<Contact>,
    private val parse: (JsonObject, String, String) -> Message,
    private val joined: suspend (Room) -> Unit,
    private val groupNames: () -> Map<String, String> = { emptyMap() },
) : Discovery {
    private var offered = emptyMap<String, PublicChannel>()

    private fun known(id: String): Room {
        if (!conversationId.matches(id)) throw SlackError("invalid_channel")
        return rooms()[id] ?: throw SlackError("channel_not_found")
    }

    private fun channel(id: String): Room = known(id).also {
        if (it.direct || !channelId.matches(id)) throw SlackError("invalid_channel")
    }

    // https://docs.slack.dev/reference/methods/search.messages/
    // Names narrow the server query. Always check the actual conversation ID as
    // well, including for group DMs and queries with additional in: modifiers.
    private fun scope(room: Room): String {
        val peer = room.memberId
        if (room.direct && peer != null && personId.matches(peer)) return " in:<@$peer>"
        val name = if (room.direct) groupNames()[room.id].orEmpty() else room.title
        return if (searchName.matches(name)) " in:$name" else ""
    }

    override suspend fun search(query: String, roomId: String?, page: Int): SearchResults {
        if (query.isBlank() || page < 1) throw SlackError("invalid_query")
        val filter = roomId?.let { scope(known(it)) }.orEmpty()
        val me = account()
        val result = rpc.call("search.messages", mapOf(
            "query" to query.trim() + filter, "team_id" to me.teamId,
            "sort" to "timestamp", "sort_dir" to "desc", "page" to page.toString(), "count" to "40",
        ))["messages"] as? JsonObject ?: invalidDiscovery()
        val hits = result.rows("matches").mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val channel = row["channel"] as? JsonObject ?: return@mapNotNull null
            val id = channel.field("id").ifBlank {
                val peer = channel.field("name")
                if (!personId.matches(peer)) return@mapNotNull null
                rooms().values.singleOrNull { it.direct && it.memberId == peer }?.id ?: return@mapNotNull null
            }
            val ts = row.field("ts")
            if (!conversationId.matches(id) || !slackTimestamp.matches(ts) || roomId != null && id != roomId ||
                row.yes("hidden") || row.field("subtype") == "message_deleted" ||
                channel.field("context_team_id").let { it.isNotBlank() && it != me.teamId }
            ) return@mapNotNull null
            val room = rooms()[id] ?: Room(id, channel.field("name").ifBlank { id },
                id.startsWith('D') || channel.yes("is_im") || channel.yes("is_mpim"))
            val message = parse(row, ts, me.userId)
            val root = message.threadTs ?: permalinkThread.find(row.field("permalink"))
                ?.groupValues?.get(1)?.takeIf(slackTimestamp::matches)
            SearchHit(room, message.copy(threadTs = root))
        }.distinctBy { it.room.id to it.message.id }
        val pages = (result["pagination"] as? JsonObject)?.field("page_count")?.toIntOrNull()
            ?: (result["paging"] as? JsonObject)?.field("pages")?.toIntOrNull()
        val more = if (pages != null) page < pages else
            (result.field("total").toLongOrNull() ?: 0L) > page * 40L
        return SearchResults(hits, more)
    }

    // A point-in-time window never changes the unread cursor or the active timeline.
    override suspend fun context(hit: SearchHit): List<Message> {
        val anchor = hit.message
        val root = anchor.threadTs?.takeUnless { it == anchor.id }
        if (!conversationId.matches(hit.room.id) || !slackTimestamp.matches(anchor.id) ||
            root != null && !slackTimestamp.matches(root)
        ) throw SlackError("invalid_arguments")
        val me = account()
        val args = mapOf("channel" to hit.room.id, "limit" to "15", "inclusive" to "true")
        val page = if (root == null) rpc.call("conversations.history", args + ("latest" to anchor.id))
            else rpc.call("conversations.replies", args + mapOf("ts" to root, "oldest" to anchor.id))
        return page.rows("messages").mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            val ts = row.field("ts")
            if (!slackTimestamp.matches(ts) || row.yes("hidden") || row.field("subtype") == "message_deleted" ||
                root != null && row.field("thread_ts").ifBlank { root } != root
            ) return@mapNotNull null
            parse(row, ts, me.userId)
        }.distinctBy(Message::id).sortedBy { it.id.toBigDecimal() }
    }

    private suspend fun pages(method: String, key: String, args: Map<String, String>, consume: (JsonElement) -> Unit) {
        var cursor = ""
        val seen = mutableSetOf<String>()
        val params = args + ("limit" to "200")
        do {
            val page = rpc.call(method, if (cursor.isEmpty()) params else params + ("cursor" to cursor))
            page.rows(key).forEach(consume)
            cursor = (page["response_metadata"] as? JsonObject)?.field("next_cursor").orEmpty().trim()
            if (!seen.add(cursor)) invalidDiscovery()
        } while (cursor.isNotEmpty())
    }

    override suspend fun channels(): List<PublicChannel> {
        val me = account()
        val channels = linkedMapOf<String, PublicChannel>()
        pages("conversations.list", "channels", mapOf(
            "types" to "public_channel", "exclude_archived" to "true", "team_id" to me.teamId,
        )) { item ->
            val row = item as? JsonObject ?: return@pages
            val id = row.field("id")
            val name = row.field("name")
            if (!channelId.matches(id) || name.isBlank() || id in rooms() || row.yes("is_member") ||
                row.yes("is_archived") || row.yes("is_private") || row.yes("is_im") || row.yes("is_mpim") ||
                row.field("context_team_id").let { it.isNotBlank() && it != me.teamId }
            ) return@pages
            channels[id] = PublicChannel(id, name, (row["purpose"] as? JsonObject)?.field("value").orEmpty())
        }
        offered = channels
        return channels.values.sortedBy { it.name.lowercase() }
    }

    override suspend fun join(channel: PublicChannel): Room {
        if (offered[channel.id] != channel) throw SlackError("channel_not_found")
        rooms()[channel.id]?.let { return it }
        val result = rpc.call("conversations.join", mapOf("channel" to channel.id))
        val row = result["channel"] as? JsonObject ?: invalidDiscovery()
        if (row.field("id") != channel.id || row.field("is_member") == "false" || row.yes("is_archived") ||
            row.yes("is_private") || row.yes("is_mpim") || row.yes("is_im")
        ) invalidDiscovery()
        val room = Room(channel.id, row.field("name").ifBlank { channel.name }, false)
        joined(room)
        return room
    }

    override suspend fun members(roomId: String): Set<String> {
        channel(roomId)
        val members = mutableSetOf<String>()
        pages("conversations.members", "members", mapOf("channel" to roomId)) { item ->
            members.add((item as? JsonPrimitive)?.contentOrNull ?: invalidDiscovery())
        }
        return members
    }

    override suspend fun invite(roomId: String, users: List<String>) {
        channel(roomId)
        val me = account()
        val eligible = contacts().mapTo(mutableSetOf()) { it.id }
        if (users.size !in 1..1000 || users.distinct().size != users.size ||
            users.any { !personId.matches(it) || it == me.userId || it !in eligible }
        ) throw SlackError("invalid_user")
        val result = rpc.call("conversations.invite", mapOf("channel" to roomId, "users" to users.joinToString(",")))
        val row = result["channel"] as? JsonObject ?: invalidDiscovery()
        if (row.field("id") != roomId) invalidDiscovery()
    }
}
