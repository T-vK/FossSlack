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
class MessageActionsDeviceTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val source = Room("C1", "Projects", false)
    private val destination = Room("D1", "Mika", true)
    private val contact = Contact("U2", "Mika", "mika")
    private val mine = Message("10.0", "Jo", "Sample", true, authorId = "U1")
    private val other = Message("11.0", "Mika", "Hello", false, authorId = "U2",
        reactions = listOf(MessageReaction("wave", 2, true)))
    private val changed = mutableListOf<MessageAction>()
    private var opened: Contact? = null
    private val actions = object : Actions {
        override fun login() {}
        override fun logout() {}
        override fun open(room: Room) {}
        override fun openThread(message: Message) {}
        override fun back() {}
        override fun refresh() {}
        override fun draft(text: String) {}
        override fun send() {}
        override fun setPresence(value: Presence, activeMinutes: Int?) {}
        override fun alerts(enabled: Boolean) {}
        override fun dismissError() {}
        override fun startDirect(contact: Contact) { opened = contact }
        override fun changeMessage(message: Message, action: MessageAction) { changed += action }
    }

    private fun show(message: Message) {
        val state = Screen(account = Account("Example", "T1", "Jo", "U1"), room = source,
            inbox = Inbox(listOf(source, destination), Presence.AUTO, true, listOf(contact)))
        ui.setContent { MaterialTheme { MessageRow(message, "10.00", state, actions) } }
    }

    private fun tap(id: String) = ui.onNodeWithTag(id).performClick()
    private fun option(id: String) = ui.onNodeWithTag("message-$id").performScrollTo().performClick()

    @Test fun ownMessagesRequireExplicitSaveAndDeleteConfirmation() {
        show(mine)
        tap("message-actions-10.0")
        option("edit")
        ui.onNodeWithTag("message-save").assertIsNotEnabled()
        ui.onNodeWithTag("message-edit-text").performTextReplacement("Updated")
        tap("message-save")
        tap("message-actions-10.0")
        option("delete")
        ui.runOnIdle { assertEquals(listOf(MessageAction.Edit("Updated")), changed) }
        tap("message-delete-confirm")
        ui.runOnIdle { assertEquals(MessageAction.Delete, changed.last()) }
    }

    @Test fun onlyConfirmedDestinationReceivesTheForwardAction() {
        show(other)
        tap("message-actions-11.0")
        ui.onNodeWithTag("message-edit").assertDoesNotExist()
        ui.onNodeWithTag("message-delete").assertDoesNotExist()
        option("forward")
        ui.onNodeWithTag("message-forward-C1").assertDoesNotExist()
        tap("message-forward-D1")
        ui.runOnIdle { assertTrue(changed.isEmpty()) }
        tap("message-forward-confirm")
        ui.runOnIdle { assertEquals(MessageAction.Forward(destination), changed.single()) }
    }

    @Test fun avatarAndAuthorOpenMemberOptionsAndReactionChipsToggle() {
        show(other)
        tap("message-avatar-11.0")
        ui.onNodeWithText("@mika").assertIsDisplayed()
        tap("message-cancel")
        tap("message-author-11.0")
        option("dm")
        ui.runOnIdle { assertEquals(contact, opened) }
        tap("reaction-11.0-wave")
        tap("message-actions-11.0")
        option("pin")
        ui.runOnIdle {
            assertEquals(listOf(MessageAction.React("wave", false), MessageAction.Pin(true)), changed)
        }
    }
}
