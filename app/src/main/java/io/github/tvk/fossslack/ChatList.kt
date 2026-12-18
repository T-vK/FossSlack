package io.github.tvk.fossslack

import android.text.format.DateFormat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class ChatTab(val title: String) { HOME("Home"), UNREAD("Unread"), FAVORITES("Favorites") }

private val Room.hasUnread get() = unread > 0 || mentions > 0

@Composable
internal fun ChatNavigation(rooms: List<Room>, selected: ChatTab, select: (ChatTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val unread = rooms.count { it.hasUnread }
    NavigationBar(containerColor = colors.surface, tonalElevation = 0.dp, windowInsets = WindowInsets(0)) {
        for (tab in ChatTab.entries) {
            val icon = when (tab) {
                ChatTab.HOME -> Icons.Rounded.Home
                ChatTab.UNREAD -> Icons.Rounded.MarkChatUnread
                ChatTab.FAVORITES -> Icons.Rounded.Star
            }
            NavigationBarItem(
                selected = tab == selected, onClick = { select(tab) },
                icon = {
                    if (tab == ChatTab.UNREAD && unread > 0) {
                        BadgedBox(badge = {
                            Badge(containerColor = colors.primary) { Text(if (unread > 99) "99+" else "$unread") }
                        }) { Icon(icon, null) }
                    } else Icon(icon, null)
                },
                label = { Text(tab.title) },
                colors = NavigationBarItemDefaults.colors(
                    indicatorColor = colors.primaryContainer, selectedIconColor = colors.onPrimaryContainer,
                    selectedTextColor = colors.primary, unselectedIconColor = colors.onSurfaceVariant,
                    unselectedTextColor = colors.onSurfaceVariant,
                ),
                modifier = Modifier.testTag(tab.name.lowercase()),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatList(state: Screen, actions: Actions, tab: ChatTab, query: String, compose: () -> Unit) {
    val rooms = state.inbox?.rooms.orEmpty()
    val ordered = remember(rooms) {
        // Slack timestamps are decimal strings. Preserve ties and the full subsecond precision.
        rooms.map { it to it.latest.toBigDecimalOrNull() }.sortedByDescending { it.second }.map { it.first }
    }
    val shown = remember(ordered, query, tab, state.favorites) {
        val term = query.trim().trimStart('#', '@')
        ordered.filter { room ->
            room.title.contains(term, ignoreCase = true) && when (tab) {
                ChatTab.HOME -> true
                ChatTab.UNREAD -> room.hasUnread
                ChatTab.FAVORITES -> room.id in state.favorites
            }
        }
    }
    val today = LocalDate.now()
    val use24h = DateFormat.is24HourFormat(LocalContext.current)
    val formats = remember(today, use24h, Locale.getDefault()) { ChatTime(today, use24h) }
    PullToRefreshBox(
        isRefreshing = state.refreshing, onRefresh = actions::refresh,
        modifier = Modifier.fillMaxSize().testTag("pull-refresh"),
    ) {
        key(tab, query) {
            val list = rememberLazyListState()
            // Capture this before layout anchors the old first chat by ID at its new position.
            val first = shown.firstOrNull()?.id
            val wasAtTop = remember(first) {
                !list.isScrollInProgress && list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
            }
            LaunchedEffect(first) {
                if (wasAtTop && first != null) list.scrollToItem(0)
            }
            LazyColumn(Modifier.fillMaxSize().testTag("rooms"), state = list) {
                if (shown.isEmpty()) {
                    item {
                        Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                            if (rooms.isEmpty() && state.loading) Loading()
                            else EmptyChats(query, tab)
                        }
                    }
                } else {
                    items(shown, key = { it.id }) { room ->
                        RoomRow(
                            room, remember(room.latest, formats) { formats.label(room.latest) },
                            room.id in state.favorites,
                            open = { actions.open(room) }, toggleFavorite = { actions.toggleFavorite(room) },
                        )
                    }
                    if (query.isEmpty()) item { Spacer(Modifier.height(88.dp)) }
                }
            }
        }
        if (state.inbox != null && query.isEmpty()) {
            FloatingActionButton(
                onClick = compose, containerColor = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(18.dp).testTag("new-dm"),
                shape = RoundedCornerShape(18.dp),
            ) {
                Icon(Icons.Rounded.Edit, "New message")
            }
        }
    }
}

@Composable
private fun EmptyChats(query: String, tab: ChatTab) {
    val (icon, label) = when {
        query.isNotEmpty() -> Icons.Rounded.SearchOff to "No matching conversations"
        tab == ChatTab.FAVORITES -> Icons.Rounded.StarOutline to "No favorites yet"
        tab == ChatTab.UNREAD -> Icons.Rounded.DoneAll to "You’re all caught up"
        else -> Icons.Rounded.ChatBubbleOutline to "No conversations yet"
    }
    Column(
        Modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (query.isEmpty() && tab == ChatTab.FAVORITES) {
            Text(
                "Touch and hold a chat on Home to add it here.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoomRow(room: Room, time: String, favorite: Boolean, open: () -> Unit, toggleFavorite: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().testTag("room-${room.id}")
            .combinedClickable(
                onClick = open,
                onLongClickLabel = if (favorite) "Remove from favorites" else "Add to favorites",
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    toggleFavorite()
                },
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (room.direct || !room.avatarUrl.isNullOrBlank()) {
            Avatar(room.title, Modifier.size(50.dp), room.avatarUrl)
        } else {
            Box(
                Modifier.size(50.dp).background(colors.surfaceVariant, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Tag, "Channel", Modifier.size(25.dp), tint = colors.onSurfaceVariant) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    room.title, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (room.hasUnread) FontWeight.Bold else FontWeight.Medium,
                )
                if (favorite) Icon(Icons.Rounded.Star, "Favorite", Modifier.size(16.dp), tint = colors.primary)
            }
            if (room.preview.isNotBlank()) {
                Text(
                    room.preview, style = MaterialTheme.typography.bodyMedium,
                    color = if (room.hasUnread) colors.onSurface else colors.onSurfaceVariant,
                    fontWeight = if (room.hasUnread) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.heightIn(min = 46.dp),
        ) {
            if (time.isNotEmpty()) Text(
                time, style = MaterialTheme.typography.labelMedium,
                color = if (room.hasUnread) colors.primary else colors.onSurfaceVariant,
                fontWeight = if (room.hasUnread) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1, modifier = Modifier.testTag("time-${room.id}"),
            )
            if (room.hasUnread) UnreadBadge(room)
        }
    }
}

@Composable
private fun UnreadBadge(room: Room) {
    val count = maxOf(room.unread, room.mentions)
    val text = when {
        count > 99 -> "99+"
        !room.unreadExact -> "$count+"
        else -> count.toString()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (room.mentions > 0) {
            val label = if (room.mentions == 1) "1 mention" else "${room.mentions} mentions"
            Icon(Icons.Rounded.AlternateEmail, label, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Surface(color = MaterialTheme.colorScheme.primary, shape = CircleShape) {
            Box(
                Modifier.defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                    .padding(horizontal = 6.dp).testTag("unread-${room.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics {
                        contentDescription = if (room.unreadExact) "$count unread" else "At least $count unread"
                    },
                )
            }
        }
    }
}

private class ChatTime(private val today: LocalDate, use24h: Boolean) {
    private val zone = ZoneId.systemDefault()
    private val time = DateTimeFormatter.ofPattern(if (use24h) "HH:mm" else "h:mm a")
    private val weekday = DateTimeFormatter.ofPattern("EEE")
    private fun date(pattern: String) =
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(Locale.getDefault(), pattern))
    private val shortDate = date("MMMd")
    private val fullDate = date("yMd")

    fun label(timestamp: String): String {
        val seconds = timestamp.substringBefore('.').toLongOrNull()?.takeIf { it > 0 } ?: return ""
        val value = Instant.ofEpochSecond(seconds).atZone(zone)
        val day = value.toLocalDate()
        return when {
            day == today -> time.format(value)
            day == today.minusDays(1) -> "Yesterday"
            day.isBefore(today) && day.isAfter(today.minusDays(7)) -> weekday.format(value)
            day.year == today.year -> shortDate.format(value)
            else -> fullDate.format(value)
        }
    }
}
