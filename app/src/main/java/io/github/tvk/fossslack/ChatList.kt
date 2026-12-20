package io.github.tvk.fossslack

import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class ChatTab(@StringRes val title: Int) {
    HOME(R.string.ws_home), UNREAD(R.string.ws_unread), FAVORITES(R.string.ws_favorites),
    ARCHIVE(R.string.ws_archive),
}

private val Room.hasUnread get() = unread > 0 || mentions > 0
private val Room.archived get() = notifyMode != NotifyMode.ALL

@Composable
internal fun ChatNavigation(rooms: List<Room>, selected: ChatTab, select: (ChatTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val unread = remember(rooms) { rooms.count { it.regular()?.hasUnread == true } }
    NavigationBar(containerColor = colors.surface, tonalElevation = 0.dp, windowInsets = WindowInsets(0)) {
        for ((tab, icon) in listOf(
            ChatTab.HOME to Icons.Rounded.Home,
            ChatTab.UNREAD to Icons.Rounded.MarkChatUnread,
            ChatTab.FAVORITES to Icons.Rounded.Star,
        )) {
            NavigationBarItem(
                selected = tab == selected, onClick = { select(tab) },
                icon = {
                    if (tab == ChatTab.UNREAD && unread > 0) {
                        BadgedBox(badge = {
                            Badge(containerColor = colors.primary) { Text(badgeText(unread), Modifier.testTag("unread-chats")) }
                        }) { Icon(icon, null) }
                    } else Icon(icon, null)
                },
                label = { Text(stringResource(tab.title)) },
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
internal fun ChatList(
    state: Screen, actions: Actions, tab: ChatTab, query: String,
    compose: (() -> Unit)? = null, openArchive: (() -> Unit)? = null, layout: HomeLayout = HomeLayout(),
) {
    val rooms = state.inbox?.rooms.orEmpty()
    val byId = remember(rooms) { rooms.associateBy { it.id } }
    val context = LocalContext.current
    val locale = context.resources.configuration.locales[0]
    val ordered = remember(rooms, tab, state.favorites, state.favoriteOrder, layout, locale) {
        state.chatOrder(tab, layout, locale)
    }
    var selected by remember(tab) { mutableStateOf<String?>(null) }
    selected?.let { byId[it] }?.let { room -> ChatOverflow(room, state, actions) { selected = null } }
    val term = query.trim().trimStart('#', '@')
    val archiveCount = remember(rooms, term, tab, layout.archive) {
        if (tab == ChatTab.HOME && layout.archive) rooms.count { it.archived && it.title.contains(term, ignoreCase = true) } else 0
    }
    val shown = remember(ordered, term, tab) {
        ordered.filter { room ->
            room.title.contains(term, ignoreCase = true) && (tab != ChatTab.UNREAD || room.hasUnread)
        }
    }
    val use24h = DateFormat.is24HourFormat(context.applicationContext)
    val yesterday = stringResource(R.string.ws_yesterday)
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val formats = remember(today, zone, locale, use24h, yesterday) {
        ChatTime(today, zone, locale, use24h, yesterday)
    }
    PullToRefreshBox(
        isRefreshing = state.refreshing, onRefresh = actions::refresh,
        modifier = Modifier.fillMaxSize().testTag("pull-refresh"),
    ) {
        key(tab, query, layout) {
            val list = rememberLazyListState()
            val reorder = tab == ChatTab.FAVORITES && query.isEmpty() && shown.size > 1
            var drag by remember { mutableStateOf<FavoriteDrag?>(null) }
            val current = drag
            val rows = current?.rooms ?: shown
            ScrollDuringDrag(list, current)
            // Capture this before layout anchors the old first chat by ID at its new position.
            val first = if (archiveCount > 0) "archive" else rows.firstOrNull()?.id
            val wasAtTop = remember(first) {
                !list.isScrollInProgress && list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
            }
            LaunchedEffect(first) {
                if (wasAtTop && first != null) list.scrollToItem(0)
            }
            Column(Modifier.fillMaxSize()) {
                if (tab == ChatTab.FAVORITES && query.isNotEmpty() && ordered.size > 1) {
                    Text(
                        stringResource(R.string.ws_clear_to_reorder), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().clipToBounds()
                        .then(if (reorder) Modifier.dragHandles(list, shown, actions) { drag = it } else Modifier),
                ) {
                    LazyColumn(Modifier.fillMaxSize().testTag("rooms"), state = list) {
                        if (archiveCount > 0 && openArchive != null) {
                            item(key = "archive") { ArchiveRow(archiveCount, openArchive) }
                        }
                        if (rows.isEmpty() && archiveCount == 0) {
                            item {
                                Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                                    if (rooms.isEmpty() && state.loading) Loading()
                                    else EmptyChats(query, tab)
                                }
                            }
                        } else {
                            itemsIndexed(rows, key = { _, room -> room.id }) { index, room ->
                                // The preview and its timestamp describe the latest message even if
                                // only a mention can move the row. Open the unfiltered conversation.
                                if (tab == ChatTab.HOME && layout.grouped) {
                                    val group = room.group(state.favorites)
                                    if (rows.getOrNull(index - 1)?.group(state.favorites) != group) {
                                        Text(stringResource(group.title), modifier = Modifier
                                            .padding(start = 16.dp, top = 14.dp, bottom = 2.dp)
                                            .testTag("group-" + group.name.lowercase()),
                                            color = MaterialTheme.colorScheme.primary,
                                            style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                                val original = byId[room.id] ?: room
                                Row(Modifier.previewDrop(current, index), verticalAlignment = Alignment.CenterVertically) {
                                    if (reorder) ReorderHandle(rows, index, actions)
                                    RoomRow(
                                        room, remember(original.latest, formats) { formats.label(original.latest) },
                                        room.id in state.favorites, withHandle = reorder, actions = actions, original = original,
                                        typing = typingLabel(state, original), options = { selected = room.id },
                                    )
                                }
                            }
                            if (query.isEmpty()) item { Spacer(Modifier.height(88.dp)) }
                        }
                    }
                    if (current != null) {
                        val lifted = current.rooms[current.from]
                        DraggedFavorite(current, list, formats.label(byId[lifted.id]?.latest ?: lifted.latest))
                    }
                }
            }
            if (compose != null && state.inbox != null && query.isEmpty() && current == null) {
                FloatingActionButton(
                    onClick = compose, containerColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(18.dp).testTag("new-dm"),
                    shape = RoundedCornerShape(18.dp),
                ) {
                    Icon(Icons.Rounded.Edit, stringResource(R.string.ws_new_message))
                }
            }
        }
    }
}

@Composable
private fun ArchiveRow(count: Int, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().testTag("archive").clickable(onClick = open)
            .padding(horizontal = 16.dp).heightIn(min = 56.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(50.dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Archive, null, tint = colors.primary)
        }
        Text(stringResource(R.string.ws_archive), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.ws_badge, count), style = MaterialTheme.typography.labelLarge, color = colors.primary)
    }
}

private fun Modifier.previewDrop(drag: FavoriteDrag?, index: Int): Modifier {
    if (drag == null) return this
    return graphicsLayer {
        alpha = if (index == drag.from) 0f else 1f
        translationY = drag.shift(index)
    }
}

@Composable
private fun ReorderHandle(rooms: List<Room>, index: Int, actions: Actions) {
    val room = rooms[index]
    val description = stringResource(R.string.ws_reorder, room.title)
    val position = stringResource(R.string.ws_position, index + 1, rooms.size)
    val up = stringResource(R.string.ws_move_up)
    val down = stringResource(R.string.ws_move_down)
    Box(
        Modifier.size(handleWidth).testTag("reorder-${room.id}").semantics {
            contentDescription = description
            stateDescription = position
            customActions = buildList {
                if (index > 0) add(CustomAccessibilityAction(up) {
                    actions.moveInList(rooms, index, index - 1)
                    true
                })
                if (index < rooms.lastIndex) add(CustomAccessibilityAction(down) {
                    actions.moveInList(rooms, index, index + 1)
                    true
                })
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.DragHandle, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val handleWidth = 48.dp

private fun Actions.moveInList(rooms: List<Room>, from: Int, to: Int) {
    if (from == to) return
    // The destination is an index after removing the dragged row.
    val before = rooms.getOrNull(if (to > from) to + 1 else to)
    moveFavorite(rooms[from].id, before?.id)
}

/** Leave the keyed rows in place until release. A preview update must not move the drop target. */
private class FavoriteDrag(
    val rooms: List<Room>, val from: Int, val height: Int, offset: Int, startY: Float,
) {
    private val grabOffset = startY - offset
    var pointerY by mutableFloatStateOf(startY)
        private set
    val top get() = pointerY - grabOffset
    var target by mutableIntStateOf(from)
        private set

    fun update(y: Float, list: LazyListState) {
        pointerY = y
        val layout = list.layoutInfo
        val center = (top + height / 2f).coerceIn(0f, layout.viewportSize.height.toFloat())
        val visible = layout.visibleItemsInfo
        target = visible.firstOrNull { it.index in rooms.indices && center < it.offset + it.size }?.index
            ?: visible.lastOrNull { it.index in rooms.indices }?.index ?: from
    }

    fun shift(index: Int): Float = when {
        index > from && index <= target -> -height.toFloat()
        index < from && index >= target -> height.toFloat()
        else -> 0f
    }
}

/** Handle gestures at list level so autoscroll can dispose of the original row mid-drag. */
@Composable
private fun Modifier.dragHandles(
    list: LazyListState, rooms: List<Room>, actions: Actions, preview: (FavoriteDrag?) -> Unit,
): Modifier {
    val latest by rememberUpdatedState(rooms)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics = LocalHapticFeedback.current
    return pointerInput(list, rtl, actions) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val start = if (rtl) size.width - down.position.x else down.position.x
            if (start !in 0f..handleWidth.toPx()) return@awaitEachGesture
            val snapshot = latest
            val item = list.layoutInfo.visibleItemsInfo.firstOrNull {
                down.position.y >= it.offset && down.position.y < it.offset + it.size &&
                    snapshot.getOrNull(it.index)?.id == it.key
            } ?: return@awaitEachGesture
            down.consume()
            val drag = FavoriteDrag(snapshot, item.index, item.size, item.offset, down.position.y)
            var dragging = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    change.consume()
                    if (!change.pressed) {
                        if (dragging && drag.from != drag.target) {
                            // Keep the drop in view after autoscroll, even when the previous
                            // first visible item changes index as a result of the move.
                            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
                            actions.moveInList(snapshot, drag.from, drag.target)
                        }
                        break
                    }
                    if (!dragging) {
                        if (abs(change.position.y - down.position.y) <= viewConfiguration.touchSlop) continue
                        dragging = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        preview(drag)
                    }
                    drag.update(change.position.y, list)
                }
            } finally {
                if (dragging) preview(null)
            }
        }
    }
}

@Composable
private fun ScrollDuringDrag(list: LazyListState, drag: FavoriteDrag?) {
    if (drag == null) return
    val density = LocalDensity.current
    LaunchedEffect(list, drag, density) {
        val maxSpeed = with(density) { 760.dp.toPx() }
        val edge = with(density) { 72.dp.toPx() }
        var previous = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val elapsed = ((now - previous) / 1_000_000_000f).coerceAtMost(0.05f)
            previous = now
            val height = list.layoutInfo.viewportSize.height
            val band = minOf(edge, height / 4f)
            if (band <= 0f) continue
            val speed = when {
                drag.pointerY < band -> (drag.pointerY - band) / band
                drag.pointerY > height - band -> (drag.pointerY - height + band) / band
                else -> 0f
            }.coerceIn(-1f, 1f)
            if (speed != 0f && list.scrollBy(speed * maxSpeed * elapsed) != 0f) {
                drag.update(drag.pointerY, list)
            }
        }
    }
}

@Composable
private fun DraggedFavorite(drag: FavoriteDrag, list: LazyListState, time: String) {
    val room = drag.rooms[drag.from]
    Surface(
        modifier = Modifier.fillMaxWidth().offset {
            val limit = (list.layoutInfo.viewportSize.height - drag.height).coerceAtLeast(0)
            IntOffset(0, drag.top.roundToInt().coerceIn(0, limit))
        }.clearAndSetSemantics {},
        shape = RoundedCornerShape(14.dp), shadowElevation = 6.dp,
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(handleWidth), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.DragHandle, null, tint = MaterialTheme.colorScheme.primary)
            }
            RoomRow(room, time, favorite = true, withHandle = true)
        }
    }
}

@Composable
private fun EmptyChats(query: String, tab: ChatTab) {
    val (icon, label) = when {
        query.isNotEmpty() -> Icons.Rounded.SearchOff to R.string.ws_no_matches
        tab == ChatTab.ARCHIVE -> Icons.Rounded.Archive to R.string.ws_empty_archive
        tab == ChatTab.FAVORITES -> Icons.Rounded.StarOutline to R.string.ws_no_favorites
        tab == ChatTab.UNREAD -> Icons.Rounded.DoneAll to R.string.ws_caught_up
        else -> Icons.Rounded.ChatBubbleOutline to R.string.ws_no_chats
    }
    Column(
        Modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (query.isEmpty() && tab == ChatTab.FAVORITES) {
            Text(
                stringResource(R.string.ws_favorites_hint),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoomRow(
    room: Room, time: String, favorite: Boolean, withHandle: Boolean,
    actions: Actions? = null, original: Room = room, typing: String? = null, options: () -> Unit = {},
) {
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme
    val clicks = if (actions == null) Modifier else Modifier.testTag("room-${room.id}")
        .combinedClickable(
            onClick = { actions.open(original) },
            onLongClickLabel = stringResource(R.string.chat_options),
            onLongClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                options()
            },
        )
    Row(
        Modifier.fillMaxWidth().then(clicks)
            .padding(start = if (withHandle) 0.dp else 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (room.direct && room.memberId != null && room.id.startsWith('D')) {
            MemberAvatar(room.title, room.avatarUrl, room.statusEmoji, room.memberActive, "room-${room.id}")
        } else if (room.direct || !room.avatarUrl.isNullOrBlank()) {
            Avatar(room.title, Modifier.size(50.dp), room.avatarUrl)
        } else {
            Box(
                Modifier.size(50.dp).background(colors.surfaceVariant, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Tag, stringResource(R.string.ws_channel), Modifier.size(25.dp), tint = colors.onSurfaceVariant)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    room.title, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (room.hasUnread) FontWeight.Bold else FontWeight.Medium,
                )
                if (favorite) Icon(Icons.Rounded.Star, stringResource(R.string.ws_favorite), Modifier.size(16.dp), tint = colors.primary)
                when {
                    room.notifyMode == NotifyMode.MUTED -> Icon(
                        Icons.Rounded.NotificationsOff, stringResource(R.string.chat_notify_muted),
                        Modifier.size(16.dp), tint = colors.onSurfaceVariant,
                    )
                    room.notifyMode == NotifyMode.MENTIONS && room.mentions == 0 -> Icon(
                        Icons.Rounded.AlternateEmail, stringResource(R.string.chat_notify_mentions),
                        Modifier.size(16.dp), tint = colors.onSurfaceVariant,
                    )
                }
            }
            if (typing != null) {
                Text(typing, Modifier.testTag("typing-" + room.id), color = colors.primary,
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else if (room.hasPreview) {
                Text(
                    room.localizedPreview(), style = MaterialTheme.typography.bodyMedium,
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
private fun badgeText(count: Int, exact: Boolean = true) = stringResource(
    if (exact && count <= 99) R.string.ws_badge else R.string.ws_badge_plus,
    minOf(99, count),
)

@Composable
private fun UnreadBadge(room: Room) {
    val count = maxOf(room.unread, room.mentions)
    val description = pluralStringResource(
        if (room.unreadExact) R.plurals.ws_unread_count else R.plurals.ws_minimum_unread, count, count,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (room.mentions > 0) {
            val label = pluralStringResource(R.plurals.ws_mentions, room.mentions, room.mentions)
            Icon(Icons.Rounded.AlternateEmail, label, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Surface(color = MaterialTheme.colorScheme.primary, shape = CircleShape) {
            Box(
                Modifier.defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                    .padding(horizontal = 6.dp).testTag("unread-${room.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    badgeText(count, room.unreadExact), style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold, modifier = Modifier.semantics { contentDescription = description },
                )
            }
        }
    }
}

private class ChatTime(
    private val today: LocalDate, private val zone: ZoneId, private val locale: Locale,
    use24h: Boolean, private val yesterday: String,
) {
    private val time = DateTimeFormatter.ofPattern(if (use24h) "HH:mm" else "h:mm a", locale)
    private val weekday = DateTimeFormatter.ofPattern("EEE", locale)
    private fun date(pattern: String) =
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, pattern), locale)
    private val shortDate = date("MMMd")
    private val fullDate = date("yMd")

    fun label(timestamp: String): String {
        val seconds = timestamp.substringBefore('.').toLongOrNull()?.takeIf { it > 0 } ?: return ""
        val value = Instant.ofEpochSecond(seconds).atZone(zone)
        val day = value.toLocalDate()
        return when {
            day == today -> time.format(value)
            day == today.minusDays(1) -> yesterday
            day.isBefore(today) && day.isAfter(today.minusDays(7)) -> weekday.format(value)
            day.year == today.year -> shortDate.format(value)
            else -> fullDate.format(value)
        }
    }
}
