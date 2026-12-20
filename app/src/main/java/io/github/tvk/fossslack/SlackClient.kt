package io.github.tvk.fossslack

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal val conversationId = Regex("[CGD][A-Z0-9]+")
private val conversationSections = listOf("channels", "groups", "ims", "mpims")
private val userIdPattern = Regex("[UW][A-Z0-9]+")
private val unavailableContactFlags = listOf(
    "deleted", "is_bot", "is_app_user", "is_restricted", "is_ultra_restricted", "is_invited_user",
)
internal val slackTimestamp = Regex("[0-9]{1,14}(?:\\.[0-9]{1,9})?")
private val avatarFields = listOf("image_192", "image_72", "image_128", "image_48", "image_512", "image_32", "image_24")
private val messageSubtypes = setOf("", "bot_message", "file_share", "thread_broadcast", "reply_broadcast", "me_message")
private val whitespace = Regex("\\s+")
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
private fun JsonObject.visibleMessage(): Boolean =
    flag("hidden") != true && str("subtype") in messageSubtypes && str("type").let { it.isBlank() || it == "message" } &&
        (str("text").isNotBlank() || !objects("blocks").isNullOrEmpty() ||
            !objects("files").isNullOrEmpty() || !objects("attachments").isNullOrEmpty())
private fun invalid(): Nothing = throw SlackError("invalid_response")

private fun latestMention(vararg times: String?): String =
    times.filterNotNull().filter(slackTimestamp::matches).maxByOrNull { it.toBigDecimal() } ?: "0"

// Keep generated labels separate so changing language never rewrites Slack content.
internal fun Message.previewParts() = PreviewParts(mine, when {
    text.isNotBlank() || !images.firstOrNull()?.description.isNullOrBlank() -> null
    images.isNotEmpty() -> R.string.chat_shared_image
    else -> R.string.chat_attachment
})

internal fun Message.summary(roomId: String): String {
    val prefix = when {
        mine -> ""
        roomId.startsWith('D') || author == "Slack" -> ""
        else -> "$author: "
    }
    val body = text.ifBlank { images.firstOrNull()?.description.orEmpty() }
    val line = (prefix + body).replace(whitespace, " ").trim()
    return if (line.length <= 180) line else line.take(179).trimEnd { it.isHighSurrogate() } + "…"
}

/** One instance per authenticated workspace. No user or room data is persisted. */
internal class SlackClient(
    private val rpc: Rpc,
    override val connection: PresenceConnection? = null,
    private val notificationPrefs: SlackNotificationPrefs? = null,
    private val nativeDirectory: Boolean = false,
    private val epochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) : Slack {
    override val profile = Profile(rpc)
    private val uploads by lazy { SlackUploads(rpc) }
    override val discovery: Discovery by lazy {
        SlackDiscovery(rpc, ::account, { directory }, { contacts },
            parse = { row, ts, me -> message(row, ts, me) },
            joined = { room ->
                refreshLock.withLock {
                    directory = directory + (room.id to room)
                    roomsUntil = Long.MIN_VALUE
                }
            },
            groupNames = { groupSearchNames },
        )
    }
    private val accountLock = Mutex()
    private var identity: Account? = null
    private val refreshLock = Mutex()
    // A long roster refresh must not delay activity checks or changes to manual Away.
    private val presenceLock = Mutex()
    @Volatile private var names: Map<String, String> = emptyMap()
    @Volatile private var directory: Map<String, Room> = emptyMap()
    @Volatile private var groupSearchNames: Map<String, String> = emptyMap()
    @Volatile private var avatars = emptyMap<String, String>()
    // The latest server snapshot deliberately stays separate from summaries
    // fetched on demand. Preview reads must never move Slack's read cursor.
    @Volatile private var activity = emptyMap<String, Room>()
    private val previews = mutableMapOf<String, Room>()
    private var contacts = emptyList<Contact>()
    private var selfDm: String? = null
    private var memberStatuses: Map<String, ProfileStatus> = emptyMap()
    private var manualNamesAfter = Long.MIN_VALUE
    private var namesUntil = Long.MIN_VALUE
    private var roomsUntil = Long.MIN_VALUE
    private var presenceUntil = Long.MIN_VALUE
    private var status = PresenceStatus(Presence.AUTO, active = false)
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

    override suspend fun inbox(forcePresence: Boolean): Inbox = refreshLock.withLock {
        val me = account()
        val rooms = coroutineScope {
            val settings = notificationPrefs?.let { async { it.refresh(now(), forcePresence) } }
            val roster = readRooms(me, forcePresence)
            settings?.await()
            roster.map { it.withMemberSettings() }
        }
        val current = presenceLock.withLock {
            if (forcePresence || now() >= presenceUntil) readPresence() else status
        }
        activity = rooms.associateBy(Room::id)
        Inbox(rooms.map { it.withPreview().withObservedMention() }, current.mode, current.active, contacts, avatarUrl = avatars[me.userId])
    }

    private fun Room.withMemberSettings(): Room {
        val mode = notificationPrefs?.mode(this, memberId) ?: slackNotifyMode
        val emoji = memberId?.let(memberStatuses::get)?.takeIf {
            it.expiresAt == 0L || it.expiresAt > epochSeconds()
        }?.emoji.orEmpty()
        return if (mode == slackNotifyMode && emoji == statusEmoji) this
            else copy(slackNotifyMode = mode, statusEmoji = emoji)
    }

    // Missing mention counts are common on the conversations.info fallback.
    // Keep an observed unread mention across sparse polls without inventing an exact count.
    private fun Room.withObservedMention(): Room =
        if (!direct && !mentionsKnown && mentions == 0 && unread > 0 &&
            lastMention.toBigDecimal() > lastRead.toBigDecimal()
        ) copy(mentions = 1) else this

    private suspend fun readRooms(me: Account, manual: Boolean): List<Room> {
        val refreshProfiles = manual && now() >= manualNamesAfter && directory.values.any { it.memberId != null }
        if (refreshProfiles || now() >= namesUntil) refreshNames(me)
        val refresh = now() >= roomsUntil
        // Native boot entries can omit is_mpim. Use the same poll's counts
        // sections to distinguish group DMs from private channels.
        if (refresh && !nativeDirectory) refreshRooms(me)
        val counts = counts()
        if (refresh && nativeDirectory) refreshRooms(me, counts)
        return if (counts == null) {
            scanRooms(me.userId)
        } else {
            // Pick up new DMs promptly. A stale unread for an archived channel
            // must not force a full membership refresh on every subsequent tick.
            val newRooms = counts.filter { (id, row) -> id !in directory && row.isUnread() }.keys
            if (!refresh && newRooms.any { it !in missingRooms }) refreshRooms(me, counts)
            missingRooms = newRooms - directory.keys
            directory.values.map { room ->
                val info = counts[room.id]
                if (info == null) room.copy(unread = 0, mentions = 0, unreadExact = true)
                else room.withActivity(info, me.userId)
            }
        }
    }

    override suspend fun refreshPresence(): PresenceStatus = presenceLock.withLock { readPresence() }

    // Both hello refreshes and regular polling share the same server-authoritative
    // cache. A failed or cancelled refresh leaves it expired for the next poll.
    private suspend fun readPresence(): PresenceStatus {
        presenceUntil = Long.MIN_VALUE
        val result = rpc.call("users.getPresence", emptyMap())
        val mode = if (result.flag("manual_away") == true) Presence.AWAY else Presence.AUTO
        val active = when (result.str("presence")) {
            "active" -> mode == Presence.AUTO
            "away" -> false
            else -> invalid()
        }
        status = PresenceStatus(mode, active)
        presenceUntil = now() + if (!active && mode == Presence.AUTO) 5_000 else 30_000
        return status
    }

    private suspend fun refreshNames(me: Account) {
        val users = linkedMapOf(me.userId to me.user)
        val pictures = mutableMapOf<String, String>()
        val handles = mutableMapOf<String, String>()
        val statuses = mutableMapOf<String, ProfileStatus>()
        val eligible = mutableSetOf<String>()
        try {
            forEachPage("users.list", "members", emptyMap()) { member ->
                val id = member.str("id")
                val profile = member.obj("profile")
                if (profile != null && userIdPattern.matches(id)) {
                    avatarFields.firstNotNullOfOrNull { field ->
                        profile.str(field).takeIf { it.isNotBlank() }?.mediaUrl()
                    }?.let { pictures[id] = it }
                    if (member.flag("deleted") != true) profile.memberStatus()?.let { statuses[id] = it }
                }
                val label = profile?.str("display_name").orEmpty()
                    .ifBlank { profile?.str("real_name").orEmpty() }
                    .ifBlank { member.str("real_name") }
                    .ifBlank { member.str("name") }
                if (id.isNotBlank() && label.isNotBlank()) {
                    users[id] = label
                    val handle = member.str("name")
                    if (handle.isNotBlank() && handle != label) handles[id] = handle
                }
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
        avatars = pictures
        memberStatuses = statuses
        eligible.add(me.userId)
        contacts = eligible.map { Contact(it, users.getValue(it), handles[it].orEmpty()) }.sortedWith(
            compareBy<Contact> { it.id != me.userId }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
        )
        namesUntil = now() + 30 * 60_000
        manualNamesAfter = now() + 60_000
        roomsUntil = Long.MIN_VALUE
    }

    // Keep only the emoji and expiry from the existing users.list response.
    // An invalid timestamp must not turn a temporary status into a permanent one.
    private fun JsonObject.memberStatus(): ProfileStatus? {
        val emoji = str("status_emoji").takeIf { it.isNotEmpty() } ?: return null
        val expires = if ("status_expiration" in this) str("status_expiration").toLongOrNull() ?: return null else 0L
        val status = ProfileStatus(emoji = emoji, expiresAt = expires)
        return try {
            status.validate()
            status.takeIf { expires == 0L || expires > epochSeconds() }
        } catch (_: SlackError) { null }
    }

    private suspend fun refreshRooms(me: Account, counts: Map<String, JsonObject>? = null) {
        val rooms = linkedMapOf<String, Room>()
        val groups = mutableMapOf<String, String>()
        val entries = if (nativeDirectory) nativeRows("client.userBoot") else {
            val rows = linkedMapOf<String, JsonObject>()
            val args = mapOf("types" to "public_channel,private_channel,im,mpim", "exclude_archived" to "true")
            forEachPage("users.conversations", "channels", args) { entry ->
                val id = entry.str("id")
                if (conversationId.matches(id) && entry.flag("is_archived") != true) rows[id] = entry
            }
            rows
        }
        var notes: String? = null
        for ((id, entry) in entries) {
            val im = entry.flag("is_im") == true || id.startsWith('D')
            val groupDm = entry.flag("is_mpim") == true || (nativeDirectory && counts?.get(id)?.flag("is_mpim") == true)
            if (nativeDirectory && im && !userIdPattern.matches(entry.str("user"))) continue
            if (im && entry.str("user") == me.userId) notes = id
            val title = when {
                im -> entry.str("user").let { names[it] ?: it }
                groupDm -> {
                    // Slack search uses the group's API name, not the participant labels.
                    groups[id] = entry.str("name")
                    val members = (entry["members"] as? JsonArray).orEmpty().mapNotNull {
                        (it as? JsonPrimitive)?.contentOrNull
                    }.filter { it != me.userId && userIdPattern.matches(it) }.distinct()
                    members.joinToString { names[it] ?: it }.ifBlank {
                        entry.str("name").removePrefix("mpdm-").replace(Regex("-[0-9]+$"), "").replace("--", ", ")
                    }
                }
                else -> entry.str("name")
            }
            val memberId = entry.str("user").takeIf { im && !groupDm && userIdPattern.matches(it) }
            rooms[id] = Room(id, title.ifBlank { id }, im || groupDm,
                avatarUrl = memberId?.let(avatars::get), memberId = memberId)
        }
        // Resolve channel references only once the entire paged directory is known.
        directory = rooms.mapValues { (id, room) -> room.withActivity(entries.getValue(id), me.userId, rooms) }
        groupSearchNames = groups
        selfDm = notes
        fallback.keys.retainAll(rooms.keys)
        previews.keys.retainAll(rooms.keys)
        roomsUntil = now() + 3 * 60_000
    }

    override suspend fun openDirect(userId: String): Room = refreshLock.withLock {
        if (!userIdPattern.matches(userId)) throw SlackError("invalid_user")
        val me = account()
        if (userId == me.userId) selfDm?.let { directory[it] }?.let { return@withLock it.withMemberSettings() }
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
        val room = Room(id, title, direct = true, avatarUrl = avatars[userId], memberId = userId)
            .withActivity(channel, me.userId)
        directory = directory + (id to room)
        if (userId == me.userId) selfDm = id
        room.withMemberSettings()
    }

    private suspend fun forEachPage(
        method: String,
        field: String,
        args: Map<String, String>,
        consume: (JsonObject) -> Unit,
    ) {
        forEachResponse(method, args + ("limit" to "200")) { page ->
            (page.objects(field) ?: invalid()).forEach(consume)
        }
    }

    private suspend fun forEachResponse(
        method: String,
        params: Map<String, String>,
        consume: (JsonObject) -> Unit,
    ) {
        var cursor = ""
        val visited = mutableSetOf<String>()
        do {
            val page = rpc.call(method, if (cursor.isEmpty()) params else params + ("cursor" to cursor))
            consume(page)
            // Filtering may yield an empty page with a perfectly valid next cursor.
            cursor = page.cursor()
            if (!visited.add(cursor)) invalid()
        } while (cursor.isNotEmpty())
    }

    // Both native endpoints group conversations by kind. Only the boot response
    // grants membership. Counts may be sparse or refer to rooms that were left.
    private suspend fun nativeRows(method: String): Map<String, JsonObject> {
        val rows = linkedMapOf<String, JsonObject>()
        val excluded = mutableSetOf<String>()
        forEachResponse(method, emptyMap()) { page ->
            if (conversationSections.none { page[it] is JsonArray }) invalid()
            for (section in conversationSections) {
                for (entry in page.objects(section) ?: continue) {
                    val id = entry.str("id")
                    if (!conversationId.matches(id) || id in excluded) continue
                    if (entry.flag("is_archived") == true || entry.flag("is_member") == false) {
                        excluded += id
                        rows.remove(id)
                        continue
                    }
                    val im = id.startsWith('D')
                    if (!im && (section == "ims" || entry.flag("is_im") == true)) continue
                    if (im && (section == "mpims" || entry.flag("is_mpim") == true)) continue
                    val merged = rows[id]?.let { JsonObject(it + entry) } ?: entry
                    rows[id] = if (section == "mpims") JsonObject(merged + ("is_mpim" to JsonPrimitive(true))) else merged
                }
            }
        }
        return rows
    }

    /**
     * Slack's web client has a single, undocumented unread summary endpoint.
     * Keep it isolated. When unavailable, use a small rotating Web API budget
     * independent of the number of joined conversations.
     */
    private suspend fun counts(): Map<String, JsonObject>? {
        if (!countsAvailable) return null
        val data = try {
            if (nativeDirectory) return nativeRows("client.counts")
            rpc.call("client.counts", emptyMap())
        } catch (e: SlackError) {
            if (nativeDirectory && e.code == "invalid_response") throw e
            if (e.code !in unsupportedCounts) throw e
            countsAvailable = false
            return null
        }
        val sections = conversationSections.mapNotNull { data.objects(it) }
        if (sections.isEmpty()) {
            countsAvailable = false
            return null
        }
        return sections.asSequence().flatten().filter { conversationId.matches(it.str("id")) }
            .associateBy { it.str("id") }
    }

    private suspend fun scanRooms(me: String): List<Room> {
        val rooms = directory.values.toList()
        repeat(minOf(3, rooms.size)) {
            scanIndex %= rooms.size
            val room = rooms[scanIndex++]
            val args = mapOf("channel" to room.id)
            try {
                val detail = rpc.call("conversations.info", args).obj("channel") ?: invalid()
                var activity = room.withActivity(detail, me)
                // Unlike DMs, channel info may lack both latest and unread_count.
                if ("latest" !in detail && "latest_ts" !in detail && "latest_message" !in detail &&
                    detail.unreadCount() == null && "has_unreads" !in detail
                ) {
                    val last = rpc.call("conversations.history", args + ("limit" to "1"))
                        .objects("messages")?.firstOrNull()
                    if (last != null) activity = room.withActivity(JsonObject(detail + ("latest" to last)), me)
                }
                fallback[room.id] = activity
            } catch (e: SlackError) {
                if (e.code != "channel_not_found" && e.code != "not_in_channel") throw e
                roomsUntil = Long.MIN_VALUE
                fallback.remove(room.id)
            }
        }
        return rooms.map { room ->
            fallback[room.id]?.copy(title = room.title, avatarUrl = room.avatarUrl, memberId = room.memberId) ?: room
        }
    }

    private fun JsonObject.unreadCount() = count("unread_count_display") ?: count("unread_count")
    private fun JsonObject.mentionCount() = count("mention_count_display") ?: count("mention_count")
    private fun JsonObject.latestTimestamp() = (obj("latest") ?: obj("latest_message"))?.str("ts")
        ?.takeIf(slackTimestamp::matches) ?: str("latest").takeIf(slackTimestamp::matches)
        ?: str("latest_ts").takeIf(slackTimestamp::matches)

    private fun JsonObject.isUnread(): Boolean {
        if (flag("has_unreads") == true || (mentionCount() ?: 0) > 0 || (unreadCount() ?: 0) > 0) return true
        if (!nativeDirectory || flag("has_unreads") == false || unreadCount() == 0) return false
        val read = str("last_read").takeIf(slackTimestamp::matches) ?: return false
        val end = latestTimestamp() ?: return false
        return end.toBigDecimal() > read.toBigDecimal()
    }

    private fun Room.withActivity(
        info: JsonObject, me: String, rooms: Map<String, Room> = directory,
    ): Room {
        val marker = info.str("last_read").takeIf(slackTimestamp::matches)
        val read = marker ?: lastRead
        val row = info.obj("latest") ?: info.obj("latest_message")
        val end = info.latestTimestamp() ?: latest
        val same = end != "0" && end == latest && lastRead == read
        val mentions = info.mentionCount()
        val n = info.unreadCount()
        val flag = info.flag("has_unreads")
        val total = n ?: unread.takeIf { same && unreadExact && unread > 0 && flag != false }
        // A first DM may have an explicit zero read marker and only a latest
        // timestamp. An absent marker is still insufficient to infer unread.
        val hasUnread = flag ?: total?.let { it > 0 } ?: (
            (read.toBigDecimal().signum() > 0 || nativeDirectory && direct && marker != null) &&
                end.toBigDecimal() > read.toBigDecimal()
            )
        val lowerBound = maxOf(mentions ?: 0, if (hasUnread) 1 else 0)
        val message = row?.takeIf { it.visibleMessage() }?.let { message(it, end, me, rooms) }
        val retain = end == latest && row?.flag("hidden") != true && row?.str("subtype") != "message_deleted"
        return copy(
            unread = maxOf(total ?: 0, lowerBound),
            unreadExact = lowerBound == 0 || (total != null && total >= lowerBound),
            lastRead = read,
            latest = end,
            lastMention = latestMention(lastMention, info.str("last_mention"), info.str("last_mention_ts"),
                row?.str("ts")?.takeIf { message != null && message.mentionsMe && !message.mine }),
            slackNotifyMode = when (info.flag("is_muted")) {
                true -> NotifyMode.MUTED
                false -> NotifyMode.ALL
                null -> slackNotifyMode
            },
            preview = message?.summary(id) ?: if (retain) preview else "",
            previewParts = message?.previewParts() ?: if (retain) previewParts else PreviewParts(),
            mentions = mentions ?: 0,
            mentionsKnown = mentions != null,
        )
    }

    /** Called under refreshLock. A cached count only applies to the same unread interval. */
    private fun Room.withPreview(): Room {
        val cached = previews[id] ?: return this
        if (latest != "0" && latest != cached.latest) {
            previews.remove(id)
            return this
        }
        val useCount = !unreadExact && unread > 0 && cached.unread >= unread && cached.lastRead == lastRead
        if (unread == 0 && cached.unread > 0) previews[id] = cached.copy(unread = 0)
        return copy(
            preview = if (hasPreview) preview else cached.preview,
            previewParts = if (hasPreview) previewParts else cached.previewParts,
            lastMention = latestMention(lastMention, cached.lastMention),
            unread = if (useCount) cached.unread else unread,
            unreadExact = if (useCount) cached.unreadExact && latest != "0" else unreadExact,
        )
    }

    /** Exactly one read-only call per requested preview. For boolean badges, use
     * the same request to count visible incoming messages since the read marker.
     * Keep network I/O out of refreshLock so preview requests cannot stall the inbox. */
    override suspend fun preview(roomId: String): Room? {
        val room = activity[roomId] ?: directory[roomId] ?: return null
        val me = account().userId
        val countUnread = room.unread > 0 && !room.unreadExact && room.lastRead.toBigDecimal().signum() > 0
        val locateMention = !room.direct && (room.mentions > 0 || !room.mentionsKnown && room.unread > 0)
        val args = if (countUnread || locateMention) mapOf("limit" to "100", "oldest" to room.lastRead)
            else mapOf("limit" to "1")
        val response = rpc.call("conversations.history", channel(roomId) + args)
        val rows = (response.objects("messages") ?: invalid()).filter {
            slackTimestamp.matches(it.str("ts")) && it.visibleMessage()
        }.distinctBy { it.str("ts") }
        val latest = rows.maxByOrNull { it.str("ts").toBigDecimal() } ?: return null
        val ts = latest.str("ts")
        val last = message(latest, ts, me)
        val mention = if (room.direct) null else rows.asSequence()
            .filter { it.str("user") != me }
            .filter { if (it === latest) last.mentionsMe else slackMarkup(it, me, names, directory).mentionsMe }
            .map { it.str("ts") }.maxByOrNull { it.toBigDecimal() }
        val more = response.flag("has_more") == true || response.cursor().isNotBlank()
        return refreshLock.withLock {
            val current = activity[roomId] ?: directory[roomId] ?: return@withLock null
            // A newer event can trigger another preview while this request is in flight.
            val known = previews[roomId]?.latest ?: "0"
            if (ts.toBigDecimal() < maxOf(current.latest.toBigDecimal(), known.toBigDecimal())) return@withLock null
            val canCount = countUnread && !current.unreadExact && current.lastRead == room.lastRead
            val total = if (canCount) rows.count {
                it.str("user") != me && it.str("ts").toBigDecimal() > current.lastRead.toBigDecimal()
            } else current.unread
            val result = current.copy(
                latest = ts, preview = last.summary(roomId), previewParts = last.previewParts(),
                lastMention = latestMention(current.lastMention, mention),
                unread = maxOf(current.unread, total),
                unreadExact = current.unreadExact || (canCount && !more && total >= current.unread),
            ).withObservedMention()
            previews[roomId] = result
            result
        }
    }

    override fun liveMessage(row: JsonObject, me: String): Message? {
        if (row.str("type") != "message" || !row.visibleMessage()) return null
        val ts = row.str("ts").takeIf(slackTimestamp::matches) ?: return null
        return message(row, ts, me)
    }

    override suspend fun history(roomId: String, after: String?): List<Message> =
        readMessages(roomId, null, after)

    override suspend fun replies(roomId: String, threadTs: String, after: String?): List<Message> =
        readMessages(roomId, threadTs, after)

    private suspend fun readMessages(roomId: String, threadTs: String?, after: String?): List<Message> {
        val args = channel(roomId) + ("limit" to "100")
        val since = after?.takeUnless { it == "0" }
        if (since != null && !slackTimestamp.matches(since)) throw SlackError("invalid_ts")
        if (threadTs != null && !slackTimestamp.matches(threadTs)) throw SlackError("invalid_ts")
        val boundary = since?.toBigDecimal()
        val me = account().userId
        val messages = linkedMapOf<String, Message>()
        val visited = mutableSetOf<String>()
        val method = if (threadTs == null) "conversations.history" else "conversations.replies"
        var params = if (since != null) args + ("oldest" to since) else args
        if (threadTs != null) params += "ts" to threadTs
        var pages = 0
        do {
            val page = rpc.call(method, params)
            val rows = page.objects("messages") ?: invalid()
            for (row in rows) {
                val ts = row.str("ts")
                if (!slackTimestamp.matches(ts) || row.flag("hidden") == true || row.str("subtype") == "message_deleted") continue
                // replies may repeat the parent on every page, even with an oldest boundary.
                if (boundary != null && ts != threadTs && ts.toBigDecimal() <= boundary) continue
                if (threadTs != null && row.str("thread_ts").ifBlank { threadTs } != threadTs) continue
                messages.getOrPut(ts) { message(row, ts, me) }
            }
            // Room history starts with the latest page. Threads are oldest first;
            // continue on the next poll if a very long thread exceeds the budget.
            if ((since == null && threadTs == null) || ++pages >= 5) break
            val cursor = page.cursor()
            val edge = rows.lastOrNull()?.str("ts")
            params = when {
                cursor.isNotEmpty() -> params + ("cursor" to cursor)
                page.flag("has_more") == true && edge != null && slackTimestamp.matches(edge) -> {
                    val key = if (threadTs == null) "latest" else "oldest"
                    (params - "cursor") + (key to edge)
                }
                else -> break
            }
            if (!visited.add(cursor.ifEmpty { edge.orEmpty() })) invalid()
        } while (true)
        return messages.values.sortedBy { it.id.toBigDecimal() }
    }

    private fun message(
        row: JsonObject, ts: String, me: String, rooms: Map<String, Room> = directory,
    ): Message {
        val user = row.str("user")
        val author = names[user] ?: row.str("username").ifBlank { row.obj("bot_profile")?.str("name").orEmpty() }
            .ifBlank { user }.ifBlank { "Slack" }
        val rich = slackMarkup(row, me, names, rooms)
        val images = slackImages(row)
        val text = rich.text.ifBlank {
            row.objects("files")?.joinToString { it.str("name") }.orEmpty()
        }.ifBlank {
            row.objects("attachments")?.firstOrNull()?.let { attachment ->
                attachment.str("fallback").ifBlank { attachment.str("title") }
                    .ifBlank { slackMarkup(attachment, me, names, rooms).text }
            }.orEmpty()
        }
        return Message(
            id = ts, author = author, text = text, mine = user == me, mentionsMe = rich.mentionsMe,
            replyCount = row.count("reply_count") ?: 0,
            threadTs = row.str("thread_ts").takeIf(slackTimestamp::matches),
            images = images, markup = rich.takeIf { it.text.isNotBlank() }, avatarUrl = avatars[user],
            authorId = user.takeIf(userIdPattern::matches),
            reactions = row.messageReactions(me),
            pinned = (row["pinned_to"] as? JsonArray)?.isNotEmpty() == true,
            editSource = if (user == me) row.str("text").editableSource(text) else null,
        )
    }

    private fun channel(id: String): Map<String, String> {
        if (!conversationId.matches(id)) throw SlackError("invalid_channel")
        return mapOf("channel" to id)
    }

    override suspend fun changeMessage(roomId: String, message: Message, action: MessageAction): Message? {
        val me = account().userId
        return rpc.changeMessage(roomId, message, action, me, names, directory)
    }

    override suspend fun send(roomId: String, text: String, threadTs: String?) {
        if (text.isBlank()) throw SlackError("no_text")
        if (text.startsCommand()) throw SlackError("command_syntax")
        if (threadTs != null && !slackTimestamp.matches(threadTs)) throw SlackError("invalid_ts")
        val escaped = messageMrkdwn(text)
        val args = channel(roomId) + mapOf(
            "text" to escaped, "unfurl_links" to "false", "unfurl_media" to "false",
        )
        rpc.call("chat.postMessage", if (threadTs == null) args else args + ("thread_ts" to threadTs))
    }

    override suspend fun upload(roomId: String, text: String, threadTs: String?, files: List<UploadAttachment>) {
        uploads.send(roomId, text, threadTs, files)
    }

    override suspend fun command(command: SlashCommand): CommandReceipt {
        if (!conversationId.matches(command.roomId)) throw SlackError("invalid_channel")
        if (command.threadTs != null && !slackTimestamp.matches(command.threadTs)) throw SlackError("invalid_ts")
        return rpc.executeCommand(command)
    }

    override suspend fun mark(roomId: String, timestamp: String) {
        if (!slackTimestamp.matches(timestamp)) throw SlackError("invalid_ts")
        rpc.call("conversations.mark", channel(roomId) + ("ts" to timestamp))
    }

    override suspend fun presence(value: Presence) = presenceLock.withLock {
        val mode = if (value == Presence.AWAY) "away" else "auto"
        rpc.call("users.setPresence", mapOf("presence" to mode))
        presenceUntil = Long.MIN_VALUE
    }
}
