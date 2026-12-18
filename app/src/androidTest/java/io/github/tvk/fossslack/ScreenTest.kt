package io.github.tvk.fossslack

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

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
    private var interactions = 0
    private var statusLoads = 0
    private var delayStatusSave = false
    private val recipients = mutableListOf<Contact>()
    private var sent = mutableListOf<String>()
    private var roomScreen: Screen? = null
    private var replies: List<Message> = emptyList()
    private val actions = object : Actions {
        override fun userInteraction() { interactions++ }
        override fun login() { screen = workspace }
        override fun logout() { screen = Screen(checkingLogin = false) }
        override fun open(room: Room) { screen = screen.copy(room = room) }
        override fun startDirect(contact: Contact) {
            recipients.add(contact)
            open(Room("D2", contact.name, direct = true))
        }
        override fun openThread(message: Message) {
            roomScreen = screen
            screen = screen.copy(thread = message, messages = replies, draft = "")
        }
        override fun back() {
            screen = roomScreen ?: screen.copy(room = null)
            roomScreen = null
        }
        override fun refresh() { refreshes++ }
        override fun toggleFavorite(room: Room) {
            val ids = screen.favorites
            screen = screen.copy(favorites = if (room.id in ids) ids - room.id else ids + room.id)
        }
        override fun loadStatus() { statusLoads++ }
        override fun saveStatus(status: ProfileStatus, startsAt: Long) {
            screen = when {
                delayStatusSave -> screen.copy(savingStatus = true, error = null)
                startsAt == 0L -> screen.copy(status = status, error = null)
                else -> screen.copy(scheduled = ScheduledStatus(status, startsAt), error = null)
            }
        }
        override fun cancelScheduledStatus() { screen = screen.copy(scheduled = null) }
        override fun draft(text: String) { screen = screen.copy(draft = text) }
        override fun send() {
            sent.add(screen.draft)
            screen = screen.copy(sending = true)
        }
        override fun setPresence(value: Presence) {
            screen = screen.copy(inbox = screen.inbox!!.copy(presence = value, active = value == Presence.AUTO))
        }
        override fun alerts(enabled: Boolean) { screen = screen.copy(alerts = enabled) }
        override fun realTime(enabled: Boolean) {
            screen = screen.copy(realTime = enabled, alerts = enabled || screen.alerts)
        }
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

    private fun openStatus(expected: String? = null) {
        val profile = ui.onNodeWithTag("profile")
        if (expected != null) profile.assertTextContains(expected)
        profile.performClick()
        ui.onNodeWithTag("edit-status").performScrollTo().performClick()
    }

    @Test fun loginSearchAndFilterByUnread() {
        show(Screen(checkingLogin = false))
        ui.onNodeWithTag("login").performClick()
        ui.runOnIdle { assertEquals(workspace, screen) }
        ui.onNodeWithText("Example").assertIsDisplayed()
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("refresh").performClick()
        ui.runOnIdle { assertEquals(1, refreshes) }
        ui.onNodeWithTag("unread").performClick()
        ui.onNodeWithTag("room-D1").assertDoesNotExist()
        ui.onNodeWithTag("room-C2").assertIsDisplayed()
        ui.onNodeWithTag("home").performClick()
        ui.onNodeWithTag("search").performTextInput("sAm")
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        ui.onNodeWithTag("room-D1").performClick()
        ui.runOnIdle { assertEquals(dm, screen.room) }
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("room-D1").assertIsDisplayed()
    }

    @Test fun mixedChatListUsesFullTimestampPreviewsAndUnreadBounds() {
        val yesterday = LocalDate.now().minusDays(1).atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val previous = dm.copy(latest = "$yesterday.100001", preview = "Thanks!", unread = 3, unreadExact = false)
        val newer = channel.copy(latest = "$yesterday.100002", preview = "Sam: On track")
        val oldest = Room("C3", "news", direct = false)
        show(workspace.copy(inbox = workspace.inbox!!.copy(rooms = listOf(oldest, previous, newer))))
        val rows = listOf("room-C2", "room-D1", "room-C3").map {
            ui.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        assertTrue(rows.zipWithNext().all { (first, next) -> first.bottom <= next.top })
        ui.onNodeWithTag("room-C2").assertTextContains("Sam: On track").assertTextContains("2")
            .assertContentDescriptionContains("1 mention")
        ui.onNodeWithTag("room-D1").assertTextContains("Thanks!").assertTextContains("Yesterday")
            .assertTextContains("3+").assertContentDescriptionContains("At least 3 unread")
        ui.onNodeWithTag("time-C3", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("rooms").performTouchInput { swipeDown() }
        ui.runOnIdle { assertEquals(1, refreshes) }
    }

    @Test fun latestPreviewAppearsAtTheTopWithoutLosingAReadersPosition() {
        val original = List(48) { Room("C$it", "Channel $it", false, latest = "${1000 - it}.00") }
        val inbox = workspace.inbox!!.copy(rooms = original)
        show(workspace.copy(inbox = inbox))
        ui.onNodeWithTag("room-C0").assertIsDisplayed()
        val updated = original.dropLast(1) + original.last().copy(latest = "2000.00", preview = "Just arrived")
        ui.runOnIdle { screen = screen.copy(inbox = inbox.copy(rooms = updated)) }
        ui.onNodeWithText("Just arrived").assertIsDisplayed()
        ui.onNodeWithTag("rooms").performScrollToIndex(22)
        ui.onNodeWithTag("room-C21").assertIsDisplayed()
        val next = updated.map { if (it.id == "C45") it.copy(latest = "3000.00") else it }
        ui.runOnIdle { screen = screen.copy(inbox = inbox.copy(rooms = next)) }
        ui.onNodeWithTag("room-C21").assertIsDisplayed().performClick()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("room-C21").assertIsDisplayed()
    }

    @Test fun longPressTogglesFavoritesAndOpeningChatPreservesSelectedTab() {
        show()
        ui.onNodeWithTag("favorites").performClick().assertIsSelected()
        ui.onNodeWithText("Touch and hold a chat on Home to add it here.").assertIsDisplayed()
        ui.onNodeWithTag("home").performClick()
        ui.onNodeWithTag("room-D1").performTouchInput { longClick() }
        ui.onNodeWithTag("room-D1").assertContentDescriptionContains("Favorite")
        ui.onNodeWithTag("favorites").performClick()
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        ui.onNodeWithTag("room-D1").performClick()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("favorites").assertIsSelected()
        ui.onNodeWithTag("room-D1").performTouchInput { longClick() }
        ui.onNodeWithText("No favorites yet").assertIsDisplayed()
        ui.runOnIdle { assertTrue(screen.favorites.isEmpty()) }
    }

    @Test fun initialProfileChecksAvailabilityUntilSlackReportsActiveOrAway() {
        show(workspace.copy(inbox = null))
        ui.onNodeWithTag("profile").assertContentDescriptionContains("Checking availability").performClick()
        ui.onNodeWithText("Example · Checking availability").assertIsDisplayed()
        ui.onNodeWithContentDescription("Away").assertDoesNotExist()
        ui.onNodeWithTag("profile-presence").assertDoesNotExist()
        ui.runOnIdle { screen = workspace }
        ui.onNodeWithText("Example · Active").assertIsDisplayed()
        ui.runOnIdle { screen = workspace.copy(inbox = workspace.inbox!!.copy(active = false)) }
        ui.onNodeWithText("Example · Away").assertIsDisplayed()
        ui.onNodeWithTag("profile-presence").assertIsOff() // Automatic presence can also be away.
        ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()
        ui.onNodeWithTag("profile").assertContentDescriptionContains("Away")
    }

    @Test fun userEditsReportInteractionButProfileUpdatesDoNot() {
        fun edit(tag: String, text: String) {
            val before = ui.runOnIdle { interactions }
            ui.onNodeWithTag(tag).performTextReplacement(text)
            ui.runOnIdle { assertTrue("No interaction from $tag", interactions > before) }
        }

        show()
        ui.runOnIdle { assertEquals(0, interactions) }
        edit("search", "sam")
        edit("search", "")
        ui.onNodeWithTag("new-dm").performClick()
        edit("people-search", "avery")
        ui.onNodeWithTag("back").performClick()
        openStatus()
        val before = ui.runOnIdle { interactions }
        ui.runOnIdle { screen = screen.copy(status = ProfileStatus("Synced from Slack")) }
        ui.onNodeWithTag("status-text").assertTextContains("Synced from Slack")
        ui.runOnIdle { assertEquals(before, interactions) }
        edit("status-text", "Writing")
        ui.onNodeWithTag("status-emoji").performClick()
        edit("emoji-search", ":coffee:")
        ui.onNodeWithTag("use-emoji").performClick()
        ui.onNodeWithTag("clear-after").performScrollTo().performClick()
        ui.onNodeWithTag("duration").performScrollTo()
        edit("duration", "3")
    }

    @Test fun profileShowsAvatarStatusAndAvailabilityWithRoomInitialsOnImageFailure() {
        val requested = mutableSetOf<Pair<String, Int>>()
        val images = Pictures { url, size ->
            requested.add(url to size)
            if (url == "me") Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888) else null
        }
        screen = workspace.copy(
            status = ProfileStatus("Heads down", ":headphones:"),
            inbox = workspace.inbox!!.copy(
                avatarUrl = "me", rooms = listOf(dm.copy(title = "Sam Harper", avatarUrl = "sam")),
            ),
        )
        ui.setContent { CompositionLocalProvider(LocalPictures provides images) { FossSlackScreen(screen, actions) } }
        ui.onNodeWithTag("room-D1").assertTextContains("SH")
        ui.runOnIdle { assertEquals(setOf("me" to 128, "sam" to 128), requested) }
        val emoji = ui.onNodeWithContentDescription(":headphones:", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val status = ui.onNodeWithText("Heads down", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(emoji.right <= status.left && emoji.center.y in status.top..status.bottom)
        ui.onNodeWithTag("profile").assertTextContains("Heads down")
            .assertContentDescriptionContains("Active").assertContentDescriptionContains(":headphones:")
            .performClick()
        ui.onNodeWithTag("profile-presence").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithTag("profile-presence").assertIsOn()
        ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()
        ui.onNodeWithTag("profile").assertContentDescriptionContains("Away")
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
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("new-dm-menu").performClick()
        ui.onNodeWithTag("contact-U2").performClick()
        ui.runOnIdle { assertEquals(listOf(person, Contact("U2", "Avery")), recipients) }
    }

    @Test fun opensReplyCountAndReturnsToOriginalRoomPosition() {
        val parent = Message("1700000000.1", "Sam", "Can we review this?", false, replyCount = 2)
        val history = listOf(parent) + List(32) {
            Message("${1700000100 + it}.1", "Sam", "Later message $it", false)
        }
        replies = listOf(
            Message("1700000001.1", "Avery", "How about tomorrow?", true, threadTs = parent.id),
            Message("1700000002.1", "Sam", "That works.", false, threadTs = parent.id),
        )
        show(workspace.copy(room = channel, messages = history, draft = "Room draft"))
        ui.onNodeWithTag("timeline").performScrollToIndex(history.lastIndex)
        ui.onNodeWithText("2 replies").assertIsDisplayed().performClick()
        ui.onNodeWithText("Thread").assertIsDisplayed()
        ui.onNodeWithText("# projects").assertIsDisplayed()
        ui.onNodeWithTag("thread-timeline").assertIsDisplayed()
        val bounds = (listOf(parent) + replies).map {
            ui.onNodeWithText(it.text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        assertTrue(bounds.zipWithNext().all { (first, next) -> first.bottom <= next.top })
        ui.onNodeWithTag("thread-${parent.id}").assertDoesNotExist()
        ui.onNodeWithTag("thread-${replies.last().id}").assertDoesNotExist()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithText(parent.text).assertIsDisplayed()
        ui.onNodeWithTag("draft").assertTextEquals("Room draft")
    }

    @Test fun startsANewThreadWithASeparateReplyComposer() {
        val parent = Message("1700000000.1", "Sam", "Anyone around?", false)
        show(workspace.copy(room = dm, messages = listOf(parent), draft = "Unsent message"))
        ui.onNodeWithContentDescription("Reply in thread").performClick()
        ui.onNodeWithText(parent.text).assertIsDisplayed()
        ui.onNodeWithText("No replies yet").assertIsDisplayed()
        ui.onNodeWithTag("send").assertIsNotEnabled()
        ui.onNodeWithContentDescription("Thread reply").performTextInput("I'm here")
        ui.onNodeWithContentDescription("Send reply").performClick()
        ui.runOnIdle {
            assertEquals(parent, screen.thread)
            assertEquals(listOf("I'm here"), sent)
        }
    }

    @Test fun broadcastMessageOpensItsExistingThread() {
        val broadcast = Message("1700000001.1", "Sam", "Shared update", false, threadTs = "1700000000.1")
        show(workspace.copy(room = channel, messages = listOf(broadcast)))
        ui.onNodeWithText("View thread").performClick()
        ui.runOnIdle { assertEquals(broadcast.threadTs, screen.thread?.threadTs) }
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
        ui.onNodeWithTag("more").performClick()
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

    @Test fun realTimeSettingsShowConnectionStateOnlyWhenEnabled() {
        show()
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        ui.onNodeWithTag("connection-state").assertDoesNotExist()
        ui.onNodeWithTag("real-time").performScrollTo().assertIsOff().performClick()
        ui.onNodeWithTag("connection-state").performScrollTo().assertTextContains("Connecting to Slack…")
        ui.runOnIdle { screen = screen.copy(connected = true) }
        ui.onNodeWithTag("connection-state").assertTextContains("Connected to Slack")
        ui.onNodeWithTag("real-time").performScrollTo().assertIsOn().performClick()
        ui.onNodeWithTag("connection-state").assertDoesNotExist()
    }

    @Test fun statusPresetSupportsCustomDurationAndClearing() {
        show()
        openStatus()
        ui.onNodeWithTag("save-status").assertIsNotEnabled()
        ui.onNodeWithTag("preset-headphones").performScrollTo().performClick()
        ui.onNodeWithTag("duration-unit").performScrollTo().performClick()
        ui.onNodeWithText("Minutes").performClick()
        ui.onNodeWithTag("duration").performScrollTo().performTextReplacement("45")
        val before = Instant.now().epochSecond
        ui.onNodeWithTag("save-status").performClick()
        openStatus("Focusing")
        ui.runOnIdle {
            val status = requireNotNull(screen.status)
            assertEquals(":headphones:", status.emoji)
            assertTrue(status.expiresAt - 45 * 60 in before..Instant.now().epochSecond)
        }
        ui.onNodeWithTag("clear-status").performScrollTo().performClick()
        ui.onNodeWithText("Set a status").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, statusLoads)
            assertEquals(ProfileStatus(), screen.status)
        }
    }

    @Test fun scheduleAndCancelLeaveTheCurrentStatusAlone() {
        val current = ProfileStatus("Available", ":coffee:")
        show(workspace.copy(status = current))
        openStatus()
        ui.onNodeWithTag("preset-calendar").performScrollTo().performClick()
        ui.onNodeWithTag("start-later").performScrollTo().performClick()
        ui.onNodeWithTag("start-date").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("start-time").assertIsDisplayed()
        ui.onNodeWithTag("save-status").performClick()
        openStatus("Available")
        ui.runOnIdle {
            val scheduled = requireNotNull(screen.scheduled)
            assertTrue(scheduled.startsAt > Instant.now().epochSecond)
            assertEquals(ProfileStatus("In a meeting", ":calendar:", scheduled.startsAt + 3600), scheduled.status)
        }
        ui.onNodeWithTag("cancel-scheduled").performScrollTo().performClick()
        ui.onNodeWithTag("cancel-scheduled").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(current, screen.status)
            assertEquals(null, screen.scheduled)
        }
    }

    @Test fun editorRejectsExpirationBeforeStartAndZeroDuration() {
        val current = ProfileStatus("Here", expiresAt = Instant.now().epochSecond + 900)
        show(workspace.copy(status = current))
        openStatus()
        ui.onNodeWithTag("start-later").performScrollTo().performClick()
        ui.onNodeWithTag("save-status").assertIsNotEnabled()
        ui.onNodeWithTag("clear-after").performScrollTo().performClick()
        ui.onNodeWithTag("duration").performScrollTo().performTextReplacement("0")
        ui.onNodeWithTag("save-status").assertIsNotEnabled()
        ui.onNodeWithTag("clear-at").performScrollTo().performClick()
        ui.onNodeWithTag("end-date").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("end-time").assertIsDisplayed()
        ui.onNodeWithTag("save-status").assertIsEnabled().performClick()
        ui.runOnIdle {
            val scheduled = requireNotNull(screen.scheduled)
            assertTrue(scheduled.status.expiresAt > scheduled.startsAt)
        }
    }

    @Test fun editorSupportsWorkspaceShortcodesAndCountsUnicodeCodePoints() {
        ui.setContent {
            CompositionLocalProvider(
                LocalCustomEmoji provides setOf("ship_it"),
                LocalEmojiData provides mapOf("ship_it" to EmojiValue.Glyph("🚢")),
            ) { FossSlackScreen(screen, actions) }
        }
        openStatus()
        ui.onNodeWithTag("status-emoji").performClick()
        ui.onNodeWithTag("emoji-search").performTextReplacement(":ship_it:")
        ui.onNodeWithTag("use-emoji").performClick()
        val text = "🚀".repeat(100)
        ui.onNodeWithTag("status-text").performTextReplacement(text + "!")
        ui.onNodeWithTag("save-status").assertIsNotEnabled()
        ui.onNodeWithTag("status-text").performTextReplacement(text)
        ui.onNodeWithTag("save-status").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(ProfileStatus(text, ":ship_it:"), screen.status) }
        openStatus()
        ui.onNodeWithTag("status-emoji").performClick()
        ui.onNodeWithTag("emoji-coffee").performClick()
        ui.onNodeWithTag("save-status").performClick()
        ui.runOnIdle { assertEquals(":coffee:", screen.status?.emoji) }
    }

    @Test fun lateProfileAndSaveFailureKeepStatusDraft() {
        delayStatusSave = true
        show()
        openStatus()
        ui.onNodeWithTag("status-text").performTextReplacement("Writing")
        ui.runOnIdle { screen = screen.copy(status = ProfileStatus("Original")) }
        ui.onNodeWithTag("status-text").assertTextContains("Writing")
        ui.onNodeWithTag("save-status").performClick().assertIsNotEnabled()
        ui.runOnIdle { screen = screen.copy(error = "Status failed", savingStatus = false) }
        ui.onNodeWithText("Status failed").assertIsDisplayed()
        ui.onNodeWithTag("status-text").assertTextContains("Writing")
        ui.onNodeWithTag("save-status").assertIsEnabled()
    }
}
