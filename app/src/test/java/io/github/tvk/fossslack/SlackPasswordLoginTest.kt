package io.github.tvk.fossslack

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class SlackPasswordLoginTest {
    private val details = LoginDetails("https://Test-Team.slack.com/", "tester+one@example.org", " a&=ß ")
    private val lookup = """{"ok":true,"url":"https://test-team.slack.com/","team_id":"T123","sso":false,"sso_providers":[],"enterprise_mobile_device_check":false}"""
    private val response = """{"ok":true,"token":"xoxp-fixture1234"}"""
    private val requests = mutableListOf<Request>()
    private fun login(vararg replies: String, input: LoginDetails = details, status: Int = 200): Session {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            if (replies.isEmpty()) throw IOException("network unavailable")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .header("Location", "https://example.org/").header("Set-Cookie", "d=unexpected")
                .message("test").body(replies[requests.lastIndex].toResponseBody()).build()
        }.build()
        return runBlocking { SlackPasswordLogin(client).signIn(input) }
    }
    private fun failure(code: String, count: Int, block: () -> Unit) {
        requests.clear()
        val failure = assertThrows(SlackError::class.java) { block() }
        assertEquals(code, failure.message)
        assertEquals(count, requests.size)
    }

    @Test fun resolvesWorkspaceBeforeSendingPasswordAndDoesNotRequireACookie() {
        val session = login(lookup, response)
        assertTrue(session.isNative)
        assertEquals("T123", session.teamId)
        assertEquals(listOf("https://slack.com/api/auth.findTeam", "https://slack.com/api/auth.signin"),
            requests.map { it.url.toString() })
        requests.forEach {
            assertEquals("POST", it.method)
            assertEquals("FossSlack/Android", it.header("User-Agent"))
            assertNull(it.header("Cookie"))
            assertNull(it.header("Authorization"))
        }
        fun form(request: Request): Map<String, String> {
            val body = requireNotNull(request.body)
            assertTrue(body.isOneShot())
            val buffer = okio.Buffer()
            body.writeTo(buffer)
            return buffer.readUtf8().split('&').associate {
                it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
        }
        assertEquals(mapOf("domain" to "test-team"), form(requests.first()))
        assertEquals(mapOf("team" to "T123", "email" to details.email, "password" to details.password),
            form(requests.last()))
    }

    @Test fun incompleteFormOrUntrustedDomainStaysOffTheNetwork() {
        for (invalid in listOf("", "not.slack.com/path", "slack.com@example.org", "http://example.org")) {
            failure("web_signin_required", 0) { login(input = LoginDetails(invalid, details.email, details.password)) }
        }
        failure("web_signin_required", 0) { login(input = LoginDetails("test-team", details.email)) }
    }

    @Test fun declinesPolicyChecksAndDifferentWorkspacesBeforeSendingAnyCredentials() {
        for (policy in listOf(lookup.replace("false", "true"), lookup.replace("[]", "[{}]"),
            lookup.replace("false}", "true}"), lookup.replace("false}", "null}"))) {
            failure("web_signin_required", 1) { login(policy) }
        }
        for (bad in listOf(lookup.replace("test-team", "other"), lookup.replace("T123", "U123"))) {
            failure("wrong_workspace", 1) { login(bad) }
        }
        failure("wrong_workspace", 2) { login(lookup, response.replace("{", """{"team":{"id":"T2"},""")) }
    }

    @Test fun noRetriesRedirectsOrLeakingServerMessagesOnFailure() {
        failure("web_signin_required", 1) { login(lookup, status = 307) }
        failure("ratelimited", 1) { login(lookup, status = 429) }
        failure("offline", 1) { login() }
        failure("invalid_response", 1) { login("malformed") }
        failure("web_signin_required", 2) { login(lookup, """{"ok":false,"error":"challenge_required"}""") }
        failure("web_signin_required", 2) { login(lookup, """{"ok":false,"error":"private data"}""") }
        failure("invalid_auth", 2) { login(lookup, """{"ok":false,"error":"invalid_auth"}""") }
        failure("invalid_response", 2) { login(lookup, response.replace("xoxp-", "xoxc-")) }
        failure("web_signin_required", 2) { login(lookup, """{"ok":true}""") }
    }
}
