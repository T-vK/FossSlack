package io.github.tvk.fossslack

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** An in-memory preview bound to one conversation. Only the reviewed arguments may be submitted. */
class SlashCommand internal constructor(
    internal val roomId: String,
    internal val threadTs: String?,
    internal val name: String,
    internal val arguments: String,
    internal val preview: String,
    internal val reminderChannel: String?,
)

class CommandReceipt internal constructor(internal val name: String, internal val message: String)

internal fun String.startsCommand() = trimStart().startsWith('/')

private val commandName = Regex("/[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}")
private val userId = Regex("[UW][A-Z0-9]+")
private val channelId = Regex("[CG][A-Z0-9]+")
// A token must start at a word boundary. Leave email addresses, URL fragments and inline code alone.
private val reference = Regex(
    """`[^`\n]*`|https?://[^\s]+|<([@#])([A-Z0-9]+)>|(?<![\p{L}\p{N}_./+-])([@#])("[^"\n]+"|[\p{L}\p{N}_-]+(?:\.[\p{L}\p{N}_-]+)*)"""
)

/** Resolve only joined channels and known members. Never guess when display names coincide. */
internal fun parseCommand(source: String, room: Room, threadTs: String?, me: Account, inbox: Inbox?): SlashCommand {
    val input = source.trim()
    val name = input.takeWhile { !it.isWhitespace() }
    if (!commandName.matches(name)) throw SlackError("command_syntax")
    if (input.length > 40_000) throw SlackError("msg_too_long")
    val text = input.drop(name.length).trimStart()
    if (name == "/remind" && text.isEmpty()) throw SlackError("command_remind")
    val users = inbox?.contacts.orEmpty() + Contact(me.userId, me.user)
    val rooms = (inbox?.rooms.orEmpty() + room).filter { !it.direct && channelId.matches(it.id) }
    val preview = StringBuilder(name)
    if (text.isNotBlank()) preview.append(' ')
    val arguments = StringBuilder()
    var reminderChannel: String? = null
    fun literal(value: String) {
        preview.append(value)
        arguments.append(value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
    }

    var start = 0
    for (match in reference.findAll(text)) {
        literal(text.substring(start, match.range.first))
        start = match.range.last + 1
        val id = match.groups[2]?.value
        val key = match.groups[4]?.value?.removeSurrounding("\"")
        when (match.groups[1]?.value ?: match.groups[3]?.value) {
            "#" -> {
                val channel = rooms.filter {
                    if (id != null) it.id == id else it.title.equals(key, true) || it.id == key
                }.distinctBy { it.id }.singleOrNull() ?: throw SlackError("command_channel")
                if (name == "/remind" && match.range.first == 0) reminderChannel = channel.title
                arguments.append("<#${channel.id}>")
                preview.append("#${channel.title}")
            }
            "@" -> {
                val contact = users.filter {
                    userId.matches(it.id) && when {
                        id != null -> it.id == id
                        key.equals("me", true) -> it.id == me.userId
                        else -> it.id == key || it.name.equals(key, true) || it.handle.equals(key, true)
                    }
                }.distinctBy { it.id }.singleOrNull() ?: throw SlackError("command_user")
                arguments.append("<@${contact.id}>")
                preview.append("@${contact.name}")
            }
            else -> literal(match.value)
        }
    }
    literal(text.substring(start))
    return SlashCommand(room.id, threadTs, name, arguments.toString(), preview.toString(), reminderChannel)
}

/** A command can have side effects even if its reply is lost. Never retry as a message. */
internal suspend fun Rpc.executeCommand(command: SlashCommand): CommandReceipt {
    val args = buildMap {
        put("channel", command.roomId)
        put("command", command.name)
        put("text", command.arguments)
        command.threadTs?.let { put("thread_ts", it) }
    }
    val response = call("chat.command", args)
    if (response["ok"] != JsonPrimitive(true)) throw SlackError("invalid_response")
    val message = response["message"] as? JsonObject
    val reply = (response["text"] ?: message?.get("text") ?: response["message"]) as? JsonPrimitive
    val text = reply?.takeIf { it.isString }?.content.orEmpty().take(4000)
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    return CommandReceipt(command.name, text)
}

internal fun commandError(code: String): UiError = UiError(when (code) {
    "command_channel" -> R.string.command_channel
    "command_user" -> R.string.command_user
    "command_syntax" -> R.string.command_syntax
    "command_remind" -> R.string.command_remind
    "msg_too_long" -> R.string.error_too_long
    "missing_scope", "no_permission", "restricted_action", "unknown_method", "not_allowed_token_type",
    "unknown_command", "command_not_found", "invalid_command" -> R.string.command_unavailable
    "offline", "invalid_response", "http_500", "http_502", "http_503", "http_504" -> R.string.command_uncertain
    else -> R.string.command_failed
})
