package io.github.tvk.fossslack

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

private val dm = Room("D1", "Lin", direct = true)
private val channel = Room("C1", "design", direct = false)
private fun row(ts: String, mine: Boolean = false, mention: Boolean = false) =
    Message(ts, if (mine) "Me" else "Lin", "Message $ts", mine, mention)

private class FakeSlack(val userId: String = "U1") : Slack {
    var rooms = listOf(dm, channel)
    var mode = Presence.AUTO
    var checks = 0
    var accountGate: CompletableDeferred<Unit>? = null
    var sendGate: CompletableDeferred<Unit>? = null
    var historyGate: CompletableDeferred<Unit>? = null
    var inboxFailure: SlackError? = null
    var sendFailure: SlackError? = null
    val historyFailures = mutableMapOf<String, SlackError>()
    val rows = mutableMapOf<String, List<Message>>()
    val requests = mutableListOf<Pair<String, String?>>()
    val sends = mutableListOf<Pair<String, String>>()
    val opened = mutableListOf<String>()
    val marks = mutableListOf<Pair<String, String>>()
    val modes = mutableListOf<Presence>()

    override suspend fun account(): Account {
        accountGate?.await()
        return Account("Field", "T1", "Me", userId)
    }

    override suspend fun inbox(): Inbox {
        checks++
        inboxFailure?.let { throw it }
        return Inbox(rooms, mode, mode == Presence.AUTO, listOf(Contact("U2", dm.title)))
    }

    override suspend fun openDirect(userId: String): Room {
        opened.add(userId)
        rooms = (rooms + dm).distinctBy(Room::id)
        return dm
    }

    override suspend fun history(roomId: String, after: String?): List<Message> {
        requests.add(roomId to after)
        historyGate?.await()
        historyFailures[roomId]?.let { throw it }
        // A server page can overlap its lower bound. Consumers must deduplicate exact timestamps.
        return rows[roomId].orEmpty().filter { after == null || it.id.toBigDecimal() >= after.toBigDecimal() }
    }

    override suspend fun send(roomId: String, text: String) {
        sends.add(roomId to text)
        sendGate?.await()
        sendFailure?.let { throw it }
        rows[roomId] = rows[roomId].orEmpty() + Message("101.00000${sends.size}", "Me", text, mine = true)
    }

    override suspend fun mark(roomId: String, timestamp: String) {
        marks.add(roomId to timestamp)
    }

    override suspend fun presence(value: Presence) {
        mode = value
        modes.add(value)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerTest {
    private class Fixture(scope: TestScope) {
        val slack = FakeSlack()
        val notifications = mutableListOf<Pair<String, Message>>()
        val alertPrefs = mutableListOf<Boolean>()
        val dismissed = mutableListOf<String>()
        var clears = 0
        val app = Controller(
            scope = scope.backgroundScope,
            post = { room, msg -> notifications.add(room.id to msg) },
            clear = { clears++ },
            rememberAlerts = alertPrefs::add,
            clearAlert = dismissed::add,
            clock = { 100_000L + scope.testScheduler.currentTime },
        )
        val screen get() = app.state.value

        fun start(alerts: Boolean = false) {
            app.foreground(true)
            app.restore(slack, alerts)
        }
    }

    private fun TestScope.tick(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    @Test fun signedOutHasNoPollingOrAlertSideEffects() = runTest {
        val f = Fixture(this)
        f.app.restore(null, alerts = true)
        f.app.foreground(true)
        f.app.enableAlerts()
        f.app.serviceRunning(true)
        f.app.refresh()
        f.app.open(dm)
        f.app.send()
        tick(60_000)
        assertEquals(Screen(checkingLogin = false), f.screen)
        assertTrue(f.alertPrefs.isEmpty())
        assertTrue(f.notifications.isEmpty())
    }

    @Test fun firstMessageRequiresCurrentContactAndReopeningDoesNotDuplicateRoom() = runTest {
        val f = Fixture(this)
        f.slack.rooms = emptyList()
        f.start()
        runCurrent()
        f.app.startDirect(Contact("U3", dm.title))
        runCurrent()
        assertTrue(f.slack.opened.isEmpty())
        val contact = f.screen.inbox!!.contacts.single()
        f.app.startDirect(contact)
        runCurrent()
        assertEquals(listOf(contact.id), f.slack.opened)
        assertEquals(dm, f.screen.room)
        assertFalse(f.screen.loading)
        f.app.draft("Hello")
        f.app.send()
        runCurrent()
        assertEquals(listOf(dm.id to "Hello"), f.slack.sends)
        f.app.back()
        runCurrent()
        f.app.startDirect(contact)
        runCurrent()
        assertEquals(dm.id, f.screen.inbox!!.rooms.single().id)
        assertEquals("Hello", f.screen.messages.single().text)
    }

    @Test fun openMarkAndAppendDeduplicateOverlappingPagesAndBoundMemory() = runTest {
        val f = Fixture(this)
        f.slack.rooms = listOf(dm.copy(unread = 2))
        f.slack.rows[dm.id] = listOf(row("1.0"), row("2.0"))
        f.start()
        runCurrent()
        f.app.open(dm)
        runCurrent()
        assertEquals(listOf(dm.id), f.dismissed)
        assertEquals(0, f.screen.inbox!!.rooms.single().unread)
        assertEquals("2.0", f.screen.inbox!!.rooms.single().lastRead)
        assertEquals(listOf(dm.id to "2.0"), f.slack.marks)
        f.app.refresh()
        runCurrent()
        assertEquals(2, f.screen.messages.size)
        assertEquals(dm.id to "2.0", f.slack.requests.last())
        assertEquals(1, f.slack.marks.size)
        f.slack.rows[dm.id] = (2..502).map { row("$it.0") }
        tick(5_000)
        assertEquals(500, f.screen.messages.size)
        assertEquals("3.0", f.screen.messages.first().id)
        assertEquals("502.0", f.screen.messages.last().id)
        assertEquals(dm.id to "502.0", f.slack.marks.last())
    }

    @Test fun postingThrottlesDoubleTapsAndPreservesFailedDraftWithoutAutomaticResend() = runTest {
        val f = Fixture(this)
        f.start()
        runCurrent()
        f.app.open(dm)
        runCurrent()
        f.app.draft(" \n")
        f.app.send()
        assertFalse(f.screen.sending)
        f.app.draft("ok")
        f.slack.sendFailure = SlackError("offline")
        f.app.send()
        f.app.send()
        f.app.draft("ignored while sending")
        assertTrue(f.screen.sending)
        runCurrent()
        assertFalse(f.screen.sending)
        assertEquals("ok", f.screen.draft)
        assertTrue(f.screen.error.orEmpty().contains("connection"))
        tick(30_000)
        assertEquals(listOf(dm.id to "ok"), f.slack.sends)
        f.slack.sendFailure = null
        f.app.send()
        runCurrent()
        assertEquals(2, f.slack.sends.size)
        assertEquals("ok", f.screen.messages.single().text)
        assertEquals("", f.screen.draft)
        assertFalse(f.screen.sending)
        assertNull(f.screen.error)
    }

    @Test fun navigationKeepsDraftAndSendingStateLocalToEachRoom() = runTest {
        val f = Fixture(this)
        f.start()
        runCurrent()
        f.app.open(dm)
        runCurrent()
        f.app.draft("DM text")
        val gate = CompletableDeferred<Unit>()
        f.slack.sendGate = gate
        f.app.send()
        runCurrent()
        f.app.back()
        f.app.open(channel)
        f.app.draft("channel text")
        runCurrent()
        assertFalse(f.screen.sending)
        gate.complete(Unit)
        runCurrent()
        assertEquals(channel.id, f.screen.room?.id)
        assertEquals("channel text", f.screen.draft)
        assertTrue(f.screen.messages.isEmpty())
        f.app.open(dm)
        runCurrent()
        assertEquals("", f.screen.draft)
        assertEquals("DM text", f.screen.messages.single().text)
        f.app.open(channel)
        runCurrent()
        assertEquals("channel text", f.screen.draft)
    }

    @Test fun pendingReadCannotPopulateAnotherConversationOrMarkTheOldOne() = runTest {
        val f = Fixture(this)
        f.start()
        runCurrent()
        f.slack.rows[dm.id] = listOf(row("1.0"))
        f.slack.rows[channel.id] = listOf(row("2.0"))
        val gate = CompletableDeferred<Unit>()
        f.slack.historyGate = gate
        f.app.open(dm)
        runCurrent()
        f.app.open(channel)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("2.0"), f.screen.messages.map { it.id })
        assertEquals(listOf(channel.id to "2.0"), f.slack.marks)
    }

    @Test fun presenceWritesRefreshAndShowTheActualServerState() = runTest {
        val f = Fixture(this)
        f.start()
        runCurrent()
        f.app.setPresence(Presence.AWAY)
        runCurrent()
        assertEquals(Presence.AWAY, f.screen.inbox!!.presence)
        assertFalse(f.screen.inbox!!.active)
        f.app.setPresence(Presence.AUTO)
        runCurrent()
        assertEquals(listOf(Presence.AWAY, Presence.AUTO), f.slack.modes)
        assertTrue(f.screen.inbox!!.active)
    }

    @Test fun pollingPausesWithoutForegroundOrServiceAndRestartsOnlyOnce() = runTest {
        val f = Fixture(this)
        f.start()
        runCurrent()
        assertEquals(1, f.slack.checks)
        f.app.foreground(false)
        tick(60_000)
        assertEquals(1, f.slack.checks)
        f.app.foreground(true)
        f.app.foreground(true)
        runCurrent()
        tick(15_000)
        assertEquals(3, f.slack.checks)
        f.app.enableAlerts()
        f.app.enableAlerts()
        f.app.serviceRunning(true)
        f.app.foreground(false)
        runCurrent()
        val prior = f.slack.checks
        tick(30_000)
        assertEquals(prior + 2, f.slack.checks)
        f.app.disableAlerts()
        tick(60_000)
        assertEquals(prior + 2, f.slack.checks)
        assertEquals(listOf(true, false), f.alertPrefs)
    }

    @Test fun backgroundCatchUpSurvivesOfflineAndDoesNotAlertAgainOrMarkAsRead() = runTest {
        val f = Fixture(this)
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "99.9"))
        f.start(alerts = true)
        f.app.serviceRunning(true)
        runCurrent()
        assertTrue(f.slack.requests.isEmpty())
        f.app.open(dm)
        runCurrent()
        f.app.foreground(false)
        f.slack.inboxFailure = SlackError("offline")
        runCurrent()
        assertNotNull(f.screen.error)
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "101.2"))
        f.slack.rows[dm.id] = listOf(row("99.9"), row("101.1"), row("101.2"))
        f.slack.inboxFailure = null
        tick(15_000)
        assertNull(f.screen.error)
        assertEquals(listOf(dm.id to row("101.2")), f.notifications)
        assertTrue(f.slack.marks.isEmpty())
        val budget = f.slack.requests.size
        tick(30_000)
        assertEquals(budget, f.slack.requests.size)
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "102.2"))
        f.slack.rows[dm.id] = listOf(row("101.2"), row("102.2"))
        tick(15_000)
        assertEquals(dm.id to "101.2", f.slack.requests.last())
        assertEquals(listOf("101.2", "102.2"), f.notifications.map { it.second.id })
        f.app.foreground(true)
        runCurrent()
        assertEquals(listOf(dm.id to "102.2"), f.slack.marks)
        assertEquals(2, f.notifications.size)
    }

    @Test fun disablingDuringBackgroundFetchSuppressesLateMessageAndReenablingIgnoresBacklog() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.slack.historyGate = gate
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "100.001"))
        f.slack.rows[dm.id] = listOf(row("100.001"))
        f.start(alerts = true)
        f.app.serviceRunning(true)
        f.app.foreground(false)
        runCurrent()
        assertEquals(1, f.slack.requests.size)
        f.app.disableAlerts()
        gate.complete(Unit)
        tick(60_000)
        f.app.enableAlerts()
        runCurrent()
        assertTrue(f.notifications.isEmpty())
        assertEquals(1, f.slack.requests.size)
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "161.001"))
        f.slack.rows[dm.id] = listOf(row("100.001"), row("161.001"))
        tick(15_000)
        assertEquals(listOf(dm.id to row("161.001")), f.notifications)
    }

    @Test fun notificationTapDuringRestoreWaitsForMembershipAndOpensOnce() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.slack.accountGate = gate
        f.start()
        runCurrent()
        f.app.fromNotification(dm.id)
        assertTrue(f.screen.checkingLogin)
        assertNull(f.screen.room)
        gate.complete(Unit)
        runCurrent()
        assertEquals(dm.id, f.screen.room?.id)
        f.app.back()
        runCurrent()
        assertNull(f.screen.room)
        f.app.fromNotification("D_MISSING")
        f.app.refresh()
        runCurrent()
        assertNull(f.screen.room)
        assertEquals(listOf(dm.id), f.dismissed)
    }

    @Test fun retryAfterIsHonoredEvenAfterManualRefresh() = runTest {
        val f = Fixture(this)
        f.slack.inboxFailure = SlackError("ratelimited", 44)
        f.start()
        runCurrent()
        assertNotNull(f.screen.error)
        f.slack.inboxFailure = null
        f.app.refresh()
        tick(43_999)
        assertEquals(1, f.slack.checks)
        tick(1)
        assertEquals(2, f.slack.checks)
        assertNotNull(f.screen.inbox)
        assertNull(f.screen.error)
    }

    @Test fun revokedSessionClearsPrivateStateAndStopsBackgroundChecks() = runTest {
        val f = Fixture(this)
        f.start(alerts = true)
        f.app.serviceRunning(true)
        runCurrent()
        f.app.open(dm)
        f.app.draft("private")
        runCurrent()
        f.slack.sendFailure = SlackError("invalid_auth")
        f.app.send()
        runCurrent()
        val before = f.slack.checks
        tick(60_000)
        assertEquals(before, f.slack.checks)
        assertEquals(1, f.clears)
        assertNull(f.screen.account)
        assertNull(f.screen.room)
        assertFalse(f.screen.alerts)
        assertFalse(f.screen.sending)
        assertEquals("", f.screen.draft)
        assertTrue(f.screen.error.orEmpty().contains("sign in again"))
    }

    @Test fun logoutCancelsDelayedLoginAndSendAcrossAccountChanges() = runTest {
        val f = Fixture(this)
        val login = CompletableDeferred<Unit>()
        f.slack.accountGate = login
        f.start()
        runCurrent()
        f.app.logout()
        login.complete(Unit)
        runCurrent()
        assertNull(f.screen.account)
        f.start()
        runCurrent()
        f.app.open(dm)
        runCurrent()
        f.app.draft("private")
        val sending = CompletableDeferred<Unit>()
        f.slack.sendGate = sending
        f.app.send()
        runCurrent()
        f.app.logout()
        val other = FakeSlack("U2")
        f.app.restore(other)
        runCurrent()
        f.app.open(dm)
        f.app.draft("new account")
        sending.complete(Unit)
        runCurrent()
        assertEquals("U2", f.screen.account?.userId)
        assertEquals("new account", f.screen.draft)
        assertFalse(f.screen.sending)
        assertTrue(f.screen.messages.isEmpty())
        assertNull(f.screen.error)
    }
}

class AlertsTest {
    @Test fun processRestartCatchesUpWithoutReplayingDeliveredAlerts() = runTest {
        val records = mutableMapOf<String, String>()
        fun restart() = Alerts("10.0", load = { records[it] }, save = { id, ts -> records[id] = ts })
        val slack = FakeSlack()
        val out = mutableListOf<String>()
        suspend fun runPoll(ts: String) {
            slack.rows[dm.id] = listOf(row(ts))
            restart().poll(listOf(dm.copy(unread = 1, latest = ts)), slack, { null }) { _, msg -> out.add(msg.id) }
        }
        runPoll("9.0")
        runPoll("11.1")
        runPoll("11.1")
        runPoll("11.2")
        assertEquals(listOf("11.1", "11.2"), out)
        assertEquals(listOf(dm.id to "10.0", dm.id to "11.1"), slack.requests)
    }

    @Test fun filtersSelfBacklogReadChannelsAndNonmentionsAndCoalescesPerRoom() = runTest {
        val slack = FakeSlack()
        val alerts = Alerts("10.0")
        val rooms = listOf(
            dm.copy(unread = 5, latest = "12", lastRead = "10.1"),
            channel.copy(unread = 4, mentions = 1, latest = "13"),
            Room("C2", "no mentions", false, unread = 2),
            Room("C3", "unknown", false, unread = 3, mentionsKnown = false),
            Room("C4", "read", false, unread = 0, mentions = 1),
            Room("D2", "old", true, unread = 1, latest = "9.9999"),
        )
        slack.rows[dm.id] = listOf(row("10.1"), row("11"), row("11.1"), row("12", mine = true))
        slack.rows[channel.id] = listOf(row("10.1"), row("12.1", mention = true), row("13"))
        slack.rows["C3"] = listOf(row("10.3"), row("11", mine = true, mention = true))
        val seen = mutableListOf<Pair<String, String>>()
        alerts.poll(rooms, slack, { null }) { room, msg -> seen.add(room.id to msg.id) }
        assertEquals(listOf(dm.id to "11.1", channel.id to "12.1"), seen)
        assertEquals(listOf(dm.id to "10.1", channel.id to "10.0", "C3" to "10.0"), slack.requests)
        alerts.poll(rooms, slack, { null }) { _, _ -> fail("Duplicate notification") }
        assertEquals("C3" to "11", slack.requests.last())
    }

    @Test fun visibleRoomAndLocalReadWatermarkSuppressOlderNotifications() = runTest {
        val slack = FakeSlack()
        val alerts = Alerts("9.0")
        val rooms = listOf(dm.copy(unread = 1))
        slack.rows[dm.id] = listOf(row("10.000001"))
        alerts.poll(rooms, slack, { dm.id }) { _, _ -> fail("Visible room") }
        alerts.read(dm.id, "11.000002")
        alerts.read(dm.id, "10.1")
        slack.rows[dm.id] = listOf(row("11.000002"), row("11.000003"))
        val seen = mutableListOf<Message>()
        alerts.poll(rooms, slack, { null }) { _, msg -> seen.add(msg) }
        assertEquals(dm.id to "11.000002", slack.requests.last())
        assertEquals(listOf(row("11.000003")), seen)
    }

    @Test fun partialFailureRetriesMissedActivityWithoutRepostingSuccessfulRoom() = runTest {
        val slack = FakeSlack()
        val alerts = Alerts("10.0")
        val rooms = listOf(dm.copy(unread = 1, latest = "11"), channel.copy(unread = 1, mentions = 1, latest = "12"))
        slack.rows[dm.id] = listOf(row("11"))
        slack.rows[channel.id] = listOf(row("12", mention = true))
        slack.historyFailures[channel.id] = SlackError("offline")
        val seen = mutableListOf<String>()
        suspend fun check() = alerts.poll(rooms, slack, { null }) { room, _ -> seen.add(room.id) }
        try {
            check()
            fail("Expected connection failure")
        } catch (e: SlackError) {
            assertEquals("offline", e.code)
        }
        assertEquals(listOf(dm.id), seen)
        slack.historyFailures.clear()
        check()
        check()
        assertEquals(listOf(dm.id, channel.id), seen)
        assertEquals(listOf(dm.id, channel.id, channel.id), slack.requests.map { it.first })
    }

    @Test fun rotationLimitsPerTickRequestsAndIgnoresMissingRoomsWithoutStarvation() = runTest {
        val slack = FakeSlack()
        val alerts = Alerts("1.0")
        val rooms = (1..10).map { Room("D$it", "name", true, unread = 1) }
        slack.historyFailures["D1"] = SlackError("channel_not_found")
        slack.historyFailures["D2"] = SlackError("not_in_channel")
        rooms.forEach { slack.rows[it.id] = listOf(row("2.0")) }
        val seen = mutableListOf<String>()
        repeat(3) {
            val before = slack.requests.size
            alerts.poll(rooms, slack, { null }) { room, _ -> seen.add(room.id) }
            assertEquals(4, slack.requests.size - before)
        }
        assertEquals((3..10).map { "D$it" }, seen)
    }
}
