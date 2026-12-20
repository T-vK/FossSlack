package io.github.tvk.fossslack

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

@Composable
internal fun FormattingToolbar(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    // Capture the selection before opening the dialog moves focus off the editor.
    var linkSource by remember(value.text, enabled) { mutableStateOf<TextFieldValue?>(null) }
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("format-toolbar")) {
        @Composable
        fun tool(tag: String, description: Int, icon: ImageVector, format: MessageFormat) {
            IconButton(
                onClick = { onValueChange(value.formatSelection(format)) },
                enabled = enabled, modifier = Modifier.testTag("format-$tag"),
            ) { Icon(icon, stringResource(description)) }
        }
        tool("bold", R.string.format_bold, Icons.Rounded.FormatBold, MessageFormat.BOLD)
        tool("italic", R.string.format_italic, Icons.Rounded.FormatItalic, MessageFormat.ITALIC)
        tool("strike", R.string.format_strike, Icons.Rounded.FormatStrikethrough, MessageFormat.STRIKE)
        IconButton(
            onClick = { linkSource = value },
            enabled = enabled, modifier = Modifier.testTag("format-link"),
        ) { Icon(Icons.Rounded.Link, stringResource(R.string.format_link)) }
        tool("code", R.string.format_code, Icons.Rounded.Code, MessageFormat.INLINE_CODE)
        tool("block", R.string.format_block, Icons.Rounded.Terminal, MessageFormat.CODE_BLOCK)
        tool("quote", R.string.format_quote, Icons.Rounded.FormatQuote, MessageFormat.QUOTE)
        tool("bullets", R.string.format_bullets, Icons.AutoMirrored.Rounded.FormatListBulleted, MessageFormat.BULLETS)
        tool("numbers", R.string.format_numbers, Icons.Rounded.FormatListNumbered, MessageFormat.NUMBERS)
    }
    linkSource?.let { source ->
        LinkDialog(
            source.text.substring(source.selection.min, source.selection.max),
            dismiss = { linkSource = null },
            insert = { url, label ->
                linkSource = null
                onValueChange(source.insertLink(url, label))
            },
        )
    }
}

@Composable
private fun LinkDialog(selected: String, dismiss: () -> Unit, insert: (String, String) -> Unit) {
    var url by remember { mutableStateOf(selected.trim().takeIf(::isLinkUrl).orEmpty()) }
    var label by remember { mutableStateOf(if (url.isEmpty()) selected.trim() else "") }
    val validUrl = isLinkUrl(url.trim())
    val validLabel = isLinkLabel(label)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.format_link)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = url, onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth().testTag("format-url"),
                    label = { Text(stringResource(R.string.format_url)) },
                    placeholder = { Text("https://") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    isError = url.isNotBlank() && !validUrl,
                )
                if (url.isNotBlank() && !validUrl) LinkError(R.string.format_invalid_url)
                OutlinedTextField(
                    value = label, onValueChange = { label = it },
                    modifier = Modifier.fillMaxWidth().testTag("format-label"),
                    label = { Text(stringResource(R.string.format_label)) },
                    singleLine = true, isError = !validLabel,
                )
                if (!validLabel) LinkError(R.string.format_invalid_label)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { insert(url.trim(), label.trim()) }, enabled = validUrl && validLabel,
                modifier = Modifier.testTag("format-insert"),
            ) { Text(stringResource(R.string.format_insert)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("format-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun LinkError(message: Int) {
    Text(stringResource(message), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}
