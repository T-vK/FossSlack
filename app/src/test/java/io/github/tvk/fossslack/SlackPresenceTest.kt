package io.github.tvk.fossslack

import java.net.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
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
    private val opened = CompletableDeferred<WebSocket>()
    private val stopped = CompletableDeferred<Unit>()
    private val messages = Channel<String>(Channel.UNLIMITED)

    @After fun finish() { server.shutdown() }

    private fun upgrade() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.trySend(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                stopped.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Immediate cancellation can end the transport without a close frame.
                stopped.complete(Unit)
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
            val job = launch { presence.connect { connected.complete(Unit) } }
            val peer = opened.await()
            val request = original.await()
            // OkHttp normalizes wss to https before passing it to interceptors.
            assertEquals("https", request.url.scheme)
            assertEquals("wss-primary.slack.com", request.url.host)
            assertEquals(443, request.url.port)
            assertEquals(session.token, request.url.queryParameter("token"))
            assertEquals("T1-1", request.url.queryParameter("gateway_server"))
            assertEquals(session.workspaceCookie, request.header("Cookie"))
            assertFalse(request.url.query.orEmpty().contains(session.workspaceCookie))
            assertFalse(connected.isCompleted)
            assertTrue(peer.send("""{"type":"hello"}"""))
            connected.await()
            val focus = nextTickle()
            assertEquals("focus", focus.getValue("reason").jsonPrimitive.content)

            now.addAndGet(19_999)
            presence.userInteraction()
            assertNull(withTimeoutOrNull(200) { messages.receive() })
            now.incrementAndGet()
            presence.userInteraction()
            assertNotEquals(focus["id"], nextTickle()["id"])
            job.cancelAndJoin()
            stopped.await()
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun forwardsOnlyValidMessageRoomIdsFromTheLiveConnection() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val changes = Channel<String>(Channel.UNLIMITED)
            val collector = launch { presence.changes.collect { changes.send(it) } }
            val job = launch { presence.connect { connected.complete(Unit) } }
            val peer = opened.await()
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
            stopped.await()
        }
    }

    @Test fun cancellingBeforeHelloClosesTheSocketWithoutAnnouncingActivity() = runBlocking {
        withTimeout(5_000) {
            upgrade()
            val job = launch { presence.connect { connected.complete(Unit) } }
            opened.await()
            presence.userInteraction()
            job.cancelAndJoin()
            stopped.await()
            assertFalse(connected.isCompleted)
            assertTrue(messages.tryReceive().isFailure)
            assertEquals(1, server.requestCount)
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
