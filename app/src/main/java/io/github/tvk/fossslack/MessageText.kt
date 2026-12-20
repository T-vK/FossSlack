package io.github.tvk.fossslack

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em
import io.github.tvk.fossslack.SlackMarkup.Kind

@Composable
internal fun MessageText(message: Message) {
    if (message.text.isBlank()) {
        if (message.images.isEmpty()) Text(stringResource(R.string.chat_attachment), style = MaterialTheme.typography.bodyLarge)
        return
    }
    val markup = message.markup
    if (markup == null || markup.spans.isEmpty()) {
        Text(message.text, style = MaterialTheme.typography.bodyLarge)
        return
    }

    Column {
        for (part in remember(markup) { markup.parts() }) {
            if (part.block) CodeBox(part.content.text) else StyledText(part.content)
        }
    }
}

@Composable
private fun CodeBox(code: String) {
    val clipboard = LocalClipboardManager.current
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 5.dp).testTag("code-block"),
        color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp),
    ) {
        Row {
            Text(
                code, Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(12.dp),
                fontFamily = FontFamily.Monospace, softWrap = false, style = MaterialTheme.typography.bodyMedium,
            )
            DisableSelection {
                IconButton(onClick = { clipboard.setText(AnnotatedString(code)) }, modifier = Modifier.testTag("code-copy")) {
                    Icon(Icons.Rounded.ContentCopy, stringResource(R.string.message_copy_code), Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun StyledText(markup: SlackMarkup) {
    val palette = MaterialTheme.colorScheme
    val opener = LocalUriHandler.current
    val names = LocalCustomEmoji.current
    val inline = remember(markup, names) {
        markup.spans.asSequence().filter { it.kind == Kind.EMOJI && it.value in names }
            .map { it.value }.distinct().associateWith { name ->
                InlineTextContent(Placeholder(1.25.em, 1.25.em, PlaceholderVerticalAlign.TextCenter)) {
                    CustomEmoji(name)
                }
            }
    }
    val text = remember(markup, inline, palette, opener) {
        buildAnnotatedString {
            // Use each original shortcode as alternate text to keep accessibility and offsets intact.
            var cursor = 0
            for (span in markup.spans) {
                if (span.kind != Kind.EMOJI || span.value !in inline) continue
                append(markup.text, cursor, span.start)
                appendInlineContent(span.value, markup.text.substring(span.start, span.end))
                cursor = span.end
            }
            append(markup.text, cursor, markup.text.length)

            for (span in markup.spans) {
                val style = when (span.kind) {
                    Kind.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
                    Kind.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
                    Kind.STRIKE -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                    Kind.CODE -> SpanStyle(
                        fontFamily = FontFamily.Monospace, background = palette.surfaceVariant,
                        color = palette.onSurfaceVariant, fontSize = 0.9.em,
                    )
                    Kind.QUOTE -> SpanStyle(color = palette.onSurfaceVariant)
                    Kind.MENTION -> SpanStyle(
                        fontWeight = FontWeight.Medium, color = palette.onSecondaryContainer,
                        background = palette.secondaryContainer,
                    )
                    Kind.LINK -> {
                        val link = LinkAnnotation.Url(span.value) {
                            // A browser or mail app may not be installed.
                            runCatching { opener.openUri(span.value) }
                        }
                        addLink(link, span.start, span.end)
                        SpanStyle(color = palette.primary, textDecoration = TextDecoration.Underline)
                    }
                    Kind.EMOJI -> continue
                }
                addStyle(style, span.start, span.end)
            }
        }
    }
    Text(text, style = MaterialTheme.typography.bodyLarge, inlineContent = inline)
}
