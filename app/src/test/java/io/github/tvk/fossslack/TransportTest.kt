package io.github.tvk.fossslack

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class TransportTest {
    private val server = MockWebServer().apply { start() }
    private val session = Session("xoxc-localfixture", "T1", "d=fixture")
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.scheme == "https" && request.url.host == "slack.com" && request.url.port == 443)
        check(request.url.query == null)
        chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
    }.build()
    private val rpc = SlackRpc(session, client)

    @After fun finish() { server.shutdown() }

    @Test fun liveHttpRoundTripThroughTheDomainClientIsFormEncodedAndScoped() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"team_id":"T1","user_id":"U1"}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        val slack = SlackClient(rpc)
        assertEquals("U1", slack.account().userId)
        slack.send("D1", "a & b")
        val auth = server.takeRequest()
        assertEquals("/api/auth.test", auth.path)
        assertEquals("POST", auth.method)
        assertEquals("Bearer " + session.token, auth.getHeader("Authorization"))
        assertEquals(session.workspaceCookie, auth.getHeader("Cookie"))
        val request = server.takeRequest()
        assertEquals("/api/chat.postMessage", request.path)
        val form = request.body.readUtf8()
        assertTrue(form.contains("channel=D1"))
        assertTrue(form.contains("text=a%20%26amp%3B%20b"))
        assertFalse(form.contains("fixture"))
    }

    private fun failure(response: MockResponse): SlackError {
        server.enqueue(response)
        return assertThrows(SlackError::class.java) {
            runBlocking { rpc.call("auth.test", emptyMap()) }
        }
    }

    @Test fun statusSuggestionsRequestOnlyWorkspacePreferencesAndIfMissingTheClientBootstrap() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"prefs":{}}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"team":{"prefs":{
            "custom_status_presets":[[":train:","Travel","Travel","30_minutes"]]
        }}}"""))
        assertEquals(listOf(StatusPreset("Travel", ":train:", 1800)), Profile(rpc).presets())
        assertEquals(2, server.requestCount)
        for (method in listOf("team.prefs.get", "client.userBoot")) {
            val request = server.takeRequest()
            assertEquals("/api/$method", request.path)
            assertEquals(0L, request.bodySize)
        }
    }

    @Test fun redirectsCannotForwardSessionOrReplayRequests() {
        val err = failure(MockResponse().setResponseCode(307).addHeader("Location", "https://example.org/"))
        assertEquals("http_307", err.code)
        assertEquals(1, server.requestCount)
    }

    @Test fun malformedResponsesAndWorkspaceMismatchFailClosed() {
        assertEquals("invalid_response", failure(MockResponse().setBody("<html>sign in</html>")).code)
        assertEquals("wrong_workspace", failure(MockResponse().setBody("""{"ok":true, "team_id":"T2"}""")).code)
        assertEquals("invalid_auth", failure(MockResponse().setBody("""{"ok":false, "error":"invalid_auth"}""")).code)
        assertEquals("invalid_response", failure(MockResponse().setBody("""{"ok":false,"error":"private text"}""")).code)
    }

    @Test fun retryAfterPropagatesWithoutHiddenRetry() {
        val err = failure(MockResponse().setResponseCode(429).addHeader("Retry-After", "90"))
        assertEquals("ratelimited", err.code)
        assertEquals(90, err.retrySeconds)
        assertEquals(1, server.requestCount)
    }

    @Test fun rejectsUrlOrCredentialInputsBeforeNetworkAccess() {
        assertThrows(IllegalArgumentException::class.java) { runBlocking { rpc.call("//outside", emptyMap()) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { rpc.call("auth.test", mapOf("token" to "unsafe")) } }
        assertThrows(IllegalArgumentException::class.java) { Session(session.token, "T1", "d=fixture; other=cookie") }
        assertEquals(0, server.requestCount)
        assertFalse(session.toString().contains(session.token))
    }

    @Test fun signInOnlyAcceptsSlackWorkspacesAndUsesExactClientOrigin() {
        assertEquals("https://slack.com/signin", loginUrl(""))
        assertEquals("https://acme.slack.com/ssb/redirect?entry_point=signin", loginUrl(" Acme "))
        assertEquals("https://acme-team.slack.com/ssb/redirect?entry_point=signin", loginUrl("https://acme-team.slack.com/"))
        listOf("bad.test", "abc.slack.com@evil.org", "user:pass@company", "a/b", "-abcd", "a#b").forEach {
            assertNull(loginUrl(it))
        }
        assertTrue(isSlackPage("https://acme.slack.com/"))
        assertTrue(isClientPage("https://app.slack.com/client/T1/C2"))
        listOf("http://app.slack.com/client/T1", "https://app.slack.com:8080/client/T1",
            "https://app.slack.com.evil.org/client/", "https://slack.com@untrusted.org/",
            "https://sub.app.slack.com/client/T1", "javascript:void(0)", "https://app.slack.com/signin",
            "https://evil.org@app.slack.com/client/T1", "file:///client/T1").forEach { assertFalse(it, isClientPage(it)) }
    }
}
