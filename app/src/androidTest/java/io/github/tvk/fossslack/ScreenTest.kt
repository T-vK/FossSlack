package io.github.tvk.fossslack

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val dm = Room("D1", "Sam", true)
    private val channel = Room("C2", "projects", false, unread = 2, mentions = 1)
    private val workspace = Screen(
        account = Account("Example", "T1", "Avery", "U2"),
        inbox = Inbox(listOf(dm, channel), Presence.AUTO, active = true),
        checkingLogin = false,
    )
    private var screen by mutableStateOf(workspace)
    private var refreshes = 0
    private val recipients = mutableListOf<Contact>()
    private var sent = mutableListOf<String>()
    private val actions = object : Actions {
        override fun login() { screen = workspace }
        override fun logout() { screen = Screen(checkingLogin = false) }
        override fun open(room: Room) { screen = screen.copy(room = room) }
        override fun startDirect(contact: Contact) {
            recipients.add(contact)
            open(Room("D2", contact.name, direct = true))
        }
        override fun back() { screen = screen.copy(room = null) }
        override fun refresh() { refreshes++ }
        override fun draft(text: String) { screen = screen.copy(draft = text) }
        override fun send() {
            sent.add(screen.draft)
            screen = screen.copy(sending = true)
        }
        override fun setPresence(value: Presence) {
            screen = screen.copy(inbox = screen.inbox!!.copy(presence = value, active = value == Presence.AUTO))
        }
        override fun alerts(enabled: Boolean) { screen = screen.copy(alerts = enabled) }
        override fun dismissError() { screen = screen.copy(error = null) }
    }
    private fun show(initial: Screen = workspace) {
        screen = initial
        // Mirror MainActivity. The default test host pans the error banner offscreen with the keyboard open.
        ui.activityRule.scenario.onActivity {
            it.enableEdgeToEdge()
            it.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        ui.setContent { FossSlackScreen(screen, actions) }
    }

    @Test fun loginSearchAndFilterByUnread() {
        show(Screen(checkingLogin = false))
        ui.onNodeWithTag("login").performClick()
        ui.runOnIdle { assertEquals(workspace, screen) }
        ui.onNodeWithText("Example").assertIsDisplayed()
        ui.onNodeWithTag("refresh").performClick()
        ui.runOnIdle { assertEquals(1, refreshes) }
        ui.onNodeWithTag("unread").performClick()
        ui.onNodeWithTag("room-D1").assertDoesNotExist()
        ui.onNodeWithTag("room-C2").assertIsDisplayed()
        ui.onNodeWithTag("unread").performClick()
        ui.onNodeWithTag("search").performTextInput("sAm")
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        ui.onNodeWithTag("room-D1").performClick()
        ui.runOnIdle { assertEquals(dm, screen.room) }
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("room-D1").assertIsDisplayed()
    }

    @Test fun newMessageSearchesContactsAndIncludesSelfWithoutAnExistingConversation() {
        val person = Contact("U3", "River Hart")
        val inbox = Inbox(emptyList(), Presence.AUTO, active = true, contacts = listOf(person))
        show(workspace.copy(inbox = inbox))
        ui.onNodeWithTag("new-dm").performClick()
        ui.onNodeWithTag("contact-U2").assertIsDisplayed()
        ui.onNodeWithTag("people-search").performTextInput("hARt")
        ui.onNodeWithTag("contact-U2").assertDoesNotExist()
        ui.onNodeWithTag("contact-U3").performClick()
        ui.onNodeWithTag("draft").assertIsDisplayed()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("new-dm").performClick()
        ui.onNodeWithTag("contact-U2").performClick()
        ui.runOnIdle { assertEquals(listOf(person, Contact("U2", "Avery")), recipients) }
    }

    @Test fun composerBlocksBlankAndDuplicateSendsAndKeepsFailedDraft() {
        show(workspace.copy(room = channel))
        ui.onNodeWithTag("send").assertIsNotEnabled()
        ui.onNodeWithTag("draft").performTextInput("   ")
        ui.onNodeWithTag("send").assertIsNotEnabled()
        ui.onNodeWithTag("draft").performTextReplacement("One message")
        ui.onNodeWithTag("send").assertIsEnabled().performClick()
        ui.onNodeWithTag("send").assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf("One message"), sent)
            screen = screen.copy(sending = false, error = "Could not send")
        }
        ui.onNodeWithText("Could not send").assertIsDisplayed()
        ui.onNodeWithTag("dismiss-error").performClick()
        ui.onNodeWithText("Could not send").assertDoesNotExist()
        ui.onNodeWithTag("draft").assertTextEquals("One message")
        ui.onNodeWithTag("send").assertIsEnabled()
    }

    @Test fun dateHeaderPrecedesTheFirstMessage() {
        val message = Message("${System.currentTimeMillis() / 1000}.000001", "Sam", "Good morning", false)
        show(workspace.copy(room = dm, messages = listOf(message)))
        val header = ui.onNodeWithText("Today").fetchSemanticsNode().boundsInRoot
        val body = ui.onNodeWithText("Good morning").fetchSemanticsNode().boundsInRoot
        assertTrue(header.bottom <= body.top)
    }

    @Test fun latestMessageVisibleAndOlderMessagesReachable() {
        val history = List(80) { Message("17000000$it.0001", "Sam", "Message $it", mine = false) }
        show(workspace.copy(room = dm, messages = history))
        ui.onNodeWithText("Message 79").assertIsDisplayed()
        ui.onNodeWithTag("timeline").performScrollToIndex(79)
        ui.onNodeWithText("Message 0").assertIsDisplayed()
        ui.onNodeWithContentDescription("Jump to latest").performClick()
        ui.onNodeWithText("Message 79").assertIsDisplayed()
    }

    @Test fun changeAvailabilityAndAlertsAndConfirmSignOut() {
        show()
        ui.onNodeWithTag("account").performClick()
        ui.onNodeWithTag("presence").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithTag("presence").assertIsOn()
        ui.runOnIdle { assertEquals(Presence.AWAY, screen.inbox!!.presence) }
        ui.onNodeWithTag("presence").performClick()
        ui.runOnIdle { assertEquals(Presence.AUTO, screen.inbox!!.presence) }
        ui.onNodeWithTag("alerts").performScrollTo().assertIsOff().performClick()
        ui.runOnIdle { assertTrue(screen.alerts) }
        ui.onNodeWithTag("logout").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithTag("logout").performClick()
        ui.onNodeWithTag("confirm-logout").performClick()
        ui.runOnIdle { assertEquals(null, screen.account) }
        ui.onNodeWithTag("login").assertIsDisplayed()
    }
}
