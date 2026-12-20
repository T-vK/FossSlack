package io.github.tvk.fossslack

import io.github.tvk.fossslack.SlackMarkup.Kind
import io.github.tvk.fossslack.SlackMarkup.Span
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** All offsets are in the same readable UTF-16 text used for selection and notifications. */
data class SlackMarkup(val text: String, val mentionsMe: Boolean, val spans: List<Span>) {
    enum class Kind { BOLD, ITALIC, STRIKE, CODE, QUOTE, MENTION, LINK, EMOJI }
    data class Span(val kind: Kind, val start: Int, val end: Int, val value: String = "")
}

private val emojiNames by lazy {
    val result = mutableMapOf<String, String>()
    SlackMarkup::class.java.getResourceAsStream("/fossslack-emoji.tsv")?.bufferedReader()?.useLines { lines ->
        lines.forEach { line ->
            val glyph = line.substringAfter('\t')
            for (name in line.substringBefore('\t').split(' ')) result[name] = glyph
        }
    }
    result
}

internal fun standardEmoji(name: String): String? = emojiNames[name.lowercase()]
internal val standardEmojiNames: Set<String> get() = emojiNames.keys

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.children(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
private fun String.decodeSlack() = replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
private val email = Regex("""mailto:[A-Za-z0-9._+-]+@[A-Za-z0-9.-]+""")
private val delimiters = mapOf("*" to Kind.BOLD, "_" to Kind.ITALIC, "~" to Kind.STRIKE)
private val token = Regex(
    """(?m)```[\s\S]*?```|`[^`\n]+`|<[^<>\n]+>|https?://[^\s<>]+""" +
        """|:([a-zA-Z0-9_+-]{1,100}(?:::skin-tone-[2-6]){0,2}):|^(?:&gt;|>) ?|^[-*] |[*_~]"""
)

internal fun slackMarkup(
    message: JsonObject,
    me: String,
    users: Map<String, String>,
    rooms: Map<String, Room>,
): SlackMarkup {
    // Slack's editor sends structured text plus a flattened fallback. Never render both.
    val blocks = message.children("blocks")
    if (blocks.isNotEmpty()) {
        val builder = MarkupBuilder(me, users, rooms)
        for (block in blocks) builder.block(block)
        val result = builder.finish()
        if (result.text.isNotBlank()) return result
    }
    val raw = message.string("text")
    if (message.string("mrkdwn") == "false") return SlackMarkup(raw.decodeSlack(), false, emptyList())
    return MarkupBuilder(me, users, rooms).apply { mrkdwn(raw) }.finish()
}

private class MarkupBuilder(
    private val me: String,
    private val users: Map<String, String>,
    private val rooms: Map<String, Room>,
) {
    private val body = StringBuilder()
    private val spans = mutableListOf<Span>()
    private var mentioned = false

    fun finish() = SlackMarkup(body.toString(), mentioned, spans)

    private fun mark(kind: Kind, start: Int, value: String = "") {
        if (body.length > start) spans.add(Span(kind, start, body.length, value))
    }

    private fun emoji(name: String) {
        val glyph = standardEmoji(name)
        if (glyph != null) {
            body.append(glyph)
        } else {
            val start = body.length
            body.append(":$name:")
            mark(Kind.EMOJI, start, name)
        }
    }

    private fun link(url: String, label: String) {
        val start = body.length
        body.append(label.ifBlank { url.removePrefix("mailto:") })
        // Keep unsupported destinations readable, without dispatching arbitrary Android intents.
        if (url.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return
        val safe = when {
            url.startsWith("https://") || url.startsWith("http://") ->
                url.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()
            email.matches(url) -> url
            else -> null
        }
        if (safe != null) mark(Kind.LINK, start, safe)
    }

    private fun reference(key: String, label: String, original: String) {
        val start = body.length
        val id = key.drop(1)
        when {
            key.startsWith('@') -> {
                if (id == me) mentioned = true
                body.append('@').append(users[id] ?: label.ifBlank { id })
            }
            key.startsWith('#') -> body.append('#').append(rooms[id]?.title ?: label.ifBlank { id })
            key == "!here" || key == "!channel" || key == "!everyone" -> {
                mentioned = true
                body.append('@').append(id)
            }
            key.startsWith("!subteam^") -> body.append(label.ifBlank { "@" + key.substringAfter('^') })
            key.startsWith("!date^") -> { body.append(label.ifBlank { id }); return }
            key.startsWith("http://") || key.startsWith("https://") || key.startsWith("mailto:") ->
                return link(key, label)
            else -> { body.append(original.decodeSlack()); return }
        }
        mark(Kind.MENTION, start)
    }

    // Pair delimiters before decoding or substituting names. Code, entities and URLs are atomic.
    fun mrkdwn(raw: String) {
        val tokens = token.findAll(raw).toList()
        val open = mutableMapOf<String, Int>()
        val pairs = mutableMapOf<Int, Int>()
        for (part in tokens) {
            if (part.value !in delimiters) continue
            val index = part.range.first
            val left = raw.getOrNull(index - 1)
            val right = raw.getOrNull(index + 1)
            val first = open[part.value]
            if (first != null && left?.isWhitespace() == false && right?.isLetterOrDigit() != true) {
                pairs[first] = index
                pairs[index] = first
                open.remove(part.value)
            } else if (right?.isWhitespace() == false && left?.isLetterOrDigit() != true) {
                open[part.value] = index
            }
        }
        val starts = mutableMapOf<Int, Int>()
        var cursor = 0
        for (part in tokens) {
            val i = part.range.first
            body.append(raw.substring(cursor, i).decodeSlack())
            cursor = part.range.last + 1
            val value = part.value
            val other = pairs[i]
            val start = body.length
            when {
                other != null -> if (i < other) starts[i] = start
                    else mark(delimiters.getValue(value), starts.getValue(other))
                value.startsWith('`') -> {
                    val fence = if (value.startsWith("```")) "```" else "`"
                    body.append(value.removeSurrounding(fence).decodeSlack())
                    mark(Kind.CODE, start, if (fence.length == 3) "block" else "")
                }
                value.startsWith('<') -> {
                    val entity = value.drop(1).dropLast(1)
                    reference(entity.substringBefore('|').decodeSlack(), entity.substringAfter('|', "").decodeSlack(), value)
                }
                value.startsWith(':') -> emoji(part.groupValues[1])
                value.startsWith("http") -> {
                    val target = value.trimEnd('.', ',', ';', '!', '?', ')', ']')
                    link(target.decodeSlack(), "")
                    body.append(value.substring(target.length))
                }
                value.startsWith('>') || value.startsWith("&gt;") -> {
                    body.append("│ ")
                    mark(Kind.QUOTE, start)
                }
                value == "- " || value == "* " -> body.append("• ")
                else -> body.append(value)
            }
        }
        body.append(raw.substring(cursor).decodeSlack())
    }

    private fun newLine() {
        if (body.isNotEmpty() && body.last() != '\n') body.append('\n')
    }

    fun block(block: JsonObject) {
        when (block.string("type")) {
            "rich_text" -> rich(block)
            "section", "header" -> {
                (block["text"] as? JsonObject)?.let { textObject(it, block.string("type") == "header") }
                for (field in block.children("fields")) textObject(field)
            }
            "context" -> for (item in block.children("elements")) textObject(item)
        }
    }

    private fun textObject(item: JsonObject, heading: Boolean = false) {
        val text = item.string("text")
        if (text.isBlank()) return
        newLine()
        val start = body.length
        if (item.string("type") == "mrkdwn") mrkdwn(text) else body.append(text.decodeSlack())
        if (heading) mark(Kind.BOLD, start)
    }

    private fun rich(block: JsonObject) {
        for (part in block.children("elements")) {
            newLine()
            val start = body.length
            when (part.string("type")) {
                "rich_text_list" -> {
                    val indent = part.string("indent").toIntOrNull()?.coerceIn(0, 8) ?: 0
                    val offset = part.string("offset").toIntOrNull()?.coerceIn(0, 99999) ?: 0
                    for ((i, item) in part.children("elements").withIndex()) {
                        newLine()
                        body.append("  ".repeat(indent))
                        body.append(if (part.string("style") == "ordered") "${offset + i + 1}. " else "• ")
                        inlineElements(item)
                    }
                }
                "rich_text_quote" -> {
                    body.append("│ ")
                    inlineElements(part)
                    mark(Kind.QUOTE, start)
                }
                "rich_text_preformatted" -> {
                    for (piece in part.children("elements")) {
                        body.append(piece.string("text").ifEmpty { piece.string("url") })
                    }
                    mark(Kind.CODE, start, "block")
                }
                "rich_text_section" -> inlineElements(part)
            }
        }
    }

    private fun inlineElements(part: JsonObject) {
        for (item in part.children("elements")) {
            val start = body.length
            val style = item["style"] as? JsonObject
            val text = item.string("text")
            when (item.string("type")) {
                "user" -> reference("@" + item.string("user_id"), "", "")
                "channel" -> reference("#" + item.string("channel_id"), "", "")
                "broadcast" -> reference("!" + item.string("range"), "", "")
                "usergroup" -> reference("!subteam^" + item.string("usergroup_id"), "", "")
                "link" -> link(item.string("url"), text)
                "emoji" -> {
                    val name = item.string("name")
                    // Some clients send only the full Unicode sequence, including both hands.
                    val tones = item.string("unicode").split('-').mapNotNull {
                        it.toIntOrNull(16)?.takeIf { code -> code in 0x1f3fb..0x1f3ff }?.minus(0x1f3f9)
                    }.ifEmpty { listOfNotNull(item.string("skin_tone").toIntOrNull()?.takeIf { it in 2..6 }) }
                    val suffix = tones.take(2).joinToString("") { "::skin-tone-$it" }
                    emoji(if ("::" in name) name else name + suffix)
                }
                "date" -> body.append(item.string("fallback").ifBlank { item.string("timestamp") })
                "color" -> body.append(item.string("value"))
                else -> body.append(text)
            }
            if (style?.string("bold") == "true") mark(Kind.BOLD, start)
            if (style?.string("italic") == "true") mark(Kind.ITALIC, start)
            if (style?.string("strike") == "true") mark(Kind.STRIKE, start)
            if (style?.string("code") == "true") mark(Kind.CODE, start)
        }
    }
}

internal data class MessagePart(val content: SlackMarkup, val block: Boolean)

// Keep the original text for notification previews. Only the displayed slices lose the
// separator newlines around a fenced block. Rebase spans, including links and custom emoji.
internal fun SlackMarkup.parts(): List<MessagePart> {
    val blocks = spans.filter { it.kind == Kind.CODE && it.value == "block" }
    if (blocks.isEmpty()) return listOf(MessagePart(this, false))
    val result = mutableListOf<MessagePart>()
    var cursor = 0
    fun prose(end: Int) {
        if (end <= cursor) return
        val local = spans.mapNotNull { span ->
            val start = maxOf(cursor, span.start)
            val limit = minOf(end, span.end)
            if (start >= limit) null else span.copy(start = start - cursor, end = limit - cursor)
        }
        result += MessagePart(SlackMarkup(text.substring(cursor, end), mentionsMe, local), false)
    }
    for (span in blocks) {
        prose(if (text.getOrNull(span.start - 1) == '\n') span.start - 1 else span.start)
        val code = text.substring(span.start, span.end).removePrefix("\n").removeSuffix("\n")
        result += MessagePart(SlackMarkup(code, false, emptyList()), true)
        cursor = span.end + if (text.getOrNull(span.end) == '\n') 1 else 0
    }
    prose(text.length)
    return result
}
