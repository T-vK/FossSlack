package io.github.tvk.fossslack

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val Room.hasUnread get() = unread > 0 || mentions > 0

@Composable
internal fun Workspace(
    account: Account, state: Screen, actions: Actions,
    preferences: () -> Unit, compose: () -> Unit, editStatus: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var unread by rememberSaveable { mutableStateOf(false) }
    val rooms = state.inbox?.rooms.orEmpty()
    val shown = remember(rooms, query, unread) {
        val term = query.trim().trimStart('#', '@')
        rooms.filter { (!unread || it.hasUnread) && it.title.contains(term, ignoreCase = true) }
            .sortedWith(compareByDescending<Room> { it.direct }.thenByDescending { it.hasUnread })
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f).clickable(onClick = preferences).padding(vertical = 3.dp)
                    .semantics { contentDescription = "Workspace settings" },
            ) {
                Text(
                    account.team, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val active = state.inbox?.active == true
                    Spacer(
                        Modifier.size(9.dp).background(
                            if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            CircleShape,
                        )
                    )
                    val status = when {
                        state.inbox == null -> ""
                        active -> " · Active"
                        else -> " · Away"
                    }
                    Text(
                        "  ${account.user}$status", color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Tool("refresh", "Refresh", Icons.Rounded.Refresh, actions::refresh)
            Tool("account", "Account and alerts", Icons.Rounded.Tune, preferences)
        }
        Surface(
            onClick = editStatus, shape = RoundedCornerShape(16.dp),
            modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().testTag("edit-status"),
        ) {
            Row(
                Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = MaterialTheme.colorScheme.primary
                val current = state.status ?: ProfileStatus()
                if (current.emoji.isBlank()) Icon(Icons.Rounded.AddReaction, null, tint = color)
                else StatusEmoji(current.emoji)
                Text(
                    current.text.ifBlank { if (current.emoji.isBlank()) "Set a status" else "Edit status" },
                    Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = color, style = MaterialTheme.typography.titleSmall,
                )
                if (state.scheduled != null) {
                    Icon(Icons.Rounded.Schedule, "Status scheduled", Modifier.size(18.dp), tint = color)
                }
                Icon(Icons.Rounded.ChevronRight, "Edit status", Modifier.size(20.dp), tint = color)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val colors = MaterialTheme.colorScheme
            SearchBox(query, "Search", "search", Modifier.weight(1f)) { query = it }
            FilterChip(
                selected = unread, onClick = { unread = !unread },
                label = { Text("Unread") },
                leadingIcon = if (unread) ({ Icon(Icons.Rounded.Check, null, Modifier.size(18.dp)) }) else null,
                modifier = Modifier.testTag("unread"), shape = CircleShape,
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = colors.primaryContainer, selectedLabelColor = colors.onPrimaryContainer,
                ),
            )
        }
        Box(Modifier.fillMaxWidth().height(6.dp)) {
            if (state.loading && rooms.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        }
        Box(Modifier.fillMaxSize()) {
            when {
                rooms.isEmpty() && state.loading -> Loading()
                shown.isEmpty() -> Empty(when {
                    query.isNotEmpty() -> "No matching conversations"
                    unread -> "You’re all caught up"
                    else -> "No conversations yet"
                })
                else -> key(query, unread) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().testTag("rooms"),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 92.dp),
                    ) {
                        itemsIndexed(shown, key = { _, room -> room.id }) { index, room ->
                            val first = shown.getOrNull(index - 1)?.direct != room.direct
                            val last = shown.getOrNull(index + 1)?.direct != room.direct
                            if (first) Text(
                                if (room.direct) "Direct messages" else "Channels",
                                modifier = Modifier.padding(start = 8.dp, top = 16.dp, bottom = 8.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelLarge,
                            )
                            RoomRow(room, first, last) { actions.open(room) }
                        }
                    }
                }
            }
            if (state.inbox != null && query.isEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = compose,
                    text = { Text("New message") },
                    icon = { Icon(Icons.Rounded.Edit, null) },
                    containerColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(18.dp).testTag("new-dm"),
                )
            }
        }
    }
}

@Composable
private fun SearchBox(query: String, placeholder: String, tag: String, modifier: Modifier, change: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.heightIn(min = 48.dp)
            .background(colors.surfaceVariant, RoundedCornerShape(16.dp)).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Search, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        BasicTextField(
            value = query, onValueChange = change, singleLine = true,
            modifier = Modifier.weight(1f).padding(start = 8.dp).testTag(tag)
                .semantics { contentDescription = placeholder },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        ) { inner ->
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Text(placeholder, color = colors.onSurfaceVariant)
                inner()
            }
        }
        if (query.isNotEmpty()) Tool("clear", "Clear search", Icons.Rounded.Close) { change("") }
    }
}

@Composable
internal fun ContactPicker(
    account: Account, contacts: List<Contact>,
    back: () -> Unit, select: (Contact) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val people = remember(account, contacts) {
        val me = contacts.firstOrNull { it.id == account.userId } ?: Contact(account.userId, account.user)
        listOf(me) + contacts.filterNot { it.id == me.id }.sortedBy { it.name.lowercase() }
    }
    val matches = remember(people, query) {
        val term = query.trim().trimStart('@')
        people.filter { it.name.contains(term, ignoreCase = true) || it.id.contains(term, ignoreCase = true) }
    }
    Column(Modifier.fillMaxSize()) {
        Bar("New direct message", back)
        SearchBox(query, "Search people", "people-search", Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            query = it
        }
        if (matches.isEmpty()) Empty("No matching people")
        else key(query) {
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(matches, key = { _, person -> person.id }) { _, person ->
                    Surface(
                        onClick = { select(person) },
                        modifier = Modifier.fillMaxWidth().testTag("contact-${person.id}"),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Row(
                            Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(person.name, Modifier.size(36.dp))
                            Text(
                                person.name, Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            if (person.id == account.userId) {
                                Text("You", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoomRow(room: Room, first: Boolean, last: Boolean, open: () -> Unit) {
    val top = if (first) 18.dp else 0.dp
    val bottom = if (last) 18.dp else 0.dp
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("room-${room.id}"),
        onClick = open, shape = RoundedCornerShape(top, top, bottom, bottom),
    ) {
        Row(
            Modifier.heightIn(min = 58.dp).padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (room.direct) Avatar(room.title, Modifier.size(36.dp))
            else Box(
                Modifier.size(36.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(11.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Tag, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                room.title, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (room.hasUnread) FontWeight.Bold else FontWeight.Normal,
            )
            if (room.hasUnread) {
                val mention = room.mentions > 0
                val count = if (mention) room.mentions else room.unread
                Surface(
                    shape = CircleShape,
                    color = if (mention) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        (if (mention) "@" else "") + if (count > 99) "99+" else count.toString(),
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                            .semantics { contentDescription = if (mention) "$count mentions" else "$count unread" },
                        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun Setting(label: String, description: String, checked: Boolean, tag: String, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).toggleable(checked, role = Role.Switch, onValueChange = change)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun Preferences(account: Account, state: Screen, actions: Actions, back: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Column {
        Bar("Account and alerts", back)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(account.user, Modifier.size(56.dp))
                Column(Modifier.padding(start = 16.dp)) {
                    Text(account.user, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(account.team, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Surface(shape = RoundedCornerShape(20.dp)) {
                Column {
                    state.inbox?.let { inbox ->
                        Setting(
                            "Set yourself away",
                            "Turn off to let Slack set your availability automatically.",
                            inbox.presence == Presence.AWAY, "presence",
                        ) { actions.setPresence(if (it) Presence.AWAY else Presence.AUTO) }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    }
                    Setting(
                        "Background alerts",
                        "Check for direct messages and mentions in the background. " +
                            "A persistent notification shows when checks are running.",
                        state.alerts, "alerts", actions::alerts,
                    )
                }
            }
            TextButton(
                onClick = { confirm = true }, modifier = Modifier.testTag("logout"),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Sign out") }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Sign out of ${account.team}?") },
        text = { Text("FossSlack will stop checking for messages on this device.") },
        confirmButton = {
            TextButton(onClick = { confirm = false; actions.logout() }, modifier = Modifier.testTag("confirm-logout")) {
                Text("Sign out", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}
