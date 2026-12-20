package io.github.tvk.fossslack

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*
import kotlin.random.Random

private val eventRoom = Regex("[CDG][A-Z0-9]{1,32}")
private val eventUser = Regex("[UW][A-Z0-9]{1,32}")
private const val MAX_DM_MEMBERS = 100
private val eventTimestamp = Regex("[0-9]{1,14}(?:\\.[0-9]{1,9})?")
private const val ACTIVITY_INTERVAL = 20_000L

/** One gateway per signed-in session. Only explicit keep-active mode signals activity while hidden. */
internal class SlackPresence(
    private val session: Session,
    client: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val heartbeatMillis: Long = 10_000L,
    private val keepActiveDelayMillis: () -> Long = { Random.nextLong(20_000L, 25_001L) },
) : PresenceConnection {
    // The web gateway requires the session in the handshake URL. Never follow a
    // redirect, pass the URL to a logger, or surface transport exceptions to the UI.
    private val client = client.newBuilder().cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    private val owner = Mutex()
    private val network = MutableStateFlow(0L)
    private var retryAt = 0L
    private val online = MutableStateFlow(false)
    override val connected = online.asStateFlow()
    private val selfActive = MutableStateFlow<Boolean?>(null)
    override val selfPresence = selfActive.asStateFlow()
    private val memberActive = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    override val memberPresence = memberActive.asStateFlow()
    private var observedMembers = emptySet<String>()
    @Volatile private var observedUser: String? = null

    override fun observeSelf(userId: String) {
        observedUser = userId.takeIf(eventUser::matches)
    }

    override fun observeMembers(userIds: Set<String>) {
        val members = userIds.asSequence().filter { it != observedUser && eventUser.matches(it) }
            .take(MAX_DM_MEMBERS).toSet()
        synchronized(lock) {
            if (members == observedMembers) return
            observedMembers = members
            memberActive.value = memberActive.value.filterKeys { it in members }
            input?.trySend(Unit)
        }
    }

    override val changes = MutableSharedFlow<String>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    // No replay or persistence. A missing or slow subscriber can catch up via the Web API.
    override val events = MutableSharedFlow<JsonObject>(
        extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // An event belongs to one uninterrupted foreground session. A pending tap
    // cannot cross a pause/resume boundary, even if both changes occur in one main-loop turn.
    private class Focus(var pendingFocus: Long?) {
        var pendingInput: Long? = null
        var lastKeydown: Long? = null
    }
    private val lock = Any()
    // Each successful keydown replaces this token, cancelling the previous deadline.
    // A null token means disabled. A new token without a timestamp requests an immediate send.
    private class KeepActive(val sentAt: Long? = null)
    private val keepActiveMode = MutableStateFlow<KeepActive?>(null)
    private var visible = true
    private var focus: Focus? = null
    // The channel is only a wake-up. Pending timestamps survive a socket retry but
    // never a visibility change. Access is serialized with the actual frame sends.
    private var input: Channel<Unit>? = null

    private fun window(): Focus? {
        if (!visible) return null
        return focus ?: Focus(clock()).also { focus = it }
    }

    override fun foreground(visible: Boolean) {
        synchronized(lock) {
            if (this.visible == visible && (!visible || focus != null)) return
            this.visible = visible
            focus = if (visible) Focus(clock()) else null
            if (visible) input?.trySend(Unit)
        }
    }

    override fun userInteraction() {
        synchronized(lock) {
            val current = window() ?: return
            current.pendingInput = clock()
            input?.trySend(Unit)
        }
    }

    override fun reportFocus() {
        synchronized(lock) {
            val current = window() ?: return
            current.pendingFocus = clock()
            input?.trySend(Unit)
        }
    }

    override fun keepActive(enabled: Boolean) {
        synchronized(lock) {
            if (enabled == (keepActiveMode.value != null)) return
            keepActiveMode.value = if (enabled) KeepActive() else null
        }
    }

    override fun networkChanged() {
        network.update { it + 1 }
    }

    override suspend fun connect(onConnected: () -> Unit) = owner.withLock {
        synchronized(lock) { window() }
        // A new route cancels a stale handshake, socket or ordinary backoff.
        // collectLatest waits for teardown before starting the replacement.
        network.collectLatest {
            var backoff = 2_000L
            while (currentCoroutineContext().isActive) {
                delay(retryAt - clock()) // Server cooldown survives route changes and controller restarts.
                retryAt = 0L
                val start = clock()
                val gateway = Gateway()
                val socket = client.newWebSocket(request(), gateway)
                try {
                    if (withTimeoutOrNull(15_000) { gateway.hello.await() } == true && !gateway.closed.isCompleted) {
                        listen(socket, gateway, onConnected)
                    }
                } finally {
                    gateway.terminate()
                    online.value = false
                    socket.cancel()
                    if (gateway.retryAfter > 0) retryAt = clock() + gateway.retryAfter
                }
                if (clock() - start >= 60_000) backoff = 2_000L
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun request(): Request {
        val url = HttpUrl.Builder().scheme("https").host("wss-primary.slack.com")
            .addQueryParameter("token", session.token)
            .addQueryParameter("gateway_server", session.teamId + "-1")
            .addQueryParameter("slack_client", "desktop")
            .addQueryParameter("batch_presence_aware", "1")
            .build()
        return Request.Builder().url(url)
            .workspaceCookie(session)
            .header("Origin", "https://app.slack.com")
            .header("User-Agent", "FossSlack/Android").build()
    }

    private suspend fun listen(
        socket: WebSocket,
        gateway: Gateway,
        onConnected: () -> Unit,
    ) = coroutineScope {
        var id = 0L
        fun send(type: String, reason: String? = null, subscribe: Set<String>? = null): Long? = synchronized(lock) {
            if (gateway.closed.isCompleted) return null
            val frame = buildJsonObject {
                put("type", type)
                put("id", ++id)
                if (reason != null) put("reason", reason)
                if (subscribe != null) putJsonArray("ids") { subscribe.forEach { add(it) } }
            }
            if (subscribe != null) gateway.sentSubscription(id, subscribe)
            if (!socket.send(frame.toString())) {
                gateway.terminate()
                return null
            }
            id
        }

        // Each presence_sub replaces the complete list. Set equality avoids
        // subscribing again just because the inbox changed order.
        var requestedMembers: Set<String>? = null
        fun subscribe() {
            val self = gateway.self ?: return
            synchronized(lock) {
                if (gateway.rejected) return
                val members = if (gateway.membersRejected) emptySet() else observedMembers
                if (members == requestedMembers) return
                requestedMembers = members
                send("presence_sub", subscribe = setOf(self) + members)
            }
        }

        var lastInteraction: Long? = null
        var lastAutomatic: Long? = null
        fun signal(periodic: KeepActive? = null): Int = synchronized(lock) {
            if (periodic != null && periodic !== keepActiveMode.value) return 0
            val current = focus
            val now = clock()
            var count = 0
            val pending = current?.pendingFocus
            if (pending != null && now - pending < ACTIVITY_INTERVAL) {
                if (send("tickle", "focus") == null) return 0
                count++
            }
            current?.pendingFocus = null

            // Focus doesn't suppress the first genuine interaction. A rejected
            // frame stays pending for the next socket while the input is fresh.
            val interaction = current?.pendingInput
            val last = current?.lastKeydown
            val automaticAt = lastAutomatic
            val actual = interaction != null && now - interaction < ACTIVITY_INTERVAL &&
                (last == null || now - last >= ACTIVITY_INTERVAL) &&
                (keepActiveMode.value == null || automaticAt == null || now - automaticAt >= 1_000L)
            // An opt-in tap that just signaled activity already started this interval.
            val recent = lastInteraction
            if (periodic != null && periodic.sentAt == null && recent != null && now - recent < 1_000L) {
                keepActiveMode.value = KeepActive(recent)
            } else if (actual || periodic != null) {
                if (send("tickle", if (actual) "keydown" else "polling") == null) return count
                val sentAt = clock()
                if (actual) {
                    current?.lastKeydown = sentAt
                    lastInteraction = sentAt
                } else lastAutomatic = sentAt
                if (keepActiveMode.value != null) keepActiveMode.value = KeepActive(sentAt)
                count++
            }
            current?.pendingInput = null
            count
        }

        val inputs = Channel<Unit>(Channel.CONFLATED)
        synchronized(lock) {
            input = inputs
            subscribe()
            signal(keepActiveMode.value)
        }
        try {
            if (gateway.closed.isCompleted) return@coroutineScope
            online.value = true
            onConnected() // One initial refresh covers hello and any queued signals.
            launch {
                for (wake in inputs) {
                    subscribe()
                    repeat(signal()) { onConnected() }
                }
            }
            val recurring = launch {
                keepActiveMode.collectLatest { mode ->
                    if (mode == null) return@collectLatest
                    mode.sentAt?.let { sentAt ->
                        // Account for time spent handling callbacks before this timer started.
                        delay(keepActiveDelayMillis() - (clock() - sentAt))
                    }
                    repeat(signal(mode)) { onConnected() }
                }
            }
            val heartbeat = launch {
                while (isActive) {
                    delay(heartbeatMillis)
                    val ping = send("ping") ?: break
                    val answered = withTimeoutOrNull(heartbeatMillis) {
                        while (gateway.pongs.receive() != ping) { /* stale reply */ }
                        true
                    }
                    if (answered == null) {
                        gateway.terminate()
                        break
                    }
                }
            }
            gateway.closed.await()
            heartbeat.cancel()
            recurring.cancel()
        } finally {
            synchronized(lock) { input = null }
            inputs.cancel()
        }
    }

    private inner class Gateway : WebSocketListener() {
        val self = observedUser
        private var subscribed = emptySet<String>()
        var rejected = false
            private set
        var membersRejected = false
            private set
        private val subscriptionIds = ArrayDeque<Long>()

        fun sentSubscription(id: Long, ids: Set<String>) {
            subscribed = ids
            // A late rejection of a superseded request cannot undo its replacement.
            if (subscriptionIds.size == 8) subscriptionIds.removeFirst()
            subscriptionIds.addLast(id)
        }

        val hello = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Unit>()
        val pongs = Channel<Long>(Channel.CONFLATED)
        @Volatile var retryAfter = 0L

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (closed.isCompleted || text.length > 1_048_576) return
            val frame = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return
            if (closed.isCompleted) return
            val type = (frame["type"] as? JsonPrimitive)?.content
            if (type == "error" || (frame["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
                val reply = (frame["reply_to"] as? JsonPrimitive)?.longOrNull
                synchronized(lock) {
                    if (closed.isCompleted) return
                    if (reply != null && reply in subscriptionIds) {
                        if (reply != subscriptionIds.last() || subscribed.isEmpty()) return
                        // Try self alone once. If that fails, leave messaging and
                        // the HTTP fallback running until the next connection.
                        rejected = subscribed.size == 1
                        membersRejected = true
                        subscribed = emptySet()
                        selfActive.value = null
                        memberActive.value = emptyMap()
                        if (!rejected) input?.trySend(Unit)
                        return
                    }
                }
            }
            when (type) {
                "hello" -> hello.complete(true)
                "presence_change" -> {
                    val active = when ((frame["presence"] as? JsonPrimitive)?.content) {
                        "active" -> true
                        "away" -> false
                        else -> return
                    }
                    val users = (frame["users"] as? JsonArray).orEmpty()
                    val single = (frame["user"] as? JsonPrimitive)?.content
                    val updates = mutableMapOf<String, Boolean>()
                    synchronized(lock) {
                        if (closed.isCompleted || subscribed.isEmpty()) return
                        fun update(id: String?) {
                            if (id == null || id !in subscribed) return
                            if (id == self) selfActive.value = active
                            else if (id in observedMembers) updates[id] = active
                        }
                        update(single)
                        users.forEach { update((it as? JsonPrimitive)?.content) }
                        if (updates.isNotEmpty()) memberActive.value = memberActive.value + updates
                    }
                }
                "pong" -> (frame["reply_to"] as? JsonPrimitive)?.longOrNull?.let { pongs.trySend(it) }
                "user_typing" -> {
                    val room = (frame["channel"] as? JsonPrimitive)?.contentOrNull ?: return
                    val user = (frame["user"] as? JsonPrimitive)?.contentOrNull ?: return
                    val parent = (frame["thread_ts"] as? JsonPrimitive)?.contentOrNull
                    if (hello.isCompleted && user != self && eventRoom.matches(room) && eventUser.matches(user) &&
                        (parent == null || eventTimestamp.matches(parent))) {
                        // Never wake the history poll or a notification for a typing event.
                        events.tryEmit(frame)
                    }
                }
                "message" -> {
                    val room = (frame["channel"] as? JsonPrimitive)?.contentOrNull
                    if (!hello.isCompleted || room == null || !eventRoom.matches(room)) return
                    val ts = (frame["ts"] as? JsonPrimitive)?.contentOrNull
                    if (ts != null && eventTimestamp.matches(ts)) events.tryEmit(frame)
                    changes.tryEmit(room)
                }
                "error", "goodbye" -> terminate()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (response?.code == 429) {
                retryAfter = (response.header("Retry-After")?.toLongOrNull() ?: 60).coerceIn(1, 3600) * 1000
            } else if (response?.code in 400..499) retryAfter = 120_000L
            terminate()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = terminate()
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = terminate()

        fun terminate() {
            synchronized(lock) {
                // Late callbacks from a retired socket must not clear its replacement's state.
                if (closed.isCompleted) return
                selfActive.value = null
                memberActive.value = emptyMap()
                closed.complete(Unit)
                hello.complete(false)
            }
        }
    }
}
