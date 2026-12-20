package io.github.tvk.fossslack

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class HomeOrderTest {
    private val rooms = listOf(
        Room("C1", "Archive", false, unread = 99, latest = "100", slackNotifyMode = NotifyMode.MUTED),
        Room("C2", "Releases", false, unread = 5, latest = "95", slackNotifyMode = NotifyMode.MENTIONS,
            mentionOrder = "5.000001"),
        Room("D1", "Boris", true, latest = "5.000002"),
        Room("C3", "docs", false, unread = 2, latest = "2"),
        Room("D2", "Zora", true, unread = 1, latest = "6"),
    )
    private val screen = Screen(inbox = Inbox(rooms, Presence.AUTO, true),
        favorites = setOf("C3", "D2"), favoriteOrder = listOf("C3", "D2"))
    private fun order(layout: HomeLayout = HomeLayout(), tab: ChatTab = ChatTab.HOME) =
        screen.chatOrder(tab, layout, Locale.ENGLISH)

    @Test fun recentUsesPreciseTimestampsAndPromotesMentionsOnlyOnce() {
        assertEquals(listOf("D2", "D1", "C2", "C3"), order().map { it.id })
        assertEquals(0, order().single { it.id == "C2" }.unread)
        assertEquals(listOf("C1", "C2"), order(tab = ChatTab.ARCHIVE).map { it.id })
        assertEquals("95", rooms[1].latest)
    }

    @Test fun disablingArchiveLeavesMutedRoomsVisibleButQuiet() {
        val options = HomeLayout(archive = false)
        val home = order(options)
        assertEquals(rooms.size, home.size)
        assertEquals("C1", home.last().id)
        assertEquals(0, home.last().unread)
        assertEquals(99, rooms.first().unread)
        assertFalse(order(options, ChatTab.UNREAD).any { it.id == "C1" })
    }

    @Test fun groupingOrdersWithinEachSectionWithoutChangingManualFavorites() {
        val options = HomeLayout(archive = false, grouped = true, sort = HomeSort.NAME)
        assertEquals(listOf("C3", "D2", "C1", "C2", "D1"), order(options).map { it.id })
        assertEquals(listOf("D2", "C3", "C2", "C1", "D1"), order(options.copy(sort = HomeSort.RECENT)).map { it.id })
        assertEquals(listOf("C3", "D2"), order(options, ChatTab.FAVORITES).map { it.id })
        assertEquals(listOf("C1", "D1", "C3", "C2", "D2"), order(options.copy(grouped = false)).map { it.id })
    }

    @Test fun unreadFirstUsesTheRegularBadgeAndRecencyWithinTies() {
        assertEquals(listOf("D2", "C3", "D1", "C2"), order(HomeLayout(sort = HomeSort.UNREAD)).map { it.id })
    }
}
