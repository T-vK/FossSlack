package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LoginFormTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val saved = SavedAccount("a", "sample.slack.com", "member@example.com")
    private val reads = AtomicInteger()
    private val resetPassword = mutableIntStateOf(0)
    @Volatile private var sent: LoginDetails? = null
    private var save = false
    private var forgotten: String? = null

    private fun show(load: () -> LoginDetails? = { LoginDetails(saved.workspace, saved.email, "fixture") }) {
        ui.setContent {
            MaterialTheme {
                LoginForm(
                    listOf(saved), submit = { details, optIn -> save = optIn; sent = details },
                    load = { check(it == saved.id); reads.incrementAndGet(); load() }, forget = { forgotten = it },
                    resetPassword = resetPassword.intValue,
                )
            }
        }
    }

    private fun field(tag: String) = ui.onNodeWithTag(tag).performScrollTo()
    private fun select() {
        field("login-accounts").performClick()
        ui.onNodeWithTag("login-account-a").performClick()
    }

    @Test fun webSignInIsAvailableAndSavingTypedCredentialsIsExplicit() {
        show()
        field("login-save").assertIsOff().assertIsNotEnabled()
        field("continue").performClick()
        ui.runOnIdle {
            assertTrue(requireNotNull(sent).workspace.isBlank())
            assertFalse(save)
        }
        field("login-password").performTextInput("fixture")
        field("continue").assertIsNotEnabled()
        field("workspace").performTextReplacement("sample")
        field("login-email").performTextReplacement("bad")
        field("continue").assertIsNotEnabled()
        field("login-email").performTextReplacement(saved.email)
        field("login-password").performTextReplacement("fixture")
        field("login-save").assertIsOff().assertIsEnabled().performClick()
        field("continue").performClick()
        ui.runOnIdle {
            assertTrue(save)
            assertTrue(sent?.password == "fixture")
            assertEquals(0, reads.get())
        }
    }

    @Test fun savedPasswordIsReadOnlyOnSubmitAndNeverPlacedInTheInput() {
        show()
        select()
        field("workspace").assertTextContains(saved.workspace)
        field("login-email").assertTextContains(saved.email)
        val password = field("login-password").fetchSemanticsNode().config
        assertTrue(password[SemanticsProperties.EditableText].text.isEmpty())
        assertEquals(0, reads.get())
        field("continue").performClick()
        ui.waitUntil(5_000) { sent != null }
        assertTrue(sent?.password == "fixture")
        assertFalse(save)
        assertEquals(1, reads.get())
    }

    @Test fun rejectionKeepsIdentityWithoutReusingSavedOrTypedPasswords() {
        show()
        select()
        field("continue").performClick()
        ui.waitUntil(5_000) { sent != null }
        ui.runOnIdle { sent = null; resetPassword.intValue++ }
        ui.onNodeWithTag("login-skip-password").assertDoesNotExist()
        field("workspace").assertTextContains(saved.workspace)
        field("login-email").assertTextContains(saved.email)
        field("continue").performClick()
        ui.runOnIdle {
            assertTrue(sent?.password?.isEmpty() == true)
            assertEquals(1, reads.get())
            assertNull(forgotten)
        }
        field("login-password").performTextReplacement("typed")
        ui.runOnIdle { resetPassword.intValue++ }
        val password = field("login-password").fetchSemanticsNode().config
        assertTrue(password[SemanticsProperties.EditableText].text.isEmpty())
    }

    @Test fun passwordEditsKeepPasswordConsentButCannotExpandEmailOnlyConsent() {
        show()
        field("workspace").performTextReplacement(saved.workspace)
        field("login-email").performTextReplacement(saved.email)
        field("login-save").performClick()
        field("login-password").performTextReplacement("typed")
        field("login-save").assertIsOff().performClick()
        field("login-password").performTextReplacement("corrected")
        field("login-save").assertIsOn()
        field("continue").performClick()
        ui.runOnIdle {
            assertTrue(save)
            assertTrue(sent?.password == "corrected")
        }
    }

    @Test fun editingEitherIdentifierSkippingOrReplacingNeverReusesSavedPassword() {
        show()
        for ((tag, value) in listOf("workspace" to "other", "login-email" to "other@example.com")) {
            select()
            field(tag).performTextReplacement(value)
            field("continue").performClick()
            ui.runOnIdle { assertTrue(sent?.password?.isEmpty() == true) }
        }
        select()
        field("login-skip-password").performClick()
        field("continue").performClick()
        ui.runOnIdle { assertTrue(sent?.password?.isEmpty() == true) }
        select()
        field("login-password").performTextReplacement("replacement")
        field("continue").performClick()
        ui.runOnIdle {
            assertFalse(save)
            assertTrue(sent?.password == "replacement")
            assertEquals(0, reads.get())
        }
    }

    @Test fun identityMismatchStopsSubmissionAndForgetRequiresConfirmation() {
        show { LoginDetails("other.slack.com", saved.email, "fixture") }
        select()
        field("continue").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("login-save").fetchSemanticsNodes().isNotEmpty() }
        assertNull(sent)
        field("login-accounts").performClick()
        ui.onNodeWithTag("login-forget-a").performClick()
        ui.runOnIdle { assertNull(forgotten) }
        ui.onNodeWithTag("login-confirm-forget").performClick()
        ui.runOnIdle { assertEquals(saved.id, forgotten) }
        assertEquals(1, reads.get())
    }
}
