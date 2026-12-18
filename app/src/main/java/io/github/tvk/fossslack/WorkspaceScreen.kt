package io.github.tvk.fossslack

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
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

@Composable
internal fun Workspace(
    account: Account, state: Screen, actions: Actions,
    preferences: () -> Unit, compose: () -> Unit, editStatus: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableStateOf(ChatTab.HOME) }
    var profile by rememberSaveable { mutableStateOf(false) }
    var overflow by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val collapsed = searching || query.isNotEmpty()
    fun chooseOption(action: () -> Unit) {
        actions.userInteraction()
        overflow = false
        action()
    }

    BackHandler(enabled = collapsed && !profile && !overflow) {
        query = ""
        focus.clearFocus()
    }
    Column(Modifier.fillMaxSize().background(colors.surface)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.clip(RoundedCornerShape(8.dp)).testTag("profile")
                    .clickable(onClickLabel = "Profile and availability") {
                        focus.clearFocus()
                        profile = true
                    },
            ) {
                ProfileAvatar(account, state, showStatus = true)
            }
            Spacer(Modifier.width(10.dp))
            SearchBox(
                query, "Search", "search", Modifier.weight(1f),
                interaction = actions::userInteraction, onFocus = { searching = it },
            ) { query = it }
            Box {
                Tool("more", "More options", Icons.Rounded.MoreVert) {
                    focus.clearFocus()
                    overflow = true
                }
                DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                    DropdownMenuItem(
                        text = { Text("New message") }, leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        onClick = { chooseOption(compose) },
                        modifier = Modifier.testTag("new-dm-menu"),
                    )
                    DropdownMenuItem(
                        text = { Text("Refresh") }, leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                        onClick = { chooseOption(actions::refresh) },
                        enabled = !state.refreshing,
                        modifier = Modifier.testTag("refresh"),
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Account and alerts") }, leadingIcon = { Icon(Icons.Rounded.Settings, null) },
                        onClick = { chooseOption(preferences) },
                        modifier = Modifier.testTag("account"),
                    )
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
        Box(Modifier.weight(1f)) { ChatList(state, actions, tab, query, compose) }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
        ChatNavigation(state.inbox?.rooms.orEmpty(), tab) {
            focus.clearFocus()
            tab = it
        }
    }
    if (profile) {
        ProfileMenu(account, state, actions, dismiss = { profile = false }, editStatus = editStatus)
    }
}

private fun statusLabel(state: Screen): String {
    val current = state.status ?: ProfileStatus()
    return current.text.ifBlank {
        when {
            current.emoji.isNotBlank() -> "Edit status"
            state.scheduled != null -> "Status scheduled"
            else -> "Set a status"
        }
    }
}

private fun availability(active: Boolean?) = when (active) {
    true -> "Active"
    false -> "Away"
    null -> "Checking availability"
}

// Slack reports actual availability separately from the mode selected on this device.
private val Screen.presenceMode get() = if (keepActive) Presence.ACTIVE else inbox?.presence

@Composable
private fun AvailabilityPicker(selected: Presence, tag: String, select: (Presence) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Availability", style = MaterialTheme.typography.titleMedium)
        Row(
            Modifier.fillMaxWidth().testTag(tag).selectableGroup()
                .background(colors.surfaceVariant, RoundedCornerShape(15.dp)).padding(4.dp),
        ) {
            for (mode in listOf(Presence.ACTIVE, Presence.AWAY, Presence.AUTO)) {
                val chosen = mode == selected
                val label = when (mode) {
                    Presence.ACTIVE -> "Active"
                    Presence.AWAY -> "Away"
                    Presence.AUTO -> "Auto"
                }
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (chosen) colors.primary else colors.surfaceVariant)
                        .testTag("$tag-${mode.name.lowercase()}")
                        .selectable(chosen, role = Role.RadioButton, onClick = { if (!chosen) select(mode) })
                        .heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label, style = MaterialTheme.typography.labelLarge,
                        color = if (chosen) colors.onPrimary else colors.onSurfaceVariant,
                        fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
        Text(
            "Auto lets Slack set your availability. Active sends periodic activity even in the background. " +
                "It requires a persistent notification and can use more battery. Slack controls the availability dot.",
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun ProfileAvatar(account: Account, state: Screen, showStatus: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val active = state.available
    val emoji = state.status?.emoji.orEmpty().takeIf { showStatus && it.isNotBlank() }
    Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) {
        Avatar(
            account.user, Modifier.size(44.dp).testTag("profile-photo"), state.inbox?.avatarUrl,
            showInitials = emoji == null,
        )
        if (emoji != null) {
            Box(
                Modifier.size(28.dp).background(colors.surface, CircleShape).testTag("profile-status"),
                contentAlignment = Alignment.Center,
            ) { StatusEmoji(emoji, onAvatar = true) }
        }
        Box(
            Modifier.align(Alignment.BottomEnd).size(16.dp).background(colors.surface, CircleShape)
                .padding(2.dp).background(
                    when (active) {
                        true -> colors.primary
                        false -> colors.outline
                        null -> colors.surfaceVariant
                    }, CircleShape,
                )
                .semantics { contentDescription = availability(active) },
        ) {
            if (active == null) Icon(Icons.Rounded.MoreHoriz, null, Modifier.fillMaxSize(), tint = colors.onSurfaceVariant)
            if (active == false) Spacer(Modifier.fillMaxSize().padding(3.dp).background(colors.surface, CircleShape))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileMenu(
    account: Account, state: Screen, actions: Actions, dismiss: () -> Unit, editStatus: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                ProfileAvatar(account, state)
                Column(Modifier.weight(1f)) {
                    Text(account.user, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${account.team} · ${availability(state.available)}",
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Tool("dismiss-profile", "Close profile", Icons.Rounded.Close) {
                    actions.userInteraction()
                    dismiss()
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 12.dp))
            Row(
                Modifier.fillMaxWidth().testTag("edit-status").clickable {
                    actions.userInteraction()
                    dismiss()
                    editStatus()
                }.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                val emoji = state.status?.emoji.orEmpty()
                if (emoji.isBlank()) Icon(Icons.Rounded.AddReaction, null, tint = colors.primary)
                else StatusEmoji(emoji)
                Column(Modifier.weight(1f)) {
                    Text(statusLabel(state), style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            state.scheduled != null -> "Manage scheduled status"
                            state.status?.text.isNullOrBlank() -> "Choose an emoji and a clear time"
                            else -> "Edit status"
                        },
                        style = MaterialTheme.typography.bodyMedium, color = colors.primary,
                    )
                }
                Icon(Icons.Rounded.ChevronRight, null, tint = colors.primary)
            }
            state.presenceMode?.let { mode ->
                HorizontalDivider(Modifier.padding(horizontal = 12.dp))
                AvailabilityPicker(mode, "profile-presence") {
                    actions.userInteraction()
                    actions.setPresence(it)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SearchBox(
    query: String, placeholder: String, tag: String, modifier: Modifier,
    interaction: () -> Unit, onFocus: (Boolean) -> Unit = {}, change: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value = query,
        onValueChange = {
            if (it != query) interaction()
            change(it)
        },
        singleLine = true,
        modifier = modifier.background(colors.surfaceVariant, CircleShape)
            .testTag(tag).onFocusChanged { onFocus(it.isFocused) }
            .semantics { contentDescription = placeholder },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    ) { inner ->
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Search, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Box(
                Modifier.weight(1f).padding(start = 8.dp, end = 6.dp).heightIn(min = 48.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) Text(placeholder, color = colors.onSurfaceVariant, maxLines = 1)
                inner()
            }
            if (query.isNotEmpty()) Tool("clear", "Clear search", Icons.Rounded.Close) {
                change("")
                focus.clearFocus()
            }
        }
    }
}

@Composable
internal fun ContactPicker(
    account: Account, contacts: List<Contact>, interaction: () -> Unit,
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
        SearchBox(
            query, "Search people", "people-search", Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            interaction = interaction,
        ) { query = it }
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
internal fun Setting(label: String, description: String, checked: Boolean, tag: String, change: (Boolean) -> Unit) {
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
internal fun Preferences(
    account: Account, state: Screen, actions: Actions, appearance: ThemePreference, back: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    Column {
        Bar("Account and alerts", back)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(account.user, Modifier.size(56.dp), state.inbox?.avatarUrl)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(account.user, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(account.team, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            ThemePicker(appearance)
            Surface(shape = RoundedCornerShape(20.dp)) {
                Column {
                    state.presenceMode?.let { mode ->
                        AvailabilityPicker(mode, "presence", actions::setPresence)
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    }
                    Setting(
                        "Background alerts",
                        "Check for direct messages and mentions in the background. " +
                            "A persistent notification shows when checks are running.",
                        state.alerts, "alerts", actions::alerts,
                    )
                    RealTimeSettings(state, actions)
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
