package io.github.tvk.fossslack

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
    private val favoriteMoves = mutableListOf<Pair<String, String?>>()
    private var interactions = 0
    private var statusLoads = 0
    private val presenceChoices = mutableListOf<Presence>()
    private val pushChoices = mutableListOf<Boolean>()
    private val savedLogins = listOf(
        SavedAccount("first", "northwind.slack.com", "member@example.invalid"),
        SavedAccount("second", "southwind.slack.com", "member@example.invalid", hasPassword = false),
    )
    private val accountChoices = mutableListOf<String>()
    private var accountStoreUnavailable = false
    private var loginRequests = 0
    private var delayStatusSave = false
    private val recipients = mutableListOf<Contact>()
    private var sent = mutableListOf<String>()
    private var roomScreen: Screen? = null
    private var replies: List<Message> = emptyList()
    private val actions = object : Actions {
        override fun userInteraction() { interactions++ }
        override fun login() { loginRequests++; screen = workspace }
        override suspend fun savedAccounts(): List<SavedAccount> {
            check(!accountStoreUnavailable)
            return savedLogins
        }
        override fun switchAccount(id: String) { accountChoices.add(id) }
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
        override fun moveFavorite(roomId: String, beforeId: String?) {
            favoriteMoves.add(roomId to beforeId)
            val order = screen.orderedFavorites().toMutableList()
            check(order.remove(roomId))
            order.add(if (beforeId == null) order.size else order.indexOf(beforeId), roomId)
            screen = screen.copy(favoriteOrder = order)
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
        override fun setPresence(value: Presence, activeMinutes: Int?) {
            presenceChoices.add(value)
            val inbox = requireNotNull(screen.inbox)
            screen = screen.copy(
                keepActive = value == Presence.ACTIVE,
                activeUntil = activeMinutes?.let { System.currentTimeMillis() + it * 60_000L },
                inbox = when (value) {
                    Presence.ACTIVE -> inbox.copy(presence = Presence.AUTO)
                    Presence.AWAY -> inbox.copy(presence = Presence.AWAY, active = false)
                    Presence.AUTO -> inbox.copy(presence = Presence.AUTO, active = true)
                },
            )
        }
        override fun alerts(enabled: Boolean) { screen = screen.copy(alerts = enabled) }
        override fun realTime(enabled: Boolean) {
            screen = screen.copy(realTime = enabled, alerts = enabled || screen.alerts)
        }
        override fun warnOnDisconnect(enabled: Boolean) { screen = screen.copy(warnOnDisconnect = enabled) }
        override fun testPush() { screen = screen.copy(deliveryTest = DeliveryTest.COUNTDOWN) }
        override fun cloudPush(enabled: Boolean) {
            pushChoices.add(enabled)
            screen = screen.copy(push = if (enabled) PushState.TESTING else PushState.OFF, realTime = false)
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
        ui.onNodeWithTag("profile").performClick()
        val edit = ui.onNodeWithTag("edit-status").performScrollTo()
        if (expected != null) edit.assertTextContains(expected)
        edit.performClick()
    }

    @Test fun loginSearchAndFilterByUnread() {
        show(Screen(checkingLogin = false))
        ui.onNodeWithTag("login").performClick()
        ui.runOnIdle { assertEquals(workspace, screen) }
        ui.onNodeWithTag("archive").assertDoesNotExist()
        ui.onNodeWithTag("profile").assertIsDisplayed()
        ui.onNodeWithText("Example").assertDoesNotExist()
        ui.onNodeWithTag("refresh").assertDoesNotExist()
        ui.onNodeWithTag("workspace-message-search").assertDoesNotExist()
        ui.onNodeWithTag("unread").performClick()
        ui.onNodeWithTag("room-D1").assertDoesNotExist()
        ui.onNodeWithTag("room-C2").assertIsDisplayed()
        ui.onNodeWithTag("home").performClick()
        ui.onNodeWithTag("search").performTextInput("sAm")
        ui.onNodeWithTag("workspace-message-search").assertIsDisplayed()
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        ui.onNodeWithTag("room-D1").performClick()
        ui.runOnIdle { assertEquals(dm, screen.room) }
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("room-D1").assertIsDisplayed()
    }

    @Test fun archiveContainsMutedAndMentionsChatsAndPreservesSearchAcrossConversationNavigation() {
        val muted = dm.copy(slackNotifyMode = NotifyMode.MUTED, unread = 6, latest = "4.000001")
        val mentions = channel.copy(slackNotifyMode = NotifyMode.MENTIONS, mentions = 0, latest = "5.000001")
        val normal = Room("C3", "general", false, latest = "3.000001")
        show(workspace.copy(
            inbox = workspace.inbox!!.copy(rooms = listOf(muted, mentions, normal)),
            favorites = setOf("D1", "C2"), favoriteOrder = listOf("D1", "C2"),
        ))
        val archive = ui.onNodeWithTag("archive").assertTextContains("2")
        val first = ui.onNodeWithTag("room-C3").fetchSemanticsNode().boundsInRoot
        assertTrue(archive.fetchSemanticsNode().boundsInRoot.bottom <= first.top)
        ui.onNodeWithTag("room-D1").assertDoesNotExist()
        ui.onNodeWithTag("room-C2").assertContentDescriptionContains("Mentions only")
        ui.onNodeWithTag("unread-chats", useUnmergedTree = true).assertDoesNotExist()
        archive.performClick()
        ui.onNodeWithTag("room-C3").assertDoesNotExist()
        ui.onNodeWithTag("room-C2").assertTextContains("2")
        ui.onNodeWithTag("room-D1").assertTextContains("6").assertContentDescriptionContains("Muted")
        ui.onNodeWithTag("archive-search").performTextInput("sam")
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        ui.onNodeWithTag("room-D1").performClick()
        ui.runOnIdle { assertEquals(muted, screen.room) }
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("archive-search").assertTextContains("sam")
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("archive").assertTextContains("2")
        ui.onNodeWithTag("favorites").performClick()
        ui.onNodeWithTag("room-D1").assertContentDescriptionContains("Muted")
        ui.onNodeWithTag("unread-D1", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("reorder-D1").assertIsDisplayed()
    }

    @Test fun ordinaryTrafficCannotBumpAMentionsOnlyChannelOrIncreaseTheUnreadCount() {
        val direct = dm.copy(latest = "20.000001")
        val quiet = channel.copy(
            slackNotifyMode = NotifyMode.MENTIONS, mentions = 0, latest = "30.000001", lastMention = "10.000001",
        )
        val inbox = workspace.inbox!!.copy(rooms = listOf(quiet, direct))
        show(workspace.copy(inbox = inbox))
        fun top(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
        assertTrue(top("room-D1") < top("room-C2"))
        ui.onNodeWithTag("unread").performClick()
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        val mentioned = quiet.copy(unread = 11, mentions = 1, lastMention = "31.000001", latest = "45.000001")
        ui.runOnIdle { screen = screen.copy(inbox = inbox.copy(rooms = listOf(mentioned, direct))) }
        ui.onNodeWithTag("unread-chats", useUnmergedTree = true).assertTextEquals("1")
        ui.onNodeWithTag("room-C2").assertTextContains("1")
        ui.onNodeWithTag("home").performClick()
        assertTrue(top("room-C2") < top("room-D1"))
        ui.onNodeWithTag("room-C2").performClick()
        ui.runOnIdle { assertEquals(mentioned, screen.room) }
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

    private fun showFavorites() {
        val rooms = listOf(
            dm.copy(latest = "1.0"), channel.copy(latest = "3.0"), Room("C3", "news", false, latest = "2.0"),
        )
        show(workspace.copy(
            inbox = workspace.inbox!!.copy(rooms = rooms),
            favorites = rooms.map { it.id }.toSet(), favoriteOrder = listOf("D1"),
        ))
    }

    private fun assertRoomOrder(vararg ids: String) {
        val positions = ids.map {
            ui.onNodeWithTag("room-$it").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.y
        }
        assertTrue("Unexpected order of ${ids.toList()} at $positions", positions.zipWithNext().all { it.first < it.second })
    }

    @Test fun dragHandleReordersOnlyFavoritesAndNewMessagesRespectTheSavedOrder() {
        showFavorites()
        assertRoomOrder("C2", "C3", "D1")
        ui.onNodeWithTag("reorder-D1").assertDoesNotExist()
        ui.onNodeWithTag("favorites").performClick()
        assertRoomOrder("D1", "C2", "C3")
        val handle = ui.onNodeWithTag("reorder-D1")
        val distance = ui.onNodeWithTag("reorder-C3").fetchSemanticsNode().boundsInRoot.center.y -
            handle.fetchSemanticsNode().boundsInRoot.center.y
        handle.performTouchInput { click() }
        handle.performTouchInput {
            down(center)
            moveTo(center + Offset(0f, distance))
            cancel()
        }
        ui.runOnIdle {
            assertTrue(favoriteMoves.isEmpty())
            assertEquals(null, screen.room)
        }
        handle.performTouchInput { swipe(center, center + Offset(0f, distance)) }
        assertRoomOrder("C2", "C3", "D1")
        ui.runOnIdle {
            assertEquals(listOf("D1" to null), favoriteMoves)
            assertEquals(0, refreshes)
            assertEquals(null, screen.room)
            val inbox = screen.inbox!!
            screen = screen.copy(inbox = inbox.copy(rooms = inbox.rooms.map {
                if (it.id == "D1") it.copy(latest = "4.0", preview = "New message") else it
            }))
        }
        assertRoomOrder("C2", "C3", "D1")
        ui.onNodeWithTag("home").performClick()
        assertRoomOrder("D1", "C2", "C3")
        ui.onNodeWithTag("favorites").performClick()
        assertRoomOrder("C2", "C3", "D1")
        ui.onNodeWithTag("search").performTextReplacement("sam")
        ui.onNodeWithTag("reorder-D1").assertDoesNotExist()
        ui.onNodeWithText("Clear search to reorder favorites.").assertIsDisplayed()
    }

    @Test fun favoriteAccessibilityActionsMoveOneStepAndRespectListBounds() {
        showFavorites()
        ui.onNodeWithTag("favorites").performClick()
        fun options(id: String) = ui.onNodeWithTag("reorder-$id").fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move down"), options("D1").map { it.label })
        assertEquals(listOf("Move up"), options("C3").map { it.label })
        val up = options("C2").single { it.label == "Move up" }
        ui.runOnIdle { assertTrue(up.action()) }
        assertRoomOrder("C2", "D1", "C3")
        val down = options("C2").single { it.label == "Move down" }
        ui.runOnIdle { assertTrue(down.action()) }
        assertRoomOrder("D1", "C2", "C3")
        ui.runOnIdle { assertEquals(listOf("C2" to "D1", "C2" to "C3"), favoriteMoves) }
        ui.onNodeWithTag("room-C2").performTouchInput { longClick() }
        ui.onNodeWithTag("room-invite").assertExists()
        ui.onNodeWithTag("room-favorite").performClick()
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
    }

    @Test fun draggingAtTheEdgeScrollsBeyondTheOriginalViewport() {
        val rooms = List(48) { Room("C$it", "Chat $it", false) }
        val ids = rooms.map { it.id }
        show(workspace.copy(
            inbox = workspace.inbox!!.copy(rooms = rooms), favorites = ids.toSet(), favoriteOrder = ids,
        ))
        ui.onNodeWithTag("favorites").performClick()
        val list = ui.onNodeWithTag("rooms")
        val viewport = list.fetchSemanticsNode().boundsInRoot
        val first = ui.onNodeWithTag("reorder-C0").fetchSemanticsNode().boundsInRoot
        val start = first.center - viewport.topLeft
        val initiallyVisible = (viewport.height / ui.onNodeWithTag("room-C0").fetchSemanticsNode().boundsInRoot.height).toInt()
        ui.mainClock.autoAdvance = false
        try {
            list.performTouchInput {
                down(start)
                moveTo(Offset(start.x, viewport.height - 2f))
            }
            ui.mainClock.advanceTimeBy(1_500)
            list.performTouchInput { up() }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.runOnIdle {
            assertTrue(screen.favoriteOrder.indexOf("C0") > initiallyVisible)
            assertEquals(1, favoriteMoves.size)
            assertEquals(null, screen.room)
        }
    }

    @Test fun longPressOffersFavoritesAndOpeningChatPreservesSelectedTab() {
        show()
        ui.onNodeWithTag("favorites").performClick().assertIsSelected()
        ui.onNodeWithText("Touch and hold a chat on Home to add it here.").assertIsDisplayed()
        ui.onNodeWithTag("home").performClick()
        ui.onNodeWithTag("room-D1").performTouchInput { longClick() }
        ui.onNodeWithTag("room-invite").assertDoesNotExist()
        ui.onNodeWithTag("room-search").assertExists()
        ui.onNodeWithTag("room-favorite").performClick()
        ui.onNodeWithTag("room-D1").assertContentDescriptionContains("Favorite")
        ui.onNodeWithTag("favorites").performClick()
        ui.onNodeWithTag("room-C2").assertDoesNotExist()
        ui.onNodeWithTag("room-D1").performClick()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("favorites").assertIsSelected()
        ui.onNodeWithTag("room-D1").performTouchInput { longClick() }
        ui.onNodeWithTag("room-invite").assertDoesNotExist()
        ui.onNodeWithTag("room-search").assertExists()
        ui.onNodeWithTag("room-favorite").performClick()
        ui.onNodeWithText("No favorites yet").assertIsDisplayed()
        ui.runOnIdle { assertTrue(screen.favorites.isEmpty()) }
    }

    @Test fun chatMenuCancelAndToolbarOptionsHaveNoSideEffects() {
        show()
        ui.onNodeWithTag("room-C2").performTouchInput { longClick() }
        ui.onNodeWithTag("dismiss-chat-options").performClick()
        ui.runOnIdle { assertTrue(screen.favorites.isEmpty()); assertEquals(null, screen.room) }
        ui.onNodeWithTag("room-C2").performClick()
        ui.onNodeWithTag("refresh").assertDoesNotExist()
        ui.onNodeWithTag("room-notifications").assertDoesNotExist()
        ui.onNodeWithTag("chat-more").performClick()
        ui.onNodeWithTag("room-search").assertExists()
        ui.onNodeWithTag("room-invite").assertExists()
        ui.onNodeWithTag("room-notifications").performClick()
        ui.onNodeWithTag("room-notify-muted").assertExists()
    }

    @Test fun typingReplacesPreviewAndIsVisibleInTheRightConversation() {
        show(workspace.copy(inbox = workspace.inbox!!.copy(
            rooms = listOf(channel.copy(preview = "Latest message"), dm),
            contacts = listOf(Contact("U1", "Sam"))),
            typing = setOf(Typist("C2", "U1"))))
        val typing = ui.activity.getString(R.string.typing_one, "Sam")
        ui.onNodeWithText(typing).assertExists()
        ui.onNodeWithText("Latest message").assertDoesNotExist()
        ui.onNodeWithTag("room-C2").performClick()
        ui.onNodeWithText(typing).assertIsDisplayed()
        ui.runOnIdle { screen = screen.copy(typing = emptySet()) }
        ui.onNodeWithText(typing).assertDoesNotExist()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithText("Latest message").assertExists()
    }

    @Test fun groupingAndArchiveCanBeChangedPerWorkspaceWithoutUnmutingChats() {
        val user = workspace.account!!.copy(teamId = "TLayout")
        val preferences = HomePreferences(ui.activity, user)
        preferences.save(HomeLayout())
        val muted = channel.copy(slackNotifyMode = NotifyMode.MUTED)
        try {
            show(workspace.copy(account = user, inbox = workspace.inbox!!.copy(rooms = listOf(dm, muted))))
            ui.onNodeWithTag("archive").assertExists()
            ui.onNodeWithTag("room-C2").assertDoesNotExist()
            ui.onNodeWithTag("more").performClick()
            ui.onNodeWithTag("account").performClick()
            ui.onNodeWithTag("home-sort").performScrollTo().performClick()
            ui.onNodeWithTag("sort-name").performClick()
            ui.onNodeWithTag("home-group").performScrollTo().assertIsOff().performClick()
            ui.onNodeWithTag("home-archive").performScrollTo().assertIsOn().performClick()
            ui.onNodeWithTag("back").performClick()
            ui.onNodeWithTag("archive").assertDoesNotExist()
            ui.onNodeWithTag("group-channels").assertExists()
            ui.onNodeWithTag("group-direct").assertExists()
            ui.onNodeWithTag("room-C2").assertExists()
            ui.onNodeWithTag("unread").performClick()
            ui.onNodeWithTag("room-C2").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(HomeLayout(false, HomeSort.NAME, true), HomePreferences(ui.activity, user).layout)
                assertEquals(HomeLayout(), HomePreferences(ui.activity, workspace.account!!).layout)
                assertEquals(NotifyMode.MUTED, screen.inbox!!.rooms.last().notifyMode)
            }
        } finally { preferences.save(HomeLayout()) }
    }

    private fun assertCornerBadges(tag: String) {
        fun bounds(suffix: String) = ui.onNodeWithTag("$tag-$suffix", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val photo = bounds("photo")
        val status = bounds("status")
        val availability = bounds("availability")
        val dot = bounds("dot")
        val density = ui.activity.resources.displayMetrics.density
        assertEquals(20f * density, status.width, 1f)
        assertEquals(status.width, status.height, 0f)
        assertEquals(status.size, availability.size)
        assertEquals(status.center.y, availability.center.y, 0f)
        assertEquals(photo.center.x - status.center.x, availability.center.x - photo.center.x, 1f)
        assertTrue(status.right < photo.center.x && availability.left > photo.center.x)
        assertTrue(status.top > photo.center.y && status.center.y < photo.bottom)
        assertEquals(15f * density, dot.width, 1f)
        assertEquals(dot.width, dot.height, 0f)
        assertEquals(availability.center.x, dot.center.x, 1f)
        assertEquals(availability.center.y, dot.center.y, 1f)
    }

    @Test fun profileBadgesShareTheBottomCornersWithoutClippingAtLargeFontSizes() {
        screen = workspace.copy(status = ProfileStatus("Focus", ":headphones:"))
        var scale by mutableStateOf(1f)
        ui.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                FossSlackScreen(screen, actions)
            }
        }
        for (fontScale in listOf(1f, 1.5f, 2f)) {
            ui.runOnIdle { scale = fontScale }
            ui.onNodeWithText("Example", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("Focus", useUnmergedTree = true).assertDoesNotExist()
            assertCornerBadges("profile")
            val badge = ui.onNodeWithTag("profile-status", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val node = ui.onNodeWithText("🎧", useUnmergedTree = true).assertIsDisplayed()
            val glyph = node.fetchSemanticsNode().boundsInRoot
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            with(layout.layoutInput.density) {
                assertEquals(15.dp.toPx(), layout.layoutInput.style.fontSize.toPx(), 1f)
            }
            assertEquals(badge.center.x, glyph.center.x, 1f)
            assertEquals(badge.center.y, glyph.center.y, 1f)
            assertEquals(1, layout.lineCount)
            assertTrue("Clipped emoji at scale $fontScale", !layout.didOverflowHeight && !layout.isLineEllipsized(0))
            assertTrue(layout.getLineBottom(0) <= glyph.height + 1f)
            // Text layout rounds to whole pixels, while glyph advances can be fractional.
            assertTrue(layout.getLineLeft(0) >= -1f && layout.getLineRight(0) <= glyph.width + 1f)
            assertTrue(glyph.width <= badge.width + 1f && glyph.height <= badge.height + 1f)
        }
        ui.onNodeWithTag("profile").assertContentDescriptionContains(":headphones:").performClick()
        ui.onNodeWithText("Example · Active").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("edit-status").performScrollTo().assertIsDisplayed()
            .assertTextContains("Focus").assertContentDescriptionContains(":headphones:")
        ui.onNodeWithTag("profile-menu-status", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun directChatBadgesReflectKnownMemberStateAndIgnoreGroupsAndChannels() {
        val sam = dm.copy(memberId = "U3", statusEmoji = ":house:", memberActive = true)
        val group = sam.copy(id = "G4", title = "Group", memberId = null)
        val ordinary = channel.copy(statusEmoji = ":house:", memberActive = true)
        val inbox = workspace.inbox!!.copy(rooms = listOf(sam, group, ordinary))
        show(workspace.copy(inbox = inbox))
        assertCornerBadges("room-D1")
        ui.onNodeWithTag("room-D1").assertContentDescriptionContains(":house:").assertContentDescriptionContains("Active")
        for (id in listOf("G4", "C2")) {
            ui.onNodeWithTag("room-$id").assertIsDisplayed()
            ui.onNodeWithTag("room-$id-status", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("room-$id-availability", useUnmergedTree = true).assertDoesNotExist()
        }
        fun change(room: Room) = ui.runOnIdle { screen = screen.copy(inbox = inbox.copy(rooms = listOf(room))) }
        change(sam.copy(memberActive = false))
        assertCornerBadges("room-D1")
        ui.onNodeWithTag("room-D1").assertContentDescriptionContains("Away")
        change(sam.copy(memberActive = null))
        ui.onNodeWithTag("room-D1-availability", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("room-D1-status", useUnmergedTree = true).assertIsDisplayed()
        change(sam.copy(statusEmoji = ""))
        ui.onNodeWithTag("room-D1-status", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("room-D1").assertContentDescriptionContains("Active").performClick()
        ui.runOnIdle { assertEquals(sam.copy(statusEmoji = ""), screen.room) }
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
        ui.onNodeWithTag("profile-presence-auto").assertIsSelected() // Automatic presence can also be away.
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
        ui.onNodeWithText("Heads down", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("profile-status", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("profile")
            .assertContentDescriptionContains("Active").assertContentDescriptionContains(":headphones:")
            .performClick()
        ui.onNodeWithText("Example · Active").assertIsDisplayed()
        ui.onNodeWithTag("edit-status").assertTextContains("Heads down")
        ui.onNodeWithTag("profile-presence-auto").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("profile-presence-away").performClick().assertIsSelected()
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
            screen = screen.copy(sending = false, error = UiError(R.string.error_offline))
        }
        ui.onNodeWithText(ui.activity.getString(R.string.error_offline)).assertIsDisplayed()
        ui.onNodeWithTag("dismiss-error").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.error_offline)).assertDoesNotExist()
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

    @Test fun activeRequiresConfirmationAndSupportsCustomReturnToAuto() {
        show()
        ui.onNodeWithTag("profile").performClick()
        val active = ui.onNodeWithTag("profile-presence-active")
        val warning = ui.activity.getString(R.string.active_warning)
        ui.onNodeWithText(warning).assertDoesNotExist()
        active.performScrollTo().performClick()
        ui.onNodeWithText(warning).assertIsDisplayed()
        ui.onNodeWithTag("active-timer").assertIsOff()
        ui.onNodeWithTag("active-cancel").performClick()
        ui.onNodeWithTag("profile-presence-auto").assertIsSelected()
        ui.runOnIdle { assertTrue(presenceChoices.isEmpty()) }

        active.performClick()
        ui.onNodeWithTag("active-timer").performClick()
        ui.onNodeWithTag("duration-unit").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.status_minutes)).performClick()
        ui.onNodeWithTag("duration").performTextReplacement("0")
        ui.onNodeWithTag("active-confirm").assertIsNotEnabled()
        ui.onNodeWithTag("duration").performTextReplacement("37")
        val earliest = System.currentTimeMillis() + 37 * 60_000L
        ui.onNodeWithTag("active-confirm").performClick()
        active.assertIsSelected()
        ui.onNodeWithTag("active-until").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf(Presence.ACTIVE), presenceChoices)
            assertTrue(requireNotNull(screen.activeUntil) in earliest..(System.currentTimeMillis() + 37 * 60_000L))
        }

        active.performClick()
        ui.onNodeWithTag("active-timer").assertIsOn().performClick()
        ui.onNodeWithTag("active-confirm").performClick()
        ui.onNodeWithTag("active-until").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(screen.keepActive)
            assertEquals(null, screen.activeUntil)
        }
    }

    @Test fun activeSelectionStaysInTheProfileWithoutOverridingTheSlackDot() {
        show(workspace.copy(inbox = workspace.inbox!!.copy(active = false)))
        ui.onNodeWithTag("profile").performClick()
        ui.onNodeWithTag("profile-presence-auto").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("profile-presence-active").performClick()
        ui.onNodeWithTag("active-confirm").performClick()
        ui.onNodeWithTag("profile-presence-active").assertIsSelected()
        ui.onNodeWithTag("profile-presence-auto").assertIsNotSelected()
        ui.onNodeWithText("Example · Away").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()
        ui.onNodeWithTag("profile").assertContentDescriptionContains("Away")
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        ui.onNodeWithTag("alerts").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(ui.activity.getString(R.string.ws_availability)).assertDoesNotExist()
        ui.onNodeWithTag("presence").assertDoesNotExist()
        ui.onNodeWithTag("profile-presence").assertDoesNotExist()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("profile").performClick()
        ui.onNodeWithTag("profile-presence-active").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("profile-presence-auto").performClick().assertIsSelected()
        ui.runOnIdle {
            assertEquals(listOf(Presence.ACTIVE, Presence.AUTO), presenceChoices)
            assertEquals(false, screen.keepActive)
        }
    }

    @Test fun profileSwitchUsesTheSelectedAccountEvenForMatchingEmailAddresses() {
        show()
        for (saved in savedLogins) {
            ui.onNodeWithTag("profile").performClick()
            ui.onNodeWithTag("switch-account").performScrollTo().performClick()
            val row = "profile-account-${saved.id}"
            ui.waitUntil(5_000) { ui.onAllNodesWithTag(row).fetchSemanticsNodes().isNotEmpty() }
            val action = if (saved.hasPassword) R.string.ws_sign_in_saved else R.string.chat_continue_to_slack
            ui.onNodeWithTag(row).assertTextContains(saved.email).assertTextContains(saved.workspace)
                .assertTextContains(ui.activity.getString(action)).performClick()
            ui.onNodeWithTag("profile-confirm-forget").assertDoesNotExist()
            ui.onNodeWithTag("switch-account").assertDoesNotExist()
        }
        ui.runOnIdle {
            assertEquals(savedLogins.map { it.id }, accountChoices)
            assertEquals(0, loginRequests)
            assertEquals(workspace, screen)
        }
    }

    @Test fun profileStillOffersAddAccountWhenSavedLoginsCannotBeRead() {
        accountStoreUnavailable = true
        show()
        ui.onNodeWithTag("profile").performClick()
        ui.onNodeWithTag("switch-account").performScrollTo().performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.login_accounts_unavailable)).assertIsDisplayed()
        ui.onNodeWithTag("profile-add-account").assertTextContains("Add account").performClick()
        ui.runOnIdle {
            assertEquals(1, loginRequests)
            assertTrue(accountChoices.isEmpty())
            assertEquals(workspace, screen)
        }
    }

    @Test fun settingsLinksToTheProfileAndReturnsAfterEditingStatus() {
        show()
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.login_switch_account)).assertDoesNotExist()
        ui.onNodeWithTag("switch-account").assertDoesNotExist()
        ui.onNodeWithTag("logout").assertDoesNotExist()
        ui.onNodeWithTag("account").assertTextContains("Settings").performClick()
        ui.onNodeWithText("Settings").assertIsDisplayed()
        ui.onNodeWithTag("switch-account").assertDoesNotExist()
        ui.onNodeWithTag("logout").assertDoesNotExist()

        ui.onNodeWithTag("settings-profile").performScrollTo().performClick()
        ui.onNodeWithTag("profile-presence-auto").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("switch-account").performScrollTo().assertHasClickAction()
        ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()
        ui.onNodeWithTag("switch-account").assertDoesNotExist()
        ui.onNodeWithTag("settings-profile").performScrollTo().performClick()
        ui.onNodeWithTag("edit-status").performScrollTo().performClick()
        ui.onNodeWithTag("status-text").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("settings-profile").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("dismiss-profile").assertDoesNotExist()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("profile").assertIsDisplayed()
    }

    @Test fun changeAvailabilityAndAlertsAndConfirmSignOut() {
        show()
        ui.onNodeWithTag("profile").performClick()
        ui.onNodeWithTag("profile-presence-auto").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("profile-presence-active").performClick()
        ui.onNodeWithTag("active-confirm").performClick()
        ui.onNodeWithTag("profile-presence-active").assertIsSelected()
        ui.onNodeWithTag("profile-presence-away").performClick().assertIsSelected()
        ui.runOnIdle { assertEquals(Presence.AWAY, screen.inbox!!.presence) }
        ui.onNodeWithTag("profile-presence-auto").performClick().assertIsSelected()
        ui.runOnIdle {
            assertEquals(Presence.AUTO, screen.inbox!!.presence)
            assertEquals(listOf(Presence.ACTIVE, Presence.AWAY, Presence.AUTO), presenceChoices)
        }
        ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        ui.onNodeWithTag("alerts").performScrollTo().assertIsOff().performClick()
        ui.runOnIdle { assertTrue(screen.alerts) }
        ui.onNodeWithTag("settings-profile").performScrollTo().performClick()
        ui.onNodeWithTag("logout").performScrollTo().performClick()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertEquals(workspace.account, screen.account) }
        ui.onNodeWithTag("logout").performScrollTo().performClick()
        ui.onNodeWithTag("confirm-logout").performClick()
        ui.runOnIdle { assertEquals(null, screen.account) }
        ui.onNodeWithTag("login").assertIsDisplayed()
    }

    @Test fun onlyOneDeliveryMethodIsSelectedAndVerifiedFcmSupportsAPrivateTest() {
        show()
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        val cloud = ui.onNodeWithTag("cloud-push")
        val status = ui.onNodeWithTag("cloud-push-state")
        val live = ui.onNodeWithTag("real-time")
        cloud.assertDoesNotExist()
        ui.onNodeWithTag("alerts").performScrollTo().performClick()
        cloud.performScrollTo().assertIsNotSelected().assertTextContains(ui.activity.getString(R.string.ws_push_hint))
        status.assertDoesNotExist()
        ui.runOnIdle { assertTrue(pushChoices.isEmpty()) }
        live.performScrollTo().performClick().assertIsSelected()
        cloud.performScrollTo().performClick().assertIsSelected()
        live.assertIsNotSelected()
        status.performScrollTo().assertTextContains(ui.activity.getString(R.string.ws_push_testing))
        ui.runOnIdle { screen = screen.copy(push = PushState.VERIFIED, keepActive = true) }
        status.assertTextContains(ui.activity.getString(R.string.ws_push_verified))
        ui.onNodeWithText(ui.activity.getString(R.string.ws_push_active)).performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("cloud-push-retry").assertDoesNotExist()
        ui.onNodeWithTag("test-push").performScrollTo().assertIsEnabled().performClick()
        ui.onNodeWithTag("test-push").assertIsNotEnabled()
        ui.onNodeWithTag("test-push-result").performScrollTo().assertTextContains(ui.activity.getString(R.string.delivery_countdown))
        ui.runOnIdle { screen = screen.copy(deliveryTest = DeliveryTest.RECEIVED) }
        ui.onNodeWithTag("test-push-result").assertTextContains(ui.activity.getString(R.string.delivery_received))
        ui.onNodeWithTag("regular-checks").performScrollTo().performClick().assertIsSelected()
        cloud.assertIsNotSelected()
        ui.onNodeWithTag("test-push").assertDoesNotExist()
        status.assertDoesNotExist()
        live.assertIsEnabled()
        ui.onNodeWithTag("alerts").performScrollTo().assertIsOn().performClick()
        cloud.assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(true, false), pushChoices) }
    }

    @Test fun cloudMessagingFailuresExplainPollingFallbackAndAllowRetryOrCancellation() {
        show(workspace.copy(alerts = true))
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        val cloud = ui.onNodeWithTag("cloud-push")
        cloud.performScrollTo().performClick()
        for ((failure, reason) in listOf(
            PushState.UNAVAILABLE to R.string.ws_push_unavailable,
            PushState.REGISTRATION_FAILED to R.string.ws_push_registration_failed,
            PushState.SLACK_REJECTED to R.string.ws_push_slack_rejected,
            PushState.TIMEOUT to R.string.ws_push_timeout,
            PushState.FAILED to R.string.ws_push_failed,
        )) {
            ui.runOnIdle { screen = screen.copy(push = failure) }
            val fallback = ui.activity.getString(R.string.ws_push_fallback, ui.activity.getString(reason))
            ui.onNodeWithTag("cloud-push-state").performScrollTo().assertTextContains(fallback)
            cloud.assertIsNotSelected()
            ui.onNodeWithTag("alerts").assertIsOn()
            ui.onNodeWithTag("real-time").assertIsEnabled()
            ui.onNodeWithTag("cloud-push-retry").performScrollTo().performClick()
            cloud.assertIsSelected()
            ui.onNodeWithTag("cloud-push-retry").assertDoesNotExist()
        }
        ui.onNodeWithTag("regular-checks").performScrollTo().performClick().assertIsSelected()
        ui.onNodeWithTag("cloud-push-state").assertDoesNotExist()
        ui.runOnIdle { assertEquals(List(6) { true } + false, pushChoices) }
    }

    @Test fun unsupportedWebSessionKeepsListenerAndDoesNotSuggestRetry() {
        show(workspace.copy(alerts = true, push = PushState.SESSION_UNSUPPORTED))
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        val message = ui.activity.getString(R.string.ws_push_fallback, ui.activity.getString(R.string.ws_push_session))
        ui.onNodeWithTag("cloud-push-state").performScrollTo().assertTextContains(message)
        ui.onNodeWithTag("cloud-push-retry").assertDoesNotExist()
        ui.onNodeWithTag("cloud-push").assertIsNotSelected()
        ui.onNodeWithTag("alerts").assertIsOn()
        ui.onNodeWithTag("real-time").assertIsEnabled()
    }

    @Test fun realTimeSettingsShowConnectionStateOnlyWhenEnabled() {
        show()
        ui.onNodeWithTag("more").performClick()
        ui.onNodeWithTag("account").performClick()
        ui.onNodeWithTag("connection-state").assertDoesNotExist()
        ui.onNodeWithTag("alerts").performScrollTo().performClick()
        ui.onNodeWithTag("real-time").performScrollTo().assertIsNotSelected().performClick()
        ui.onNodeWithTag("connection-state").performScrollTo().assertTextContains("Connecting to Slack…")
        ui.runOnIdle { screen = screen.copy(connected = true) }
        ui.onNodeWithTag("connection-state").assertTextContains("Connected to Slack")
        ui.onNodeWithTag("warn-on-disconnect").performScrollTo().assertIsOff().performClick().assertIsOn()
        ui.onNodeWithTag("real-time").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("regular-checks").performScrollTo().performClick()
        ui.onNodeWithTag("connection-state").assertDoesNotExist()
    }

    @Test fun loadingWorkspaceSuggestionsNeverReplacesAPartiallyEditedStatus() {
        show(workspace.copy(loadingPresets = true))
        openStatus()
        ui.onNodeWithTag("preset-calendar").assertDoesNotExist()
        ui.onNodeWithTag("status-text").performTextReplacement("Planning next week")
        ui.runOnIdle {
            screen = screen.copy(loadingPresets = false, statusPresets = listOf(
                StatusPreset("On a site visit", ":office:", 3600),
                StatusPreset("Visiting another desk", ":office:", 0),
            ))
        }
        ui.onNodeWithTag("workspace-preset-0").performScrollTo().assertTextContains("On a site visit")
        ui.onNodeWithTag("workspace-preset-1").performScrollTo().assertTextContains("Visiting another desk")
        ui.onNodeWithTag("preset-house").assertDoesNotExist()
        ui.onNodeWithTag("status-text").assertTextContains("Planning next week")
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
        ui.onNodeWithTag("profile-status", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("profile").performClick()
        ui.onNodeWithTag("edit-status").performScrollTo().assertTextContains("Set a status")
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
        ui.runOnIdle { screen = screen.copy(error = UiError(R.string.error_invalid_status), savingStatus = false) }
        ui.onNodeWithText(ui.activity.getString(R.string.error_invalid_status)).assertIsDisplayed()
        ui.onNodeWithTag("status-text").assertTextContains("Writing")
        ui.onNodeWithTag("save-status").assertIsEnabled()
    }
}
