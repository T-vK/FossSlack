package io.github.tvk.fossslack

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun NotifyMode.notificationLabel() = stringResource(when (this) {
    NotifyMode.ALL -> R.string.chat_notify_all
    NotifyMode.MENTIONS -> R.string.chat_notify_mentions
    NotifyMode.MUTED -> R.string.chat_notify_muted
})

@Composable
internal fun RoomNotifications(room: Room, dismiss: () -> Unit, select: (NotifyMode?) -> Unit) {
    val title = stringResource(R.string.chat_notify_title)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                Text(stringResource(R.string.chat_notify_local), Modifier.padding(bottom = 8.dp))
                val options = listOf(null, NotifyMode.ALL, NotifyMode.MENTIONS, NotifyMode.MUTED)
                for (mode in options) {
                    if (mode == NotifyMode.MENTIONS && room.direct) continue
                    val selected = mode == room.notifyOverride
                    val hint = when (mode) {
                        null -> room.slackNotifyMode.notificationLabel()
                        NotifyMode.ALL -> stringResource(R.string.chat_notify_all_hint)
                        NotifyMode.MENTIONS -> stringResource(R.string.chat_notify_mentions_hint)
                        NotifyMode.MUTED -> stringResource(R.string.chat_notify_muted_hint)
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .testTag("room-notify-" + (mode?.name?.lowercase() ?: "slack"))
                            .selectable(selected, role = Role.RadioButton) {
                                dismiss()
                                select(mode)
                            }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                mode?.notificationLabel() ?: stringResource(R.string.chat_notify_slack),
                                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(hint, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
