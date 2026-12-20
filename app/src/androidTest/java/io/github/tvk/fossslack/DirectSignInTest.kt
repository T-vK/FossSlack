package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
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
    private var website: LoginDetails? = null
    private var saveOnWeb = false
    private var saveOnDirect: LoginDetails? = null
    @Volatile private var connected: Session? = null

    private fun show(reject: String? = null, method: PinMethod? = null) {
        ui.setContent {
            MaterialTheme {
                LoginEntry(
                    listOf(saved), load = {
                        reads.incrementAndGet()
                        LoginDetails(saved.workspace, saved.email, "fixture")
                    }, forget = {},
                    authenticated = { result, save ->
                        activations.incrementAndGet()
                        saveOnDirect = save
                        connected = result
                        null
                    },
                    web = { details, save -> website = details; saveOnWeb = save },
                    passwordLogin = { details ->
                        attempts.incrementAndGet()
                        check(details.workspace == saved.workspace && details.email == saved.email && details.password == "fixture")
                        if (reject != null) throw SlackError(reject)
                        if (method != null) throw PinChallenge(method, "TTEST", details.id)
                        session
                    },
                    verifyPin = { details, challenge, code ->
                        verifications.incrementAndGet()
                        check(challenge.method == method && challenge.teamId == "TTEST" && challenge.accountId == details.id)
                        check(details.workspace == saved.workspace && details.email == saved.email && details.password == "fixture")
                        if (code != "123456") throw SlackError("invalid_pin")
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
}
