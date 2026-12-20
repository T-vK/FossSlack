package io.github.tvk.fossslack

import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class NativeSessionTest {
    private val native = Session.native("xoxs-synthetic.token_1", "T1")
    private val web = Session("xoxc-localfixture", "T1", "d=fixture")

    @Test fun reselectingTheSameValidAccountKeepsItsSessionWithoutBlockingChanges() = runBlocking {
        val active = Session.native("xoxp-oldfixture", "T1")
        val fresh = Session.native("xoxp-newfixture", "T1")
        val account = Account("Example", "T1", "Member", "U1")
        assertTrue(active.canKeepFor(active, account) { error("Already validated") })
        assertTrue(active.canKeepFor(fresh, account) { account.copy(user = "New name") })
        assertFalse(active.canKeepFor(fresh, account) { account.copy(userId = "U2") })
        assertFalse(active.canKeepFor(fresh, account) { throw SlackError("invalid_auth") })
        val web = Session("xoxc-localfixture", "T1", "d=fixture")
        assertFalse(web.canKeepFor(fresh, account) { error("Allow native sign-in") })
        assertFalse(active.canKeepFor(Session.native("xoxp-newfixture", "T2"), account) { error("Wrong team") })
    }

    @Test fun tokenShapesCannotBeMixedAndSecretsStayOutOfDiagnostics() {
        assertFalse(web.isNative)
        for (prefix in listOf("xoxs", "xoxp", "xoxabc")) {
            val token = "$prefix-1234A.5_8-9"
            val session = Session.native(token, "T1")
            assertTrue(session.isNative)
            assertEquals("", session.workspaceCookie)
            assertEquals(token, session.token)
            assertFalse(session.toString().contains(token))
            assertThrows(IllegalArgumentException::class.java) { Session(token, "T1", web.workspaceCookie) }
        }
        assertThrows(IllegalArgumentException::class.java) { Session(web.token, "T1", "") }
        for (bad in listOf(
            web.token, web.workspaceCookie, "xoxs-tiny", "xox-12345678", "xoxS-12345678",
            "xoxs-1234 5678", " xoxs-12345678", "xoxs-12345678\n", "xoxs-12345678;d=fixture",
            "xoxs-12345678\r\nCookie: d=fixture", "xoxs-" + "A".repeat(4097),
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) { Session.native(bad, "T1") }
            assertFalse(error.toString().contains(bad))
        }
        for (team in listOf("", "U1", "T1/other", "T1\nT2", "T1 ")) {
            assertThrows(IllegalArgumentException::class.java) { Session.native(native.token, team) }
        }
    }

    @Test fun pushRequestsRejectMisroutedCredentialsBeforeOpeningTheTransport() {
        val push = SlackPushApi(Rpc { _, _ -> error("Unexpected RPC") })
        for (bad in listOf(native.token, web.token, web.workspaceCookie, "xoxp-placeholder", "xoxabc-placeholder")) {
            fun reject(action: suspend () -> Unit) {
                val error = assertThrows(SlackError::class.java) { runBlocking { action() } }
                assertFalse(error.toString().contains(bad))
            }
            reject { push.add(bad, "device", false) }
            reject { push.test(bad, java.util.UUID.randomUUID()) }
            reject { push.remove(bad, "device") }
            reject { push.add("fixture", bad, false) }
            reject { push.acknowledge(bad) }
        }
    }

    // Even an injected OkHttpClient with a populated cookie jar must never
    // attach cookies to native requests. Route all traffic to the loopback fixture.
    private fun client(server: MockWebServer) = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
            override fun loadForRequest(url: HttpUrl) =
                listOf(Cookie.Builder().name("d").value("ambient").hostOnlyDomain(url.host).build())
        })
        .addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps && request.url.host in setOf(
                "slack.com", "files.slack.com", "emoji.slack-edge.com", "wss-primary.slack.com",
            ))
            val local = server.url(request.url.encodedPath).newBuilder()
                .encodedQuery(request.url.encodedQuery).build()
            chain.proceed(request.newBuilder().url(local).build())
        }.build()

    @Test fun nativeApiUsesBearerOnlyAndPrivateMediaDoesNotForwardItToTheCdn() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = client(server)
            server.enqueue(MockResponse().setBody("""{"ok":true,"team_id":"T1"}"""))
            SlackRpc(native, http).call("auth.test", emptyMap())
            val api = server.takeRequest()
            assertEquals("Bearer ${native.token}", api.getHeader("Authorization"))
            assertNull(api.getHeader("Cookie"))
            assertEquals("/api/auth.test", api.path)
            assertEquals(0L, api.bodySize)

            server.enqueue(MockResponse().setResponseCode(302)
                .setHeader("Location", "https://emoji.slack-edge.com/preview.png"))
            server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody("image"))
            val media = SlackMedia(native, http).download("https://files.slack.com/private", 32)
            assertArrayEquals("image".toByteArray(), media)
            val file = server.takeRequest()
            assertNull(file.getHeader("Cookie"))
            assertEquals("Bearer ${native.token}", file.getHeader("Authorization"))
            val cdn = server.takeRequest()
            assertNull(cdn.getHeader("Authorization"))
            assertNull(cdn.getHeader("Cookie"))
        }
    }

    @Test fun nativePresenceHandshakeNeverSendsAnyCookie() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(401))
            val gateway = SlackPresence(native, client(server))
            val connecting = launch(Dispatchers.Default) { gateway.connect {} }
            try {
                val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertNull(request.getHeader("Cookie"))
                assertEquals(native.token, request.requestUrl?.queryParameter("token"))
                assertEquals("T1-1", request.requestUrl?.queryParameter("gateway_server"))
            } finally {
                connecting.cancelAndJoin()
            }
        }
    }
}
