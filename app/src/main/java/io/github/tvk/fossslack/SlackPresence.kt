package io.github.tvk.fossslack

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.*
import okhttp3.*
import java.util.concurrent.atomic.AtomicReference

/**
 * One foreground Slack connection. Message events invalidate the corresponding history.
 * Slack’s Web API remains authoritative. Polling still catches up after gaps or disconnects.
 */
internal class SlackPresence(
    private val session: Session,
    client: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) : PresenceConnection {
    // The web gateway requires the session in the handshake URL. Never follow a
    // redirect, pass the URL to a logger, or surface transport exceptions to the UI.
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
    private val input = AtomicReference<Channel<Unit>?>(null)

    override val changes = MutableSharedFlow<String>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override fun userInteraction() {
        input.get()?.trySend(Unit)
    }

    override suspend fun connect(onConnected: () -> Unit) {
        val focusTime = clock()
        var backoff = 2_000L
        while (currentCoroutineContext().isActive) {
            val start = clock()
            val listener = Gateway()
            val url = HttpUrl.Builder().scheme("https").host("wss-primary.slack.com")
                .addQueryParameter("token", session.token)
                .addQueryParameter("gateway_server", session.teamId + "-1")
                .addQueryParameter("slack_client", "desktop")
                .addQueryParameter("batch_presence_aware", "1")
                .build()
            val request = Request.Builder().url(url)
                .header("Cookie", session.workspaceCookie)
                .header("Origin", "https://app.slack.com")
                .header("User-Agent", "FossSlack/Android").build()
            val socket = client.newWebSocket(request, listener)
            try {
                if (withTimeoutOrNull(15_000) { listener.hello.await() } == true) {
                    listen(socket, listener, focusTime, onConnected)
                }
            } finally {
                socket.cancel()
            }
            if (clock() - start >= 60_000) backoff = 2_000L
            delay(maxOf(backoff, listener.retryAfter))
            backoff = (backoff * 2).coerceAtMost(120_000L)
        }
    }

    private suspend fun listen(
        socket: WebSocket,
        gateway: Gateway,
        focusTime: Long,
        onConnected: () -> Unit,
    ) = coroutineScope {
        var id = 0L
        fun send(type: String, reason: String? = null) {
            val frame = buildJsonObject {
                put("type", type)
                put("id", ++id)
                if (reason != null) put("reason", reason)
            }
            if (!socket.send(frame.toString())) gateway.closed.complete(Unit)
        }
        // A reconnect minutes later is not a new focus event.
        val now = clock()
        var lastSignal = focusTime
        if (now - focusTime < 20_000) {
            send("tickle", "focus")
            lastSignal = now
        }
        val events = Channel<Unit>(Channel.CONFLATED)
        input.set(events)
        val activity = launch {
            for (event in events) {
                val time = clock()
                val elapsed = time - lastSignal
                if (elapsed < 20_000) continue
                send("tickle", "keydown")
                lastSignal = time
                if (elapsed >= 60_000) onConnected() // Recheck after returning from idle.
            }
        }
        val heartbeat = launch {
            while (isActive) {
                delay(10_000)
                send("ping")
                if (withTimeoutOrNull(10_000) { gateway.pongs.receive() } == null) {
                    gateway.closed.complete(Unit)
                    break
                }
            }
        }
        try {
            onConnected()
            gateway.closed.await()
        } finally {
            input.compareAndSet(events, null)
            events.close()
            activity.cancel()
            heartbeat.cancel()
        }
    }

    private inner class Gateway : WebSocketListener() {
        val hello = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Unit>()
        val pongs = Channel<Unit>(Channel.CONFLATED)
        @Volatile var retryAfter = 0L

        override fun onMessage(webSocket: WebSocket, text: String) {
            // Keep only the room ID, never message bodies. Background delivery is independent.
            if (text.length > 1_048_576) return
            val frame = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return
            when ((frame["type"] as? JsonPrimitive)?.content) {
                "hello" -> hello.complete(true)
                "pong" -> pongs.trySend(Unit)
                "message" -> {
                    val room = (frame["channel"] as? JsonPrimitive)?.contentOrNull
                    if (hello.isCompleted && room != null && room.matches(Regex("[CDG][A-Z0-9]{1,32}"))) {
                        changes.tryEmit(room)
                    }
                }
                "error" -> terminate()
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

        private fun terminate() {
            hello.complete(false)
            closed.complete(Unit)
        }
    }
}
