package io.github.tvk.fossslack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private fun problemText(code: String): Int = when (code) {
    "offline" -> R.string.error_offline
    "missing_scope", "restricted_action", "no_permission", "not_allowed_token_type",
    "access_denied", "unknown_method", "feature_not_enabled" -> R.string.error_denied
    "channel_not_found", "not_in_channel", "is_archived" -> R.string.error_room
    "already_in_channel" -> R.string.discovery_member
    "ratelimited" -> R.string.discovery_rate
    else -> R.string.discovery_failure
}

@Composable
private fun DiscoveryDialog(
    state: Screen, actions: Actions, dismiss: () -> Unit, content: @Composable (Account, Discovery) -> Unit,
) {
    val account = state.account ?: return
    key(account) {
        val api = remember(actions) { actions.discovery(account) }
        Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding().imePadding().fillMaxSize()) {
                    if (api == null) {
                        Bar(account.team, dismiss)
                        Empty(stringResource(R.string.error_session))
                    } else content(account, api)
                }
            }
        }
    }
}

@Composable
private fun FindField(
    text: String, onChange: (String) -> Unit, label: Int, tag: String, submit: (() -> Unit)? = null,
) {
    val focus = LocalFocusManager.current
    fun run() {
        focus.clearFocus()
        if (text.isNotBlank()) submit?.invoke()
    }
    OutlinedTextField(
        value = text, onValueChange = onChange, singleLine = true,
        label = { Text(stringResource(label)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag(tag),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { run() }),
        trailingIcon = {
            if (submit != null) IconButton(
                onClick = { run() }, enabled = text.isNotBlank(), modifier = Modifier.testTag("message-search-run"),
            ) { Icon(Icons.Rounded.Search, stringResource(R.string.ws_search)) }
        },
    )
}

@Composable
private fun Problem(problem: Int?) {
    if (problem != null) Text(
        stringResource(problem), color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(16.dp).testTag("discovery-problem"),
    )
}

private val Room.displayTitle get() = if (direct) title else "#$title"

@Composable
internal fun MessageSearch(state: Screen, actions: Actions, query: String, room: Room?, dismiss: () -> Unit) {
    var selected by remember(state.account, room?.id) { mutableStateOf<SearchHit?>(null) }
    val back = { if (selected == null) dismiss() else selected = null }
    DiscoveryDialog(state, actions, back) { account, api ->
        var text by remember { mutableStateOf(query) }
        var request by remember { mutableStateOf(query.trim()) }
        var page by remember { mutableIntStateOf(1) }
        var generation by remember { mutableIntStateOf(0) }
        var hits by remember { mutableStateOf(emptyList<SearchHit>()) }
        var more by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(request.isNotEmpty()) }
        var error by remember { mutableStateOf<Int?>(null) }
        val list = rememberLazyListState()
        LaunchedEffect(generation, page) {
            if (request.isBlank()) return@LaunchedEffect
            loading = true
            error = null
            try {
                val result = api.search(request, room?.id, page)
                hits = (hits + result.hits).distinctBy { it.room.id to it.message.id }
                more = result.more
            } catch (e: SlackError) {
                error = problemText(e.code)
                more = false
            } finally { loading = false }
        }
        val hit = selected
        if (hit != null) {
            MessageContext(api, hit, state, back) { target -> dismiss(); actions.open(target) }
        } else {
            Bar(stringResource(R.string.search_messages), back, subtitle = room?.displayTitle ?: account.team)
            FindField(text, { text = it }, R.string.search_messages, "message-search-query") {
                hits = emptyList()
                request = text.trim()
                page = 1
                generation++
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Problem(error)
            if (request.isNotBlank() && !loading && hits.isEmpty() && !more && error == null) {
                Empty(stringResource(R.string.search_empty))
            } else LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
                items(hits, key = { it.room.id + "-" + it.message.id }) { result ->
                    val msg = result.message
                    ListItem(
                        headlineContent = { Text(result.room.displayTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        overlineContent = { Text(msg.caption()) },
                        supportingContent = {
                            Text(msg.text.ifBlank { stringResource(R.string.chat_attachment) },
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                        },
                        modifier = Modifier.testTag("hit-" + result.room.id + "-" + msg.id)
                            .clickable { selected = result },
                    )
                }
                if (!loading && more) item {
                    TextButton(onClick = { loading = true; page++ },
                        modifier = Modifier.fillMaxWidth().testTag("message-search-more")) {
                        Text(stringResource(R.string.search_more))
                    }
                }
            }
        }
    }
}

private fun Message.caption(): String {
    val seconds = id.substringBefore('.').toLongOrNull() ?: return author
    return author + " · " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(seconds * 1000))
}

@Composable
private fun MessageContext(api: Discovery, hit: SearchHit, state: Screen, back: () -> Unit, open: (Room) -> Unit) {
    var rows by remember { mutableStateOf(listOf(hit.message)) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(true) }
    val room = state.inbox?.rooms?.find { it.id == hit.room.id }
    LaunchedEffect(hit) {
        try {
            rows = (api.context(hit) + hit.message).distinctBy(Message::id).sortedBy { it.id.toBigDecimal() }
        } catch (e: SlackError) { problem = problemText(e.code) }
        finally { loading = false }
    }
    Bar(hit.room.displayTitle, back, subtitle = stringResource(R.string.search_messages), extraAction = {
        if (room != null) TextButton(onClick = { open(room) }) { Text(stringResource(R.string.search_latest)) }
    })
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    Problem(problem)
    val list = key(rows) { rememberLazyListState(rows.indexOfFirst { it.id == hit.message.id }) }
    LazyColumn(state = list) {
        items(rows, key = Message::id) { msg ->
            val selected = msg.id == hit.message.id
            Surface(
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().testTag("context-" + msg.id),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(msg.caption(), style = MaterialTheme.typography.labelLarge)
                    SelectionContainer { MessageText(msg) }
                    MessageImages(msg)
                }
            }
        }
    }
}

@Composable
internal fun ChannelBrowser(state: Screen, actions: Actions, dismiss: () -> Unit) {
    DiscoveryDialog(state, actions, dismiss) { account, api ->
        val scope = rememberCoroutineScope()
        var query by remember { mutableStateOf("") }
        var channels by remember { mutableStateOf<List<PublicChannel>?>(null) }
        var joining by remember { mutableStateOf<String?>(null) }
        var problem by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(api) {
            try { channels = api.channels() } catch (e: SlackError) { problem = problemText(e.code) }
        }
        Bar(stringResource(R.string.browse_channels), dismiss, subtitle = account.team)
        FindField(query, { query = it }, R.string.ws_search, "channel-filter")
        Problem(problem)
        val filtered = channels?.filter { it.name.contains(query.trim().removePrefix("#"), ignoreCase = true) }
        when {
            filtered == null -> if (problem == null) Loading()
            filtered.isEmpty() -> Empty(stringResource(R.string.discovery_no_channels))
            else -> LazyColumn {
                items(filtered, key = PublicChannel::id) { channel ->
                    ListItem(
                        headlineContent = { Text("#" + channel.name) },
                        supportingContent = {
                            if (channel.purpose.isNotBlank()) Text(channel.purpose, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        },
                        trailingContent = {
                            Button(
                                modifier = Modifier.testTag("join-" + channel.id),
                                enabled = joining == null,
                                onClick = {
                                    if (joining == null) {
                                        joining = channel.id
                                        problem = null
                                        scope.launch {
                                            try {
                                                val room = api.join(channel)
                                                dismiss()
                                                actions.open(room)
                                            } catch (e: SlackError) { problem = problemText(e.code) }
                                            finally { joining = null }
                                        }
                                    }
                                },
                            ) {
                                if (joining == channel.id) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Text(stringResource(R.string.discovery_join))
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun InvitePeople(state: Screen, actions: Actions, room: Room, dismiss: () -> Unit) {
    DiscoveryDialog(state, actions, dismiss) { account, api ->
        val scope = rememberCoroutineScope()
        var query by remember { mutableStateOf("") }
        var members by remember { mutableStateOf<Set<String>?>(null) }
        var selected by remember { mutableStateOf(emptySet<String>()) }
        var confirm by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var problem by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(api, room.id) {
            try { members = api.members(room.id) } catch (e: SlackError) { problem = problemText(e.code) }
        }
        Bar(stringResource(R.string.invite_people), dismiss, subtitle = room.displayTitle)
        FindField(query, { query = it }, R.string.ws_search_people, "invite-filter")
        Problem(problem)
        val roster = members
        if (roster == null) {
            if (problem == null) Loading()
            return@DiscoveryDialog
        }
        val people = state.inbox?.contacts.orEmpty().filter { it.id != account.userId && it.id !in roster }
        val chosen = people.filter { it.id in selected }
        val search = query.trim().removePrefix("@")
        val filtered = people.filter { it.name.contains(search, true) || it.handle.contains(search, true) }
        Column(Modifier.fillMaxSize()) {
            if (filtered.isEmpty()) Box(Modifier.weight(1f)) { Empty(stringResource(R.string.discovery_no_people)) }
            else LazyColumn(Modifier.weight(1f)) {
                items(filtered, key = Contact::id) { contact ->
                    val included = contact.id in selected
                    ListItem(
                        headlineContent = { Text(contact.name) },
                        supportingContent = { Text(if (contact.handle.isEmpty()) contact.id else "@" + contact.handle) },
                        leadingContent = { Avatar(contact.name, Modifier.size(40.dp)) },
                        trailingContent = { Checkbox(checked = included, onCheckedChange = null) },
                        modifier = Modifier.testTag("invite-" + contact.id).toggleable(
                            value = included, role = Role.Checkbox,
                            enabled = !busy && (included || selected.size < 1000),
                        ) { checked -> selected = if (checked) selected + contact.id else selected - contact.id },
                    )
                }
            }
            Button(
                onClick = { confirm = true }, enabled = chosen.isNotEmpty() && !busy,
                modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("invite-review"),
            ) {
                Text(stringResource(R.string.invite_people) + " (" + chosen.size + ")")
            }
        }
        if (confirm) AlertDialog(
            onDismissRequest = { if (!busy) confirm = false },
            title = { Text(stringResource(R.string.discovery_confirm, room.displayTitle)) },
            text = {
                LazyColumn {
                    items(chosen) { person ->
                        Text(person.name + " · " + person.handle.ifBlank { person.id }, Modifier.padding(vertical = 4.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("invite-confirm"), enabled = !busy && chosen.isNotEmpty(),
                    onClick = {
                        if (!busy) {
                            busy = true
                            problem = null
                            scope.launch {
                                try {
                                    api.invite(room.id, chosen.map(Contact::id))
                                    dismiss()
                                } catch (e: SlackError) { problem = problemText(e.code) }
                                finally { busy = false; confirm = false }
                            }
                        }
                    },
                ) { Text(stringResource(R.string.invite_people)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
