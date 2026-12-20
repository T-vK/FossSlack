package io.github.tvk.fossslack

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyStore
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SwitchAccountTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun cancellingAddAndForgettingASavedLoginPreserveTheCurrentSession() {
        val scenario = ui.activityRule.scenario
        val app = ui.activity.application as FossSlackApp
        val prefs = app.getSharedPreferences("private", Context.MODE_PRIVATE)
        val vault = SavedAccounts(app)
        val alias = "FossSlack.savedAccounts.v1"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(app.controller.state.value.let { it.account == null && !it.checkingLogin } &&
            !prefs.contains("workspace") && !keys.containsAlias(alias) &&
            app.getSharedPreferences(alias, Context.MODE_PRIVATE).all.isEmpty() && vault.list().isEmpty()
        ) { "Run on an isolated test install." }
        val saved = LoginDetails("southwind.slack.com", "member@example.invalid")
        val original = Account("Northwind", "TTEST", "Avery", "UTEST")
        var identityChecks = 0
        val fixture = Rpc { method, _ -> buildJsonObject {
            when (method) {
                "auth.test" -> {
                    identityChecks++
                    put("team_id", original.teamId)
                    put("team", original.team)
                    put("user_id", original.userId)
                    put("user", original.user)
                }
                "users.list" -> putJsonArray("members") {}
                "users.conversations", "client.counts" -> putJsonArray("channels") {}
                "users.getPresence" -> put("presence", "active")
                "users.profile.get" -> putJsonObject("profile") {}
                else -> error("Unexpected RPC: $method")
            }
        } }
        try {
            scenario.onActivity { app.controller.restore(SlackClient(fixture)) }
            ui.onNodeWithTag("profile").performClick()
            val active = requireNotNull(app.controller.state.value.account)
            assertEquals(original, active)
            fun assertStillSignedIn() {
                ui.onNodeWithTag("workspace").assertDoesNotExist()
                ui.onNodeWithTag("login").assertDoesNotExist()
                assertSame(active, app.controller.state.value.account)
                assertEquals(1, identityChecks)
                assertFalse(prefs.contains("workspace"))
            }
            // An empty picker must still offer a blank form.
            ui.onNodeWithTag("switch-account").performScrollTo().performClick()
            awaitTag("profile-add-account")
            ui.onNodeWithTag("profile-add-account").performClick()
            awaitTag("workspace")
            for (tag in listOf("workspace", "login-email", "login-password")) {
                val field = ui.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
                assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty())
            }
            assertSame(active, app.controller.state.value.account)
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            ui.onNodeWithTag("profile").assertIsDisplayed()
            assertStillSignedIn()

            // Tap only the separate forget action. No login request or WebView is needed.
            vault.save(saved)
            ui.onNodeWithTag("profile").performClick()
            ui.onNodeWithTag("switch-account").performScrollTo().performClick()
            val row = "profile-account-${saved.id}"
            awaitTag(row)
            val choice = ui.onNodeWithTag(row).assertTextContains(saved.email).assertTextContains(saved.workspace)
            val add = ui.onNodeWithTag("profile-add-account")
            assertTrue(choice.fetchSemanticsNode().boundsInRoot.bottom <= add.fetchSemanticsNode().boundsInRoot.top)
            val forget = ui.onNodeWithTag("profile-forget-${saved.id}")
            forget.performClick()
            ui.onNodeWithTag("profile-confirm-forget").assertIsDisplayed()
            ui.onNodeWithText(app.getString(R.string.ws_cancel)).performClick()
            awaitTag(row)
            assertEquals(saved.id, vault.list().single().id)
            assertStillSignedIn()

            forget.performClick()
            ui.onNodeWithTag("profile-confirm-forget").performClick()
            awaitTag("profile-add-account")
            ui.waitUntil(5_000) {
                ui.onAllNodesWithTag(row).fetchSemanticsNodes().isEmpty() && vault.list().isEmpty()
            }
            add.assertIsDisplayed()
            forget.assertDoesNotExist()
            assertStillSignedIn()
        } finally {
            scenario.onActivity { app.controller.restore(null) }
            vault.forget(saved.id)
        }
    }

    private fun awaitTag(tag: String) {
        ui.waitUntil(5_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }
}
