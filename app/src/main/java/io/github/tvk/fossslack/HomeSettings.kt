package io.github.tvk.fossslack

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.text.Collator
import java.util.Locale

internal enum class HomeSort(@StringRes val title: Int) {
    RECENT(R.string.order_recent), NAME(R.string.order_name), UNREAD(R.string.order_unread),
}

internal data class HomeLayout(
    val archive: Boolean = true,
    val sort: HomeSort = HomeSort.RECENT,
    val grouped: Boolean = false,
)

internal class HomePreferences(context: Context, account: Account) {
    private val prefs = context.getSharedPreferences("chat_layout", Context.MODE_PRIVATE)
    private val key = SessionStore(context).roomHash(account, "layout")
    var layout by mutableStateOf(HomeLayout(
        archive = prefs.getBoolean("$key.archive", true),
        sort = HomeSort.entries.find { it.name == prefs.getString("$key.sort", null) } ?: HomeSort.RECENT,
        grouped = prefs.getBoolean("$key.group", false),
    ))
        private set

    fun save(value: HomeLayout) {
        layout = value
        prefs.edit().putBoolean("$key.archive", value.archive).putString("$key.sort", value.sort.name)
            .putBoolean("$key.group", value.grouped).apply()
    }
}

@Composable
internal fun homePreferences(account: Account): HomePreferences {
    val context = LocalContext.current
    return remember(context, account.teamId, account.userId) { HomePreferences(context, account) }
}

internal enum class HomeGroup(@StringRes val title: Int) {
    FAVORITES(R.string.ws_favorites), CHANNELS(R.string.home_channels), DIRECT(R.string.home_direct),
}

internal fun Room.group(favorites: Set<String>) = when {
    id in favorites -> HomeGroup.FAVORITES
    direct -> HomeGroup.DIRECT
    else -> HomeGroup.CHANNELS
}

/** Compute ordering keys once per chat. Slack timestamps can differ by less than a millisecond. */
internal fun Screen.chatOrder(tab: ChatTab, layout: HomeLayout, locale: Locale): List<Room> {
    val rooms = inbox?.rooms.orEmpty()
    if (tab == ChatTab.FAVORITES) {
        val byId = rooms.associateBy { it.id }
        return orderedFavorites().mapNotNull { byId[it] }.map { it.regular() ?: it.copy(unread = 0, mentions = 0) }
    }
    val home = tab == ChatTab.HOME
    val candidates = rooms.mapNotNull { room ->
        when {
            tab == ChatTab.ARCHIVE -> room.takeIf { it.notifyMode != NotifyMode.ALL }
            home && !layout.archive && room.notifyMode == NotifyMode.MUTED ->
                room.copy(unread = 0, mentions = 0, latest = "0")
            else -> room.regular()
        }
    }
    val sorted = if (home && layout.sort == HomeSort.NAME) {
        val names = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
        candidates.sortedWith { a, b -> names.compare(a.title, b.title) }
    } else {
        val recent = candidates.map { it to it.latest.toBigDecimalOrNull() }
            .sortedByDescending { it.second }.map { it.first }
        if (home && layout.sort == HomeSort.UNREAD) recent.sortedByDescending { it.unread > 0 || it.mentions > 0 }
        else recent
    }
    return if (home && layout.grouped) sorted.sortedBy { it.group(favorites) } else sorted
}

@Composable
internal fun HomeSettings(account: Account) {
    val settings = homePreferences(account)
    val layout = settings.layout
    var sorting by remember { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(20.dp)) {
        Column {
            Text(stringResource(R.string.ws_home), Modifier.padding(start = 16.dp, top = 14.dp),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            Surface(onClick = { sorting = true }, modifier = Modifier.fillMaxWidth().testTag("home-sort")) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.order_title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(layout.sort.title), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Rounded.ChevronRight, null)
                }
            }
            Setting(stringResource(R.string.home_group), stringResource(R.string.group_hint),
                layout.grouped, "home-group", { settings.save(layout.copy(grouped = it)) })
            Setting(stringResource(R.string.ws_archive), stringResource(R.string.archive_hint),
                layout.archive, "home-archive", { settings.save(layout.copy(archive = it)) })
        }
    }
    if (sorting) AlertDialog(
        onDismissRequest = { sorting = false },
        title = { Text(stringResource(R.string.order_title)) },
        text = {
            Column(Modifier.selectableGroup()) {
                HomeSort.entries.forEach { sort ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("sort-" + sort.name.lowercase())
                            .selectable(layout.sort == sort, role = Role.RadioButton) {
                                settings.save(layout.copy(sort = sort))
                                sorting = false
                            },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        RadioButton(selected = layout.sort == sort, onClick = null)
                        Text(stringResource(sort.title))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { sorting = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
}
