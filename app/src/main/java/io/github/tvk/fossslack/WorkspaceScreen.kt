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
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.Collator
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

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
    var messages by rememberSaveable { mutableStateOf(false) }
    var channels by rememberSaveable { mutableStateOf(false) }
    val layout = homePreferences(account).layout
    if (channels) ChannelBrowser(state, actions) { channels = false }
    if (messages) MessageSearch(state, actions, query.trim(), null) { messages = false }
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    if (tab == ChatTab.ARCHIVE) {
        // Carry over a Home search but keep subsequent edits scoped to the archive.
        var archiveQuery by rememberSaveable { mutableStateOf(query) }
        fun leave() {
            focus.clearFocus()
            tab = ChatTab.HOME
        }
        BackHandler {
            if (archiveQuery.isEmpty()) leave()
            else {
                archiveQuery = ""
                focus.clearFocus()
            }
        }
        Column(Modifier.fillMaxSize().background(colors.surface)) {
            Bar(stringResource(R.string.ws_archive), ::leave)
            SearchBox(
                archiveQuery, stringResource(R.string.ws_search), "archive-search",
                Modifier.fillMaxWidth().padding(horizontal = 16.dp), interaction = actions::userInteraction,
            ) { archiveQuery = it }
            Spacer(Modifier.height(8.dp))
            ChatList(state, actions, tab, archiveQuery)
        }
        return
    }
    val collapsed = searching || query.isNotEmpty()
    fun chooseOption(action: () -> Unit) {
        actions.userInteraction()
        overflow = false
        action()
    }

    BackHandler(enabled = collapsed && !profile && !overflow && !messages && !channels) {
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
                    .clickable(onClickLabel = stringResource(R.string.ws_profile)) {
                        focus.clearFocus()
                        profile = true
                    },
            ) {
                ProfileAvatar(account, state, showStatus = true)
            }
            Spacer(Modifier.width(10.dp))
            SearchBox(
                query, stringResource(R.string.ws_search), "search", Modifier.weight(1f),
                interaction = actions::userInteraction, onFocus = { searching = it },
            ) { query = it }
            Box {
                Tool("more", stringResource(R.string.ws_more), Icons.Rounded.MoreVert) {
                    focus.clearFocus()
                    overflow = true
                }
                DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ws_new_message)) },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        onClick = { chooseOption(compose) },
                        modifier = Modifier.testTag("new-dm-menu"),
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.browse_channels)) },
                        leadingIcon = { Icon(Icons.Rounded.Tag, null) },
                        onClick = { chooseOption { channels = true } },
                        modifier = Modifier.testTag("join-channels"),
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ws_account)) },
                        leadingIcon = { Icon(Icons.Rounded.Settings, null) },
                        onClick = { chooseOption(preferences) },
                        modifier = Modifier.testTag("account"),
                    )
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
        if (collapsed) TextButton(
            onClick = { focus.clearFocus(); messages = true },
            modifier = Modifier.fillMaxWidth().testTag("workspace-message-search"),
        ) {
            Icon(Icons.Rounded.ManageSearch, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.search_messages))
        }
        Box(Modifier.weight(1f)) {
            ChatList(state, actions, tab, query, compose, layout = layout, openArchive = {
                focus.clearFocus()
                tab = ChatTab.ARCHIVE
            })
        }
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

@Composable
private fun statusLabel(state: Screen): String {
    val current = state.status ?: ProfileStatus()
    if (current.text.isNotBlank()) return current.text
    return stringResource(when {
        current.emoji.isNotBlank() -> R.string.ws_edit_status
        state.scheduled != null -> R.string.ws_status_scheduled
        else -> R.string.ws_set_status
    })
}

@Composable
private fun availability(active: Boolean?) = stringResource(when (active) {
    true -> R.string.ws_active
    false -> R.string.ws_away
    null -> R.string.ws_checking_availability
})

// Slack reports actual availability separately from the mode selected on this device.
private val Screen.presenceMode get() = if (keepActive) Presence.ACTIVE else inbox?.presence

@Composable
private fun AvailabilityPicker(selected: Presence, until: Long?, select: (Presence, Int?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var confirming by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.ws_availability), Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            if (selected == Presence.ACTIVE && until != null) {
                Text(
                    stringResource(R.string.active_auto_at, activeTime(LocalContext.current, until)),
                    Modifier.testTag("active-until"), style = MaterialTheme.typography.labelLarge, color = colors.primary,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().testTag("profile-presence").selectableGroup()
                .background(colors.surfaceVariant, RoundedCornerShape(15.dp)).padding(4.dp),
        ) {
            for (mode in listOf(Presence.ACTIVE, Presence.AWAY, Presence.AUTO)) {
                val chosen = mode == selected
                val label = when (mode) {
                    Presence.ACTIVE -> R.string.ws_active
                    Presence.AWAY -> R.string.ws_away
                    Presence.AUTO -> R.string.ws_auto
                }
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (chosen) colors.primary else colors.surfaceVariant)
                        .testTag("profile-presence-${mode.name.lowercase()}")
                        .selectable(chosen, role = Role.RadioButton, onClick = {
                            if (mode == Presence.ACTIVE) confirming = true
                            else if (!chosen) select(mode, null)
                        })
                        .heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(label), style = MaterialTheme.typography.labelLarge,
                        color = if (chosen) colors.onPrimary else colors.onSurfaceVariant,
                        fontWeight = if (chosen) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
    if (confirming) ActiveDialog(until, dismiss = { confirming = false }) { minutes ->
        confirming = false
        select(Presence.ACTIVE, minutes)
    }
}

@Composable
private fun ProfileAvatar(account: Account, state: Screen, showStatus: Boolean = false) {
    MemberAvatar(
        name = account.user, avatarUrl = state.inbox?.avatarUrl, active = state.available,
        emoji = if (showStatus) state.status?.emoji.orEmpty() else "",
        tag = if (showStatus) "profile" else "profile-menu", checking = state.available == null,
    )
}

@Composable
internal fun MemberAvatar(
    name: String, avatarUrl: String?, emoji: String, active: Boolean?, tag: String, checking: Boolean = false,
) {
    // Sharing the outer circle keeps both centers level at fractional screen densities.
    val charcoal = Color(0xff4d4e50)
    val badge = Modifier.size(20.dp).background(charcoal, CircleShape)
    Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) {
        Avatar(name, Modifier.size(46.dp).testTag("$tag-photo"), avatarUrl)
        if (emoji.isNotBlank()) {
            Box(
                badge.align(Alignment.BottomStart).testTag("$tag-status"),
                contentAlignment = Alignment.Center,
            ) { StatusEmoji(emoji, onAvatar = true) }
        }
        if (active != null || checking) {
            val label = availability(active)
            Box(
                badge.align(Alignment.BottomEnd).testTag("$tag-availability").semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                val color = when (active) {
                    true -> Color(0xff56e3ac)
                    false -> Color(0xffd5d9dc)
                    null -> charcoal
                }
                Box(Modifier.size(15.dp).background(color, CircleShape).testTag("$tag-dot")) {
                    if (active == null) Icon(Icons.Rounded.MoreHoriz, null, Modifier.fillMaxSize(), tint = Color.White)
                    if (active == false) Spacer(Modifier.fillMaxSize().padding(3.dp).background(charcoal, CircleShape))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileMenu(
    account: Account, state: Screen, actions: Actions, dismiss: () -> Unit, editStatus: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var confirm by remember { mutableStateOf(false) }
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
                        stringResource(R.string.ws_team_availability, account.team, availability(state.available)),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Tool("dismiss-profile", stringResource(R.string.ws_close_profile), Icons.Rounded.Close) {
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
                        stringResource(when {
                            state.scheduled != null -> R.string.ws_manage_status
                            state.status?.text.isNullOrBlank() -> R.string.ws_choose_emoji
                            else -> R.string.ws_edit_status
                        }),
                        style = MaterialTheme.typography.bodyMedium, color = colors.primary,
                    )
                }
                Icon(Icons.Rounded.ChevronRight, null, tint = colors.primary)
            }
            state.presenceMode?.let { mode ->
                HorizontalDivider(Modifier.padding(horizontal = 12.dp))
                AvailabilityPicker(mode, state.activeUntil) { choice, minutes ->
                    actions.userInteraction()
                    actions.setPresence(choice, minutes)
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 12.dp))
            ProfileAccountPicker(actions, dismiss)
            Row(
                Modifier.fillMaxWidth().testTag("logout").clickable(role = Role.Button) { confirm = true }
                    .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Rounded.Logout, null, tint = colors.error)
                Text(stringResource(R.string.ws_sign_out), color = colors.error, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.ws_sign_out_question, account.team)) },
        text = { Text(stringResource(R.string.ws_sign_out_effect)) },
        confirmButton = {
            TextButton(onClick = { confirm = false; actions.logout() }, modifier = Modifier.testTag("confirm-logout")) {
                Text(stringResource(R.string.ws_sign_out), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.ws_cancel)) } },
    )
}

@Composable
private fun ProfileAccountPicker(actions: Actions, dismiss: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var accounts by remember { mutableStateOf(emptyList<SavedAccount>()) }
    var removing by remember { mutableStateOf<SavedAccount?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var deleteFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    // Load only the index on demand. Wait for it before opening the popup so its first
    // layout has all the rows and Add account cannot move underneath a tap.
    var loading by remember { mutableStateOf(false) }
    fun openPicker() {
        if (loading || expanded) return
        actions.userInteraction()
        loading = true
        unavailable = false
        accounts = emptyList()
        scope.launch {
            try {
                accounts = actions.savedAccounts()
            } catch (_: Exception) {
                ensureActive()
                unavailable = true
            } finally {
                loading = false
            }
            expanded = true
        }
    }
    fun cancelForget() {
        removing = null
        deleteFailed = false
    }
    fun forget(account: SavedAccount) {
        if (deleting) return
        deleting = true
        deleteFailed = false
        scope.launch {
            try {
                actions.forgetAccount(account.id)
                accounts = accounts.filterNot { it.id == account.id }
                cancelForget()
            } catch (_: Exception) {
                ensureActive()
                deleteFailed = true
            } finally {
                deleting = false
            }
        }
    }
    fun choose(id: String?) {
        expanded = false
        dismiss()
        if (id == null) actions.login() else actions.switchAccount(id)
    }
    Box {
        Row(
            Modifier.fillMaxWidth().testTag("switch-account")
                .clickable(enabled = !loading, role = Role.Button, onClick = ::openPicker)
                .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.SwitchAccount, null, tint = colors.primary)
            Text(
                stringResource(R.string.login_switch_account), Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else Icon(if (expanded) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown, null, tint = colors.primary)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                if (!deleting) {
                    if (removing != null) cancelForget() else expanded = false
                }
            },
            modifier = Modifier.widthIn(min = 288.dp, max = 344.dp).heightIn(max = 360.dp),
            containerColor = colors.surface, shape = RoundedCornerShape(16.dp),
        ) {
            // Keep one popup through confirmation. Opening another window here can swallow
            // the returning focus event or dismiss the menu on the same touch as Cancel.
            val target = removing
            if (target != null) {
                ConfirmForgetAccount(target, deleting, deleteFailed, cancel = ::cancelForget, confirm = { forget(target) })
                return@DropdownMenu
            }
            when {
                unavailable -> Text(
                    stringResource(R.string.login_accounts_unavailable), Modifier.padding(16.dp),
                    color = colors.error, style = MaterialTheme.typography.bodyMedium,
                )
                else -> accounts.forEach { account ->
                    ProfileAccountRow(
                        account, signIn = { choose(account.id) },
                        forget = { removing = account },
                    )
                }
            }
            if (accounts.isNotEmpty()) HorizontalDivider()
            DropdownMenuItem(
                modifier = Modifier.testTag("profile-add-account"),
                leadingIcon = { Icon(Icons.Rounded.PersonAdd, null, tint = colors.primary) },
                text = { Text(stringResource(R.string.ws_add_account), color = colors.primary) },
                onClick = { choose(null) },
            )
        }
    }
}

@Composable
private fun ProfileAccountRow(account: SavedAccount, signIn: () -> Unit, forget: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // Independent touch targets keep Forget separate from direct password sign-in.
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier.weight(1f).testTag("profile-account-${account.id}")
                .clickable(role = Role.Button, onClick = signIn)
                .heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        ) {
            Text(account.email, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                account.workspace, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(if (account.hasPassword) R.string.ws_sign_in_saved else R.string.chat_continue_to_slack),
                Modifier.padding(top = 4.dp),
                color = colors.primary, style = MaterialTheme.typography.labelMedium,
            )
        }
        IconButton(
            modifier = Modifier.padding(end = 8.dp).testTag("profile-forget-${account.id}"),
            onClick = forget,
        ) {
            Icon(
                Icons.Rounded.DeleteOutline,
                stringResource(R.string.login_forget_description, account.email, account.workspace),
                tint = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ConfirmForgetAccount(
    account: SavedAccount, deleting: Boolean, failed: Boolean, cancel: () -> Unit, confirm: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.login_forget_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.login_forget_explain, account.email, account.workspace),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (failed) Text(stringResource(R.string.ws_forget_failed), color = colors.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = cancel, enabled = !deleting) { Text(stringResource(R.string.ws_cancel)) }
            TextButton(
                enabled = !deleting, modifier = Modifier.testTag("profile-confirm-forget"),
                onClick = confirm, colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
            ) { Text(stringResource(R.string.login_forget)) }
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
            if (query.isNotEmpty()) Tool("clear", stringResource(R.string.ws_clear_search), Icons.Rounded.Close) {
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
    val locale = LocalContext.current.resources.configuration.locales[0]
    val people = remember(account, contacts, locale) {
        val me = contacts.firstOrNull { it.id == account.userId } ?: Contact(account.userId, account.user)
        val names = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
        listOf(me) + contacts.filterNot { it.id == me.id }.sortedWith { a, b -> names.compare(a.name, b.name) }
    }
    val matches = remember(people, query) {
        val term = query.trim().trimStart('@')
        people.filter { it.name.contains(term, ignoreCase = true) || it.id.contains(term, ignoreCase = true) }
    }
    Column(Modifier.fillMaxSize()) {
        Bar(stringResource(R.string.ws_new_dm), back)
        SearchBox(
            query, stringResource(R.string.ws_search_people), "people-search", Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            interaction = interaction,
        ) { query = it }
        if (matches.isEmpty()) Empty(stringResource(R.string.ws_no_people))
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
                                Text(
                                    stringResource(R.string.ws_you), style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Setting(
    label: String, description: String, checked: Boolean, tag: String, change: (Boolean) -> Unit, enabled: Boolean = true,
) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

@Composable
internal fun Preferences(
    account: Account, state: Screen, actions: Actions, appearance: ThemePreference,
    editStatus: () -> Unit, back: () -> Unit,
) {
    var profile by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Column {
        Bar(stringResource(R.string.ws_account), back)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Surface(
                onClick = { actions.userInteraction(); profile = true },
                modifier = Modifier.fillMaxWidth().testTag("settings-profile"),
                shape = RoundedCornerShape(20.dp), color = colors.primary.copy(alpha = 0.08f),
                contentColor = colors.onSurface,
            ) {
                Row(
                    Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Avatar(account.user, Modifier.size(52.dp), state.inbox?.avatarUrl)
                    Column(Modifier.weight(1f)) {
                        Text(account.user, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(account.team, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.ws_profile), Modifier.padding(top = 4.dp),
                            color = colors.primary, style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Icon(Icons.Rounded.ChevronRight, null, tint = colors.primary)
                }
            }
            ThemePicker(appearance)
            LanguagePicker()
            Surface(shape = RoundedCornerShape(20.dp)) {
                Column {
                    NotificationSettings(state, actions)
                }
            }
            HomeSettings(account)
        }
    }
    if (profile) {
        ProfileMenu(account, state, actions, dismiss = { profile = false }, editStatus = editStatus)
    }
}
