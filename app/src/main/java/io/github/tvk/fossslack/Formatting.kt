package io.github.tvk.fossslack

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class MessageFormat(val marker: String = "") {
    BOLD("*"), ITALIC("_"), STRIKE("~"), INLINE_CODE("`"), CODE_BLOCK("```"),
    QUOTE, BULLETS, NUMBERS,
}

// TextFieldValue offsets use UTF-16. Never put delimiters between the halves of an emoji.
private fun TextFieldValue.safeSelection(): TextRange {
    fun splitsPair(index: Int) = index in 1 until text.length &&
        text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()
    val right = if (splitsPair(selection.max)) selection.max + 1 else selection.max
    val left = when {
        selection.collapsed -> right
        splitsPair(selection.min) -> selection.min - 1
        else -> selection.min
    }
    return TextRange(left, right)
}

private fun TextFieldValue.edited(result: String, from: Int, to: Int) =
    TextFieldValue(result, if (selection.reversed) TextRange(to, from) else TextRange(from, to))

internal fun TextFieldValue.formatSelection(format: MessageFormat): TextFieldValue {
    val range = safeSelection()
    if (format.marker.isEmpty()) return formatLines(format, range)
    var start = range.min
    var end = range.max
    // Slack treats "* word *" as literal asterisks.
    if (format != MessageFormat.CODE_BLOCK && format != MessageFormat.INLINE_CODE) {
        while (start < end && text[start].isWhitespace()) start++
        while (start < end && text[end - 1].isWhitespace()) end--
    }
    var selected = text.substring(start, end)
    // Test a block before inline code so switching styles never leaves stray backticks.
    val candidates = if (format == MessageFormat.INLINE_CODE || format == MessageFormat.CODE_BLOCK)
        listOf(MessageFormat.CODE_BLOCK.marker, MessageFormat.INLINE_CODE.marker) else listOf(format.marker)
    var existing = ""
    for (marker in candidates) {
        val n = marker.length
        if (start >= n && text.startsWith(marker, start - n) && text.startsWith(marker, end)) {
            start -= n
            end += n
        } else if (selected.length >= 2 * n && selected.startsWith(marker) && selected.endsWith(marker)) {
            selected = selected.removeSurrounding(marker)
        } else continue
        existing = marker
        break
    }
    val requested = if (format == MessageFormat.INLINE_CODE && ('\n' in selected || '`' in selected))
        MessageFormat.CODE_BLOCK.marker else format.marker
    val marker = if (requested == existing) "" else requested
    val result = text.replaceRange(start, end, marker + selected + marker)
    val inside = start + marker.length
    return edited(result, inside, inside + selected.length)
}

private val numbered = Regex("""[0-9]{1,9}\. """)
private fun TextFieldValue.formatLines(format: MessageFormat, range: TextRange): TextFieldValue {
    val first = text.lastIndexOf('\n', range.min - 1) + 1
    // A selection ending just after a newline doesn't include the following line.
    val last = if (range.collapsed) range.max else range.max - 1
    val limit = text.indexOf('\n', last).takeIf { it >= 0 } ?: text.length
    val lines = text.substring(first, limit).split('\n')
    val prefixes = lines.map {
        when (format) {
            MessageFormat.QUOTE -> if (it.startsWith("> ")) "> " else ""
            else -> when {
                it.startsWith("• ") || it.startsWith("- ") -> it.take(2)
                else -> numbered.matchAt(it, 0)?.value.orEmpty()
            }
        }
    }
    val remove = prefixes.all {
        when (format) {
            MessageFormat.NUMBERS -> it.firstOrNull()?.isDigit() == true
            MessageFormat.BULLETS -> it == "• " || it == "- "
            else -> it == "> "
        }
    }
    var start = range.min
    var end = range.max
    val result = buildString {
        append(text, 0, first)
        for ((index, line) in lines.withIndex()) {
            if (index > 0) append('\n')
            val old = prefixes[index].length
            val prefix = when {
                remove -> ""
                format == MessageFormat.QUOTE -> "> "
                format == MessageFormat.BULLETS -> "• "
                else -> (index + 1).toString() + ". "
            }
            // Offsets on a removed marker collapse to the beginning of that line.
            fun shift(offset: Int) = if (offset < length) offset
                else length + prefix.length + (offset - length - old).coerceAtLeast(0)
            start = shift(start)
            end = shift(end)
            append(prefix).append(line, old, line.length)
        }
        append(text, limit, text.length)
    }
    return edited(result, start, end)
}

internal fun isLinkLabel(label: String) = label.none { it in "<>|" || it.isISOControl() }

internal fun isLinkUrl(url: String): Boolean {
    if (!url.startsWith("https://") && !url.startsWith("http://")) return false
    if (url.any { it.isWhitespace() || it.isISOControl() || it in "<>|\\`" }) return false
    val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority) return false
    return url.toHttpUrlOrNull() != null
}

internal fun TextFieldValue.insertLink(url: String, label: String): TextFieldValue {
    if (!isLinkUrl(url) || !isLinkLabel(label)) return this
    val range = safeSelection()
    val link = "<$url|" + label.ifBlank { url } + ">"
    return TextFieldValue(text.replaceRange(range.min, range.max, link), TextRange(range.min + link.length))
}

// Code takes precedence over link syntax. Only explicit, validated web links and
// line-initial quote markers survive escaping. In particular <!channel> stays literal.
private val outgoingMarkup = Regex("""(?m)```[\s\S]*?```|`[^`\n]*`|<https?://[^<>|\s]+\|[^<>|\r\n]+>|^> """)
private fun String.escapeSlackText() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

internal fun messageMrkdwn(text: String): String = buildString {
    var cursor = 0
    for (match in outgoingMarkup.findAll(text)) {
        append(text.substring(cursor, match.range.first).escapeSlackText())
        val token = match.value
        when {
            token == "> " -> append(token)
            token.startsWith('<') && isLinkUrl(token.substring(1).substringBefore('|')) &&
                isLinkLabel(token.substringAfter('|').dropLast(1)) -> append(token.replace("&", "&amp;"))
            else -> append(token.escapeSlackText())
        }
        cursor = match.range.last + 1
    }
    append(text.substring(cursor).escapeSlackText())
}
