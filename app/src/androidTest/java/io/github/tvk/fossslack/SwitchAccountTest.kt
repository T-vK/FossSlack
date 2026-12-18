package io.github.tvk.fossslack

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SwitchAccountTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun cancellingSwitchReturnsToTheSameAccountWithoutSigningOut() {
        val scenario = ui.activityRule.scenario
        val app = ui.activity.application as FossSlackApp
        val prefs = app.getSharedPreferences("private", Context.MODE_PRIVATE)
        check(app.controller.state.value.let { it.account == null && !it.checkingLogin } &&
            !prefs.contains("workspace")) { "Run on an isolated test install." }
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
            ui.onNodeWithTag("more").performClick()
            val active = requireNotNull(app.controller.state.value.account)
            assertEquals(original, active)
            ui.onNodeWithTag("switch-account").performClick()
            ui.waitUntil(5_000) {
                ui.onAllNodesWithTag("workspace").fetchSemanticsNodes().isNotEmpty()
            }
            for (tag in listOf("workspace", "login-email", "login-password")) {
                ui.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
            }
            // Cancel before continuing to Slack. No WebView or login request is needed.
            assertSame(active, app.controller.state.value.account)
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            ui.onNodeWithTag("more").assertIsDisplayed()
            ui.onNodeWithTag("workspace").assertDoesNotExist()
            ui.onNodeWithTag("login").assertDoesNotExist()
            assertSame(active, app.controller.state.value.account)
            assertEquals(1, identityChecks)
            assertFalse(prefs.contains("workspace"))
        } finally {
            scenario.onActivity { app.controller.restore(null) }
        }
    }
}
