package io.github.tvk.fossslack

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PushPin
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.TextFormat
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
    CommandDialog(state, actions)
    val roomName = if (room.direct) room.title else "# ${room.title}"
    // Keep the room's scroll anchor even when its timeline leaves Composition.
    val roomList = rememberLazyListState()
    val thread = state.thread
    Column(Modifier.fillMaxSize()) {
        val typing = typingLabel(state, room, thread?.id)
        Bar(
            if (thread == null) roomName else stringResource(R.string.chat_thread), actions::back,
            subtitle = typing ?: roomName.takeIf { thread != null },
            extraAction = { ChatOverflow(room, state, actions) },
        )
        key(state.account?.userId, room.id, thread?.id) {
            val list = if (thread == null) roomList else rememberLazyListState()
            Surface(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    thread != null || state.messages.isNotEmpty() -> Timeline(state, list, actions)
                    state.loading -> Loading()
                    state.error == null -> Empty(stringResource(R.string.chat_no_messages))
                    else -> Empty(stringResource(R.string.chat_retry))
                }
            }
            Composer(state, actions)
        }
    }
}

private fun Message.timestamp(): ZonedDateTime? = id.substringBefore('.').toLongOrNull()?.let { seconds ->
    runCatching { Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()) }.getOrNull()
}

@Composable
private fun Timeline(state: Screen, list: LazyListState, actions: Actions) {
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
    val locale = LocalConfiguration.current.locales[0]
    val format24 = DateFormat.is24HourFormat(LocalContext.current)
    val time = remember(locale, format24) {
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, if (format24) "Hm" else "hm"), locale)
    }
    val date = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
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
                            today -> stringResource(R.string.chat_today)
                            today.minusDays(1) -> stringResource(R.string.chat_yesterday)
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
                    MessageRow(message, now?.format(time).orEmpty(), state, actions)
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
            ) { Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.chat_jump_to_latest)) }
        }
    }
}

@Composable
private fun ThreadDivider(count: Int, loading: Boolean, failed: Boolean) {
    val label = when {
        count > 0 -> repliesLabel(count)
        loading -> stringResource(R.string.chat_loading_replies)
        failed -> stringResource(R.string.chat_retry)
        else -> stringResource(R.string.chat_no_replies)
    }
    Row(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.weight(1f))
    }
}

@Composable
private fun repliesLabel(count: Int) = pluralStringResource(R.plurals.chat_replies, count, count)

@Composable
internal fun MessageRow(message: Message, time: String, state: Screen, actions: Actions) {
    val openThread: ((Message) -> Unit)? = if (state.thread == null) actions::openThread else null
    var menu by remember(message.id) { mutableStateOf<MessageMenu?>(null) }
    val member = Modifier.clickable { menu = MessageMenu.MEMBER }
    MessageMenus(menu, message, state, actions) { menu = it }
    val palette = MaterialTheme.colorScheme
    val hasThread = message.replyCount > 0 || (message.threadTs != null && message.threadTs != message.id)
    val highlight = if (message.mentionsMe) Modifier.background(palette.tertiaryContainer.copy(alpha = 0.5f)) else Modifier
    Row(
        Modifier.fillMaxWidth().testTag("message-${message.id}").then(highlight).padding(horizontal = 16.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(message.author, Modifier.size(36.dp).testTag("message-avatar-${message.id}").then(member), message.avatarUrl)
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
                        if (message.mine) stringResource(R.string.chat_you) else message.author,
                        Modifier.weight(1f, fill = false).testTag("message-author-${message.id}").then(member),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (message.mine) palette.primary else palette.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                    )
                    Text(time, style = MaterialTheme.typography.labelSmall, color = palette.onSurfaceVariant)
                    if (message.pinned) Icon(Icons.Rounded.PushPin, stringResource(R.string.message_pinned),
                        Modifier.size(16.dp), tint = palette.primary)
                }
                if (openThread != null && !hasThread) {
                    IconButton(
                        onClick = { openThread(message) },
                        modifier = Modifier.size(32.dp).testTag("thread-${message.id}"),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Reply, stringResource(R.string.chat_reply_in_thread),
                            Modifier.size(20.dp), tint = palette.onSurfaceVariant,
                        )
                    }
                }
                if (state.changingMessage == message.id) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                } else IconButton(
                    onClick = { menu = MessageMenu.MORE }, enabled = state.changingMessage == null,
                    modifier = Modifier.size(32.dp).testTag("message-actions-${message.id}"),
                ) {
                    Icon(Icons.Rounded.MoreHoriz, stringResource(R.string.message_actions), tint = palette.onSurfaceVariant)
                }
            }
            SelectionContainer { MessageText(message) }
            MessageImages(message)
            MessageReactions(message, state.changingMessage == null, actions)
            if (openThread != null && hasThread) {
                TextButton(
                    modifier = Modifier.testTag("thread-${message.id}"),
                    onClick = { openThread(message) },
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) {
                    Icon(Icons.Rounded.Forum, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (message.replyCount > 0) repliesLabel(message.replyCount) else stringResource(R.string.chat_view_thread))
                }
            }
        }
    }
}

@Composable
private fun Composer(state: Screen, actions: Actions) {
    val replying = state.thread != null
    val draft = state.draft
    val sending = state.sending
    val files = state.attachments
    var formatting by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var field by remember { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
    // Keep selection and IME composition local. The controller owns draft text across navigation.
    val value = if (field.text == draft) field else TextFieldValue(draft, TextRange(draft.length))
    SideEffect { if (field.text != draft) field = value }
    val update: (TextFieldValue) -> Unit = { next ->
        field = next
        if (next.text != draft) actions.draft(next.text)
    }
    if (picking) AttachmentPicker(
        existingCount = files.size, onAdd = actions::addAttachments, onDismiss = { picking = false },
    )
    AttachmentStrip(files, !sending, actions::removeAttachment)
    if (formatting) FormattingToolbar(value, update, enabled = !sending)
    val colors = MaterialTheme.colorScheme
    val fieldLabel = stringResource(if (replying) R.string.chat_thread_reply else R.string.chat_message)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        IconButton(
            onClick = { picking = true }, enabled = !sending && files.size < MAX_UPLOAD_FILES,
            modifier = Modifier.testTag("attach"),
        ) { Icon(Icons.Rounded.Add, stringResource(R.string.upload_attach)) }
        IconToggleButton(
            checked = formatting, onCheckedChange = { formatting = it }, enabled = !sending,
            modifier = Modifier.testTag("format-toggle"),
        ) { Icon(Icons.Rounded.TextFormat, stringResource(R.string.format_toggle)) }
        BasicTextField(
            value = value, onValueChange = update,
            modifier = Modifier.weight(1f).testTag("draft").semantics { contentDescription = fieldLabel },
            maxLines = 5, readOnly = sending, cursorBrush = SolidColor(colors.primary),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        ) { inner ->
            Box(
                Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (draft.isEmpty()) Text(
                    stringResource(if (replying) R.string.chat_reply_in_thread else R.string.chat_write_message),
                    color = colors.onSurfaceVariant,
                )
                inner()
            }
        }
        Spacer(Modifier.width(6.dp))
        FilledIconButton(
            onClick = actions::send, enabled = (draft.isNotBlank() || files.isNotEmpty()) && !sending,
            modifier = Modifier.size(48.dp).testTag("send"),
        ) {
            if (sending) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Icon(
                Icons.AutoMirrored.Rounded.Send,
                stringResource(if (replying) R.string.chat_send_reply else R.string.chat_send_message),
                Modifier.size(22.dp),
            )
        }
    }
}
