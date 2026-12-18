package io.github.tvk.fossslack

import java.net.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SlackPresenceTest {
    private val session = Session("xoxc-localfixture", "T1", "d=fixture")
    private val server = MockWebServer().apply { start() }
    private val original = CompletableDeferred<Request>()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
        // Inspect the intended destination, but route every connection to the local fixture.
        val request = chain.request()
        original.complete(request)
        val local = server.url("/").newBuilder().encodedQuery(request.url.encodedQuery).build()
        chain.proceed(request.newBuilder().url(local).build())
    }.build()
    private val now = AtomicLong(100_000L)
    private val presence = SlackPresence(session, client, now::get)
    private val connected = CompletableDeferred<Unit>()
    private val opened = Channel<WebSocket>(Channel.UNLIMITED)
    private val stopped = Channel<Unit>(Channel.UNLIMITED)
    private val messages = Channel<String>(Channel.UNLIMITED)

    @After fun finish() { server.shutdown() }

    private fun upgrade() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.trySend(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.trySend(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                stopped.trySend(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Immediate cancellation can end the transport without a close frame.
                stopped.trySend(Unit)
            }
        }))
    }

    private suspend fun nextTickle(): JsonObject {
        val frame = Json.parseToJsonElement(messages.receive()).jsonObject
        assertEquals("tickle", frame.getValue("type").jsonPrimitive.content)
        assertTrue(frame.getValue("id").jsonPrimitive.int > 0)
        return frame
    }

    @Test fun scopedHandshakeWaitsForHelloAndThrottlesRealInput() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            val peer = opened.receive()
            val request = original.await()
            // OkHttp normalizes wss to https before passing it to interceptors.
            assertEquals("https", request.url.scheme)
            assertEquals("wss-primary.slack.com", request.url.host)
            assertEquals(443, request.url.port)
            assertEquals(session.token, request.url.queryParameter("token"))
            assertEquals("T1-1", request.url.queryParameter("gateway_server"))
            assertEquals(session.workspaceCookie, request.header("Cookie"))
            assertFalse(request.url.query.orEmpty().contains(session.workspaceCookie))
            assertTrue(callbacks.tryReceive().isFailure)
            assertFalse(presence.connected.value)
            assertTrue(peer.send("""{"type":"hello"}"""))
            callbacks.receive()
            assertTrue(presence.connected.value)
            val focus = nextTickle()
            assertEquals("focus", focus.getValue("reason").jsonPrimitive.content)
            assertTrue(callbacks.tryReceive().isFailure)

            presence.userInteraction()
            callbacks.receive()
            val keydown = nextTickle()
            assertEquals("keydown", keydown.getValue("reason").jsonPrimitive.content)
            assertNotEquals(focus["id"], keydown["id"])
            now.addAndGet(19_999)
            presence.userInteraction()
            assertNull(withTimeoutOrNull(200) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)
            now.incrementAndGet()
            presence.userInteraction()
            callbacks.receive()
            assertNotEquals(keydown["id"], nextTickle()["id"])
            job.cancelAndJoin()
            stopped.receive()
            assertFalse(presence.connected.value)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun explicitAutoRefreshesFocusEvenDuringKeydownCooldownAndOnlyWhileVisible() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            opened.receive().send("""{"type":"hello"}""")
            callbacks.receive()
            nextTickle()
            presence.userInteraction()
            callbacks.receive()
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            presence.reportFocus()
            callbacks.receive()
            assertEquals("focus", nextTickle().getValue("reason").jsonPrimitive.content)
            presence.userInteraction()
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            presence.foreground(false)
            presence.reportFocus()
            presence.userInteraction()
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun freshInputQueuedWithFocusBeforeHelloSendsBothAndRefreshesOnce() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            presence.foreground(false)
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            val peer = opened.receive()
            presence.foreground(true)
            presence.userInteraction()
            presence.userInteraction()
            peer.send("""{"type":"hello"}""")
            callbacks.receive()
            assertEquals("focus", nextTickle().getValue("reason").jsonPrimitive.content)
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun delayedHelloKeepsOnlyTheLatestRealInputAndDropsStaleFocus() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val job = launch { presence.connect {} }
            val peer = opened.receive()
            presence.userInteraction()
            now.addAndGet(30_000)
            presence.userInteraction()
            now.addAndGet(19_999)
            peer.send("""{"type":"hello"}""")
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun rejectedHandshakeRetainsRecentInputForOneSuccessfulConnectionOnly() = runBlocking {
        withTimeout(5_000) {
            repeat(3) { upgrade() }
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            val rejected = opened.receive()
            now.addAndGet(30_000)
            presence.userInteraction()
            rejected.send("""{"type":"error","error":{"code":1}}""")
            stopped.receive()
            assertTrue(messages.tryReceive().isFailure)
            assertTrue(callbacks.tryReceive().isFailure)
            presence.networkChanged()
            opened.receive().send("""{"type":"hello"}""")
            callbacks.receive()
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            presence.networkChanged()
            stopped.receive()
            opened.receive().send("""{"type":"hello"}""")
            callbacks.receive()
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun inputDuringReconnectIsDeliveredUnlessItExpiredOrTheAppWasHidden() = runBlocking {
        withTimeout(5_000) {
            repeat(4) { upgrade() }
            val job = launch { presence.connect {} }
            opened.receive().send("""{"type":"hello"}""")
            nextTickle()
            repeat(3) { attempt ->
                presence.networkChanged()
                val next = opened.receive()
                stopped.receive()
                now.addAndGet(30_000)
                presence.userInteraction()
                when (attempt) {
                    1 -> now.addAndGet(20_000)
                    2 -> presence.foreground(false)
                }
                next.send("""{"type":"hello"}""")
                presence.connected.first { it }
                if (attempt == 0) assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
                assertNull(withTimeoutOrNull(100) { messages.receive() })
            }
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun forwardsOnlyValidMessageRoomIdsFromTheLiveConnection() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val changes = Channel<String>(Channel.UNLIMITED)
            val collector = launch { presence.changes.collect { changes.send(it) } }
            val job = launch { presence.connect { connected.complete(Unit) } }
            val peer = opened.receive()
            peer.send("""{"type":"message","channel":"DBEFORE"}""")
            peer.send("""{"type":"hello"}""")
            connected.await()
            peer.send("""{"type":"user_typing","channel":"CTYPING"}""")
            peer.send("""{"type":"message","channel":"not a room"}""")
            peer.send("""{"type":"message","channel":"D1","text":"${"x".repeat(4096)}"}""")
            peer.send("""{"type":"message","channel":"C1","thread_ts":"123.456"}""")
            assertEquals("D1", changes.receive())
            assertEquals("C1", changes.receive())
            job.cancelAndJoin()
            collector.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun cancellingBeforeHelloClosesTheSocketWithoutAnnouncingActivity() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val job = launch { presence.connect { connected.complete(Unit) } }
            opened.receive()
            presence.userInteraction()
            job.cancelAndJoin()
            stopped.receive()
            assertFalse(connected.isCompleted)
            assertFalse(presence.connected.value)
            assertTrue(messages.tryReceive().isFailure)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun backgroundReceivesValidatedMessagesButOnlyFocusAndLiveInputSignalActivity() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            presence.foreground(false)
            val frames = Channel<JsonObject>(Channel.UNLIMITED)
            val collector = launch { presence.events.collect { frames.send(it) } }
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            val peer = opened.receive()
            peer.send("""{"type":"message","channel":"DBEFORE","ts":"1.0"}""")
            peer.send("""{"type":"hello"}""")
            callbacks.receive()
            assertTrue(presence.connected.value)
            presence.userInteraction()
            peer.send("""{"type":"message","channel":"D1","ts":"broken"}""")
            peer.send("""{"type":"message","channel":"bad","ts":"2.0"}""")
            peer.send("""{"type":"user_typing","channel":"D1","ts":"3.0"}""")
            val valid = """{"type":"message","channel":"D1","ts":"4.0","user":"U2","text":"Hello"}"""
            peer.send(valid)
            assertEquals(Json.parseToJsonElement(valid), frames.receive())
            assertNull(withTimeoutOrNull(100) { messages.receive() })

            presence.foreground(true)
            callbacks.receive()
            assertEquals("focus", nextTickle().getValue("reason").jsonPrimitive.content)
            now.addAndGet(25_000)
            presence.userInteraction() // queued, then hidden before the coroutine consumes it
            presence.foreground(false)
            presence.userInteraction()
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertTrue(presence.connected.value)
            assertEquals(1, server.requestCount)
            job.cancelAndJoin()
            collector.cancelAndJoin()
            stopped.receive()
            assertFalse(presence.connected.value)
        }
    }

    @Test fun missingOrStaleHeartbeatReplyClosesTheSocketAndNetworkRecoveryBypassesBackoff() = runBlocking {
        withTimeout(5_000) {
            val socket = SlackPresence(session, client, now::get, heartbeatMillis = 300)
            socket.foreground(false)
            upgrade()
            upgrade()
            val job = launch { socket.connect {} }
            val peer = opened.receive()
            peer.send("""{"type":"hello"}""")
            socket.connected.first { it }
            val ping = Json.parseToJsonElement(messages.receive()).jsonObject
            assertEquals("ping", ping.getValue("type").jsonPrimitive.content)
            val reply = """{"type":"pong","reply_to":${ping.getValue("id")}}"""
            peer.send(reply)
            val second = Json.parseToJsonElement(messages.receive()).jsonObject
            assertNotEquals(ping["id"], second["id"])
            peer.send(reply) // an old response must not keep an unresponsive connection alive
            socket.connected.first { !it }
            stopped.receive()
            socket.networkChanged()
            val newPeer = withTimeout(1_500) { opened.receive() }
            assertFalse(socket.connected.value)
            newPeer.send("""{"type":"hello"}""")
            socket.connected.first { it }
            job.cancelAndJoin()
            stopped.receive()
            assertFalse(socket.connected.value)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun routeChangeReplacesTheSocketWithoutInventingAForegroundTransition() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            upgrade()
            val job = launch { presence.connect {} }
            opened.receive().send("""{"type":"hello"}""")
            presence.connected.first { it }
            nextTickle()
            presence.networkChanged()
            val next = opened.receive()
            stopped.receive()
            assertFalse(presence.connected.value)
            next.send("""{"type":"hello"}""")
            presence.connected.first { it }
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            job.cancelAndJoin()
            stopped.receive()
            assertFalse(presence.connected.value)
        }
    }

    @Test fun networkChangesCannotSkipSlacksRetryAfter() = runBlocking {
        withTimeout(5_000) {
            val idle = CompletableDeferred<Unit>()
            client.dispatcher.idleCallback = Runnable { idle.complete(Unit) }
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "60"))
            upgrade()
            val job = launch { presence.connect {} }
            idle.await()
            presence.networkChanged()
            assertNull(withTimeoutOrNull(150) { opened.receive() })
            assertEquals(1, server.requestCount)
            assertFalse(presence.connected.value)
            now.addAndGet(60_000)
            presence.networkChanged()
            val peer = withTimeout(1_500) { opened.receive() }
            peer.send("""{"type":"hello"}""")
            presence.connected.first { it }
            job.cancelAndJoin()
            stopped.receive()
            assertFalse(presence.connected.value)
        }
    }

    @Test fun immediateStopAndRestartCannotEraseNewConnectionStateOrInput() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            upgrade()
            val first = launch { presence.connect {} }
            opened.receive().send("""{"type":"hello"}""")
            presence.connected.first { it }
            nextTickle()
            presence.foreground(false)
            first.cancel()
            // Start the replacement before giving the old job a chance to release its socket.
            val next = launch(start = CoroutineStart.UNDISPATCHED) { presence.connect {} }
            val peer = opened.receive()
            first.join()
            stopped.receive()
            assertFalse(presence.connected.value)
            peer.send("""{"type":"hello"}""")
            presence.connected.first { it }
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            presence.foreground(true)
            assertEquals("focus", nextTickle().getValue("reason").jsonPrimitive.content)
            now.addAndGet(25_000)
            presence.userInteraction()
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            assertTrue(presence.connected.value)
            next.cancelAndJoin()
            stopped.receive()
            assertFalse(presence.connected.value)
        }
    }

    @Test fun redirectCannotForwardCredentials() = runBlocking {
        withTimeout(5_000) {
            val idle = CompletableDeferred<Unit>()
            client.dispatcher.idleCallback = Runnable { idle.complete(Unit) }
            server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/leak")))
            server.enqueue(MockResponse().setResponseCode(403))
            val job = launch { presence.connect { connected.complete(Unit) } }
            idle.await()
            job.cancelAndJoin()
            assertEquals(1, server.requestCount)
            assertFalse(connected.isCompleted)
        }
    }
}
