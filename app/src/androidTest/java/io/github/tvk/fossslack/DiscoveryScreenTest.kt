package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiscoveryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val me = Account("Example", "T1", "Sam", "U1")
    private val room = Room("C1", "projects", false)
    private val state = Screen(
        account = me, checkingLogin = false,
        inbox = Inbox(listOf(room), Presence.AUTO, true, listOf(
            Contact("U1", "Sam"), Contact("U2", "Member"), Contact("U3", "Ada"), Contact("U4", "Lin"),
        )),
    )
    private var closed = false
    private var opened: Room? = null
    private val queries = mutableListOf<Triple<String, String?, Int>>()
    private val invited = mutableListOf<List<String>>()
    private val tools = object : Discovery {
        override suspend fun search(query: String, roomId: String?, page: Int): SearchResults {
            queries.add(Triple(query, roomId, page))
            return SearchResults(listOf(SearchHit(room, Message("$page.1", "Ada", "Old result $page", false))), page == 1)
        }
        override suspend fun context(hit: SearchHit) = listOf(Message("0.1", "Lin", "Earlier message", false), hit.message)
        override suspend fun channels() = listOf(PublicChannel("C2", "garden"), PublicChannel("C3", "kitchen"))
        override suspend fun join(channel: PublicChannel) = Room(channel.id, channel.name, false)
        override suspend fun members(roomId: String) = setOf("U2")
        override suspend fun invite(roomId: String, users: List<String>) {
            assertEquals("C1", roomId)
            invited.add(users)
            if (invited.size == 1) throw SlackError("offline")
        }
    }
    private val actions = object : Actions {
        override fun discovery(account: Account): Discovery { assertEquals(me, account); return tools }
        override fun open(room: Room) { opened = room }
        override fun login() {}
        override fun logout() {}
        override fun openThread(message: Message) {}
        override fun back() {}
        override fun refresh() {}
        override fun draft(text: String) {}
        override fun send() {}
        override fun setPresence(value: Presence, activeMinutes: Int?) {}
        override fun alerts(enabled: Boolean) {}
        override fun dismissError() {}
        override fun startDirect(contact: Contact) {}
    }

    @Test fun homeSearchPagesAndOpensAnOldResultWithoutOpeningOrMarkingTheRoom() {
        ui.setContent { MaterialTheme { MessageSearch(state, actions, "Old", null) { closed = true } } }
        ui.onNodeWithTag("message-search-more").performScrollTo().performClick()
        ui.onNodeWithTag("hit-C1-2.1").performClick()
        ui.onNodeWithTag("context-2.1").assertIsDisplayed()
        ui.onNodeWithText("Earlier message").assertExists()
        ui.runOnIdle {
            assertEquals(listOf(Triple("Old", null, 1), Triple("Old", null, 2)), queries)
            assertFalse(closed)
            assertNull(opened)
        }
    }

    @Test fun roomSearchOnlySubmitsWhenRequestedAndIncludesTheRoom() {
        ui.setContent { MaterialTheme { MessageSearch(state, actions, "", room) { closed = true } } }
        ui.onNodeWithTag("message-search-query").performTextReplacement("Old")
        ui.runOnIdle { assertTrue(queries.isEmpty()) }
        ui.onNodeWithTag("message-search-run").performClick()
        ui.onNodeWithTag("hit-C1-1.1").assertExists()
        ui.runOnIdle { assertEquals(Triple("Old", "C1", 1), queries.single()) }
    }

    @Test fun publicChannelFilterJoinsOnlyTheSelectedChannel() {
        ui.setContent { MaterialTheme { ChannelBrowser(state, actions) { closed = true } } }
        ui.onNodeWithTag("channel-filter").performTextReplacement("#KIT")
        ui.onNodeWithTag("join-C2").assertDoesNotExist()
        ui.onNodeWithTag("join-C3").performClick()
        ui.runOnIdle {
            assertTrue(closed)
            assertEquals(Room("C3", "kitchen", false), opened)
        }
    }

    @Test fun inviteExcludesSelfAndMembersAndKeepsSelectionAfterFailure() {
        ui.setContent { MaterialTheme { InvitePeople(state, actions, room) { closed = true } } }
        ui.onNodeWithTag("invite-U1").assertDoesNotExist()
        ui.onNodeWithTag("invite-U2").assertDoesNotExist()
        ui.onNodeWithTag("invite-U3").performClick()
        ui.onNodeWithTag("invite-U4").performClick()
        ui.onNodeWithTag("invite-review").performClick()
        ui.runOnIdle { assertTrue(invited.isEmpty()) }
        ui.onNodeWithTag("invite-confirm").performClick()
        ui.onNodeWithTag("discovery-problem").assertExists()
        ui.onNodeWithTag("invite-U3").assertIsOn()
        ui.onNodeWithTag("invite-U4").performClick()
        ui.onNodeWithTag("invite-review").performClick()
        ui.onNodeWithTag("invite-confirm").performClick()
        ui.runOnIdle {
            assertTrue(closed)
            assertEquals(listOf(listOf("U3", "U4"), listOf("U3")), invited)
        }
    }
}
