package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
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
    private var website: LoginDetails? = null
    private var saveOnWeb = false
    private var saveOnDirect: LoginDetails? = null
    @Volatile private var connected: Session? = null

    private fun show(reject: String? = null) {
        ui.setContent {
            MaterialTheme {
                LoginEntry(
                    listOf(saved), load = {
                        reads.incrementAndGet()
                        LoginDetails(saved.workspace, saved.email, "fixture")
                    }, forget = {},
                    authenticated = { result, save -> saveOnDirect = save; connected = result; null },
                    web = { details, save -> website = details; saveOnWeb = save },
                    passwordLogin = { details ->
                        attempts.incrementAndGet()
                        check(details.workspace == saved.workspace && details.email == saved.email && details.password == "fixture")
                        if (reject != null) throw SlackError(reject)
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

    @Test fun typedPasswordActivatesSessionAndForwardsOnlyAnExplicitSaveRequest() {
        show()
        field("workspace").performTextReplacement(saved.workspace)
        field("login-email").performTextReplacement(saved.email)
        field("login-password").performTextReplacement("fixture")
        field("login-save").assertIsOff().performClick()
        field("continue").assertTextContains(ui.activity.getString(R.string.login_direct)).performClick()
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
}
