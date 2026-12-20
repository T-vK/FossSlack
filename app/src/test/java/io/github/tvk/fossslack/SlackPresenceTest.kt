package io.github.tvk.fossslack

import java.net.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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

    @Test fun optedInBackgroundActivityStartsOnlyOnHelloAndSurvivesReconnectUntilDisabled() = runBlocking {
        withTimeout(5_000) {
            repeat(3) { upgrade() }
            presence.foreground(false)
            presence.keepActive(true)
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            repeat(3) { attempt ->
                if (attempt == 2) presence.keepActive(false)
                if (attempt > 0) {
                    presence.networkChanged()
                    stopped.receive()
                }
                val peer = opened.receive()
                assertNull(withTimeoutOrNull(100) { messages.receive() })
                peer.send("""{"type":"hello"}""")
                callbacks.receive()
                if (attempt < 2) assertEquals("polling", nextTickle().getValue("reason").jsonPrimitive.content)
                assertNull(withTimeoutOrNull(100) { messages.receive() })
                assertTrue(callbacks.tryReceive().isFailure)
            }
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun enablingWhileConnectedSignalsImmediatelyResamplesTheDelayAndStopsOnDisable() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val delays = AtomicLong()
            val socket = SlackPresence(session, client, keepActiveDelayMillis = {
                if (delays.incrementAndGet() == 1L) 100L else 200L
            })
            socket.foreground(false)
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { socket.connect { callbacks.trySend(Unit) } }
            opened.receive().send("""{"type":"hello"}""")
            callbacks.receive()
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertEquals(0L, delays.get())

            socket.keepActive(true)
            socket.keepActive(true)
            repeat(3) {
                callbacks.receive()
                assertEquals("polling", nextTickle().getValue("reason").jsonPrimitive.content)
            }
            socket.keepActive(false)
            assertTrue(delays.get() >= 2)
            assertNull(withTimeoutOrNull(400) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)
            assertTrue(socket.connected.value)
            assertEquals(1, server.requestCount)

            socket.foreground(true)
            callbacks.receive()
            assertEquals("focus", nextTickle().getValue("reason").jsonPrimitive.content)
            socket.userInteraction()
            callbacks.receive()
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun activeModeReschedulesFromTheLastRealKeydownAndBoundsEveryInterval() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val time = TestCoroutineScheduler()
            val sent = mutableListOf<Long>()
            val socket = SlackPresence(session, client, { time.currentTime }, heartbeatMillis = 300_000L)
            socket.keepActive(true)
            val job = launch(StandardTestDispatcher(time)) {
                socket.connect { sent.add(time.currentTime) }
            }
            try {
                time.runCurrent()
                opened.receive().send("""{"type":"hello"}""")
                // Only the local WebSocket handshake uses real time.
                while (!socket.connected.value) {
                    delay(5)
                    time.runCurrent()
                }
                assertEquals("focus", nextTickle().getValue("reason").jsonPrimitive.content)
                assertEquals("polling", nextTickle().getValue("reason").jsonPrimitive.content)
                time.advanceTimeBy(19_999)
                socket.userInteraction()
                time.runCurrent()
                assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
                // The original 20–25s timer must be cancelled. The new one cannot fire until 39,999.
                time.advanceTimeBy(20_000)
                assertEquals(listOf(0L, 19_999L), sent)

                time.advanceTimeBy(250_000)
                val intervals = sent.drop(1).zipWithNext { a, b -> b - a }
                assertTrue(intervals.size >= 10)
                assertTrue(intervals.all { it in 20_000L..25_000L })
                // A single missed activity frame still leaves less than a minute between signals.
                assertTrue(intervals.zipWithNext().all { (a, b) -> a + b <= 50_000L })
                val count = sent.size
                socket.keepActive(false)
                time.runCurrent()
                time.advanceTimeBy(30_000)
                assertEquals(count, sent.size)
            } finally {
                job.cancel()
                time.runCurrent()
            }
            stopped.receive()
        }
    }

    @Test fun queuedEnableCannotOutliveDisableAndRecentTapAvoidsADuplicateKeydown() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val callbacks = Channel<Unit>(Channel.UNLIMITED)
            val job = launch { presence.connect { callbacks.trySend(Unit) } }
            opened.receive().send("""{"type":"hello"}""")
            callbacks.receive()
            nextTickle()
            presence.keepActive(true)
            presence.keepActive(false)
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)

            presence.userInteraction()
            callbacks.receive()
            assertEquals("keydown", nextTickle().getValue("reason").jsonPrimitive.content)
            presence.keepActive(true)
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertTrue(callbacks.tryReceive().isFailure)
            presence.keepActive(false)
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

    @Test fun validTypingEventsReachTheUiWithoutPollingHistory() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            presence.observeSelf("U1")
            val frames = Channel<JsonObject>(Channel.UNLIMITED)
            val changes = Channel<String>(Channel.UNLIMITED)
            val collector = launch { presence.events.collect { frames.send(it) } }
            val watcher = launch { presence.changes.collect { changes.send(it) } }
            val connected = Channel<Unit>(Channel.CONFLATED)
            val job = launch { presence.connect { connected.trySend(Unit) } }
            val peer = opened.receive()
            peer.send("""{"type":"user_typing","channel":"C1","user":"U3"}""")
            peer.send("""{"type":"hello"}""")
            connected.receive()
            peer.send("""{"type":"user_typing","channel":"C1","user":"U1"}""")
            peer.send("""{"type":"user_typing","channel":"C1","user":"U2","thread_ts":"invalid"}""")
            peer.send("""{"type":"user_typing","channel":"bad","user":"U2"}""")
            val valid = """{"type":"user_typing","channel":"C1","user":"U2","thread_ts":"5.4"}"""
            peer.send(valid)
            assertEquals(Json.parseToJsonElement(valid), frames.receive())
            assertTrue(changes.tryReceive().isFailure)
            job.cancelAndJoin()
            collector.cancelAndJoin()
            watcher.cancelAndJoin()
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

    private suspend fun subscription(vararg users: String): Long {
        val frame = Json.parseToJsonElement(messages.receive()).jsonObject
        assertEquals("presence_sub", frame.getValue("type").jsonPrimitive.content)
        assertEquals(buildJsonArray { users.forEach { add(it) } }, frame["ids"])
        return frame.getValue("id").jsonPrimitive.long.also { assertTrue(it > 0) }
    }

    @Test fun liveMembersReplaceTheSubscriptionWithoutDisturbingSelfOrReconnecting() = runBlocking {
        withTimeout(5_000) {
            repeat(2) { upgrade() }
            presence.observeSelf("U1")
            val job = launch { presence.connect {} }
            val peer = opened.receive()
            presence.observeMembers(setOf("U2", "W3", "U1", "C4", "U1,U2", "U" + "A".repeat(100)))
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            peer.send("""{"type":"hello"}""")
            val first = subscription("U1", "U2", "W3")
            nextTickle()
            presence.observeMembers(setOf("W3", "U2"))
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            peer.send("""{"type":"presence_change","users":["U2","W3","W4",null,{}],"presence":"active"}""")
            presence.memberPresence.first { it.size == 2 }
            assertEquals(mapOf("U2" to true, "W3" to true), presence.memberPresence.value)
            assertNull(presence.selfPresence.value)
            peer.send("""{"type":"presence_change","user":"W3","presence":"away"}""")
            presence.memberPresence.first { it["W3"] == false }
            presence.observeMembers(setOf("U2", "W4"))
            assertEquals(mapOf("U2" to true), presence.memberPresence.value)
            subscription("U1", "U2", "W4")
            peer.send("""{"type":"error","reply_to":$first}""")
            peer.send("""{"type":"presence_change","user":"W3","presence":"active"}""")
            peer.send("""{"type":"presence_change","user":"W4","presence":"unknown"}""")
            peer.send("""{"type":"presence_change","users":["U2","U1"],"presence":"away"}""")
            presence.memberPresence.first { it["U2"] == false }
            assertEquals(false, presence.selfPresence.value)
            assertEquals(mapOf("U2" to false), presence.memberPresence.value)
            assertEquals(1, server.requestCount)

            presence.networkChanged()
            stopped.receive()
            val next = opened.receive()
            assertTrue(presence.memberPresence.value.isEmpty())
            assertNull(presence.selfPresence.value)
            next.send("""{"type":"hello"}""")
            subscription("U1", "U2", "W4")
            next.send("""{"type":"presence_change","user":"W4","presence":"active"}""")
            presence.memberPresence.first { it["W4"] == true }
            presence.observeMembers(emptySet())
            assertTrue(presence.memberPresence.value.isEmpty())
            subscription("U1")
            next.send("""{"type":"presence_change","users":["W4","U1"],"presence":"active"}""")
            presence.selfPresence.first { it == true }
            assertTrue(presence.memberPresence.value.isEmpty())
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun memberCountIsBoundedAndRejectedBatchFallsBackToSelfOnlyOnce() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            presence.observeSelf("W1")
            presence.observeMembers((1..150).map { "U$it" }.toSet())
            val job = launch { presence.connect {} }
            val peer = opened.receive()
            peer.send("""{"type":"hello"}""")
            val id = subscription("W1", *(1..100).map { "U$it" }.toTypedArray())
            nextTickle()
            peer.send("""{"type":"presence_change","users":["U1","U101"],"presence":"active"}""")
            presence.memberPresence.first { it.isNotEmpty() }
            assertEquals(mapOf("U1" to true), presence.memberPresence.value)
            peer.send("""{"ok":false,"reply_to":$id}""")
            subscription("W1")
            assertTrue(presence.memberPresence.value.isEmpty())
            presence.observeMembers(setOf("U15"))
            peer.send("""{"type":"presence_change","users":["U15","W1"],"presence":"active"}""")
            presence.selfPresence.first { it == true }
            assertTrue(presence.memberPresence.value.isEmpty())
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertEquals(1, server.requestCount)
            assertTrue(presence.connected.value)
            job.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun selfSubscriptionHandlesSingleAndBatchedChangesAndResetsBetweenSockets() = runBlocking {
        withTimeout(5_000) {
            repeat(2) { upgrade() }
            presence.foreground(false)
            presence.observeSelf("W12")
            val markers = Channel<String>(Channel.UNLIMITED)
            val collector = launch { presence.changes.collect { markers.send(it) } }
            val job = launch { presence.connect {} }
            val peer = opened.receive()
            assertNull(presence.selfPresence.value)
            peer.send("""{"type":"hello"}""")
            subscription("W12")
            peer.send("""{"type":"presence_change","user":"W123","presence":"active"}""")
            peer.send("""{"type":"presence_change","users":["U1","U12"],"presence":"away"}""")
            peer.send("""{"type":"presence_change","user":"W12","presence":"unknown"}""")
            peer.send("""{"type":"message","channel":"D1"}""")
            assertEquals("D1", markers.receive())
            assertNull(presence.selfPresence.value)
            peer.send("""{"type":"presence_change","users":["U1","W12"],"presence":"active"}""")
            presence.selfPresence.first { it == true }
            peer.send("""{"type":"presence_change","user":"W12","presence":"away"}""")
            presence.selfPresence.first { it == false }
            presence.networkChanged()
            presence.connected.first { !it }
            assertNull(presence.selfPresence.value)
            stopped.receive()
            val next = opened.receive()
            next.send("""{"type":"hello"}""")
            subscription("W12")
            next.send("""{"type":"presence_change","user":"W12","presence":"active"}""")
            presence.selfPresence.first { it == true }
            job.cancelAndJoin()
            collector.cancelAndJoin()
            assertNull(presence.selfPresence.value)
            stopped.receive()
        }
    }

    @Test fun rejectedSelfSubscriptionLeavesTheSameSocketReadyForMessages() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            presence.foreground(false)
            presence.observeSelf("U1")
            val markers = Channel<String>(Channel.UNLIMITED)
            val collector = launch { presence.changes.collect { markers.send(it) } }
            val job = launch { presence.connect {} }
            val peer = opened.receive()
            peer.send("""{"type":"hello"}""")
            val id = subscription("U1")
            peer.send("""{"type":"error","reply_to":$id,"error":{"code":1}}""")
            peer.send("""{"type":"presence_change","user":"U1","presence":"active"}""")
            peer.send("""{"type":"message","channel":"D1"}""")
            assertEquals("D1", markers.receive())
            assertNull(presence.selfPresence.value)
            assertTrue(presence.connected.value)
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertEquals(1, server.requestCount)
            job.cancelAndJoin()
            collector.cancelAndJoin()
            stopped.receive()
        }
    }

    @Test fun malformedIdentityDoesNotSubscribe() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            presence.foreground(false)
            presence.observeSelf("U1,U2")
            val job = launch { presence.connect {} }
            opened.receive().send("""{"type":"hello"}""")
            presence.connected.first { it }
            assertNull(withTimeoutOrNull(100) { messages.receive() })
            assertNull(presence.selfPresence.value)
            job.cancelAndJoin()
            stopped.receive()
        }
    }
}
