package io.github.tvk.fossslack

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs on the main dispatcher. The activity and the optional foreground service share one
 * session, one inbox poll and one set of notification cursors. Network I/O is in SlackRpc.
 */
internal class Controller(
    private val scope: CoroutineScope,
    private val post: (Room, Message) -> Unit,
    private val clear: () -> Unit,
    private val rememberAlerts: (Boolean) -> Unit,
    private val clearAlert: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val createAlerts: (() -> Alerts)? = null,
    private val schedule: StatusSchedule? = null,
    private val rememberRealTime: (Boolean) -> Unit = {},
    private val rememberActive: (Boolean, Long?) -> Unit = { _, _ -> },
    private val isFavorite: (Account, String) -> Boolean = { _, _ -> false },
    private val rememberFavorite: (Account, String, Boolean) -> Unit = { _, _, _ -> },
    private val loadFavoriteOrder: (Account, Set<String>) -> List<String> = { _, _ -> emptyList() },
    private val rememberFavoriteOrder: (Account, List<String>) -> Unit = { _, _ -> },
    private val archive: Archive = Archive(),
    private val stopPush: () -> Unit = {},
) {
    private val mutable = MutableStateFlow(Screen())
    val state = mutable.asStateFlow()
    private val screen get() = state.value
    private val typing = TypingTracker { people -> mutable.update { it.copy(typing = people) } }
    private var slack: Slack? = null
    private var visible = false
    private var running = false
    private var jobs = SupervisorJob(scope.coroutineContext[Job])
    private var polling: Job? = null
    private var presenceJob: Job? = null
    private var presenceWrite: Job? = null
    private var activeExpiry: Job? = null
    private var conversation: Job? = null
    private var tracker: Alerts? = null
    // The socket may win the race with a fresh account's mute settings.
    private val pendingAlerts = ArrayDeque<Pair<String, Message>>()
    private var notificationRoom: Target? = null
    private var pauseUntil = 0L
    private data class Target(val roomId: String, val threadTs: String? = null)
    private val target get() = screen.room?.let { Target(it.id, screen.thread?.id) }
    private class Draft(val text: String, val files: List<UploadAttachment>)
    private val drafts = mutableMapOf<Target, Draft>()
    private val sending = mutableSetOf<Target>()
    private var roomHistory = emptyList<Message>()
    private var viewRevision = 0L
    private var liveReload: Job? = null
    private var reloadAgain = false
    private val historyLock = Mutex()
    private val pendingChanges = mutableMapOf<String, String>()
    private val lastMarked = mutableMapOf<String, String>()
    private var transientProblem: UiError? = null
    private val statusLock = Mutex()
    private var expiration: Job? = null
    private var scheduledStart: Job? = null
    private var profileRead: Job? = null
    private var presetRead: Job? = null
    private var nextPresetRead = 0L
    private var previews: ChatPreviews? = null
    private val knownFavorites = mutableSetOf<String>()
    private val needSocket get() = visible || (running && screen.liveInBackground)

    fun restore(
        client: Slack?, alerts: Boolean = false, realTime: Boolean = false, keepActive: Boolean = false,
        push: PushState = PushState.OFF, activeUntil: Long? = null,
        warnOnDisconnect: Boolean = false,
    ) {
        if (screen.account != null) notificationRoom = null
        reset()
        slack = client
        mutable.value = Screen(checkingLogin = client != null, alerts = alerts && client != null)
        if (client == null) return
        // Never start a stale Active socket on a cold start, reboot or package upgrade.
        val active = keepActive && (activeUntil == null || activeUntil > clock())
        if (!active && keepActive) rememberActive(false, null)
        mutable.update { it.copy(scheduled = schedule?.read(), realTime = alerts && realTime && !push.enabled,
            warnOnDisconnect = warnOnDisconnect,
            keepActive = active, activeUntil = activeUntil.takeIf { active }, push = if (alerts) push else PushState.OFF) }
        scheduleAuto()
        previews = ChatPreviews(
            CoroutineScope(scope.coroutineContext + jobs), client, clock, { pauseUntil },
            error = { problem(it, automatic = true) }, update = ::previewReady,
        )
        watchScheduledStatus()
        if (alerts) tracker = newTracker()
        monitor()
    }

    private fun reset() {
        typing.clear()
        slack?.connection?.keepActive(false)
        jobs.cancel()
        jobs = SupervisorJob(scope.coroutineContext[Job])
        polling = null
        presenceJob = null
        presenceWrite = null
        activeExpiry = null
        slack = null
        tracker = null
        pendingAlerts.clear()
        pauseUntil = 0L
        liveReload = null
        previews = null
        presetRead = null
        nextPresetRead = 0L
        knownFavorites.clear()
        archive.clear()
        roomHistory = emptyList()
        drafts.clear()
        pendingChanges.clear()
        sending.clear()
        lastMarked.clear()
        transientProblem = null
    }

    fun logout() {
        reset()
        notificationRoom = null
        mutable.value = Screen(checkingLogin = false)
        clear()
    }

    fun error(text: UiError?) { mutable.update { it.copy(error = text) } }

    private suspend fun problem(e: SlackError, automatic: Boolean = false, source: Target? = null) {
        currentCoroutineContext().ensureActive()
        if (e.code in setOf("invalid_auth", "account_inactive", "token_revoked", "token_expired", "not_authed", "wrong_workspace")) {
            logout()
            error(UiError(R.string.error_session))
            return
        }
        if (e.code == "ratelimited") pauseUntil = clock() + (e.retrySeconds ?: 60).coerceIn(1, 3600) * 1000L
        if (source != null && target != source) return
        val text = when (e.code) {
            "ratelimited" -> UiError(R.string.error_slow)
            "offline" -> UiError(R.string.error_offline)
            "restricted_action", "no_permission", "missing_scope" -> UiError(R.string.error_denied)
            "invalid_status", "invalid_emoji", "status_text_too_long" -> UiError(R.string.error_invalid_status)
            "schedule_failed" -> UiError(R.string.error_schedule)
            "msg_too_long" -> UiError(R.string.error_too_long)
            "cant_update_message", "cant_delete_message", "edit_window_closed", "not_allowed",
            "restricted_action_read_only_channel", "not_pinnable" -> UiError(R.string.error_denied)
            else -> uploadError(e.code)?.let { UiError(it) } ?: UiError(R.string.error_failed, e.code)
        }
        if (automatic) transientProblem = text
        val retry = automatic && (e.code == "offline" || e.code == "ratelimited" || e.code.startsWith("http_5"))
        mutable.update { it.copy(checkingLogin = it.checkingLogin && retry, loading = false, refreshing = false, error = text) }
    }

    fun foreground(value: Boolean) {
        if (value) expireActiveIfDue()
        if (visible == value) return
        visible = value
        watchScheduledStatus()
        if (visible && screen.status != null) loadStatus()
        if (!visible) {
            typing.clear()
            liveReload?.cancel()
            previews?.stop()
            slack?.connection?.observeMembers(emptySet())
            updateMemberPresence(emptyMap())
        }
        monitor()
    }

    private fun updateMemberPresence(reported: Map<String, Boolean>) {
        val inbox = screen.inbox ?: return
        val rooms = inbox.rooms.map { room ->
            val active = if (visible && screen.connected) reported[room.memberId] else null
            if (active == room.memberActive) room else room.copy(memberActive = active)
        }
        if (rooms != inbox.rooms) mutable.update { it.copy(inbox = inbox.copy(rooms = rooms)) }
    }

    private fun syncSocket(client: Slack) {
        client.connection?.foreground(visible)
        client.connection?.keepActive(screen.keepActive && needSocket)
        if (!needSocket) {
            presenceJob?.cancel()
            presenceJob = null
            mutable.update { it.copy(connected = false, livePresence = null) }
        } else {
            if (screen.account != null) startPresence(client)
        }
    }

    fun networkChanged() {
        if (needSocket && screen.liveInBackground) slack?.connection?.networkChanged()
    }

    fun userInteraction() {
        // The gateway can hold a recent input until its handshake completes.
        if (visible && presenceJob?.isActive == true) slack?.connection?.userInteraction()
    }

    // Reading a long message may involve no touch events. Report actual window
    // focus separately from input. The activity cancels this on pause, even
    // when the notification service keeps its own socket open.
    suspend fun watchFocus(focused: () -> Boolean) {
        while (currentCoroutineContext().isActive) {
            delay(45_000)
            if (focused()) reportFocus()
        }
    }

    fun reportFocus() {
        if (visible && !screen.keepActive && screen.connected && screen.inbox?.presence == Presence.AUTO) {
            slack?.connection?.reportFocus()
        }
    }

    /** A single socket survives navigation and can stay connected without signaling input. */
    private fun startPresence(client: Slack) {
        if (!needSocket || presenceJob != null) return
        val connection = client.connection ?: return
        connection.observeSelf(screen.account?.userId ?: return)
        // A sibling of polling so refresh, navigation and alerts never restart the socket.
        presenceJob = scope.launch(jobs) {
            val presenceChecks = Channel<Unit>(Channel.CONFLATED)
            val inboxChanges = Channel<Unit>(Channel.CONFLATED)
            val status = launch {
                connection.connected?.collect { up ->
                    if (!up) typing.clear()
                    mutable.update { it.copy(connected = up) }
                    updateMemberPresence(if (up) connection.memberPresence?.value.orEmpty() else emptyMap())
                    if (up && screen.realTime && screen.backgroundPolling) inboxChanges.trySend(Unit)
                }
            }
            val incoming = launch {
                connection.events.collect { event -> receive(client, event) }
            }
            val availability = launch {
                connection.selfPresence?.collect { reported ->
                    mutable.update { it.copy(livePresence = reported) }
                }
            }
            val members = launch { connection.memberPresence?.collect { updateMemberPresence(it) } }
            launch {
                fun waitingForActive(): Boolean {
                    val inbox = screen.inbox ?: return false
                    return (visible || (screen.keepActive && screen.connected)) &&
                        inbox.presence == Presence.AUTO && !inbox.active
                }
                presenceChecks.receiveAsFlow().collectLatest {
                    if (!visible && !screen.keepActive) return@collectLatest
                    updatePresence(client)
                    // Slack may still return the old state just after receiving activity.
                    delay(2_000)
                    if (visible || waitingForActive()) updatePresence(client)
                    if (waitingForActive()) {
                        delay(4_000)
                        if (waitingForActive()) updatePresence(client)
                    }
                }
            }
            // Reconcile edits, partial events and membership changes even if the
            // message itself already produced a notification.
            val activity = launch {
                connection.changes.collect { id ->
                    previews?.invalidate(id)
                    if (visible && screen.room?.id == id) refreshVisibleConversation()
                    else if (visible || screen.backgroundPolling) inboxChanges.trySend(Unit)
                }
            }
            val badges = launch {
                for (event in inboxChanges) {
                    if (needSocket && (visible || screen.backgroundPolling) && clock() >= pauseUntil) {
                        try {
                            refreshInbox(client)
                        } catch (e: SlackError) {
                            problem(e, true)
                        }
                    }
                    delay(1_000)
                }
            }
            try {
                connection.connect { presenceChecks.trySend(Unit) }
            } catch (_: IOException) {
                // Continue with the normal Web API polls when the socket is unavailable.
            } catch (_: SlackError) {
                // A workspace may support regular messaging but decline the socket.
            } finally {
                status.cancel()
                incoming.cancel()
                availability.cancel()
                members.cancel()
                if (isActive) {
                    typing.clear()
                    mutable.update { it.copy(connected = false, livePresence = null) }
                    updateMemberPresence(emptyMap())
                }
                activity.cancel()
                badges.cancel()
                presenceChecks.close()
            }
        }
    }

    private suspend fun updatePresence(client: Slack) {
        if (clock() < pauseUntil) return
        try {
            val status = client.refreshPresence()
            currentCoroutineContext().ensureActive()
            respectManualAway(status.mode)
            mutable.update { state ->
                state.copy(inbox = state.inbox?.copy(presence = status.mode, active = status.active))
            }
        } catch (e: SlackError) {
            problem(e, automatic = true)
        }
    }

    fun serviceRunning(enabled: Boolean) {
        if (enabled) expireActiveIfDue()
        running = enabled
        monitor()
    }

    private fun newTracker() = createAlerts?.invoke() ?: Alerts((clock().toBigDecimal().movePointLeft(3)).toPlainString())

    fun enableAlerts() {
        if (slack == null || screen.alerts) return
        rememberAlerts(true)
        tracker = newTracker()
        mutable.update { it.copy(alerts = true) }
        monitor()
    }

    fun realTime(enabled: Boolean) {
        if (screen.realTime == enabled || (enabled && (!screen.alerts || screen.push.enabled))) return
        if (!enabled) pendingAlerts.clear()
        rememberRealTime(enabled)
        mutable.update { it.copy(realTime = enabled) }
        slack?.let(::syncSocket)
    }

    fun warnOnDisconnect(enabled: Boolean) {
        mutable.update { it.copy(warnOnDisconnect = enabled) }
    }

    fun deliveryTest(value: DeliveryTest) {
        if (screen.alerts && screen.push == PushState.VERIFIED) mutable.update { it.copy(deliveryTest = value) }
    }

    fun pushState(value: PushState) {
        if (!screen.alerts || screen.push == value) return
        if (value == PushState.VERIFIED) realTime(false)
        mutable.update { it.copy(push = value, deliveryTest = DeliveryTest.IDLE) }
        monitor()
    }

    /** Fetch from the authenticated workspace. Never display text supplied by a push. */
    suspend fun pushWake(recovery: Boolean = false, hints: List<PushHint> = emptyList()): Boolean {
        val client = slack ?: return true
        val owner = jobs
        fun current() = owner === jobs && screen.alerts &&
            (screen.push == PushState.VERIFIED || (recovery && !running && !screen.push.enabled))
        if (!current()) return true
        if (clock() < pauseUntil) return false
        try {
            if (screen.account == null) {
                val account = client.account()
                currentCoroutineContext().ensureActive()
                if (!current()) return true
                mutable.update { it.copy(account = account, checkingLogin = false) }
            }
            refreshInbox(client, guard = ::current, hints = hints)
            return true
        } catch (e: SlackError) {
            if (!current()) return true
            problem(e, automatic = true)
            val retry = e.code == "offline" || e.code == "ratelimited" || e.code.startsWith("http_5")
            return !current() || !retry
        }
    }

    fun disableAlerts() {
        stopPush()
        realTime(false)
        tracker = null
        rememberAlerts(false)
        mutable.update { it.copy(alerts = false, push = PushState.OFF, deliveryTest = DeliveryTest.IDLE) }
        monitor()
    }

    fun stopBackground() {
        stopActive()
        disableAlerts()
    }

    fun stopActive() {
        presenceWrite?.cancel()
        setActiveMode(false)
    }

    private fun setActiveMode(enabled: Boolean, until: Long? = null) {
        if (screen.keepActive == enabled && screen.activeUntil == until) return
        rememberActive(enabled, until)
        mutable.update { it.copy(keepActive = enabled, activeUntil = until) }
        scheduleAuto()
        slack?.let(::syncSocket)
    }

    private fun expireActiveIfDue() {
        // Slack already uses Auto during Active. Just stop the local activity signals.
        // Sending another presence write here could override a newer manual Away.
        if (screen.activeUntil?.let { it <= clock() } == true) setActiveMode(false)
    }

    private fun scheduleAuto() {
        activeExpiry?.cancel()
        val deadline = screen.activeUntil ?: return
        activeExpiry = scope.launch(jobs) {
            // Recheck the wall clock periodically in case the device time changes.
            while (true) {
                val remaining = deadline - clock()
                if (remaining <= 0) break
                delay(minOf(remaining, 60_000L))
            }
            activeExpiry = null
            expireActiveIfDue()
        }
    }

    private fun respectManualAway(mode: Presence) {
        // A manual override on another Slack client also stops the local loop.
        if (mode == Presence.AWAY && screen.keepActive && presenceWrite?.isActive != true) {
            setActiveMode(false)
        }
    }

    fun setNotifyMode(room: Room, mode: NotifyMode?) {
        val account = screen.account ?: return
        val current = screen.inbox?.rooms?.find { it.id == room.id } ?: return
        if (mode == NotifyMode.MENTIONS && current.direct) return
        val updated = archive.update(account, current, current, mode)
        if (updated.notifyMode == NotifyMode.MUTED) clearAlert(room.id)
        if (updated.notifyMode == NotifyMode.MUTED || current.notifyMode == NotifyMode.MUTED) {
            tracker?.read(room.id, current.latest)
        }
        updateRoom(room.id) { updated }
    }

    fun toggleFavorite(room: Room) {
        val account = screen.account ?: return
        if (screen.inbox?.rooms?.none { it.id == room.id } != false) return
        val ids = screen.favorites
        val add = room.id !in ids
        rememberFavorite(account, room.id, add)
        val order = when {
            screen.favoriteOrder.isEmpty() -> emptyList()
            add -> screen.favoriteOrder + room.id
            else -> screen.favoriteOrder - room.id
        }
        if (order != screen.favoriteOrder) rememberFavoriteOrder(account, order)
        mutable.update { it.copy(favorites = if (add) ids + room.id else ids - room.id, favoriteOrder = order) }
    }

    fun moveFavorite(roomId: String, beforeId: String?) {
        val account = screen.account ?: return
        val order = screen.orderedFavorites().toMutableList()
        if (!order.remove(roomId)) return
        val target = if (beforeId == null) order.size else order.indexOf(beforeId)
        if (target < 0) return
        order.add(target, roomId)
        rememberFavoriteOrder(account, order)
        mutable.update { it.copy(favoriteOrder = order) }
    }

    fun refresh() { monitor(manual = true) }

    private fun monitor(manual: Boolean = false) {
        polling?.cancel()
        val client = slack ?: return
        syncSocket(client)
        if (!manual && screen.refreshing) mutable.update { it.copy(refreshing = false) }
        if (!visible && screen.push == PushState.VERIFIED && !needSocket) return
        if (!visible && !(screen.backgroundPolling && running) && !screen.checkingLogin) return
        polling = scope.launch(jobs) {
            var backoff = 0L
            var nextInbox = 0L
            var force = manual
            if (manual) mutable.update { it.copy(loading = true, refreshing = true, error = null) }
            do {
                val wait = pauseUntil - clock()
                if (wait > 0) delay(wait)
                try {
                    if (screen.account == null) {
                        val account = client.account()
                        currentCoroutineContext().ensureActive()
                        mutable.update { it.copy(account = account, checkingLogin = false, loading = true) }
                    }
                    startPresence(client)
                    if (!visible && screen.keepActive && !screen.backgroundPolling) return@launch
                    val current = target
                    if (current != null && visible) {
                        try {
                            loadConversation(client, current)
                        } catch (e: SlackError) {
                            if (current == target && e.code == "thread_not_found" && current.threadTs != null) {
                                back()
                                error(UiError(R.string.error_thread))
                            } else if (current == target && e.code in setOf("channel_not_found", "not_in_channel")) {
                                goToInbox()
                                error(UiError(R.string.error_room))
                                return@launch
                            } else if (current == target) throw e
                        }
                    }
                    if (clock() >= nextInbox) {
                        refreshInbox(client, force)
                        force = false
                        nextInbox = clock() + 15_000
                    }
                    if (screen.error == transientProblem) error(null)
                    backoff = 0
                } catch (e: SlackError) {
                    problem(e, true)
                    backoff = (backoff * 2).coerceIn(5_000, 120_000)
                }
                delay(maxOf(backoff, if (visible && screen.room != null) 5_000L else 15_000L))
            } while (visible || (running && screen.backgroundPolling))
        }
    }

    private val inboxLock = Mutex()

    private suspend fun refreshInbox(
        client: Slack, force: Boolean = false, guard: () -> Boolean = { true },
        hints: List<PushHint> = emptyList(),
    ) = inboxLock.withLock {
        if (!guard()) return@withLock
        val inbox = client.inbox(forcePresence = force)
        currentCoroutineContext().ensureActive()
        if (!guard()) return@withLock
        respectManualAway(inbox.presence)
        val account = screen.account ?: return@withLock
        val previous = screen.inbox?.rooms.orEmpty().associateBy(Room::id)
        val activeMembers = if (visible && screen.connected) client.connection?.memberPresence?.value.orEmpty() else emptyMap()
        val favorites = screen.favorites.toMutableSet()
        val rooms = inbox.rooms.map { room ->
            if (knownFavorites.add(room.id) && isFavorite(account, room.id)) favorites.add(room.id)
            val old = previous[room.id]
            val merged = archive.apply(account, room.withRecent(old), old)
            if (merged.notifyMode == NotifyMode.MUTED && old != null && old.notifyMode != NotifyMode.MUTED) {
                clearAlert(room.id)
            }
            merged.copy(memberActive = activeMembers[merged.memberId])
        }
        val order = if (favorites == screen.favorites) screen.favoriteOrder else loadFavoriteOrder(account, favorites)
        mutable.update { it.copy(inbox = inbox.copy(rooms = rooms), loading = false, favorites = favorites, favoriteOrder = order,
            room = it.room?.let { active -> rooms.find { r -> r.id == active.id } ?: active },
            refreshing = it.refreshing && !force) }
        if (visible) previews?.enqueue(rooms, force)
        if (visible) client.connection?.observeMembers(
            rooms.asSequence().filter { it.memberId != null && it.memberId != account.userId }
                .sortedByDescending { it.latest.toBigDecimal() }.mapNotNull { it.memberId }.take(100).toSet()
        )
        notificationRoom?.let { pending ->
            notificationRoom = null
            rooms.find { it.id == pending.roomId }?.let { openAlert(it, pending.threadTs) }
        }
        val activeTracker = tracker
        while (pendingAlerts.isNotEmpty()) {
            val (id, message) = pendingAlerts.removeFirst()
            val room = rooms.find { it.id == id } ?: continue
            activeTracker?.live(room, message, visible && screen.room?.id == id, post)
        }
        activeTracker?.poll(rooms, client, { if (visible && screen.thread == null) screen.room?.id else null },
            current = { tracker === activeTracker && guard() }, hints = hints,
            visibleThread = { if (visible) screen.thread?.id else null },
        ) { room, msg ->
            val current = screen.inbox?.rooms?.find { it.id == room.id }
            if (tracker === activeTracker && screen.alerts && current != null && current.notifyMode != NotifyMode.MUTED) {
                post(current, msg)
            }
        }
    }

    private fun previewReady(summary: Room) {
        updateRoom(summary.id) { room ->
            if (room.latest.toBigDecimal() > summary.latest.toBigDecimal()) return@updateRoom room
            val count = !room.unreadExact && summary.lastRead == room.lastRead && room.unread > 0
            room.copy(
                latest = summary.latest, preview = summary.preview, previewParts = summary.previewParts,
                lastMention = maxOf(room.lastMention, summary.lastMention, compareBy { it.toBigDecimal() }),
                mentions = if (!room.mentionsKnown && summary.lastMention.toBigDecimal() > room.lastRead.toBigDecimal())
                    maxOf(room.mentions, summary.mentions, 1) else room.mentions,
                unread = if (count) maxOf(room.unread, summary.unread) else room.unread,
                unreadExact = if (count) summary.unreadExact && summary.unread >= room.unread else room.unreadExact,
            )
        }
    }

    private fun updateRoom(id: String, change: (Room) -> Room) {
        val inbox = screen.inbox ?: return
        val account = screen.account ?: return
        val old = inbox.rooms.find { it.id == id } ?: return
        val updated = archive.apply(account, change(old), old)
        val rooms = inbox.rooms.map { if (it.id == id) updated else it }
        mutable.update { it.copy(inbox = inbox.copy(rooms = rooms), room = if (it.room?.id == id) updated else it.room) }
    }

    private fun receive(client: Slack, event: JsonObject) {
        val me = screen.account?.userId ?: return
        val id = (event["channel"] as? JsonPrimitive)?.contentOrNull ?: return
        val actor = (event["user"] as? JsonPrimitive)?.contentOrNull
        val parent = (event["thread_ts"] as? JsonPrimitive)?.contentOrNull
        if ((event["type"] as? JsonPrimitive)?.contentOrNull == "user_typing") {
            if (visible && actor != null && actor != me &&
                (screen.room?.id == id || screen.inbox?.rooms?.any { it.id == id } == true)) {
                typing.pulse(CoroutineScope(scope.coroutineContext + jobs), Typist(id, actor, parent))
            }
            return
        }
        if (actor != null) typing.posted(id, actor, parent)
        val message = client.liveMessage(event, me) ?: return
        val thread = message.threadTs?.takeUnless { it == message.id }
        val broadcast = (event["subtype"] as? JsonPrimitive)?.contentOrNull == "thread_broadcast"
        val showing = visible && screen.room?.id == id &&
            (screen.thread?.id == thread || (broadcast && screen.thread == null))
        if (screen.realTime && screen.alerts) {
            val room = screen.inbox?.rooms?.find { it.id == id }
            if (room != null) tracker?.live(room, message, showing, post)
            else if (!message.mine && (id.startsWith('D') || message.mentionsMe)) {
                if (pendingAlerts.size >= 32) pendingAlerts.removeFirst()
                pendingAlerts.addLast(id to message)
            }
        }
        val mention = message.mentionsMe && !message.mine
        if (thread == null || broadcast || mention) updateRoom(id) {
            val incoming = !showing && !message.mine && message.id.toBigDecimal() > it.lastRead.toBigDecimal()
            val newMention = mention && message.id.toBigDecimal() > it.lastMention.toBigDecimal()
            val row = if (!newMention) it else it.copy(lastMention = message.id,
                mentions = if (incoming && (message.id.toBigDecimal() > it.latest.toBigDecimal() || it.mentions == 0))
                    it.mentions + 1 else it.mentions)
            if ((thread != null && !broadcast) || message.id.toBigDecimal() <= row.latest.toBigDecimal()) row
            else row.copy(latest = message.id, preview = message.summary(id), previewParts = message.previewParts(),
                unread = if (incoming) row.unread + 1 else row.unread)
        }
    }

    fun fromNotification(id: String, thread: String? = null) {
        val room = screen.inbox?.rooms?.find { it.id == id }
        if (room == null) {
            notificationRoom = Target(id, thread)
            if (visible) monitor()
        } else openAlert(room, thread)
    }

    private fun openAlert(room: Room, thread: String?) {
        if (thread == null) return open(room)
        clearAlert(room.id)
        roomHistory = emptyList()
        // Resolve even an old parent through conversations.replies. Do not mark the channel read.
        show(room, Message(thread, "", "", false), emptyList())
    }

    // The dialog can outlive the session that opened it. Never send its query,
    // channel or recipient IDs through a replacement account.
    fun discovery(account: Account): Discovery? {
        val owner = jobs
        val client = slack ?: return null
        if (screen.account != account) return null
        return ScopedDiscovery(client.discovery ?: return null,
            active = { owner === jobs && owner.isActive && screen.account == account },
            joined = { room ->
                val joined = archive.apply(account, room, screen.inbox?.rooms?.find { it.id == room.id })
                mutable.update { state ->
                    state.copy(inbox = state.inbox?.let { it.copy(rooms = (listOf(joined) + it.rooms).distinctBy(Room::id)) })
                }
            },
        )
    }

    fun startDirect(contact: Contact) {
        val client = slack ?: return
        if (screen.inbox?.contacts?.contains(contact) != true) return
        conversation?.cancel()
        mutable.update { it.copy(loading = true, error = null) }
        conversation = scope.launch(jobs) {
            val direct = try {
                client.openDirect(contact.id)
            } catch (e: SlackError) {
                problem(e)
                return@launch
            }
            currentCoroutineContext().ensureActive()
            val account = screen.account ?: return@launch
            val room = archive.apply(account, direct, screen.inbox?.rooms?.find { it.id == direct.id })
            mutable.update { state ->
                state.copy(inbox = state.inbox?.let { it.copy(rooms = (listOf(room) + it.rooms).distinctBy(Room::id)) })
            }
            open(room)
        }
    }

    fun open(room: Room) {
        if (slack == null) return
        clearAlert(room.id)
        roomHistory = emptyList()
        show(room, null, emptyList())
    }

    fun openThread(message: Message) {
        val room = screen.room ?: return
        if (screen.thread != null) return
        val selected = screen.messages.find { it.id == message.id } ?: return
        roomHistory = screen.messages
        // A broadcast is a reply shown in the channel. Its parent need not be
        // in the current window; conversations.replies resolves it by thread_ts.
        val root = selected.threadTs ?: selected.id
        val parent = roomHistory.find { it.id == root } ?: Message(root, "", "", false)
        show(room, parent, emptyList())
    }

    private fun show(room: Room, parent: Message?, messages: List<Message>) {
        val client = slack ?: return
        val key = Target(room.id, parent?.id)
        if (screen.room?.id != room.id) dropFileDrafts()
        val draft = drafts[key]
        viewRevision++
        conversation?.cancel()
        liveReload?.cancel()
        mutable.update {
            it.copy(room = room, thread = parent, messages = messages, draft = draft?.text.orEmpty(),
                changingMessage = pendingChanges[room.id],
                attachments = draft?.files.orEmpty(), pendingCommand = null, commandReceipt = null,
                sending = key in sending, loading = true, error = null)
        }
        conversation = scope.launch(jobs) {
            try { loadConversation(client, key) } catch (e: SlackError) { problem(e) }
        }
    }

    /** Refresh the active view only. Several socket events during one fetch need
     * just one more pass, since later messages may have missed its snapshot. */
    fun refreshVisibleConversation() {
        val client = slack ?: return
        val key = target ?: return
        if (!visible || clock() < pauseUntil) return
        if (liveReload?.isActive == true) {
            reloadAgain = true
            return
        }
        liveReload = scope.launch(jobs) {
            do {
                reloadAgain = false
                try {
                    // New replies update a parent's reply_count without changing its ts.
                    loadConversation(client, key, recent = true)
                } catch (e: SlackError) {
                    if (target == key) problem(e, automatic = true)
                    return@launch
                }
                if (reloadAgain) delay(250)
            } while (reloadAgain && visible && target == key && clock() >= pauseUntil)
        }
    }

    private suspend fun loadConversation(
        client: Slack, key: Target, recent: Boolean = false, revision: Long = viewRevision,
    ) = historyLock.withLock {
        // A poll or send can survive navigating away and back to the same target.
        if (target != key || revision != viewRevision) return@withLock
        val previous = screen.messages
        val after = previous.lastOrNull()?.id
        if (key.threadTs != null) {
            val rows = client.replies(key.roomId, key.threadTs, after)
            currentCoroutineContext().ensureActive()
            if (target != key || revision != viewRevision) return@withLock
            val replies = merge(previous, rows.filterNot { it.id == key.threadTs })
            val root = rows.find { it.id == key.threadTs } ?: screen.thread ?: return@withLock
            val parent = root.copy(replyCount = maxOf(root.replyCount, replies.size))
            roomHistory = roomHistory.map { if (it.id == parent.id) parent else it }
            mutable.update { it.copy(thread = parent, messages = replies, loading = false) }
            // Reading replies must not acknowledge unrelated messages in the room.
            return@withLock
        }

        val rows = client.history(key.roomId, if (recent) null else after)
        currentCoroutineContext().ensureActive()
        if (target != key || revision != viewRevision) return@withLock
        val room = screen.room ?: return@withLock
        val messages = merge(previous, rows)
        mutable.update { it.copy(messages = messages, loading = false) }
        val last = messages.lastOrNull() ?: return@withLock
        val newest = last.id
        updateRoom(room.id) {
            if (newest.toBigDecimal() >= it.latest.toBigDecimal()) {
                it.copy(latest = newest, preview = last.summary(room.id), previewParts = last.previewParts())
            } else it
        }
        if (!visible || newest == lastMarked[room.id]) return@withLock
        tracker?.read(room.id, newest)
        if (newest.toBigDecimal() > room.lastRead.toBigDecimal()) client.mark(room.id, newest)
        currentCoroutineContext().ensureActive()
        lastMarked[room.id] = newest
        updateRoom(room.id) {
            if (it.latest.toBigDecimal() > newest.toBigDecimal()) it
            else it.copy(unread = 0, unreadExact = true, mentions = 0, lastRead = newest)
        }
    }

    private fun merge(previous: List<Message>, incoming: List<Message>): List<Message> {
        if (incoming.isEmpty()) return previous
        return (previous + incoming).associateBy(Message::id).values
            .sortedBy { it.id.toBigDecimal() }.takeLast(500)
    }

    fun back() {
        val room = screen.room
        if (room != null && screen.thread != null) {
            show(room, null, roomHistory)
            roomHistory = emptyList()
        } else goToInbox()
    }

    // Keep room and thread drafts independent. Release temporary file handles and
    // their captions together when leaving the room, preserving plain text drafts.
    private fun dropFileDrafts() {
        drafts.values.removeAll { it.files.isNotEmpty() }
    }

    private fun goToInbox() {
        dropFileDrafts()
        viewRevision++
        conversation?.cancel()
        liveReload?.cancel()
        roomHistory = emptyList()
        mutable.update {
            it.copy(room = null, thread = null, messages = emptyList(), loading = false, draft = "", sending = false,
                changingMessage = null,
                attachments = emptyList(), pendingCommand = null, commandReceipt = null)
        }
        monitor()
    }

    fun draft(text: String) = updateDraft(text = text)

    fun addAttachments(files: List<UploadAttachment>) {
        if (files.isEmpty() || screen.sending || target == null) return
        if (files.size > MAX_UPLOAD_FILES - screen.attachments.size) {
            error(UiError(R.string.upload_too_many))
            return
        }
        updateDraft(files = screen.attachments + files)
    }

    fun removeAttachment(file: UploadAttachment) {
        if (file in screen.attachments) updateDraft(files = screen.attachments - file)
    }

    private fun updateDraft(text: String = screen.draft, files: List<UploadAttachment> = screen.attachments) {
        val key = target ?: return
        if (key in sending) return
        if (text.isEmpty() && files.isEmpty()) drafts.remove(key) else drafts[key] = Draft(text, files)
        mutable.update { it.copy(draft = text, attachments = files, pendingCommand = null, commandReceipt = null) }
    }

    fun changeMessage(message: Message, action: MessageAction) {
        val client = slack ?: return
        val key = target ?: return
        val account = screen.account ?: return
        if (key.roomId in pendingChanges) return
        val current = screen.thread?.takeIf { it.id == message.id }
            ?: screen.messages.find { it.id == message.id } ?: return
        if (current !== message) return
        if ((action is MessageAction.Edit || action == MessageAction.Delete) && !current.canModify(account.userId)) return
        if (action is MessageAction.Forward && (action.destination.id == key.roomId ||
                screen.inbox?.rooms?.none { it.id == action.destination.id && it.title == action.destination.title } != false)) return
        pendingChanges[key.roomId] = current.id
        mutable.update { it.copy(changingMessage = current.id, error = null) }
        scope.launch(jobs) {
            try {
                val changed = client.changeMessage(key.roomId, current, action)
                currentCoroutineContext().ensureActive()
                if (action is MessageAction.Forward) return@launch
                historyLock.withLock {
                    if (target?.roomId != key.roomId) return@withLock
                    fun patch(item: Message): Message? = when {
                        item.id == current.id -> changed?.let { item.withChange(action, it) }
                        changed == null && key.threadTs == item.id -> item.copy(replyCount = (item.replyCount - 1).coerceAtLeast(0))
                        else -> item
                    }
                    roomHistory = roomHistory.mapNotNull(::patch)
                    if (changed == null && screen.thread?.id == current.id) {
                        back()
                    } else {
                        mutable.update { it.copy(messages = it.messages.mapNotNull(::patch), thread = it.thread?.let(::patch)) }
                    }
                    if (action == MessageAction.Delete || action is MessageAction.Edit) updateRoom(key.roomId) { room ->
                        if (room.latest != current.id) room else room.copy(
                            preview = changed?.summary(room.id).orEmpty(), previewParts = changed?.previewParts() ?: PreviewParts(),
                        )
                    }
                }
            } catch (e: SlackError) {
                problem(e, source = key)
            } finally {
                if (slack === client && currentCoroutineContext().isActive) {
                    pendingChanges.remove(key.roomId)
                    if (target?.roomId == key.roomId) mutable.update { it.copy(changingMessage = null) }
                }
            }
        }
    }

    fun send() {
        val room = screen.room ?: return
        if (screen.sending || screen.pendingCommand != null) return
        if (screen.draft.startsCommand()) {
            if (screen.attachments.isNotEmpty()) {
                error(UiError(R.string.upload_command))
                return
            }
            val account = screen.account ?: return
            try {
                val command = parseCommand(screen.draft, room, screen.thread?.id, account, screen.inbox)
                mutable.update { it.copy(pendingCommand = command, commandReceipt = null, error = null) }
            } catch (e: SlackError) {
                error(commandError(e.code))
            }
            return
        }
        dispatch(null)
    }

    fun dismissCommand() {
        mutable.update { it.copy(pendingCommand = null, commandReceipt = null) }
    }

    fun confirmCommand(command: SlashCommand) {
        if (screen.pendingCommand !== command || target != Target(command.roomId, command.threadTs)) return
        dispatch(command)
    }

    private fun dispatch(command: SlashCommand?) {
        val client = slack ?: return
        val key = target ?: return
        val text = screen.draft
        val files = screen.attachments
        if ((text.isBlank() && files.isEmpty()) || !sending.add(key)) return
        mutable.update { it.copy(sending = true, error = null, pendingCommand = null, commandReceipt = null) }
        scope.launch(jobs) {
            try {
                val receipt = if (command != null) client.command(command) else {
                    if (files.isEmpty()) client.send(key.roomId, text, key.threadTs)
                    else client.upload(key.roomId, text, key.threadTs, files)
                    null
                }
                currentCoroutineContext().ensureActive()
                drafts.remove(key)
                if (target == key) {
                    mutable.update { it.copy(draft = "", attachments = emptyList(), commandReceipt = receipt) }
                    if (receipt == null) loadConversation(client, key)
                } else if (key.threadTs != null && target == Target(key.roomId)) {
                    refreshVisibleConversation()
                }
            } catch (e: SlackError) {
                if (command == null || e.code in setOf("invalid_auth", "account_inactive", "token_revoked",
                        "token_expired", "not_authed", "wrong_workspace", "ratelimited")) {
                    problem(e, source = key)
                } else {
                    currentCoroutineContext().ensureActive()
                    if (target == key) error(commandError(e.code))
                }
            } finally {
                if (slack === client) {
                    sending.remove(key)
                    if (target == key) mutable.update { it.copy(sending = false) }
                }
            }
        }
    }

    private fun displayStatus(value: ProfileStatus) {
        expiration?.cancel()
        mutable.update { it.copy(status = value) }
        if (value.expiresAt > 0) expiration = scope.launch(jobs) {
            delay(value.expiresAt * 1000 - clock())
            if (screen.status == value) mutable.update { it.copy(status = ProfileStatus()) }
        }
    }

    // Suggestions are optional. A failed preference request must not block profile
    // reads or writes, erase a cached list, or affect another workspace.
    fun loadStatusPresets() {
        val profile = slack?.profile ?: return
        if (presetRead?.isActive == true || clock() < maxOf(pauseUntil, nextPresetRead)) return
        mutable.update { it.copy(loadingPresets = true) }
        presetRead = scope.launch(jobs) {
            try {
                val presets = profile.presets()
                currentCoroutineContext().ensureActive()
                nextPresetRead = clock() + 300_000
                mutable.update { it.copy(statusPresets = presets) }
            } catch (e: SlackError) {
                currentCoroutineContext().ensureActive()
                nextPresetRead = clock() + (e.retrySeconds ?: 30).coerceIn(1, 3600) * 1000L
            } finally {
                if (isActive && profile === slack?.profile) mutable.update { it.copy(loadingPresets = false) }
            }
        }
    }

    fun loadStatus() {
        val profile = slack?.profile ?: return
        if (profileRead?.isActive == true || screen.savingStatus) return
        profileRead = scope.launch(jobs) {
            try {
                statusLock.withLock {
                    val status = profile.get()
                    currentCoroutineContext().ensureActive()
                    displayStatus(status)
                }
            } catch (e: SlackError) {
                // A workspace can restrict profiles independently of reading messages.
                if (e.code == "invalid_auth" || e.code == "ratelimited") problem(e)
            }
        }
    }

    private fun watchScheduledStatus() {
        scheduledStart?.cancel()
        if (!visible) return
        val upcoming = screen.scheduled ?: return
        scheduledStart = scope.launch(jobs) {
            delay(upcoming.startsAt * 1000 - clock())
            deliverScheduledStatus() // Android's persisted job covers sleep and retries.
        }
    }

    fun saveStatus(status: ProfileStatus, startsAt: Long) {
        val profile = slack?.profile ?: return
        if (screen.savingStatus) return
        mutable.update { it.copy(savingStatus = true, error = null) }
        scope.launch(jobs) {
            try {
                statusLock.withLock {
                    status.validate()
                    val now = clock() / 1000
                    if (status.expiresAt != 0L && status.expiresAt <= maxOf(startsAt, now)) {
                        throw SlackError("invalid_status")
                    }
                    if (startsAt > 0) {
                        if (startsAt <= now || schedule == null) throw SlackError("schedule_failed")
                        val next = ScheduledStatus(status, startsAt)
                        schedule.replace(next)
                        mutable.update { it.copy(scheduled = next) }
                        watchScheduledStatus()
                    } else {
                        val updated = profile.set(status)
                        currentCoroutineContext().ensureActive()
                        displayStatus(updated)
                    }
                }
            } catch (e: SlackError) {
                problem(e)
            } finally {
                if (profile === slack?.profile) mutable.update { it.copy(savingStatus = false) }
            }
        }
    }

    fun cancelScheduledStatus() {
        try {
            schedule?.replace(null)
            scheduledStart?.cancel()
            mutable.update { it.copy(scheduled = null) }
        } catch (_: SlackError) {
            error(UiError(R.string.error_cancel))
        }
    }

    /** Returns true only if Android should retry. Never publish an expired or superseded status. */
    suspend fun deliverScheduledStatus(): Boolean = statusLock.withLock {
        val profile = slack?.profile ?: return@withLock false
        val next = screen.scheduled ?: return@withLock false
        val now = clock() / 1000
        if (next.startsAt > now) return@withLock true
        try {
            if (next.status.expiresAt == 0L || next.status.expiresAt > now) {
                val updated = profile.set(next.status)
                currentCoroutineContext().ensureActive()
                if (profile !== slack?.profile || screen.scheduled != next) return@withLock false
                displayStatus(updated)
            }
        } catch (e: SlackError) {
            if (profile !== slack?.profile || screen.scheduled != next) return@withLock false
            if (e.code == "offline" || e.code == "ratelimited" || e.code.startsWith("http_5")) return@withLock true
            problem(e)
            if (slack == null) return@withLock false
        }
        try {
            schedule?.replace(null)
            mutable.update { it.copy(scheduled = null) }
        } catch (_: SlackError) {
            return@withLock true
        }
        false
    }

    fun setPresence(value: Presence, activeMinutes: Int? = null, startActive: () -> Unit = {}) {
        require(activeMinutes == null || (value == Presence.ACTIVE && activeMinutes > 0))
        val client = slack ?: return
        presenceWrite?.cancel()
        if (value != Presence.ACTIVE) setActiveMode(false)
        presenceWrite = scope.launch(jobs) {
            try {
                // Slack supports only auto and manual away. Active is a local
                // socket policy, never a fabricated server result.
                client.presence(if (value == Presence.ACTIVE) Presence.AUTO else value)
                currentCoroutineContext().ensureActive()
                if (value == Presence.ACTIVE) {
                    setActiveMode(true, activeMinutes?.let { clock() + it * 60_000L })
                    startActive()
                }
                // The original tap may have reached Slack while manual Away was still set.
                if (visible && value == Presence.AUTO) client.connection?.reportFocus()
                monitor()
            } catch (e: SlackError) { problem(e) }
        }
    }
}
