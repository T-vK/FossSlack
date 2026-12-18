package io.github.tvk.fossslack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Forum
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
    val roomName = if (room.direct) room.title else "# ${room.title}"
    // Keep the room's scroll anchor even when its timeline leaves Composition.
    val roomList = rememberLazyListState()
    val thread = state.thread
    Column(Modifier.fillMaxSize()) {
        Bar(
            if (thread == null) roomName else "Thread", actions::back, actions::refresh,
            subtitle = if (thread == null) null else roomName,
        )
        key(thread?.id) {
            val list = if (thread == null) roomList else rememberLazyListState()
            Surface(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    thread != null || state.messages.isNotEmpty() -> Timeline(state, list, actions::openThread)
                    state.loading -> Loading()
                    state.error == null -> Empty("No messages yet")
                    else -> Empty("Refresh to try again")
                }
            }
            Composer(state.draft, state.sending, thread != null, actions)
        }
    }
}

private fun Message.timestamp(): ZonedDateTime? = id.substringBefore('.').toLongOrNull()?.let { seconds ->
    runCatching { Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()) }.getOrNull()
}

@Composable
private fun Timeline(state: Screen, list: LazyListState, openThread: (Message) -> Unit) {
    val thread = state.thread
    // Rooms open on the newest message. A thread opens on the original post.
    val rows = remember(thread, state.messages) {
        if (thread == null) state.messages.asReversed() else listOf(thread) + state.messages
    }
    val latestIndex = if (thread == null) 0 else rows.lastIndex
    val scope = rememberCoroutineScope()
    val awayFromBottom by remember(list) {
        derivedStateOf {
            if (thread == null) list.canScrollBackward else list.canScrollForward
        }
    }
    val newest = rows[latestIndex]
    var previousId by remember { mutableStateOf(newest.id) }
    var initialized by remember { mutableStateOf(thread == null || !state.loading) }
    LaunchedEffect(newest.id, state.loading) {
        if (initialized && previousId != newest.id && (newest.mine || !awayFromBottom)) list.scrollToItem(latestIndex)
        previousId = newest.id
        if (!state.loading) initialized = true
    }
    val format24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val time = remember(format24) { DateTimeFormatter.ofPattern(if (format24) "HH:mm" else "h:mm a") }
    val date = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    val today = LocalDate.now()
    Box {
        LazyColumn(
            state = list, reverseLayout = thread == null,
            modifier = Modifier.fillMaxSize().testTag(if (thread == null) "timeline" else "thread-timeline"),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            itemsIndexed(rows, key = { _, message -> message.id }) { index, message ->
                val now = remember(message.id) { message.timestamp() }
                val older = rows.getOrNull(if (thread == null) index + 1 else index - 1)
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
                    MessageRow(message, now?.format(time).orEmpty(), if (thread == null) openThread else null)
                    if (thread != null && index == 0) {
                        ThreadDivider(state.messages.size, state.loading, state.error != null)
                    }
                }
            }
        }
        if (awayFromBottom) {
            SmallFloatingActionButton(
                onClick = { scope.launch { list.animateScrollToItem(latestIndex) } },
                modifier = Modifier.align(Alignment.BottomEnd).padding(10.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer, shape = CircleShape,
            ) { Icon(Icons.Rounded.ArrowDownward, "Jump to latest") }
        }
    }
}

@Composable
private fun ThreadDivider(count: Int, loading: Boolean, failed: Boolean) {
    val label = when {
        count > 0 -> repliesLabel(count)
        loading -> "Loading replies…"
        failed -> "Refresh to try again"
        else -> "No replies yet"
    }
    Row(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.weight(1f))
    }
}

private fun repliesLabel(count: Int) = if (count == 1) "1 reply" else "$count replies"

@Composable
private fun MessageRow(message: Message, time: String, openThread: ((Message) -> Unit)?) {
    val palette = MaterialTheme.colorScheme
    val hasThread = message.replyCount > 0 || (message.threadTs != null && message.threadTs != message.id)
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
                Row(
                    Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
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
                if (openThread != null && !hasThread) {
                    IconButton(
                        onClick = { openThread(message) },
                        modifier = Modifier.size(32.dp).testTag("thread-${message.id}"),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Reply, "Reply in thread", Modifier.size(20.dp), tint = palette.onSurfaceVariant)
                    }
                }
            }
            SelectionContainer { MessageText(message) }
            MessageImages(message)
            if (openThread != null && hasThread) {
                TextButton(
                    modifier = Modifier.testTag("thread-${message.id}"),
                    onClick = { openThread(message) },
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) {
                    Icon(Icons.Rounded.Forum, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (message.replyCount > 0) repliesLabel(message.replyCount) else "View thread")
                }
            }
        }
    }
}

@Composable
private fun Composer(draft: String, sending: Boolean, replying: Boolean, actions: Actions) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        BasicTextField(
            value = draft, onValueChange = actions::draft,
            modifier = Modifier.weight(1f).testTag("draft").semantics {
                contentDescription = if (replying) "Thread reply" else "Message"
            },
            maxLines = 5, readOnly = sending, cursorBrush = SolidColor(colors.primary),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        ) { inner ->
            Box(
                Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (draft.isEmpty()) Text(if (replying) "Reply in thread" else "Write a message", color = colors.onSurfaceVariant)
                inner()
            }
        }
        FilledIconButton(
            onClick = actions::send, enabled = draft.isNotBlank() && !sending,
            modifier = Modifier.size(48.dp).testTag("send"),
        ) {
            if (sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Icon(Icons.AutoMirrored.Rounded.Send, if (replying) "Send reply" else "Send message", Modifier.size(22.dp))
        }
    }
}
