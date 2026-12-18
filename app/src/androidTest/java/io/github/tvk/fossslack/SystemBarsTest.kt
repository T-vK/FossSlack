package io.github.tvk.fossslack

import android.content.res.Configuration
import android.view.WindowManager
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SystemBarsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun changingThemeUpdatesBothBarsAndSurvivesActivityRecreation() {
        val scenario = ui.activityRule.scenario
        val app = ui.activity.application as FossSlackApp
        val original = ThemePreference(app).mode
        check(app.controller.state.value.let { it.account == null && !it.checkingLogin })
        val fixture = Rpc { method, _ ->
            buildJsonObject {
                when (method) {
                    "auth.test" -> {
                        put("team_id", "T1")
                        put("user_id", "U1")
                    }
                    "users.list" -> putJsonArray("members") {}
                    "users.conversations", "client.counts" -> putJsonArray("channels") {}
                    "users.getPresence" -> put("presence", "active")
                    "users.profile.get" -> putJsonObject("profile") {}
                    else -> error("Unexpected RPC: $method")
                }
            }
        }
        try {
            scenario.onActivity { app.controller.restore(SlackClient(fixture)) }
            ui.onNodeWithTag("more").performClick()
            ui.onNodeWithTag("account").performClick()
            ui.onNodeWithTag("theme-bright").performScrollTo().performClick().assertIsSelected()
            scenario.onActivity {
                assertBars(it, true)
                assertEquals(ThemeMode.BRIGHT, ThemePreference(app).mode)
            }
            ui.onNodeWithTag("theme-dark").performClick().assertIsSelected()
            scenario.onActivity { assertBars(it, false) }
            scenario.recreate()
            ui.onNodeWithTag("theme-dark").assertIsSelected()
            scenario.onActivity { assertBars(it, false) }
            ui.onNodeWithTag("theme-system").performClick().assertIsSelected()
            scenario.onActivity {
                assertBars(it, nativeLightTheme(it))
                assertEquals(ThemeMode.SYSTEM, ThemePreference(app).mode)
            }
        } finally {
            scenario.onActivity {
                app.controller.restore(null)
                ThemePreference(app).select(original)
            }
        }
    }

    @Test fun signInUsesDarkIconsAndAllowsScreenshotsThenRestoresDarkTheme() {
        val scenario = ui.activityRule.scenario
        val app = ui.activity.application
        val original = ThemePreference(app).mode
        try {
            // Exercise a real saved preference, independently of the device theme.
            scenario.onActivity { ThemePreference(app).select(ThemeMode.DARK) }
            scenario.recreate()
            ui.onNodeWithTag("login").assertExists()
            scenario.onActivity { assertBars(it, false) }
            ui.onNodeWithTag("login").performClick()
            ui.onNodeWithTag("workspace").assertExists()
            scenario.onActivity { activity ->
                assertBars(activity, true)
                activity.onBackPressedDispatcher.onBackPressed()
            }
            ui.onNodeWithTag("login").assertExists()
            scenario.onActivity { assertBars(it, false) }
        } finally {
            scenario.onActivity { ThemePreference(app).select(original) }
        }
    }

    private fun nativeLightTheme(activity: MainActivity): Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES

    private fun assertBars(activity: MainActivity, lightBackground: Boolean) {
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        assertEquals(lightBackground, bars.isAppearanceLightStatusBars)
        assertEquals(lightBackground, bars.isAppearanceLightNavigationBars)
        assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
    }
}
