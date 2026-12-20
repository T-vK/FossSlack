package io.github.tvk.fossslack

import java.net.URLDecoder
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

    @Test fun failedSessionCheckPreservesTheHttpStatusAndOnlyTheSafeReason() {
        for ((status, reason) in listOf(401 to "invalid_auth", 403 to "request_rejected", 429 to "ratelimited")) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("private server message"))
            val failure = assertThrows(LoginError::class.java) {
                runBlocking { rpc.call("auth.test", emptyMap()) }
            }
            assertEquals("auth.test · HTTP $status · $reason", failure.diagnostic.summary)
            if (status == 429) assertEquals(60, failure.retrySeconds)
        }
    }

    @Test fun androidPushUsesTheWorkspaceSessionAndOnlyThisInstallation() = runBlocking {
        val push = SlackPushApi(rpc)
        val address = "fixture:token+for/testing="
        val device = "55ab4f08-a2bd-4318-8d94-6ee4e596eb09"
        val target = mapOf("app_id" to "slackandroid", "push_token" to address)
        fun checkPost(method: String, expected: Map<String, String>) {
            val request = server.takeRequest()
            assertEquals("/api/$method", request.path)
            assertEquals("POST", request.method)
            assertEquals("FossSlack/Android", request.getHeader("User-Agent"))
            assertEquals("Bearer " + session.token, request.getHeader("Authorization"))
            assertEquals(session.workspaceCookie, request.getHeader("Cookie"))
            val fields = request.body.readUtf8().split('&')
            assertEquals(expected.size, fields.size)
            assertEquals(expected, fields.associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            })
        }
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        push.add(address, device, workProfile = true)
        checkPost("push.add", target + mapOf(
            "device_id" to device, "desc" to "FossSlack/Android", "payload_version" to "15",
            "is_work_profile" to "true", "os_notifs_off" to "0",
        ))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        val challenge = java.util.UUID.randomUUID()
        assertNull(push.test(address, challenge))
        checkPost("push.test", target + ("message" to challenge.toString()))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        push.acknowledge("probe-1")
        checkPost("push.ack", mapOf("unique_id" to "probe-1"))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        push.remove(address, device)
        checkPost("push.remove", target + ("device_id" to device))
        assertEquals(4, server.requestCount)
    }

    @Test fun pushFailuresDoNotReplayOrExposeCredentials() {
        val push = SlackPushApi(rpc)
        server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/unexpected")))
        server.enqueue(MockResponse().setBody("""{"ok":false,"error":"address:do-not-echo"}"""))
        for (code in listOf("http_307", "invalid_response")) {
            val error = assertThrows(SlackError::class.java) {
                runBlocking { push.add("address:do-not-echo", "device", false) }
            }
            assertEquals(code, error.message)
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun pushRequestsCannotOverrideLoginOrSendAddressesToOtherMethods() {
        for ((method, name) in listOf(
            "push.add" to "token", "push.list" to "push_token", "push.add?target=bad" to "push_token",
            "push.ack" to "push_token", "chat.postMessage" to "push_token", "auth.test" to "unique_id",
            "push.test" to "app_id", "push.remove" to "push_token",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { rpc.call(method, mapOf(name to "invalid")) }
            }
        }
        assertEquals(0, server.requestCount)
    }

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
