package io.github.tvk.fossslack

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.*

private val eventRoom = Regex("[CDG][A-Z0-9]{1,32}")
private val eventTimestamp = Regex("[0-9]{1,14}(?:\\.[0-9]{1,9})?")
private const val ACTIVITY_INTERVAL = 20_000L

/** One gateway per signed-in session. Background alerts consume events without signaling input. */
internal class SlackPresence(
    private val session: Session,
    client: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val heartbeatMillis: Long = 10_000L,
) : PresenceConnection {
    // The web gateway requires the session in the handshake URL. Never follow a
    // redirect, pass the URL to a logger, or surface transport exceptions to the UI.
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    private val owner = Mutex()
    private val network = MutableStateFlow(0L)
    private var retryAt = 0L
    private val online = MutableStateFlow(false)
    override val connected = online.asStateFlow()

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
                    online.value = false
                    gateway.terminate()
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
            .header("Cookie", session.workspaceCookie)
            .header("Origin", "https://app.slack.com")
            .header("User-Agent", "FossSlack/Android").build()
    }

    private suspend fun listen(
        socket: WebSocket,
        gateway: Gateway,
        onConnected: () -> Unit,
    ) = coroutineScope {
        var id = 0L
        fun send(type: String, reason: String? = null): Long? = synchronized(lock) {
            if (gateway.closed.isCompleted) return null
            val frame = buildJsonObject {
                put("type", type)
                put("id", ++id)
                if (reason != null) put("reason", reason)
            }
            if (!socket.send(frame.toString())) {
                gateway.terminate()
                return null
            }
            id
        }

        fun signal(): Int = synchronized(lock) {
            val current = focus ?: return 0
            val now = clock()
            var count = 0
            val pending = current.pendingFocus
            if (pending != null && now - pending < ACTIVITY_INTERVAL) {
                if (send("tickle", "focus") == null) return 0
                count++
            }
            current.pendingFocus = null

            // Focus doesn't suppress the first genuine interaction. A rejected
            // frame stays pending for the next socket while the input is fresh.
            val interaction = current.pendingInput ?: return count
            val last = current.lastKeydown
            if (now - interaction < ACTIVITY_INTERVAL && (last == null || now - last >= ACTIVITY_INTERVAL)) {
                if (send("tickle", "keydown") == null) return count
                current.lastKeydown = now
                count++
            }
            current.pendingInput = null
            count
        }

        val inputs = Channel<Unit>(Channel.CONFLATED)
        synchronized(lock) {
            input = inputs
            signal()
        }
        try {
            if (gateway.closed.isCompleted) return@coroutineScope
            online.value = true
            onConnected() // One initial refresh covers hello and any queued signals.
            launch {
                for (wake in inputs) repeat(signal()) { onConnected() }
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
        } finally {
            synchronized(lock) { input = null }
            inputs.cancel()
        }
    }

    private inner class Gateway : WebSocketListener() {
        val hello = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Unit>()
        val pongs = Channel<Long>(Channel.CONFLATED)
        @Volatile var retryAfter = 0L

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (closed.isCompleted || text.length > 1_048_576) return
            val frame = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return
            if (closed.isCompleted) return
            when ((frame["type"] as? JsonPrimitive)?.content) {
                "hello" -> hello.complete(true)
                "pong" -> (frame["reply_to"] as? JsonPrimitive)?.longOrNull?.let { pongs.trySend(it) }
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
            closed.complete(Unit)
            hello.complete(false)
        }
    }
}
