package io.github.tvk.fossslack

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
private fun NotifyMode.label() = stringResource(when (this) {
    NotifyMode.ALL -> R.string.chat_notify_all
    NotifyMode.MENTIONS -> R.string.chat_notify_mentions
    NotifyMode.MUTED -> R.string.chat_notify_muted
})

@Composable
internal fun RoomNotifications(room: Room, select: (NotifyMode?) -> Unit) {
    var open by rememberSaveable(room.id) { mutableStateOf(false) }
    val title = stringResource(R.string.chat_notify_title)
    val icon = when (room.notifyMode) {
        NotifyMode.ALL -> Icons.Rounded.NotificationsNone
        NotifyMode.MENTIONS -> Icons.Rounded.AlternateEmail
        NotifyMode.MUTED -> Icons.Rounded.NotificationsOff
    }
    Tool("room-notifications", "$title · ${room.notifyMode.label()}", icon) { open = true }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                Text(stringResource(R.string.chat_notify_local), Modifier.padding(bottom = 8.dp))
                val options = listOf(null, NotifyMode.ALL, NotifyMode.MENTIONS, NotifyMode.MUTED)
                for (mode in options) {
                    if (mode == NotifyMode.MENTIONS && room.direct) continue
                    val selected = mode == room.notifyOverride
                    val hint = when (mode) {
                        null -> room.slackNotifyMode.label()
                        NotifyMode.ALL -> stringResource(R.string.chat_notify_all_hint)
                        NotifyMode.MENTIONS -> stringResource(R.string.chat_notify_mentions_hint)
                        NotifyMode.MUTED -> stringResource(R.string.chat_notify_muted_hint)
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .testTag("room-notify-" + (mode?.name?.lowercase() ?: "slack"))
                            .selectable(selected, role = Role.RadioButton) {
                                open = false
                                select(mode)
                            }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                mode?.label() ?: stringResource(R.string.chat_notify_slack),
                                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(hint, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
