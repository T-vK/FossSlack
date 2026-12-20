package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the real form with local callbacks. No WebView, credential store or Slack service. */
@RunWith(AndroidJUnit4::class)
class DirectSignInTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val saved = SavedAccount("sample", "sample.slack.com", "member@example.com")
    private val session = Session.native("xoxp-testfixture", "TTEST")
    private val reads = AtomicInteger()
    private val attempts = AtomicInteger()
    private val verifications = AtomicInteger()
    private val activations = AtomicInteger()
    @Volatile private var website: LoginDetails? = null
    private var saveOnWeb = false
    private var saveOnDirect: LoginDetails? = null
    @Volatile private var connected: Session? = null

    private fun show(
        reject: String? = null, method: PinMethod? = null,
        loginFailure: LoginError? = null, activationFailure: LoginProblem? = null,
        fromProfile: SavedAccount? = null,
    ) {
        ui.setContent {
            MaterialTheme {
                LoginEntry(
                    listOf(fromProfile ?: saved), initialAccount = fromProfile, load = {
                        reads.incrementAndGet()
                        LoginDetails(saved.workspace, saved.email, "fixture")
                    }, forget = {},
                    authenticated = { result, save ->
                        activations.incrementAndGet()
                        if (activationFailure == null) {
                            saveOnDirect = save
                            connected = result
                        }
                        activationFailure
                    },
                    web = { details, save -> website = details; saveOnWeb = save },
                    passwordLogin = { details ->
                        attempts.incrementAndGet()
                        check(details.workspace == saved.workspace && details.email == saved.email && details.password == "fixture")
                        if (reject != null) throw SlackError(reject)
                        if (method != null) throw PinChallenge(method, "TTEST", details.id)
                        if (loginFailure != null) throw loginFailure
                        session
                    },
                    verifyPin = { details, challenge, code ->
                        verifications.incrementAndGet()
                        check(challenge.method == method && challenge.teamId == "TTEST" && challenge.accountId == details.id)
                        check(details.workspace == saved.workspace && details.email == saved.email && details.password == "fixture")
                        if (code != "123456") throw SlackError("invalid_pin")
                        if (loginFailure != null) throw loginFailure
                        session
                    },
                )
            }
        }
    }

    private fun field(tag: String) = ui.onNodeWithTag(tag).performScrollTo()
    private fun chooseSaved() {
        field("login-accounts").performClick()
        ui.onNodeWithTag("login-account-sample").performClick()
    }

    private fun submitTyped() {
        field("workspace").performTextReplacement(saved.workspace)
        field("login-email").performTextReplacement(saved.email)
        field("login-password").performTextReplacement("fixture")
        field("login-save").assertIsOff().performClick()
        field("continue").assertTextContains(ui.activity.getString(R.string.login_direct)).performClick()
    }

    @Test fun typedPasswordActivatesSessionAndForwardsOnlyAnExplicitSaveRequest() {
        show()
        submitTyped()
        ui.waitUntil(5_000) { connected != null }
        assertSame(session, connected)
        assertEquals(1, attempts.get())
        assertTrue(saveOnDirect?.password == "fixture")
        assertNull(website)
    }

    @Test fun explicitWebChoiceSkipsTheSavedPasswordAndPasswordSubmissionUsesItOnce() {
        show()
        chooseSaved()
        field("login-web").performClick()
        ui.runOnIdle {
            assertEquals(saved.workspace, website?.workspace)
            assertEquals(saved.email, website?.email)
            assertTrue(website?.password?.isEmpty() == true)
            assertFalse(saveOnWeb)
            assertEquals(0, reads.get())
            assertEquals(0, attempts.get())
            website = null
        }
        chooseSaved()
        field("continue").performClick()
        ui.waitUntil(5_000) { connected != null }
        assertSame(session, connected)
        assertEquals(1, reads.get())
        assertEquals(1, attempts.get())
        assertNull(saveOnDirect)
        assertNull(website)
    }

    @Test fun challengeRequiresASeparateChoiceAndWebFallbackNeverResendsPassword() {
        show("web_signin_required")
        chooseSaved()
        field("continue").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("login-fallback-web").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(ui.activity.getString(R.string.login_web_required)).assertIsDisplayed()
        ui.runOnIdle { assertNull(website); assertNull(connected) }
        ui.onNodeWithTag("login-fallback-web").performClick()
        ui.runOnIdle {
            assertEquals(saved.email, website?.email)
            assertTrue(website?.password?.isEmpty() == true)
            assertFalse(saveOnWeb)
            assertEquals(1, attempts.get())
        }
    }

    @Test fun cancelledRejectionDoesNotRetryOrLaunchWebSignIn() {
        show("invalid_auth")
        chooseSaved()
        field("continue").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("login-fallback-cancel").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("login-fallback-cancel").performClick()
        field("workspace").assertTextContains(saved.workspace)
        ui.runOnIdle {
            assertNull(website)
            assertNull(connected)
            assertEquals(1, attempts.get())
        }
    }

    private fun awaitMessage(resource: Int) {
        val message = ui.activity.getString(resource)
        ui.waitUntil(5_000) { ui.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(message).assertIsDisplayed()
    }

    private fun assertEmptyCode() {
        val input = ui.onNodeWithTag("login-pin").fetchSemanticsNode().config
        assertTrue(input[SemanticsProperties.EditableText].text.isEmpty())
    }

    @Test fun emailCodeRequiresConfirmationAndInvalidCodeCanBeReplacedWithoutReplayingSignIn() {
        show(method = PinMethod.EMAIL)
        submitTyped()
        awaitMessage(R.string.login_pin_email)
        assertEmptyCode()
        ui.onNodeWithTag("login-pin").performTextReplacement("000000")
        ui.runOnIdle { assertEquals(0, verifications.get()) }
        ui.onNodeWithTag("login-verify").performClick()
        awaitMessage(R.string.login_pin_invalid)
        assertEmptyCode()
        ui.runOnIdle {
            assertEquals(1, verifications.get())
            assertEquals(0, activations.get())
            assertNull(saveOnDirect)
            assertNull(website)
        }
        ui.onNodeWithTag("login-pin").performTextReplacement("123456")
        ui.runOnIdle { assertEquals(1, verifications.get()) }
        ui.onNodeWithTag("login-verify").performClick()
        ui.waitUntil(5_000) { connected != null }
        ui.runOnIdle {
            assertSame(session, connected)
            assertEquals(1, attempts.get())
            assertEquals(2, verifications.get())
            assertEquals(1, activations.get())
            val details = requireNotNull(saveOnDirect)
            assertEquals(saved.workspace, details.workspace)
            assertEquals(saved.email, details.email)
            assertTrue(details.password == "fixture")
            assertNull(website)
        }
    }

    @Test fun authenticatorWebChoiceDropsPasswordCodeAndSaveRequest() {
        show(method = PinMethod.AUTHENTICATOR)
        submitTyped()
        awaitMessage(R.string.login_pin_app)
        ui.onNodeWithTag("login-pin").performTextReplacement("123456")
        ui.onNodeWithTag("login-pin-web").performClick()
        ui.runOnIdle {
            val details = requireNotNull(website)
            assertEquals(saved.workspace, details.workspace)
            assertEquals(saved.email, details.email)
            assertTrue(details.password.isEmpty())
            assertFalse(saveOnWeb)
            assertEquals(1, attempts.get())
            assertEquals(0, verifications.get())
            assertEquals(0, activations.get())
        }
    }

    @Test fun cancellingSmsChallengeDiscardsTheCodeAndDoesNotRereadSavedPassword() {
        show(method = PinMethod.SMS)
        chooseSaved()
        field("continue").performClick()
        awaitMessage(R.string.login_pin_sms)
        ui.onNodeWithTag("login-pin").performTextReplacement("123456")
        ui.onNodeWithTag("login-pin-cancel").performClick()
        ui.onNodeWithTag("login-pin").assertDoesNotExist()
        field("workspace").assertTextContains(saved.workspace)
        ui.runOnIdle {
            assertEquals(1, reads.get())
            assertEquals(1, attempts.get())
            assertEquals(0, verifications.get())
            assertEquals(0, activations.get())
            assertNull(website)
        }
        chooseSaved()
        field("continue").performClick()
        awaitMessage(R.string.login_pin_sms)
        assertEmptyCode()
        assertEquals(2, reads.get())
        assertEquals(2, attempts.get())
        assertEquals(0, verifications.get())
    }

    @Test fun profileSelectionStartsDirectSignInExactlyOnce() {
        show(fromProfile = saved)
        ui.waitUntil(5_000) { connected != null }
        ui.runOnIdle {
            assertSame(session, connected)
            assertEquals(1, reads.get())
            assertEquals(1, attempts.get())
            assertEquals(1, activations.get())
            assertNull(saveOnDirect)
            assertNull(website)
        }
    }

    @Test fun profileSwitchWaitsForAnEmailCodeWithoutStartingOver() {
        show(method = PinMethod.EMAIL, fromProfile = saved)
        awaitMessage(R.string.login_pin_email)
        assertEmptyCode()
        assertNull(connected)
        assertNull(website)
        ui.onNodeWithTag("login-pin").performTextReplacement("123456")
        ui.runOnIdle { assertEquals(0, verifications.get()) }
        ui.onNodeWithTag("login-verify").performClick()
        ui.waitUntil(5_000) { connected != null }
        assertEquals(1, attempts.get())
        assertEquals(1, reads.get())
        assertEquals(1, activations.get())
        assertEquals(1, verifications.get())
    }

    @Test fun profileSwitchOpensInteractiveChallengeWithoutPassingPasswordToTheWebsite() {
        show(reject = "web_challenge", fromProfile = saved)
        ui.waitUntil(5_000) { website != null }
        ui.runOnIdle {
            assertEquals(saved.workspace, website?.workspace)
            assertEquals(saved.email, website?.email)
            assertTrue(website?.password?.isEmpty() == true)
            assertFalse(saveOnWeb)
            assertEquals(1, reads.get())
            assertEquals(1, attempts.get())
            assertEquals(0, activations.get())
        }
    }

    @Test fun profileEmailOnlySwitchOpensSlackWithoutReadingAPassword() {
        show(fromProfile = SavedAccount(saved.id, saved.workspace, saved.email, false))
        ui.waitUntil(5_000) { website != null }
        ui.runOnIdle {
            assertEquals(saved.workspace, website?.workspace)
            assertEquals(saved.email, website?.email)
            assertTrue(website?.password?.isEmpty() == true)
            assertFalse(saveOnWeb)
            assertEquals(0, reads.get())
            assertEquals(0, attempts.get())
        }
    }

    @Test fun profileSwitchFailureAllowsCorrectionWithNoAutomaticRetry() {
        show(reject = "invalid_auth", fromProfile = saved)
        awaitMessage(R.string.login_invalid_auth)
        ui.onNodeWithTag("login-fallback-cancel").performClick()
        field("workspace").assertTextContains(saved.workspace)
        field("login-email").assertTextContains(saved.email)
        field("login-save").assertIsOff()
        ui.onNodeWithTag("login-skip-password").assertDoesNotExist()
        assertEquals(1, reads.get())
        assertEquals(1, attempts.get())
        assertEquals(0, activations.get())
    }

    @Test fun rejectedSavedPasswordCanBeCorrectedAndVerifiedThroughTheHttpClient() {
        val lookup = """{"ok":true,"team_id":"TTEST","url":"https://sample.slack.com/","sso":false,"enterprise_mobile_device_check":false}"""
        val steps = listOf(
            Triple("auth.findTeam", 200, lookup),
            Triple("auth.signin", 401, """{"ok":false,"error":"invalid_login"}"""),
            Triple("auth.findTeam", 200, lookup),
            Triple("auth.signin", 403, """{"ok":false,"error":"missing_pin_email"}"""),
            Triple("auth.signin", 401, """{"ok":false,"error":"missing_pin"}"""),
            Triple("auth.signin", 200, """{"ok":true,"team":"TTEST","token":"xoxp-testfixture"}"""),
            Triple("auth.test", 200, """{"ok":true,"team_id":"TTEST","user_id":"UTEST"}"""),
        )
        // Exercise the real form, request builder, response parser and session validation entirely offline.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val index = attempts.getAndIncrement()
            val (method, status, json) = steps[index]
            check(request.url.toString() == "https://slack.com/api/$method")
            if (method == "auth.signin") {
                val form = okio.Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
                check(form.contains(if (index == 1) "password=outdated" else "password=corrected"))
                when (index) {
                    4 -> check(form.endsWith("&pin=001234"))
                    5 -> check(form.endsWith("&pin=123456"))
                    else -> check(!form.contains("pin="))
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(json.toResponseBody()).build()
        }.build()
        val login = SlackPasswordLogin(client)
        ui.setContent {
            MaterialTheme {
                LoginEntry(
                    listOf(saved), load = {
                        reads.incrementAndGet()
                        LoginDetails(saved.workspace, saved.email, "outdated")
                    }, forget = {}, web = { _, _ -> error("Unexpected web sign-in") },
                    passwordLogin = login::signIn, verifyPin = login::verify,
                    authenticated = { candidate, save ->
                        check(save == null && candidate.isNative)
                        check(SlackClient(SlackRpc(candidate, client)).account().userId == "UTEST")
                        connected = candidate
                        null
                    },
                )
            }
        }
        chooseSaved()
        field("continue").performClick()
        awaitMessage(R.string.login_invalid_auth)
        assertDiagnostic(R.string.login_step_password, "auth.signin · HTTP 401 · invalid_login")
        ui.onNodeWithTag("login-fallback-cancel").performClick()
        field("workspace").assertTextContains(saved.workspace)
        field("login-email").assertTextContains(saved.email)
        field("login-save").assertIsOff()
        assertEquals(2, attempts.get())
        field("login-password").performTextReplacement("corrected")
        field("continue").performClick()
        awaitMessage(R.string.login_pin_email)
        ui.onNodeWithTag("login-pin").performTextReplacement("001234")
        ui.runOnIdle { assertEquals(4, attempts.get()) }
        ui.onNodeWithTag("login-verify").performClick()
        awaitMessage(R.string.login_pin_app)
        assertEmptyCode()
        assertEquals(5, attempts.get())
        ui.onNodeWithTag("login-pin").performTextReplacement("123456")
        ui.onNodeWithTag("login-verify").performClick()
        ui.waitUntil(5_000) { connected != null }
        assertEquals(1, reads.get())
        assertEquals(steps.size, attempts.get())
    }

    private fun savedPasswordFailure(code: String, message: Int) {
        show(reject = code)
        chooseSaved()
        field("continue").performClick()
        awaitMessage(message)
        ui.onNodeWithTag("login-fallback-cancel").performClick()
        ui.runOnIdle {
            assertEquals(1, reads.get())
            assertEquals(1, attempts.get())
            assertEquals(0, verifications.get())
            assertEquals(0, activations.get())
            assertNull(website)
        }
    }

    @Test fun malformedResponseHasActionableMessage() =
        savedPasswordFailure("invalid_response", R.string.login_unexpected)

    @Test fun temporaryUnavailableMessageDoesNotRetrySavedPassword() =
        savedPasswordFailure("unavailable", R.string.login_temporarily_unavailable)

    private fun assertDiagnostic(step: Int, expected: String) {
        ui.onNodeWithText(ui.activity.getString(step)).assertIsDisplayed()
        ui.onNodeWithTag("login-diagnostic").assertIsDisplayed().assertTextEquals(expected)
        ui.onNodeWithTag("login-copy-diagnostic").assertIsDisplayed().assertHasClickAction()
            .assertContentDescriptionContains(ui.activity.getString(R.string.login_copy_diagnostic))
    }

    @Test fun declinedSavedSignInShowsThePasswordStepAndOnlyTheSafeSummary() {
        val diagnostic = LoginDiagnostic(LoginStage.PASSWORD, "unexpected_login_policy", 403)
        show(loginFailure = LoginError("login_declined", diagnostic))
        chooseSaved()
        field("continue").performClick()
        awaitMessage(R.string.login_declined)
        assertDiagnostic(R.string.login_step_password, "auth.signin · HTTP 403 · unexpected_login_policy")
        ui.onNodeWithTag("login-fallback-cancel").performClick()
        ui.onNodeWithTag("login-diagnostic").assertDoesNotExist()
        assertEquals(1, reads.get())
        assertEquals(1, attempts.get())
        assertEquals(0, activations.get())
    }

    @Test fun verificationFailureShowsTheFailedStepWithoutTheVerificationCode() {
        val diagnostic = LoginDiagnostic(LoginStage.VERIFICATION, "unexpected_login_policy", 403)
        show(method = PinMethod.EMAIL, loginFailure = LoginError("login_declined", diagnostic))
        submitTyped()
        awaitMessage(R.string.login_pin_email)
        ui.onNodeWithTag("login-pin").performTextReplacement("123456")
        ui.onNodeWithTag("login-verify").performClick()
        awaitMessage(R.string.login_declined)
        ui.onNodeWithTag("login-pin").assertDoesNotExist()
        assertDiagnostic(R.string.login_step_verification, "auth.signin (PIN) · HTTP 403 · unexpected_login_policy")
        assertEquals(1, attempts.get())
        assertEquals(1, verifications.get())
        assertEquals(0, activations.get())
        assertNull(website)
    }

    @Test fun rejectedSessionShowsTheActivationDiagnosticAndLeavesWebSignInOptional() {
        val diagnostic = LoginDiagnostic(LoginStage.SESSION, "invalid_auth", 401)
        show(activationFailure = LoginProblem(R.string.login_auth_failed, diagnostic))
        submitTyped()
        awaitMessage(R.string.login_auth_failed)
        assertDiagnostic(R.string.login_step_session, diagnostic.summary)
        ui.runOnIdle {
            assertEquals(1, attempts.get())
            assertEquals(1, activations.get())
            assertNull(connected)
            assertNull(website)
        }
    }

    @Test fun copyButtonWritesOnlyTheSummaryAtNarrowDialogWidth() {
        val writes = mutableListOf<AnnotatedString>()
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) { writes += annotatedString }
            override fun getText(): AnnotatedString? = null
        }
        val diagnostic = LoginDiagnostic(LoginStage.WORKSPACE, "team_not_found", 404)
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    Box(Modifier.width(232.dp)) { LoginDiagnosticView(diagnostic) }
                }
            }
        }
        val summary = "auth.findTeam · HTTP 404 · team_not_found"
        assertDiagnostic(R.string.login_step_workspace, summary)
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithTag("login-copy-diagnostic").performClick()
        ui.runOnIdle { assertEquals(listOf(AnnotatedString(summary)), writes) }
    }
}
