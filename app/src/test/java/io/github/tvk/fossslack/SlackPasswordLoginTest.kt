package io.github.tvk.fossslack

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SlackPasswordLoginTest {
    private val details = LoginDetails("https://Test-Team.slack.com/", "tester+one@example.org", " a&=ß ")
    private val lookup = """{"ok":true,"url":"https://test-team.slack.com/","team_id":"T123","sso":false,"sso_required":"all","sso_type":"","sso_providers":[],"enterprise_mobile_device_check":false}"""
    private val response = """{"ok":true,"token":"xoxp-fixture1234"}"""
    private val requests = mutableListOf<Request>()
    // Keep preceding steps successful so an HTTP failure can target the password or PIN exchange.
    private fun client(vararg replies: String, status: Int = 200) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            if (replies.isEmpty()) throw IOException("network unavailable")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (requests.size == replies.size) status else 200)
                .header("Location", "https://example.org/").header("Set-Cookie", "d=unexpected")
                .message("test").body(replies[requests.lastIndex].toResponseBody()).build()
        }.build()
    private fun login(vararg replies: String, input: LoginDetails = details, status: Int = 200): Session =
        runBlocking { SlackPasswordLogin(client(*replies, status = status)).signIn(input) }

    private fun failure(code: String, count: Int, summary: String? = null, block: () -> Unit) {
        requests.clear()
        val failure = assertThrows(SlackError::class.java) { block() }
        assertEquals(code, failure.message)
        assertEquals(count, requests.size)
        if (summary != null) {
            assertEquals(summary, (failure as LoginError).diagnostic.summary)
            assertNull(failure.cause)
        }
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
            lookup.replace("false}", "true}"))) {
            failure("web_signin_required", 1) { login(policy) }
        }
        failure("bad_reply", 1) { login(lookup.replace("false}", "null}")) }
        failure("bad_reply", 1) { login(lookup.replace("[]", "{}")) }
        for (bad in listOf(lookup.replace("test-team", "other"), lookup.replace("T123", "U123"))) {
            failure("wrong_workspace", 1) { login(bad) }
        }
        failure("wrong_workspace", 2) { login(lookup, response.replace("{", """{"team":{"id":"T2"},""")) }
        failure("wrong_workspace", 2) { login(lookup, response.replace("{", """{"team":"T2",""")) }
    }

    @Test fun noRetriesRedirectsOrLeakingServerMessagesOnFailure() {
        failure("http_error", 1) { login(lookup, status = 307) }
        failure("ratelimited", 1) { login(lookup, status = 429) }
        failure("offline", 1) { login() }
        failure("bad_reply", 1) { login("malformed") }
        failure("web_challenge", 2) { login(lookup, """{"ok":false,"error":"challenge_required"}""") }
        failure("login_declined", 2) { login(lookup, """{"ok":false,"error":"private data"}""") }
        failure("invalid_auth", 2) { login(lookup, """{"ok":false,"error":"invalid_auth"}""") }
        failure("no_session", 2) { login(lookup, response.replace("xoxp-", "xoxc-")) }
        failure("no_session", 2) { login(lookup, """{"ok":true}""") }
    }

    @Test fun siteRequirementIsNotAGenericErrorForEveryStep() {
        failure("unavailable", 1) { login(lookup, status = 503) }
        failure("login_declined", 1) { login("""{"ok":false,"error":"invalid_auth"}""") }
        failure("team_not_found", 1) { login("""{"ok":false,"error":"team_not_found"}""") }
        failure("login_declined", 1) { login("""{"ok":false,"error":"missing_pin_email"}""") }
        for ((error, code) in mapOf(
            "sso_nonra" to "web_signin_required", "sso_nonowner" to "web_signin_required",
            "password_reset_required" to "password_reset_required",
            "two_factor_setup_required" to "two_factor_setup_required",
            "account_inactive" to "account_inactive", "invalid_credentials" to "invalid_auth",
            "ratelimited" to "ratelimited", "unknown" to "login_declined",
        )) failure(code, 2) { login(lookup, """{"ok":false,"error":"$error"}""") }
    }

    @Test fun handlesStructuredErrorsOnClientHttpFailuresWithoutReplayingCredentials() {
        for (error in listOf("invalid_auth", "invalid_login", "invalid_email_password")) {
            failure("invalid_auth", 2, "auth.signin · HTTP 401 · $error") {
                login(lookup, """{"ok":false,"error":"$error"}""", status = 401)
            }
        }
        failure("login_declined", 1, "auth.findTeam · HTTP 400 · unknown_workspace_policy") {
            login("""{"ok":false,"error":"unknown_workspace_policy"}""", status = 400)
        }
        failure("login_declined", 2, "auth.signin · HTTP 403 · unexpected_login_policy") {
            login(lookup, """{"ok":false,"error":"unexpected_login_policy","message":"private"}""", status = 403)
        }
    }

    @Test fun clientHttpFailuresCannotGrantSessionsOrPromptForCodesFromMalformedReplies() {
        for (body in listOf(
            response, "<html>private error</html>", """{"error":"missing_pin"}""",
            """{"ok":"false","error":"missing_pin"}""", """{"ok":false}""",
        )) failure("http_error", 2) { login(lookup, body, status = 403) }
        val challenge = """{"ok":false,"error":"missing_pin_email"}"""
        failure("http_error", 2) { login(lookup, challenge, status = 307) }
        failure("ratelimited", 2) { login(lookup, challenge, status = 429) }
        failure("unavailable", 2) { login(lookup, challenge, status = 503) }
        failure("bad_reply", 2) { login(lookup, """{"ok":true,"token":""") }
    }

    @Test fun diagnosticsExcludeReflectedInputIdentifiersAndFreeFormServerText() {
        val input = LoginDetails("test-team", "fixture_person@example.org", "fixture_phrase")
        for (unsafe in listOf(
            input.email, input.password, "echo_fixture_phrase", "fixture_person", "T123", "001234",
            "https://example.org/", "d=fixture", "xoxp-fixture123", "xoxc_fixture_secret",
            "private data", "private_data\\n", "a".repeat(80) + "_long",
        )) {
            failure("login_declined", 2, "auth.signin · HTTP 200 · unrecognized_error") {
                login(lookup, """{"ok":false,"error":"$unsafe","token":"xoxp-fixture","detail":"private"}""", input = input)
            }
        }
        failure("login_declined", 1, "auth.findTeam · HTTP 200 · unrecognized_error") {
            login("""{"ok":false,"error":"blocked_exampleteam"}""",
                input = LoginDetails("exampleteam.slack.com", input.email, input.password))
        }
    }

    @Test fun verificationFailuresAreDistinctFromPasswordFailuresAndExcludeTheCode() {
        val challenge = PinChallenge(PinMethod.EMAIL, "T123", details.id)
        for ((error, reason) in listOf("unknown_pin_policy" to "unknown_pin_policy", "pin_001234" to "unrecognized_error")) {
            val auth = SlackPasswordLogin(client("""{"ok":false,"error":"$error"}""", status = 403))
            failure("login_declined", 1, "auth.signin (PIN) · HTTP 403 · $reason") {
                runBlocking { auth.verify(details, challenge, "001234") }
            }
        }
    }

    @Test fun interactiveChallengesNeverLaunchAnotherPasswordRequest() {
        for (error in listOf("captcha_required", "recaptcha_required", "challenge_required")) {
            failure("web_challenge", 2) { login(lookup, """{"ok":false,"error":"$error"}""", status = 403) }
        }
        val challenge = PinChallenge(PinMethod.EMAIL, "T123", details.id)
        failure("invalid_pin", 1) {
            val auth = SlackPasswordLogin(client("""{"ok":false,"error":"missing_pin_email"}"""))
            runBlocking { auth.verify(details, challenge, "001234") }
        }
    }

    @Test fun primaryCodeMethodComesFromThePasswordResponseOnly() {
        for ((error, method) in mapOf(
            "missing_pin_email" to PinMethod.EMAIL, "missing_pin" to PinMethod.AUTHENTICATOR,
            "missing_pin_app_sms" to PinMethod.AUTHENTICATOR, "missing_pin_sms" to PinMethod.SMS,
            "missing_pin_sms_app" to PinMethod.SMS, "missing_pin_sms_sms" to PinMethod.SMS,
        )) {
            requests.clear()
            val challenge = assertThrows(PinChallenge::class.java) {
                login(lookup, """{"ok":false,"error":"$error"}""")
            }
            assertEquals(2, requests.size)
            assertEquals(method, challenge.method)
            assertEquals("T123", challenge.teamId)
            assertEquals(details.id, challenge.accountId)
            assertEquals("verification_required", challenge.message)
        }
    }

    @Test fun pinMustMatchTheOriginalAccountAndContainSixOrNineDigits() {
        val auth = SlackPasswordLogin(OkHttpClient.Builder().addInterceptor { error("unexpected network request") }.build())
        val challenge = PinChallenge(PinMethod.EMAIL, "T123", details.id)
        for (different in listOf(
            LoginDetails("other", details.email, details.password),
            LoginDetails(details.workspace, "other@example.org", details.password),
        )) {
            failure("wrong_workspace", 0) { runBlocking { auth.verify(different, challenge, "001234") } }
        }
        for (invalid in listOf("", "12-345", "12345", "1234567", "ABCDE1", "12345678", "1234567890")) {
            failure("invalid_pin", 0) { runBlocking { auth.verify(details, challenge, invalid) } }
        }
    }

    @Test fun emailChallengeAndUserCorrectionProduceANativeSessionForPush() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).addInterceptor { chain ->
                val request = chain.request()
                check(request.url.isHttps && request.url.host == "slack.com" && request.url.query == null)
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build()
            val auth = SlackPasswordLogin(client)
            fun enqueue(body: String, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))
            enqueue(lookup)
            enqueue("""{"ok":false,"error":"missing_pin_email"}""", 400)
            val challenge = try {
                auth.signIn(details)
                error("Expected a second step")
            } catch (e: PinChallenge) { e }
            assertEquals(2, server.requestCount)
            enqueue("""{"ok":false,"error":"invalid_pin"}""", 401)
            try {
                auth.verify(details, challenge, "000012")
                fail("An incorrect code must never create a session")
            } catch (e: SlackError) { assertEquals("invalid_pin", e.code) }
            assertEquals(3, server.requestCount)
            enqueue(response)
            val session = auth.verify(details, challenge, "001234567")
            assertTrue(session.isNative)
            val rpc = SlackRpc(session, client)
            enqueue("""{"ok":true,"team_id":"T123","user_id":"U123"}""")
            assertEquals("U123", SlackClient(rpc).account().userId)
            enqueue("""{"ok":true}""")
            SlackPushApi(rpc).add("provider-fixture", "device", false)
            assertEquals(6, server.requestCount)
            assertEquals("/api/auth.findTeam", server.takeRequest().path)
            val initial = server.takeRequest()
            assertEquals("/api/auth.signin", initial.path)
            val body = initial.body.readUtf8()
            assertFalse(body.contains("pin="))
            for (pin in listOf("000012", "001234567")) {
                val retry = server.takeRequest()
                assertEquals("/api/auth.signin", retry.path)
                assertEquals("$body&pin=$pin", retry.body.readUtf8())
                assertNull(retry.getHeader("Cookie"))
            }
            for (path in listOf("/api/auth.test", "/api/push.add")) {
                val request = server.takeRequest()
                assertEquals(path, request.path)
                assertEquals("Bearer " + session.token, request.getHeader("Authorization"))
                val form = request.body.readUtf8()
                assertFalse(form.contains("pin=") || form.contains("password="))
            }
        }
    }
}
