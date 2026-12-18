package io.github.tvk.fossslack

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
) {
    private val mutable = MutableStateFlow(Screen())
    val state = mutable.asStateFlow()
    private val screen get() = state.value
    private var slack: Slack? = null
    private var visible = false
    private var running = false
    private var jobs = SupervisorJob(scope.coroutineContext[Job])
    private var polling: Job? = null
    private var conversation: Job? = null
    private var tracker: Alerts? = null
    private var notificationRoom: String? = null
    private var pauseUntil = 0L
    private val drafts = mutableMapOf<String, String>()
    private val sending = mutableSetOf<String>()
    private val historyLock = Mutex()
    private val lastMarked = mutableMapOf<String, String>()
    private var transientProblem: String? = null

    fun restore(client: Slack?, alerts: Boolean = false) {
        reset()
        slack = client
        mutable.value = Screen(checkingLogin = client != null, alerts = alerts && client != null)
        if (client == null) return
        if (alerts) tracker = newTracker()
        monitor()
    }

    private fun reset() {
        jobs.cancel()
        jobs = SupervisorJob(scope.coroutineContext[Job])
        polling = null
        slack = null
        tracker = null
        pauseUntil = 0L
        drafts.clear()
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

    fun error(text: String?) { mutable.update { it.copy(error = text) } }

    private suspend fun problem(e: SlackError, automatic: Boolean = false) {
        currentCoroutineContext().ensureActive()
        if (e.code in setOf("invalid_auth", "account_inactive", "token_revoked", "token_expired", "not_authed", "wrong_workspace")) {
            logout()
            error("This Slack session has ended. Please sign in again.")
            return
        }
        if (e.code == "ratelimited") pauseUntil = clock() + (e.retrySeconds ?: 60).coerceIn(1, 3600) * 1000L
        val text = when (e.code) {
            "ratelimited" -> "Slack asked us to slow down. We’ll retry shortly."
            "offline" -> "Can’t reach Slack. Check your connection."
            "restricted_action", "no_permission", "missing_scope" -> "Slack denied this action in your workspace."
            "msg_too_long" -> "That message is too long. Shorten it and try again."
            else -> "Slack couldn’t complete the request (${e.code})."
        }
        if (automatic) transientProblem = text
        mutable.update { it.copy(checkingLogin = false, loading = false, error = text) }
    }

    fun foreground(value: Boolean) {
        if (visible == value) return
        visible = value
        monitor()
    }

    fun serviceRunning(enabled: Boolean) {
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

    fun disableAlerts() {
        tracker = null
        rememberAlerts(false)
        mutable.update { it.copy(alerts = false) }
        monitor()
    }

    fun refresh() { monitor(manual = true) }

    private fun monitor(manual: Boolean = false) {
        polling?.cancel()
        val client = slack ?: return
        if (!visible && !(screen.alerts && running) && !screen.checkingLogin) return
        polling = scope.launch(jobs) {
            var backoff = 0L
            var nextInbox = 0L
            if (manual) mutable.update { it.copy(loading = true, error = null) }
            do {
                val wait = pauseUntil - clock()
                if (wait > 0) delay(wait)
                try {
                    if (screen.account == null) {
                        val account = client.account()
                        currentCoroutineContext().ensureActive()
                        mutable.update { it.copy(account = account, checkingLogin = false, loading = true) }
                    }
                    val current = screen.room
                    if (current != null && visible) {
                        try {
                            loadRoom(client, current)
                        } catch (e: SlackError) {
                            if (e.code !in setOf("channel_not_found", "not_in_channel")) throw e
                            if (current.id == screen.room?.id) {
                                back()
                                error("You no longer have access to this conversation.")
                                return@launch
                            }
                        }
                    }
                    if (clock() >= nextInbox) {
                        val inbox = client.inbox()
                        currentCoroutineContext().ensureActive()
                        mutable.update { it.copy(inbox = inbox, loading = false) }
                        nextInbox = clock() + 15_000
                        notificationRoom?.let { id ->
                            notificationRoom = null
                            inbox.rooms.find { it.id == id }?.let(::open)
                        }
                        val activeTracker = tracker
                        activeTracker?.poll(inbox.rooms, client, { if (visible) screen.room?.id else null }) { room, msg ->
                            if (tracker === activeTracker && screen.alerts) post(room, msg)
                        }
                    }
                    if (screen.error == transientProblem) error(null)
                    backoff = 0
                } catch (e: SlackError) {
                    problem(e, true)
                    backoff = (backoff * 2).coerceIn(5_000, 120_000)
                }
                delay(maxOf(backoff, if (visible && screen.room != null) 5_000L else 15_000L))
            } while (visible || (running && screen.alerts))
        }
    }

    fun fromNotification(id: String) {
        val target = screen.inbox?.rooms?.find { it.id == id }
        if (target == null) notificationRoom = id else open(target)
    }

    fun startDirect(contact: Contact) {
        val client = slack ?: return
        if (screen.inbox?.contacts?.contains(contact) != true) return
        conversation?.cancel()
        mutable.update { it.copy(loading = true, error = null) }
        conversation = scope.launch(jobs) {
            val room = try {
                client.openDirect(contact.id)
            } catch (e: SlackError) {
                problem(e)
                return@launch
            }
            currentCoroutineContext().ensureActive()
            mutable.update { state ->
                state.copy(inbox = state.inbox?.let { it.copy(rooms = (listOf(room) + it.rooms).distinctBy(Room::id)) })
            }
            open(room)
        }
    }

    fun open(room: Room) {
        val client = slack ?: return
        conversation?.cancel()
        clearAlert(room.id)
        mutable.update { it.copy(room = room, messages = emptyList(), draft = drafts[room.id].orEmpty(),
            sending = room.id in sending, loading = true, error = null) }
        conversation = scope.launch(jobs) {
            try { loadRoom(client, room) } catch (e: SlackError) { problem(e) }
        }
    }

    private suspend fun loadRoom(client: Slack, room: Room) = historyLock.withLock {
        if (screen.room?.id != room.id) return@withLock
        val previous = screen.messages
        val rows = client.history(room.id, previous.lastOrNull()?.id)
        currentCoroutineContext().ensureActive()
        if (screen.room?.id != room.id) return@withLock
        val messages = (previous + rows).distinctBy { it.id }.takeLast(500)
        mutable.update { it.copy(messages = messages, loading = false) }
        val newest = messages.lastOrNull()?.id ?: return@withLock
        if (!visible || newest == lastMarked[room.id]) return@withLock
        tracker?.read(room.id, newest)
        if (newest.toBigDecimal() > room.lastRead.toBigDecimal()) client.mark(room.id, newest)
        lastMarked[room.id] = newest
        mutable.update { state ->
            state.copy(inbox = state.inbox?.let { list ->
                list.copy(rooms = list.rooms.map {
                    if (it.id == room.id) it.copy(unread = 0, mentions = 0, lastRead = newest) else it
                })
            })
        }
    }

    fun back() {
        conversation?.cancel()
        mutable.update { it.copy(room = null, messages = emptyList(), loading = false, draft = "", sending = false) }
        monitor()
    }

    fun draft(text: String) {
        val id = screen.room?.id ?: return
        if (id in sending) return
        drafts[id] = text
        mutable.update { it.copy(draft = text) }
    }

    fun send() {
        val client = slack ?: return
        val room = screen.room ?: return
        val text = screen.draft
        if (text.isBlank() || !sending.add(room.id)) return
        mutable.update { it.copy(sending = true, error = null) }
        scope.launch(jobs) {
            try {
                client.send(room.id, text)
                currentCoroutineContext().ensureActive()
                drafts.remove(room.id)
                if (screen.room?.id == room.id) {
                    mutable.update { it.copy(draft = "") }
                    loadRoom(client, room)
                }
            } catch (e: SlackError) {
                problem(e)
            } finally {
                if (slack === client) {
                    sending.remove(room.id)
                    if (screen.room?.id == room.id) mutable.update { it.copy(sending = false) }
                }
            }
        }
    }

    fun setPresence(value: Presence) {
        val client = slack ?: return
        scope.launch(jobs) {
            try {
                client.presence(value)
                currentCoroutineContext().ensureActive()
                monitor()
            } catch (e: SlackError) { problem(e) }
        }
    }
}
