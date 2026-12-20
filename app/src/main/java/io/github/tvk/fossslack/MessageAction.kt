package io.github.tvk.fossslack

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class MessageReaction(val name: String, val count: Int, val mine: Boolean)

sealed interface MessageAction {
    data class Edit(val text: String) : MessageAction
    data object Delete : MessageAction
    data class React(val name: String, val add: Boolean) : MessageAction
    data class Pin(val add: Boolean) : MessageAction
    data class Forward(val destination: Room) : MessageAction
}

private val emojiCode = Regex("[A-Za-z0-9_+-]{1,100}(?:::skin-tone-[2-6]){0,2}")
private fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun JsonObject.messageReactions(me: String) =
    (get("reactions") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { item ->
        val name = item.value("name").takeIf(emojiCode::matches) ?: return@mapNotNull null
        val count = item.value("count").toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        MessageReaction(name, count, JsonPrimitive(me) in (item["users"] as? JsonArray).orEmpty())
    }.distinctBy { it.name }

internal fun String.editableSource(rendered: String): String? =
    replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").takeUnless { it == rendered }

internal fun Message.canModify(me: String) = mine && authorId == me

internal suspend fun Rpc.changeMessage(
    room: String, message: Message, action: MessageAction, me: String,
    names: Map<String, String>, rooms: Map<String, Room>,
): Message? {
    if (!conversationId.matches(room)) throw SlackError("invalid_channel")
    if (!slackTimestamp.matches(message.id)) throw SlackError("invalid_ts")
    if ((action is MessageAction.Edit || action == MessageAction.Delete) && !message.canModify(me)) {
        throw SlackError("no_permission")
    }
    val item = mapOf("channel" to room, "ts" to message.id)
    val target = mapOf("channel" to room, "timestamp" to message.id)
    return when (action) {
        is MessageAction.Edit -> {
            if (action.text.isBlank()) throw SlackError("no_text")
            val escaped = messageMrkdwn(action.text)
            if (escaped.length > 40_000) throw SlackError("msg_too_long")
            val result = call("chat.update", item + ("text" to escaped))
            val raw = result.value("text").ifBlank { escaped }
            val row = result["message"] as? JsonObject ?: buildJsonObject { put("text", raw) }
            val rich = slackMarkup(row, me, names, rooms)
            message.copy(text = rich.text, markup = rich, mentionsMe = rich.mentionsMe,
                editSource = raw.editableSource(rich.text))
        }
        MessageAction.Delete -> {
            call("chat.delete", item)
            null
        }
        is MessageAction.React -> {
            if (!emojiCode.matches(action.name)) throw SlackError("invalid_name")
            val old = message.reactions.find { it.name == action.name }
            if ((old?.mine == true) == action.add) return message
            val method = if (action.add) "reactions.add" else "reactions.remove"
            try {
                call(method, target + ("name" to action.name))
            } catch (e: SlackError) {
                if (e.code != (if (action.add) "already_reacted" else "no_reaction")) throw e
            }
            val count = (old?.count ?: 0) + if (action.add) 1 else -1
            val next = MessageReaction(action.name, count, action.add)
            val reactions = if (old == null) message.reactions + next else message.reactions.mapNotNull {
                if (it == old) next.takeIf { count > 0 } else it
            }
            message.copy(reactions = reactions)
        }
        is MessageAction.Pin -> {
            if (action.add == message.pinned) return message
            try {
                call(if (action.add) "pins.add" else "pins.remove", target)
            } catch (e: SlackError) {
                if (e.code != (if (action.add) "already_pinned" else "no_pin")) throw e
            }
            message.copy(pinned = action.add)
        }
        is MessageAction.Forward -> {
            val destination = action.destination.id
            if (!conversationId.matches(destination) || destination == room) throw SlackError("invalid_channel")
            val result = call("chat.getPermalink", mapOf("channel" to room, "message_ts" to message.id))
            val url = result.value("permalink").toHttpUrlOrNull()
            if (url == null || !url.isHttps || !url.host.endsWith(".slack.com") || url.port != 443 ||
                url.username.isNotEmpty() || url.password.isNotEmpty() ||
                !url.encodedPath.startsWith("/archives/$room/p") || url.encodedPath.substringAfterLast("/p") != message.id.replace(".", "")
            ) throw SlackError("invalid_response")
            currentCoroutineContext().ensureActive()
            // Share only the original Slack link. The destination never receives copied private content.
            call("chat.postMessage", mapOf("channel" to destination, "text" to url.toString(),
                "unfurl_links" to "false", "unfurl_media" to "false"))
            message
        }
    }
}

internal fun Message.withChange(action: MessageAction, result: Message): Message = when (action) {
    is MessageAction.Edit -> copy(text = result.text, markup = result.markup, mentionsMe = result.mentionsMe,
        editSource = result.editSource)
    is MessageAction.Pin -> copy(pinned = result.pinned)
    is MessageAction.React -> copy(reactions = result.reactions)
    else -> this
}
