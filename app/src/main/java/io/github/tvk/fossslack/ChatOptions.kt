package io.github.tvk.fossslack

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class ChatOption { MENU, SEARCH, NOTIFICATIONS, INVITE }

/** Share the same actions between the conversation toolbar and Home's long-press sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatOverflow(room: Room, state: Screen, actions: Actions, closeSheet: (() -> Unit)? = null) {
    var option by rememberSaveable(room.id) {
        mutableStateOf(if (closeSheet != null) ChatOption.MENU else null)
    }
    fun close() {
        option = null
        closeSheet?.invoke()
    }
    val favorite = room.id in state.favorites
    val notifications = stringResource(R.string.chat_notify_title)
    @Composable fun choices() {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.search_messages)) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            modifier = Modifier.testTag("room-search"),
            onClick = { option = ChatOption.SEARCH },
        )
        DropdownMenuItem(
            text = {
                Column {
                    Text(notifications)
                    Text(room.notifyMode.notificationLabel(), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            leadingIcon = {
                Icon(when (room.notifyMode) {
                    NotifyMode.ALL -> Icons.Rounded.NotificationsNone
                    NotifyMode.MENTIONS -> Icons.Rounded.AlternateEmail
                    NotifyMode.MUTED -> Icons.Rounded.NotificationsOff
                }, null)
            },
            modifier = Modifier.testTag("room-notifications"),
            onClick = { option = ChatOption.NOTIFICATIONS },
        )
        DropdownMenuItem(
            text = { Text(stringResource(if (favorite) R.string.ws_remove_favorite else R.string.ws_add_favorite)) },
            leadingIcon = { Icon(if (favorite) Icons.Rounded.Star else Icons.Rounded.StarOutline, null) },
            onClick = { close(); actions.toggleFavorite(room) },
            modifier = Modifier.testTag("room-favorite"),
        )
        if (!room.direct) DropdownMenuItem(
            text = { Text(stringResource(R.string.invite_people)) },
            leadingIcon = { Icon(Icons.Rounded.PersonAdd, null) },
            modifier = Modifier.testTag("room-invite"),
            onClick = { option = ChatOption.INVITE },
        )
    }

    if (closeSheet == null) {
        Box {
            Tool("chat-more", stringResource(R.string.ws_more), Icons.Rounded.MoreVert) { option = ChatOption.MENU }
            DropdownMenu(expanded = option == ChatOption.MENU, onDismissRequest = ::close) { choices() }
        }
    } else if (option == ChatOption.MENU) {
        ModalBottomSheet(onDismissRequest = ::close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (room.direct) room.title else "# " + room.title, modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Tool("dismiss-chat-options", stringResource(R.string.chat_close), Icons.Rounded.Close, ::close)
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.open_chat)) },
                    leadingIcon = { Icon(Icons.Rounded.ChatBubbleOutline, null) },
                    onClick = { close(); actions.open(room) },
                    modifier = Modifier.testTag("room-open"),
                )
                choices()
            }
        }
    }
    when (option) {
        ChatOption.SEARCH -> MessageSearch(state, actions, "", room, ::close)
        ChatOption.INVITE -> InvitePeople(state, actions, room, ::close)
        ChatOption.NOTIFICATIONS -> RoomNotifications(room, ::close) { actions.setNotifyMode(room, it) }
        else -> Unit
    }
}
