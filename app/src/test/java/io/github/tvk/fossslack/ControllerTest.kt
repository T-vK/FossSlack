package io.github.tvk.fossslack

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

private val dm = Room("D1", "Lin", direct = true)
private val channel = Room("C1", "design", direct = false)
private fun row(ts: String, mine: Boolean = false, mention: Boolean = false) =
    Message(ts, if (mine) "Me" else "Lin", "Message $ts", mine, mention)

private class FakePresence : PresenceConnection {
    override val changes = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val connected = MutableStateFlow(false)
    override val selfPresence = MutableStateFlow<Boolean?>(null)
    override val memberPresence = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    var members = emptySet<String>()
    override fun observeMembers(userIds: Set<String>) { members = userIds }
    var observedUser: String? = null
    override fun observeSelf(userId: String) { observedUser = userId }
    override val events = MutableSharedFlow<JsonObject>(extraBufferCapacity = 8)
    var visible = true
    var networks = 0
    override fun foreground(visible: Boolean) { this.visible = visible }
    override fun networkChanged() { networks++ }
    val hellos = mutableListOf<() -> Unit>()
    var stops = 0
    var interactions = 0
    var activeEnabled = false
    override fun keepActive(enabled: Boolean) { activeEnabled = enabled }
    var focusReports = 0
    override fun reportFocus() { focusReports++ }
    var disconnect = false

    override suspend fun connect(onConnected: () -> Unit) {
        hellos.add(onConnected)
        try {
            if (disconnect) throw IOException("Socket offline")
            awaitCancellation()
        } finally {
            stops++
        }
    }

    override fun userInteraction() { interactions++ }
}

private class FakeSlack(val userId: String = "U1") : Slack {
    var rooms = listOf(dm, channel)
    var mode = Presence.AUTO
    var accountChecks = 0
    var checks = 0
    override var connection: PresenceConnection? = null
    var serverActive = true
    var presenceReads = 0
    var presenceGate: CompletableDeferred<Unit>? = null
    var accountGate: CompletableDeferred<Unit>? = null
    var sendGate: CompletableDeferred<Unit>? = null
    val summaries = mutableMapOf<String, Room>()
    val previewCalls = mutableListOf<String>()
    var previewGate: CompletableDeferred<Unit>? = null
    var inboxGate: CompletableDeferred<Unit>? = null

    override suspend fun preview(roomId: String): Room? {
        previewCalls.add(roomId)
        previewGate?.await()
        return summaries[roomId]
    }

    override fun liveMessage(row: JsonObject, me: String) = row(row.getValue("ts").jsonPrimitive.content,
        mine = row["user"]?.jsonPrimitive?.content == me,
        mention = row["text"]?.jsonPrimitive?.content == "@me")
    var historyGate: CompletableDeferred<Unit>? = null
    var inboxFailure: SlackError? = null
    var sendFailure: SlackError? = null
    val historyFailures = mutableMapOf<String, SlackError>()
    val rows = mutableMapOf<String, List<Message>>()
    val threads = mutableMapOf<String, List<Message>>()
    val threadRequests = mutableListOf<Triple<String, String, String?>>()
    val sentThreads = mutableListOf<String?>()
    val requests = mutableListOf<Pair<String, String?>>()
    val sends = mutableListOf<Pair<String, String>>()
    val opened = mutableListOf<String>()
    val marks = mutableListOf<Pair<String, String>>()
    val modes = mutableListOf<Presence>()

    override suspend fun account(): Account {
        accountChecks++
        accountGate?.await()
        accountFailure?.let { throw it }
        return Account("Field", "T1", "Me", userId)
    }

    var accountFailure: SlackError? = null
    var forcedPresenceReads = 0
    override suspend fun inbox(forcePresence: Boolean): Inbox {
        if (forcePresence) forcedPresenceReads++
        checks++
        inboxGate?.await()
        inboxFailure?.let { throw it }
        return Inbox(rooms, mode, serverActive && mode == Presence.AUTO, listOf(Contact("U2", dm.title)))
    }

    override suspend fun refreshPresence(): PresenceStatus {
        presenceReads++
        presenceGate?.await()
        return PresenceStatus(mode, serverActive && mode == Presence.AUTO)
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

    override suspend fun replies(roomId: String, threadTs: String, after: String?): List<Message> {
        threadRequests.add(Triple(roomId, threadTs, after))
        historyGate?.await()
        return threads[threadTs].orEmpty().filter {
            it.id == threadTs || after == null || it.id.toBigDecimal() >= after.toBigDecimal()
        }
    }

    override suspend fun send(roomId: String, text: String, threadTs: String?) {
        sends.add(roomId to text)
        sentThreads.add(threadTs)
        sendGate?.await()
        sendFailure?.let { throw it }
        val message = Message("101.00000${sends.size}", "Me", text, mine = true, threadTs = threadTs)
        if (threadTs == null) rows[roomId] = rows[roomId].orEmpty() + message
        else threads[threadTs] = threads[threadTs].orEmpty() + message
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
        val saved = mutableSetOf<Pair<String, String>>()
        val savedOrder = mutableMapOf<String, List<String>>()
        val savedPrefs = mutableMapOf<Pair<String, String>, RoomPreference>()
        var liveSetting = false
        var activeSetting = false
        var savedDeadline: Long? = null
        var clears = 0
        val app = Controller(
            scope = scope.backgroundScope,
            post = { room, msg -> notifications.add(room.id to msg) },
            clear = { clears++ },
            rememberAlerts = alertPrefs::add,
            clearAlert = dismissed::add,
            rememberRealTime = { liveSetting = it },
            rememberActive = { enabled, until -> activeSetting = enabled; savedDeadline = until },
            isFavorite = { a, id -> a.userId to id in saved },
            rememberFavorite = { a, id, add -> if (add) saved.add(a.userId to id) else saved.remove(a.userId to id) },
            loadFavoriteOrder = { a, ids -> savedOrder[a.userId].orEmpty().filter { it in ids } },
            rememberFavoriteOrder = { a, order -> savedOrder[a.userId] = order },
            archive = Archive({ a, id -> savedPrefs[a.userId to id] ?: RoomPreference() },
                { a, id, pref -> savedPrefs[a.userId to id] = pref }),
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

    @Test fun typingPulsesExpirePerUserAndNeverCountAsMessages() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start(alerts = true)
        runCurrent()
        socket.connected.value = true
        fun pulse(user: String, room: String = "C1", thread: String? = null) {
            socket.events.tryEmit(buildJsonObject {
                put("type", "user_typing")
                put("channel", room)
                put("user", user)
                thread?.let { put("thread_ts", it) }
            })
            runCurrent()
        }
        val count = f.slack.checks
        pulse("U1")
        pulse("U2", "C9")
        assertTrue(f.screen.typing.isEmpty())
        pulse("U2")
        pulse("U3")
        pulse("U4", thread = "10.1")
        assertEquals(3, f.screen.typing.size)
        assertEquals(count, f.slack.checks)
        assertTrue(f.notifications.isEmpty())
        assertTrue(f.slack.requests.isEmpty())
        tick(4000)
        pulse("U2")
        tick(2001)
        assertEquals(setOf(Typist("C1", "U2")), f.screen.typing)
        socket.events.emit(buildJsonObject {
            put("type", "message"); put("user", "U2"); put("channel", "C1"); put("ts", "2.0")
        })
        runCurrent()
        assertTrue(f.screen.typing.isEmpty())
        pulse("U2")
        socket.connected.value = false
        runCurrent()
        assertTrue(f.screen.typing.isEmpty())
        socket.connected.value = true
        pulse("U2", "D1")
        assertEquals(1, f.screen.typing.size)
        f.app.foreground(false)
        assertTrue(f.screen.typing.isEmpty())
        f.app.foreground(true)
        runCurrent()
        pulse("U3")
        f.app.restore(null)
        tick(7000)
        assertTrue(f.screen.typing.isEmpty())
    }

    @Test fun subscribeToRecentDmPartnersOnlyInForegroundAndForgetPresenceOnDisconnect() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.rooms = listOf(channel, dm.copy(memberId = "U1")) + (2..105).map {
            dm.copy(id = "D$it", memberId = "U$it", latest = "$it")
        }
        f.start()
        runCurrent()
        assertEquals((6..105).map { "U$it" }.toSet(), socket.members)
        socket.connected.value = true
        socket.memberPresence.value = mapOf("U105" to true, "U104" to false)
        runCurrent()
        fun partner() = f.screen.inbox!!.rooms.last().memberActive
        assertEquals(true, partner())
        assertEquals(false, f.screen.inbox!!.rooms.dropLast(1).last().memberActive)
        assertNull(f.screen.inbox!!.rooms.first().memberActive)
        socket.connected.value = false
        runCurrent()
        assertNull(partner())
        f.app.foreground(false)
        assertTrue(socket.members.isEmpty())
    }

    @Test fun incomingAlertsWaitForRoomMuteSettingsDuringSignIn() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        val gate = CompletableDeferred<Unit>()
        f.slack.inboxGate = gate
        f.slack.rooms = listOf(dm.copy(slackNotifyMode = NotifyMode.MUTED), channel)
        f.start(alerts = true)
        f.app.realTime(true)
        runCurrent()
        for (room in f.slack.rooms) socket.events.emit(buildJsonObject {
            put("channel", room.id); put("ts", "101.0"); put("user", "U2"); put("text", "@me")
        })
        runCurrent()
        assertTrue(f.notifications.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(channel.id), f.notifications.map { it.first })
    }

    @Test fun localMuteSuppressesLiveAndPolledAlertsAndReturningToSlackSkipsMutedBacklog() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start(alerts = true)
        f.app.realTime(true)
        runCurrent()
        f.app.setNotifyMode(dm, NotifyMode.MUTED)
        socket.events.emit(buildJsonObject { put("channel", dm.id); put("ts", "101.0"); put("user","U2") })
        runCurrent()
        f.slack.rooms = listOf(dm.copy(unread = 2, latest = "102"))
        f.slack.rows[dm.id] = listOf(row("101.0"), row("102"))
        f.app.refresh()
        runCurrent()
        assertTrue(f.slack.requests.isEmpty())
        assertNull(f.screen.inbox!!.rooms.single().regular())
        f.app.setNotifyMode(dm, null)
        f.app.refresh()
        runCurrent()
        assertTrue(f.notifications.isEmpty())
        socket.events.emit(buildJsonObject { put("channel", dm.id); put("ts", "104.0"); put("user","U2") })
        runCurrent()
        assertEquals(listOf(dm.id to row("104.0")), f.notifications)
    }

    @Test fun mentionsOnlyTracksTheLastPingAcrossOrdinaryTrafficReadAndRestart() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.rooms = listOf(channel.copy(latest = "90"))
        f.start()
        runCurrent()
        f.app.setNotifyMode(channel, NotifyMode.MENTIONS)
        fun raw() = f.screen.inbox!!.rooms.single()
        fun home() = raw().regular()!!
        suspend fun deliver(ts: String, text: String) {
            socket.events.emit(buildJsonObject {
                put("channel", channel.id); put("ts", ts); put("user", "U2"); put("text", text)
            })
            runCurrent()
        }
        deliver("101", "hello")
        assertEquals(0, home().unread)
        assertEquals("90", home().latest)
        deliver("102.000002", "@me")
        deliver("102.000002", "@me")
        deliver("103", "other")
        assertEquals(1, home().unread)
        assertEquals(3, raw().unread)
        assertEquals("103", raw().latest)
        assertEquals("102.000002", home().latest)
        f.slack.rooms = listOf(channel.copy(latest = "104", mentions = 1, unread = 4))
        f.start()
        runCurrent()
        assertEquals("102.000002", home().latest)
        f.slack.rows[channel.id] = listOf(row("104"))
        f.app.open(raw())
        runCurrent()
        assertEquals(0, home().unread)
        assertEquals("102.000002", home().latest)
        f.app.restore(FakeSlack("U3").also { it.rooms = f.slack.rooms })
        runCurrent()
        assertEquals(NotifyMode.ALL, raw().notifyMode)
    }

    @Test fun foregroundMessagesRefreshImmediatelyAndBackgroundDropsEvents() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start()
        runCurrent()
        f.app.open(dm)
        runCurrent()
        val checks = f.slack.checks
        val now = testScheduler.currentTime
        f.slack.rows[dm.id] = listOf(row("101.0"))
        socket.changes.emit(dm.id)
        runCurrent()
        assertEquals(now, testScheduler.currentTime)
        assertEquals(f.slack.rows[dm.id], f.screen.messages)
        assertEquals(checks, f.slack.checks)
        socket.changes.emit(channel.id)
        runCurrent()
        assertEquals(checks + 1, f.slack.checks)
        f.app.foreground(false)
        runCurrent()
        val before = f.slack.requests.size
        socket.changes.emit(dm.id)
        runCurrent()
        assertEquals(before, f.slack.requests.size)
        assertEquals(0, socket.changes.subscriptionCount.value)
    }

    @Test fun previewsLoadWithoutMarkingAndManualRefreshStartsImmediately() = runTest {
        val f = Fixture(this)
        f.slack.summaries[dm.id] = dm.copy(latest = "12.5", preview = "First")
        f.start()
        runCurrent()
        assertTrue(f.slack.marks.isEmpty())
        assertEquals("First", f.screen.inbox!!.rooms.first().preview)
        f.slack.inboxGate = CompletableDeferred()
        f.app.refresh()
        runCurrent()
        assertTrue(f.screen.refreshing)
        assertEquals(2, f.slack.checks)
        f.slack.summaries[dm.id] = dm.copy(latest = "13.5", preview = "Second")
        f.slack.inboxGate!!.complete(Unit)
        runCurrent()
        assertFalse(f.screen.refreshing)
        assertEquals("Second", f.screen.inbox!!.rooms.first().preview)
        tick(15_000)
        assertEquals("13.5", f.screen.inbox!!.rooms.first().latest)
        assertTrue(f.slack.marks.isEmpty())
    }

    @Test fun delayedPreviewCannotOverwriteNewLiveMessageOrReadCount() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.previewGate = CompletableDeferred()
        f.slack.summaries[dm.id] = dm.copy(latest = "100.0", preview = "Stale", unread = 99)
        f.start()
        runCurrent()
        socket.events.emit(buildJsonObject { put("channel", dm.id); put("ts", "101.0") })
        runCurrent()
        f.slack.previewGate!!.complete(Unit)
        runCurrent()
        val room = f.screen.inbox!!.rooms.first()
        assertEquals("Message 101.0", room.preview)
        assertEquals(1, room.unread)
        assertEquals("101.0", room.latest)
    }

    @Test fun favoritesPersistForOneAccountAndSurviveRefresh() = runTest {
        val f = Fixture(this)
        f.start()
        runCurrent()
        f.app.toggleFavorite(dm)
        f.app.toggleFavorite(channel.copy(id = "COTHER"))
        assertEquals(setOf(dm.id), f.screen.favorites)
        f.app.refresh()
        runCurrent()
        assertEquals(setOf(dm.id), f.screen.favorites)
        f.app.restore(FakeSlack("U9"))
        runCurrent()
        assertTrue(f.screen.favorites.isEmpty())
        f.app.restore(f.slack)
        runCurrent()
        assertEquals(setOf(dm.id), f.screen.favorites)
        f.app.toggleFavorite(dm)
        assertTrue(f.screen.favorites.isEmpty())
        assertTrue(f.saved.isEmpty())
    }

    @Test fun manualOrderSurvivesNewMessagesAndAccountSwitchesAndAppendsNewFavorites() = runTest {
        val f = Fixture(this)
        val third = dm.copy(id = "D3", latest = "300")
        f.slack.rooms = listOf(channel.copy(latest = "100"), dm.copy(latest = "200"), third)
        f.start()
        runCurrent()
        f.app.toggleFavorite(channel)
        f.app.toggleFavorite(dm)
        assertEquals(listOf("D1", "C1"), f.screen.orderedFavorites())
        f.app.moveFavorite("D3", "D1")
        f.app.moveFavorite("D1", "missing")
        f.app.moveFavorite("D1", "D1")
        assertTrue(f.savedOrder.isEmpty())
        f.app.moveFavorite("C1", "D1")
        f.app.toggleFavorite(third)
        val wanted = listOf("C1", "D1", "D3")
        assertEquals(wanted, f.screen.orderedFavorites())
        f.slack.rooms = listOf(third, dm.copy(latest = "400"), channel.copy(latest = "100"))
        f.app.refresh()
        runCurrent()
        assertEquals(wanted, f.screen.orderedFavorites())
        f.app.restore(FakeSlack("U9"))
        runCurrent()
        assertTrue(f.screen.orderedFavorites().isEmpty())
        f.app.restore(f.slack)
        runCurrent()
        assertEquals(wanted, f.screen.orderedFavorites())
        f.app.moveFavorite("C1", null)
        assertEquals(listOf("D1", "D3", "C1"), f.screen.orderedFavorites())
        f.app.toggleFavorite(dm)
        f.app.toggleFavorite(dm)
        assertEquals(listOf("D3", "C1", "D1"), f.savedOrder["U1"])
    }

    @Test fun liveModeKeepsOneSocketWhenHiddenAndDeduplicatesAlertsAcrossTransports() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start(alerts = true)
        runCurrent()
        f.app.serviceRunning(true)
        f.app.realTime(true)
        f.app.foreground(false)
        runCurrent()
        assertTrue(f.liveSetting)
        assertFalse(socket.visible)
        assertEquals(1, socket.hellos.size)
        socket.hellos.single().invoke()
        socket.connected.value = true
        f.app.networkChanged()
        runCurrent()
        assertTrue(f.screen.connected)
        assertEquals(1, socket.networks)
        f.app.userInteraction()
        assertEquals(0, socket.interactions)
        assertEquals(0, f.slack.presenceReads)
        suspend fun deliver(room: Room, ts: String, user: String, body: String) {
            socket.events.emit(buildJsonObject { put("channel", room.id); put("ts", ts); put("user", user); put("text", body) })
            runCurrent()
        }
        deliver(dm, "101.0", "U2", "hello")
        deliver(dm, "101.0", "U2", "hello")
        deliver(dm, "102.0", "U1", "from myself")
        deliver(channel, "103.0", "U3", "no mention")
        deliver(channel, "104.0", "U3", "@me")
        assertEquals(listOf(dm.id, channel.id), f.notifications.map { it.first })
        f.slack.rows[dm.id] = listOf(row("101.0"))
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "101.0"))
        tick(15_000)
        assertEquals(2, f.notifications.size)
        f.app.disableAlerts()
        runCurrent()
        assertFalse(f.liveSetting)
        assertFalse(f.screen.connected)
        assertFalse(f.screen.realTime)
        assertEquals(1, socket.stops)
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

    @Test fun notificationOpensOlderParentAndDoesNotAcknowledgeOtherMessages() = runTest {
        val f = Fixture(this)
        val parent = row("3.01")
        val reply = row("4.1").copy(threadTs = parent.id)
        f.slack.threads[parent.id] = listOf(parent, reply)
        f.slack.rows[channel.id] = listOf(row("6.0"))
        f.app.fromNotification(channel.id, parent.id)
        f.start()
        runCurrent()
        assertEquals(parent.id, f.screen.thread?.id)
        assertEquals(listOf(reply), f.screen.messages)
        assertTrue(f.slack.marks.isEmpty())
        f.app.back()
        runCurrent()
        assertNull(f.screen.thread)
        assertEquals("6.0", f.screen.messages.single().id)
    }

    @Test fun threadRepliesHaveIndependentDraftAndNeverMarkTheirRoomRead() = runTest {
        val f = Fixture(this)
        val parent = row("3.01")
        val other = row("3.02")
        val first = row("4.1").copy(threadTs = parent.id)
        f.slack.rows[channel.id] = listOf(parent, other)
        f.slack.threads[parent.id] = listOf(parent, first)
        f.slack.threads[other.id] = listOf(other)
        f.start()
        runCurrent()
        f.app.open(channel)
        runCurrent()
        f.app.draft("For the room")
        f.app.openThread(parent)
        runCurrent()
        assertEquals(parent.id, f.screen.thread!!.id)
        assertEquals(1, f.screen.thread!!.replyCount)
        assertEquals(listOf(first), f.screen.messages)
        assertEquals("", f.screen.draft)
        f.app.draft("Thread draft")
        f.app.back()
        runCurrent()
        assertEquals(channel.id, f.screen.room!!.id)
        assertNull(f.screen.thread)
        assertEquals("For the room", f.screen.draft)
        assertEquals(1, f.screen.messages.first().replyCount)
        f.app.openThread(other)
        runCurrent()
        assertEquals("", f.screen.draft)
        f.app.back()
        runCurrent()
        f.app.openThread(parent)
        runCurrent()
        assertEquals("Thread draft", f.screen.draft)
        f.app.send()
        f.app.send()
        runCurrent()
        assertEquals(listOf(parent.id), f.slack.sentThreads)
        assertEquals(listOf(channel.id to "Thread draft"), f.slack.sends)
        assertEquals("Thread draft", f.screen.messages.last().text)
        assertEquals("", f.screen.draft)
        assertEquals(2, f.screen.thread!!.replyCount)
        assertEquals(Triple(channel.id, parent.id, first.id), f.slack.threadRequests.last())
        assertEquals(listOf(channel.id to other.id), f.slack.marks)
        f.app.back()
        runCurrent()
        assertEquals("For the room", f.screen.draft)
        assertEquals(2, f.screen.messages.first().replyCount)
    }

    @Test fun broadcastResolvesRealParentAndPollsRepliesOnlyWhileVisible() = runTest {
        val f = Fixture(this)
        val root = row("2.0")
        val broadcast = row("4.0").copy(threadTs = root.id)
        f.slack.rows[dm.id] = listOf(broadcast)
        f.slack.threads[root.id] = listOf(root, broadcast)
        f.start(alerts = true)
        f.app.serviceRunning(true)
        runCurrent()
        f.app.open(dm)
        runCurrent()
        f.app.openThread(broadcast)
        runCurrent()
        assertEquals(root.id, f.screen.thread!!.id)
        assertEquals(root.text, f.screen.thread!!.text)
        assertEquals(listOf(broadcast), f.screen.messages)
        val second = row("5.0").copy(threadTs = root.id)
        f.slack.threads[root.id] = listOf(root, broadcast, second)
        tick(15_000)
        assertEquals(Triple(dm.id, root.id, broadcast.id), f.slack.threadRequests.last())
        assertEquals(listOf(broadcast, second), f.screen.messages)
        assertEquals(listOf(dm.id to broadcast.id), f.slack.marks)
        val requests = f.slack.threadRequests.size
        f.app.foreground(false)
        f.app.refreshVisibleConversation()
        tick(30_000)
        assertEquals(requests, f.slack.threadRequests.size)
        f.app.foreground(true)
        runCurrent()
        assertEquals(requests + 1, f.slack.threadRequests.size)
    }

    @Test fun leavingThreadIgnoresDelayedHistoryAndDoesNotOverwriteRoomDraftOnLateSend() = runTest {
        val f = Fixture(this)
        val root = row("3.0")
        f.slack.rows[channel.id] = listOf(root)
        f.slack.threads[root.id] = listOf(root, row("4.0"))
        f.start()
        runCurrent()
        f.app.open(channel)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.slack.historyGate = gate
        f.app.openThread(root)
        runCurrent()
        f.app.back()
        gate.complete(Unit)
        runCurrent()
        assertNull(f.screen.thread)
        assertEquals(listOf(root), f.screen.messages)
        f.app.openThread(root)
        runCurrent()
        f.app.draft("Only the thread")
        val send = CompletableDeferred<Unit>()
        f.slack.sendGate = send
        f.app.send()
        runCurrent()
        f.app.back()
        f.app.draft("Different draft")
        send.complete(Unit)
        runCurrent()
        assertEquals("Different draft", f.screen.draft)
        assertEquals(listOf(root.id), f.screen.messages.map(Message::id))
        assertFalse(f.screen.sending)
        assertNull(f.screen.thread)
        f.app.openThread(root)
        runCurrent()
        assertEquals("", f.screen.draft)
        assertEquals("Only the thread", f.screen.messages.last().text)
    }

    @Test fun liveReloadMergesChangedParentsCoalescesBurstsAndLeavesPollScheduleAlone() = runTest {
        val f = Fixture(this)
        val root = row("3.0")
        val last = row("5.0")
        f.slack.rows[dm.id] = listOf(root, last)
        f.start()
        runCurrent()
        f.app.open(dm)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        f.slack.historyGate = gate
        f.app.refreshVisibleConversation()
        runCurrent()
        repeat(30) { f.app.refreshVisibleConversation() }
        f.slack.rows[dm.id] = listOf(root.copy(replyCount = 3), last)
        gate.complete(Unit)
        tick(500)
        assertEquals(listOf(null, null, null), f.slack.requests.map { it.second })
        assertEquals(3, f.screen.messages.first().replyCount)
        assertEquals(2, f.screen.messages.size)
        assertEquals(1, f.slack.checks)
        assertEquals(listOf(dm.id to last.id), f.slack.marks)
        tick(14_500)
        assertEquals(2, f.slack.checks)
        assertEquals(dm.id to last.id, f.slack.requests.last())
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
        assertEquals(R.string.error_offline, f.screen.error?.resource)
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

    @Test fun offlineSessionStartupRetriesWithoutOfferingToSignInAgain() = runTest {
        val f = Fixture(this)
        f.slack.accountFailure = SlackError("offline")
        f.start()
        runCurrent()
        assertTrue(f.screen.checkingLogin)
        assertNotNull(f.screen.error)
        f.slack.accountFailure = null
        tick(15_000)
        assertNotNull(f.screen.account)
        assertFalse(f.screen.checkingLogin)
        assertNull(f.screen.error)
    }

    @Test fun liveSelfEventsDriveTheDotWithManualAwayAndDisconnectedFallback() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.serverActive = false
        f.start()
        runCurrent()
        assertEquals("U1", socket.observedUser)
        socket.connected.value = true
        runCurrent()
        assertEquals(false, f.screen.available)
        socket.selfPresence.value = true
        runCurrent()
        assertEquals(true, f.screen.available)
        f.app.refresh()
        runCurrent()
        assertEquals(true, f.screen.available)
        socket.selfPresence.value = false
        runCurrent()
        assertEquals(false, f.screen.available)
        socket.selfPresence.value = true
        socket.connected.value = false
        runCurrent()
        assertEquals(false, f.screen.available)
        socket.connected.value = true
        f.app.setPresence(Presence.AWAY)
        runCurrent()
        assertEquals(false, f.screen.available)
        f.app.foreground(false)
        runCurrent()
        assertNull(f.screen.livePresence)
        assertFalse(f.screen.connected)
    }

    @Test fun activeIsLocalAndAutoKeepsTheOriginalAlertSettings() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.serverActive = false
        f.start(alerts = true)
        f.app.serviceRunning(true)
        runCurrent()
        f.app.setPresence(Presence.ACTIVE)
        runCurrent()
        assertEquals(listOf(Presence.AUTO), f.slack.modes)
        assertTrue(f.screen.keepActive && socket.activeEnabled && f.activeSetting)
        assertFalse(f.screen.inbox!!.active)
        f.app.foreground(false)
        runCurrent()
        assertTrue(socket.activeEnabled)
        assertFalse(f.screen.realTime)
        f.app.stopActive()
        runCurrent()
        assertFalse(f.screen.keepActive || socket.activeEnabled || f.activeSetting)
        assertTrue(f.screen.alerts)
        assertEquals(1, socket.stops)
        f.app.foreground(true)
        f.app.setPresence(Presence.ACTIVE)
        runCurrent()
        f.app.setPresence(Presence.AWAY)
        assertFalse(socket.activeEnabled)
        runCurrent()
        assertEquals(Presence.AWAY, f.screen.inbox!!.presence)
        assertFalse(f.screen.keepActive)
        assertTrue(f.screen.alerts)
    }

    @Test fun listenerFailureStopsActiveButKeepsVerifiedPush() = runTest {
        val f = Fixture(this)
        f.start(alerts = true)
        f.app.pushState(PushState.VERIFIED)
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 1)
        runCurrent()
        assertTrue(f.screen.keepActive)
        f.app.stopListenerModes()
        assertFalse(f.screen.keepActive || f.screen.needsService || f.activeSetting)
        assertNull(f.savedDeadline)
        assertEquals(PushState.VERIFIED, f.screen.push)
        assertTrue(f.screen.alerts)
        f.app.pushState(PushState.OFF)
        assertTrue(f.screen.backgroundPolling)
        f.app.stopListenerModes()
        assertFalse(f.screen.alerts || f.screen.needsService)
    }

    @Test fun timedActiveExpiresInBackgroundWithoutChangingPushOrRewritingPresence() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start(alerts = true)
        f.app.pushState(PushState.VERIFIED)
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 1)
        runCurrent()
        f.app.serviceRunning(true)
        f.app.foreground(false)
        tick(59_999)
        assertTrue(f.screen.keepActive && socket.activeEnabled && f.screen.needsService)
        assertEquals(160_000L, f.screen.activeUntil)
        assertEquals(f.screen.activeUntil, f.savedDeadline)
        tick(1)
        assertFalse(f.screen.keepActive || socket.activeEnabled || f.screen.needsService || f.activeSetting)
        assertNull(f.screen.activeUntil)
        assertNull(f.savedDeadline)
        assertEquals(PushState.VERIFIED, f.screen.push)
        assertTrue(f.screen.alerts)
        assertEquals(listOf(Presence.AUTO), f.slack.modes)
    }

    @Test fun activeRestoresOnlyRemainingTimeAndRejectsElapsedDeadlineBeforeOpeningASocket() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.activeSetting = true
        f.savedDeadline = 99_999L
        f.app.restore(f.slack, keepActive = true, activeUntil = f.savedDeadline)
        assertFalse(f.screen.needsService || f.activeSetting)
        assertNull(f.savedDeadline)
        f.app.serviceRunning(true)
        runCurrent()
        assertTrue(socket.hellos.isEmpty())

        f.app.restore(f.slack, alerts = true, realTime = true, keepActive = true, activeUntil = 172_000L)
        tick(71_999)
        assertTrue(socket.activeEnabled)
        tick(1)
        assertFalse(socket.activeEnabled || f.screen.keepActive)
        assertTrue(f.screen.needsService && f.screen.liveInBackground && f.screen.realTime)
        assertTrue(f.slack.modes.isEmpty())
    }

    @Test fun changingTimerAndSwitchingAccountsCancelThePreviousDeadline() = runTest {
        val f = Fixture(this)
        f.start()
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 1)
        tick(30_000)
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 2)
        tick(30_000)
        assertTrue(f.screen.keepActive)
        assertEquals(250_000L, f.savedDeadline)
        f.app.setPresence(Presence.ACTIVE)
        tick(90_000)
        assertTrue(f.screen.keepActive)
        assertNull(f.savedDeadline)
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 1)
        runCurrent()
        f.app.restore(FakeSlack("U2"), keepActive = true)
        tick(60_000)
        assertEquals("U2", f.screen.account?.userId)
        assertTrue(f.screen.keepActive)
        assertNull(f.screen.activeUntil)
    }

    @Test fun manualAwayAndNotificationActionCancelTimedActive() = runTest {
        val f = Fixture(this)
        f.start()
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 1)
        runCurrent()
        f.app.stopActive()
        assertNull(f.savedDeadline)
        assertFalse(f.activeSetting)
        f.app.setPresence(Presence.ACTIVE, activeMinutes = 1)
        runCurrent()
        f.app.setPresence(Presence.AWAY)
        tick(60_001)
        assertFalse(f.screen.keepActive)
        assertNull(f.savedDeadline)
        assertEquals(Presence.AWAY, f.screen.inbox?.presence)
        assertEquals(listOf(Presence.AUTO, Presence.AUTO, Presence.AWAY), f.slack.modes)
    }

    @Test fun connectedActiveModeRechecksAutomaticAwayInTheBackgroundUntilConfirmed() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start()
        runCurrent()
        f.app.setPresence(Presence.ACTIVE)
        runCurrent()
        f.app.serviceRunning(true)
        f.app.foreground(false)
        socket.connected.value = true
        runCurrent()
        f.slack.serverActive = false
        socket.hellos.single().invoke()
        runCurrent()
        assertFalse(f.screen.inbox!!.active)
        val reads = f.slack.presenceReads
        tick(2_000)
        f.slack.serverActive = true
        tick(4_000)
        assertTrue(f.screen.inbox!!.active)
        assertEquals(reads + 2, f.slack.presenceReads)
        socket.hellos.single().invoke()
        tick(6_000)
        assertEquals(reads + 3, f.slack.presenceReads)
    }

    @Test fun restoredActiveModeYieldsToManualAwayOnAnotherClient() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.app.restore(f.slack, keepActive = true)
        f.app.serviceRunning(true)
        runCurrent()
        assertTrue(f.screen.keepActive && socket.activeEnabled)
        assertFalse(f.screen.alerts)
        f.slack.mode = Presence.AWAY
        socket.hellos.single().invoke()
        runCurrent()
        assertFalse(f.screen.keepActive || socket.activeEnabled || f.screen.needsService)
        assertTrue(f.slack.modes.isEmpty())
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

    @Test fun readingReportsFocusOnlyWhileResumedFocusedAndAutomatic() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start(alerts = true)
        f.app.serviceRunning(true)
        f.app.realTime(true)
        socket.connected.value = true
        var focused = true
        val watch = backgroundScope.launch { f.app.watchFocus { focused } }
        runCurrent()
        tick(44_999)
        assertEquals(0, socket.focusReports)
        tick(1)
        assertEquals(1, socket.focusReports)
        assertEquals(0, socket.interactions)
        focused = false // A locked phone, another window or system overlay
        tick(45_000)
        assertEquals(1, socket.focusReports)
        focused = true
        f.app.setPresence(Presence.AWAY)
        tick(45_000)
        assertEquals(1, socket.focusReports)
        f.app.setPresence(Presence.AUTO)
        runCurrent()
        assertEquals(2, socket.focusReports) // Signal after the manual override clears.
        socket.connected.value = false
        tick(45_000)
        assertEquals(2, socket.focusReports)
        socket.connected.value = true
        f.app.foreground(false)
        tick(45_000)
        assertTrue(f.screen.connected)
        assertEquals(2, socket.focusReports)
        watch.cancel()
        f.app.foreground(true)
        tick(45_000)
        assertEquals(2, socket.focusReports)
        assertEquals(listOf(Presence.AWAY, Presence.AUTO), f.slack.modes)
    }

    @Test fun slowAutomaticPresenceChangeIsConfirmedWithoutAnotherTap() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.serverActive = false
        f.start()
        runCurrent()
        socket.hellos.single().invoke()
        tick(2_000)
        assertFalse(f.screen.inbox!!.active)
        f.slack.serverActive = true
        tick(4_000)
        assertTrue(f.screen.inbox!!.active)
        assertEquals(3, f.slack.presenceReads)
        assertTrue(f.slack.modes.isEmpty())
    }

    @Test fun helloRefreshesOnlyPresenceTwiceAndNeverAssumesASocketMakesYouActive() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.serverActive = false
        f.start()
        runCurrent()
        f.app.open(dm)
        f.app.draft("pending")
        runCurrent()
        val before = f.screen
        assertFalse(before.inbox!!.active)
        socket.hellos.single().invoke()
        runCurrent()
        assertEquals(1, f.slack.presenceReads)
        assertEquals(before, f.screen)
        f.slack.serverActive = true
        tick(1_999)
        assertFalse(f.screen.inbox!!.active)
        tick(1)
        assertEquals(before.copy(inbox = before.inbox.copy(active = true)), f.screen)
        tick(2_000)
        assertEquals(2, f.slack.presenceReads)
        assertEquals(1, f.slack.checks)
        assertEquals(1, f.slack.requests.size)
        assertTrue(f.slack.modes.isEmpty())
    }

    @Test fun onlyValidatedVisibleSessionsCanQueueRealInputDuringAHandshake() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        val login = CompletableDeferred<Unit>()
        f.slack.connection = socket
        f.slack.accountGate = login
        f.start(alerts = true)
        runCurrent()
        assertTrue(socket.hellos.isEmpty())
        f.app.foreground(false)
        f.app.serviceRunning(true)
        login.complete(Unit)
        runCurrent()
        assertNotNull(f.screen.account)
        assertTrue(socket.hellos.isEmpty())

        f.app.foreground(true)
        runCurrent()
        f.app.userInteraction()
        assertEquals(1, socket.interactions)
        val firstHello = socket.hellos.single()
        firstHello()
        runCurrent()
        f.app.userInteraction()
        assertEquals(2, socket.interactions)
        f.app.refresh()
        runCurrent()
        f.app.serviceRunning(true)
        f.app.foreground(true)
        runCurrent()
        assertEquals(1, socket.hellos.size)
        assertEquals(1, f.slack.forcedPresenceReads)
        f.app.foreground(false)
        f.app.userInteraction()
        runCurrent()
        assertEquals(1, socket.stops)
        val checks = f.slack.checks
        tick(15_000)
        assertEquals(checks + 1, f.slack.checks)
        assertEquals(1, f.slack.presenceReads)

        f.app.foreground(true)
        runCurrent()
        assertEquals(2, socket.hellos.size)
        firstHello()
        runCurrent()
        f.app.userInteraction()
        assertEquals(3, socket.interactions)
        socket.hellos.last().invoke()
        runCurrent()
        f.app.userInteraction()
        assertEquals(4, socket.interactions)
        f.app.logout()
        f.app.userInteraction()
        tick(3_000)
        assertEquals(2, socket.stops)
        assertEquals(4, socket.interactions)
        assertEquals(2, f.slack.presenceReads)
        assertNull(f.screen.inbox)
    }

    @Test fun reconnectReplacesTheDelayedReadAndNeverResetsManualAway() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.slack.mode = Presence.AWAY
        f.start()
        runCurrent()
        val hello = socket.hellos.single()
        hello()
        tick(1_000)
        hello()
        tick(1_000)
        assertEquals(2, f.slack.presenceReads)
        tick(1_000)
        assertEquals(3, f.slack.presenceReads)
        assertEquals(Presence.AWAY, f.screen.inbox!!.presence)
        assertFalse(f.screen.inbox!!.active)
        assertTrue(f.slack.modes.isEmpty())
    }

    @Test fun restoringAnotherAccountDropsInFlightAndLatePresenceEvents() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        val gate = CompletableDeferred<Unit>()
        f.slack.connection = socket
        f.slack.mode = Presence.AWAY
        f.slack.presenceGate = gate
        f.start()
        runCurrent()
        val stale = socket.hellos.single()
        stale()
        runCurrent()
        assertEquals(1, f.slack.presenceReads)
        val other = FakeSlack("U2")
        f.app.restore(other)
        runCurrent()
        gate.complete(Unit)
        stale()
        tick(3_000)
        assertEquals(1, socket.stops)
        assertEquals(1, f.slack.presenceReads)
        assertEquals("U2", f.screen.account!!.userId)
        assertTrue(f.screen.inbox!!.active)
        assertEquals(Presence.AUTO, f.screen.inbox!!.presence)
    }

    @Test fun failedSocketDoesNotBreakNormalPollingOrAuthentication() = runTest {
        val f = Fixture(this)
        val socket = FakePresence().apply { disconnect = true }
        f.slack.connection = socket
        f.start()
        runCurrent()
        f.app.userInteraction()
        tick(30_000)
        assertEquals(1, socket.stops)
        assertEquals(0, socket.interactions)
        assertEquals(0, f.slack.presenceReads)
        assertEquals(3, f.slack.checks)
        assertNotNull(f.screen.account)
        assertNull(f.screen.error)
    }

    @Test fun pushStopsBackgroundPollingOnlyAfterVerificationAndPreservesForegroundRefresh() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.start(alerts = true)
        f.app.serviceRunning(true)
        f.app.realTime(true)
        runCurrent()
        f.app.pushState(PushState.TESTING)
        f.app.foreground(false)
        runCurrent()
        assertTrue(f.screen.alerts && f.screen.needsService)
        assertTrue(f.screen.realTime && f.screen.liveInBackground)
        val testing = f.slack.checks
        tick(30_000)
        assertEquals(testing + 2, f.slack.checks)

        f.app.pushState(PushState.VERIFIED)
        runCurrent()
        assertTrue(f.screen.alerts)
        assertFalse(f.screen.realTime || f.screen.needsService || f.screen.liveInBackground)
        val idle = f.slack.checks
        // A service which has not observed its stop request yet must not keep polling.
        tick(30_000)
        assertEquals(idle, f.slack.checks)
        f.app.serviceRunning(false)
        f.app.foreground(true)
        runCurrent()
        assertTrue(f.slack.checks > idle)
        val foreground = f.slack.checks
        tick(15_000)
        assertEquals(foreground + 1, f.slack.checks)
        assertTrue(socket.visible)
        f.app.foreground(false)
        tick(30_000)
        assertEquals(foreground + 1, f.slack.checks)
        assertEquals(socket.hellos.size, socket.stops)
        assertTrue(f.alertPrefs.isEmpty())
    }

    @Test fun failedPushVerificationKeepsRegularAlertsAndTheirExistingCursor() = runTest {
        val f = Fixture(this)
        f.start(alerts = true)
        f.app.serviceRunning(true)
        f.app.pushState(PushState.TESTING)
        f.app.foreground(false)
        runCurrent()
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "101.1"))
        f.slack.rows[dm.id] = listOf(row("101.1"))
        tick(15_000)
        assertEquals(listOf(dm.id to row("101.1")), f.notifications)
        // This message arrived before fallback, but after the last scheduled check.
        tick(2_000)
        f.slack.rooms = listOf(dm.copy(unread = 2, latest = "116.0"))
        f.slack.rows[dm.id] = listOf(row("101.1"), row("116.0"))
        f.app.pushState(PushState.TIMEOUT)
        runCurrent()
        assertEquals(PushState.TIMEOUT, f.screen.push)
        assertTrue(f.screen.alerts && f.screen.needsService)
        assertFalse(f.screen.realTime)
        val checks = f.slack.checks
        tick(30_000)
        assertEquals(checks + 2, f.slack.checks)
        assertEquals(listOf("101.1", "116.0"), f.notifications.map { it.second.id })
        assertEquals(dm.id to "101.1", f.slack.requests.last())
        assertTrue(f.alertPrefs.isEmpty())
    }

    @Test fun activeAndVerifiedPushKeepPresenceConnectedWithoutAnInboxPollLoop() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.app.restore(f.slack, alerts = true, keepActive = true, push = PushState.VERIFIED)
        f.app.serviceRunning(true)
        runCurrent()
        assertTrue(f.screen.needsService && f.screen.liveInBackground && socket.activeEnabled)
        assertFalse(socket.visible)
        socket.connected.value = true
        socket.hellos.single().invoke()
        runCurrent()
        val checks = f.slack.checks
        tick(60_000)
        assertEquals(checks, f.slack.checks)
        assertEquals(0, socket.stops)
        f.app.stopActive()
        runCurrent()
        assertEquals(1, socket.stops)
        assertFalse(f.screen.needsService || socket.activeEnabled)
        assertTrue(f.screen.alerts)
        assertEquals(PushState.VERIFIED, f.screen.push)
    }

    @Test fun coldVerifiedPushStaysIdleUntilWakeThenDeduplicatesAndRespectsMute() = runTest {
        val f = Fixture(this)
        val socket = FakePresence()
        f.slack.connection = socket
        f.app.restore(f.slack, alerts = true, push = PushState.VERIFIED)
        tick(45_000)
        assertEquals(0, f.slack.accountChecks)
        assertEquals(0, f.slack.checks)
        assertFalse(f.screen.needsService)
        f.slack.rooms = listOf(
            dm.copy(unread = 1, latest = "144.0"),
            channel.copy(unread = 1, mentions = 1, latest = "144.1", slackNotifyMode = NotifyMode.MUTED),
        )
        f.slack.rows[dm.id] = listOf(row("144.0"))
        f.slack.rows[channel.id] = listOf(row("144.1", mention = true))
        assertTrue(f.app.pushWake())
        assertEquals(listOf(dm.id to row("144.0")), f.notifications)
        assertTrue(f.app.pushWake())
        assertEquals(listOf(dm.id), f.slack.requests.map { it.first })
        assertEquals(1, f.notifications.size)
        assertTrue(f.slack.marks.isEmpty())
        assertTrue(f.slack.previewCalls.isEmpty())
        assertTrue(socket.hellos.isEmpty())
        val checks = f.slack.checks
        tick(60_000)
        assertEquals(checks, f.slack.checks)
        f.app.disableAlerts()
        f.slack.rooms = listOf(dm.copy(unread = 2, latest = "204.0"))
        f.slack.rows[dm.id] = listOf(row("204.0"))
        assertTrue(f.app.pushWake())
        assertEquals(checks, f.slack.checks)
        assertEquals(1, f.notifications.size)
    }

    @Test fun pushWakeRetriesTemporaryFailureAndSuppressesHistoryArrivingAfterDisable() = runTest {
        val f = Fixture(this)
        f.app.restore(f.slack, alerts = true, push = PushState.VERIFIED)
        f.slack.inboxFailure = SlackError("offline")
        assertFalse(f.app.pushWake())
        f.slack.inboxFailure = null
        val checks = f.slack.checks
        tick(30_000)
        assertEquals(checks, f.slack.checks)
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "129.0"))
        f.slack.rows[dm.id] = listOf(row("129.0"))
        val gate = CompletableDeferred<Unit>()
        f.slack.historyGate = gate
        val wake = backgroundScope.launch { f.app.pushWake() }
        runCurrent()
        assertEquals(1, f.slack.requests.size)
        f.app.disableAlerts()
        gate.complete(Unit)
        runCurrent()
        assertTrue(wake.isCompleted)
        assertTrue(f.notifications.isEmpty())
        assertFalse(f.screen.alerts || f.screen.needsService)
    }

    @Test fun renewalFallbackUsesRecoveryOnlyWhileAndroidBlocksTheService() = runTest {
        val f = Fixture(this)
        f.app.restore(f.slack, alerts = true, push = PushState.VERIFIED)
        assertTrue(f.app.pushWake())
        f.app.pushState(PushState.UNAVAILABLE)
        f.slack.rooms = listOf(dm.copy(unread = 1, latest = "144.0"))
        f.slack.rows[dm.id] = listOf(row("144.0"))
        assertTrue(f.app.pushWake())
        assertTrue(f.notifications.isEmpty())
        assertTrue(f.app.pushWake(recovery = true))
        assertEquals(listOf(dm.id to row("144.0")), f.notifications)
        f.app.serviceRunning(true)
        runCurrent()
        val checks = f.slack.checks
        assertTrue(f.app.pushWake(recovery = true))
        assertEquals(checks, f.slack.checks)
        f.app.disableAlerts()
        f.app.serviceRunning(false)
        assertTrue(f.app.pushWake(recovery = true))
        assertEquals(checks, f.slack.checks)
    }

    @Test fun rejectedPushPreservesAnExistingLiveListener() = runTest {
        val f = Fixture(this)
        f.start(alerts = true)
        f.app.serviceRunning(true)
        f.app.realTime(true)
        f.app.pushState(PushState.TESTING)
        f.app.pushState(PushState.SLACK_REJECTED)
        assertTrue(f.screen.realTime && f.screen.liveInBackground && f.liveSetting)
    }

    @Test fun pushHintsHandleStaleCountsAndVerifyRepliesAgainstJoinedRooms() = runTest {
        val f = Fixture(this)
        f.app.restore(f.slack, alerts = true, push = PushState.VERIFIED)
        assertNull(PushHint.parse("https://example.com", null))
        assertNull(PushHint.parse(dm.id, "invalid")?.thread)
        val dmHint = requireNotNull(PushHint.parse(dm.id, null))
        val threadHint = requireNotNull(PushHint.parse(channel.id, "120.0"))
        val unknown = requireNotNull(PushHint.parse("DUNKNOWN", null))
        val reply = row("144.1", mention = true).copy(threadTs = "120.0")
        f.slack.rooms = listOf(dm, channel) // The summary still says zero unread.
        f.slack.rows[dm.id] = listOf(row("144.0"))
        f.slack.threads["120.0"] = listOf(row("120.0", mention = true), reply)
        val hints = listOf(unknown, dmHint, threadHint, dmHint)
        assertTrue(f.app.pushWake(hints = hints))
        assertEquals(listOf(dm.id), f.slack.requests.map { it.first })
        assertEquals(listOf(dm.id to row("144.0"), channel.id to reply), f.notifications)
        assertTrue(f.app.pushWake(hints = hints))
        assertEquals(2, f.notifications.size)
        f.slack.rooms = listOf(dm.copy(slackNotifyMode = NotifyMode.MUTED), channel)
        f.slack.rows[dm.id] = listOf(row("145.0"))
        assertTrue(f.app.pushWake(hints = listOf(dmHint)))
        assertEquals(2, f.notifications.size)
        assertEquals(2, f.slack.requests.size)
    }

    @Test fun delayedPushWakeCannotReplaceTheNextAccount() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.slack.accountGate = gate
        f.app.restore(f.slack, alerts = true, push = PushState.VERIFIED)
        val wake = backgroundScope.launch { f.app.pushWake() }
        runCurrent()
        assertEquals(1, f.slack.accountChecks)
        val replacement = FakeSlack("U2")
        f.app.restore(replacement, alerts = true, push = PushState.VERIFIED)
        gate.complete(Unit)
        runCurrent()
        assertTrue(wake.isCompleted)
        assertEquals(0, f.slack.checks)
        assertNull(f.screen.account)
        assertTrue(f.app.pushWake())
        assertEquals("U2", f.screen.account?.userId)
        assertTrue(f.notifications.isEmpty())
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
        assertEquals(R.string.error_session, f.screen.error?.resource)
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
