package io.github.tvk.fossslack

import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class MessageMenu { MORE, MEMBER, EDIT, DELETE, REACT, FORWARD, CONFIRM }

@Composable
internal fun MessageReactions(message: Message, enabled: Boolean, actions: Actions) {
    if (message.reactions.isEmpty()) return
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (reaction in message.reactions) {
            FilterChip(
                selected = reaction.mine, enabled = enabled,
                onClick = { actions.changeMessage(message, MessageAction.React(reaction.name, !reaction.mine)) },
                modifier = Modifier.testTag("reaction-" + message.id + "-" + reaction.name),
                label = {
                    if (reaction.name in LocalCustomEmoji.current || standardEmoji(reaction.name) != null) {
                        StatusEmoji(reaction.name)
                    } else Text(":" + reaction.name + ":")
                    Spacer(Modifier.width(6.dp))
                    Text(reaction.count.toString())
                },
            )
        }
    }
}

@Composable
private fun Option(tag: String, @StringRes label: Int, icon: ImageVector, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label), color = if (tag == "delete") MaterialTheme.colorScheme.error else LocalContentColor.current) },
        leadingIcon = { Icon(icon, null) }, onClick = onClick, modifier = Modifier.testTag("message-" + tag),
    )
}

@Composable
private fun ActionDialog(
    title: String, close: () -> Unit, confirm: @Composable () -> Unit = {}, body: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = close, title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = body, confirmButton = confirm, dismissButton = {
            TextButton(onClick = close, modifier = Modifier.testTag("message-cancel")) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private val Room.label get() = if (direct) title else "#$title"

@Composable
internal fun MessageMenus(
    menu: MessageMenu?, message: Message, state: Screen, actions: Actions, show: (MessageMenu?) -> Unit,
) {
    var destination by remember(message.id) { mutableStateOf<Room?>(null) }
    if (menu == null) return
    val clipboard = LocalClipboardManager.current
    val me = state.account?.userId
    val mine = me != null && message.canModify(me)
    val close = { show(null) }
    fun apply(action: MessageAction) {
        close()
        actions.changeMessage(message, action)
    }
    fun copy(content: String) {
        clipboard.setText(AnnotatedString(content))
        close()
    }
    when (menu) {
        MessageMenu.MORE -> ActionDialog(stringResource(R.string.message_actions), close) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (message.text.isNotBlank()) Option("copy", R.string.message_copy, Icons.Rounded.ContentCopy) { copy(message.text) }
                Option("react", R.string.message_react, Icons.Rounded.AddReaction) { show(MessageMenu.REACT) }
                Option("pin", if (message.pinned) R.string.message_unpin else R.string.message_pin, Icons.Rounded.PushPin) {
                    apply(MessageAction.Pin(!message.pinned))
                }
                Option("forward", R.string.message_forward, Icons.Rounded.Share) { show(MessageMenu.FORWARD) }
                if (mine) {
                    Option("edit", R.string.message_edit, Icons.Rounded.Edit) { show(MessageMenu.EDIT) }
                    Option("delete", R.string.message_delete, Icons.Rounded.Delete) { show(MessageMenu.DELETE) }
                }
            }
        }
        MessageMenu.MEMBER -> {
            val contact = state.inbox?.contacts?.find { it.id == message.authorId }
            ActionDialog(message.author, close) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Avatar(message.author, Modifier.size(56.dp), message.avatarUrl)
                        Text(contact?.handle?.takeIf { it.isNotBlank() }?.let { "@$it" } ?: message.authorId.orEmpty())
                    }
                    if (contact != null) Option("dm", R.string.message_dm, Icons.Rounded.Chat) {
                        close()
                        actions.startDirect(contact)
                    }
                    Option("copy-name", R.string.message_copy_name, Icons.Rounded.ContentCopy) { copy(message.author) }
                }
            }
        }
        MessageMenu.REACT -> EmojiPicker("", actions::userInteraction, close) { code ->
            val name = code.trim(':')
            apply(MessageAction.React(name, message.reactions.none { it.mine && it.name == name }))
        }
        MessageMenu.EDIT -> {
            val original = message.editSource ?: message.text
            var value by remember { mutableStateOf(original) }
            ActionDialog(stringResource(R.string.message_edit), close, confirm = {
                Button(
                    onClick = { apply(MessageAction.Edit(value)) },
                    enabled = mine && value.isNotBlank() && value != original,
                    modifier = Modifier.testTag("message-save"),
                ) { Text(stringResource(R.string.message_save)) }
            }) {
                OutlinedTextField(
                    value = value, onValueChange = { value = it }, minLines = 2, maxLines = 8,
                    modifier = Modifier.fillMaxWidth().testTag("message-edit-text"),
                )
            }
        }
        MessageMenu.DELETE -> ActionDialog(stringResource(R.string.message_delete_question), close, confirm = {
            Button(onClick = { apply(MessageAction.Delete) }, enabled = mine,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("message-delete-confirm")) { Text(stringResource(R.string.message_delete)) }
        }) {
            Text(message.text.ifBlank { stringResource(R.string.chat_attachment) }, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
        MessageMenu.FORWARD -> {
            var query by remember { mutableStateOf("") }
            val rooms = state.inbox?.rooms.orEmpty().filter {
                it.id != state.room?.id && it.label.contains(query.trim(), ignoreCase = true)
            }
            ActionDialog(stringResource(R.string.message_forward), close) {
                Column {
                    OutlinedTextField(
                        value = query, onValueChange = { query = it }, singleLine = true,
                        label = { Text(stringResource(R.string.message_destination)) },
                        modifier = Modifier.fillMaxWidth().testTag("message-destination"),
                    )
                    if (rooms.isEmpty()) Text(stringResource(R.string.message_no_destinations), Modifier.padding(top = 12.dp))
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(rooms, key = { it.id }) { room ->
                            DropdownMenuItem(
                                text = { Text(room.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.testTag("message-forward-" + room.id),
                                onClick = { destination = room; show(MessageMenu.CONFIRM) },
                            )
                        }
                    }
                }
            }
        }
        MessageMenu.CONFIRM -> {
            val room = destination ?: return
            ActionDialog(stringResource(R.string.message_forward_question, room.label), close, confirm = {
                Button(onClick = { apply(MessageAction.Forward(room)) }, modifier = Modifier.testTag("message-forward-confirm")) {
                    Text(stringResource(R.string.message_forward))
                }
            }) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(message.text.ifBlank { stringResource(R.string.chat_attachment) }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.message_link_only), Modifier.padding(top = 12.dp),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
