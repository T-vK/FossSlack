package io.github.tvk.fossslack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun Conversation(room: Room, state: Screen, actions: Actions) {
    Column(Modifier.fillMaxSize()) {
        Bar(if (room.direct) room.title else "# ${room.title}", actions::back, actions::refresh)
        Surface(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.messages.isNotEmpty() -> Timeline(state.messages)
                state.loading -> Loading()
                state.error == null -> Empty("No messages yet")
                else -> Empty("Refresh to try again")
            }
        }
        Composer(state.draft, state.sending, actions)
    }
}

private fun Message.timestamp(): ZonedDateTime? = id.substringBefore('.').toLongOrNull()?.let { seconds ->
    runCatching { Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()) }.getOrNull()
}

@Composable
private fun Timeline(messages: List<Message>) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val awayFromBottom by remember {
        derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 }
    }
    val newest = messages.last()
    var previousId by remember { mutableStateOf(newest.id) }
    LaunchedEffect(newest.id) {
        if (previousId != newest.id && (newest.mine || !awayFromBottom)) list.scrollToItem(0)
        previousId = newest.id
    }
    val format24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val time = remember(format24) { DateTimeFormatter.ofPattern(if (format24) "HH:mm" else "h:mm a") }
    val date = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    val today = LocalDate.now()
    Box {
        // Anchor at the bottom and retain a reader's place when newer messages arrive.
        LazyColumn(
            state = list, reverseLayout = true, modifier = Modifier.fillMaxSize().testTag("timeline"),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            itemsIndexed(messages.asReversed(), key = { _, message -> message.id }) { index, message ->
                val now = remember(message.id) { message.timestamp() }
                val older = messages.getOrNull(messages.lastIndex - index - 1)
                val before = remember(older?.id) { older?.timestamp() }
                val day = now?.toLocalDate()
                // Keep the date ahead of the first message even in the reversed list.
                Column {
                    if (day != null && day != before?.toLocalDate()) {
                        val label = when (day) {
                            today -> "Today"
                            today.minusDays(1) -> "Yesterday"
                            else -> day.format(date)
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            HorizontalDivider(Modifier.weight(1f))
                            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            HorizontalDivider(Modifier.weight(1f))
                        }
                    }
                    MessageRow(message, now?.format(time).orEmpty())
                }
            }
        }
        if (awayFromBottom) {
            SmallFloatingActionButton(
                onClick = { scope.launch { list.animateScrollToItem(0) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(10.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer, shape = CircleShape,
            ) { Icon(Icons.Rounded.ArrowDownward, "Jump to latest") }
        }
    }
}

@Composable
private fun MessageRow(message: Message, time: String) {
    val palette = MaterialTheme.colorScheme
    val highlight = if (message.mentionsMe) Modifier.background(palette.tertiaryContainer.copy(alpha = 0.5f)) else Modifier
    Row(
        Modifier.fillMaxWidth().testTag("message-${message.id}").then(highlight).padding(horizontal = 16.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(message.author, Modifier.size(36.dp))
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (message.mine) "You" else message.author,
                    Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall,
                    color = if (message.mine) palette.primary else palette.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                )
                Text(time, style = MaterialTheme.typography.labelSmall, color = palette.onSurfaceVariant)
            }
            SelectionContainer { Text(message.text, style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

@Composable
private fun Composer(draft: String, sending: Boolean, actions: Actions) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        BasicTextField(
            value = draft, onValueChange = actions::draft,
            modifier = Modifier.weight(1f).testTag("draft").semantics { contentDescription = "Message" },
            maxLines = 5, readOnly = sending, cursorBrush = SolidColor(colors.primary),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        ) { inner ->
            Box(
                Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (draft.isEmpty()) Text("Write a message", color = colors.onSurfaceVariant)
                inner()
            }
        }
        FilledIconButton(
            onClick = actions::send, enabled = draft.isNotBlank() && !sending,
            modifier = Modifier.size(48.dp).testTag("send"),
        ) {
            if (sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Icon(Icons.AutoMirrored.Rounded.Send, "Send message", Modifier.size(22.dp))
        }
    }
}
