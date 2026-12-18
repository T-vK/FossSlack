package io.github.tvk.fossslack

import android.content.res.Configuration
import android.view.WindowManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SystemBarsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun signInUsesDarkIconsAndAllowsScreenshotsThenRestoresNativeTheme() {
        ui.onNodeWithTag("login").assertExists()
        val scenario = ui.activityRule.scenario
        scenario.onActivity { activity ->
            assertBars(activity, nativeLightTheme(activity))
            // Reproduce entry from dark mode even when CI uses a light emulator.
            val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            bars.isAppearanceLightStatusBars = false
            bars.isAppearanceLightNavigationBars = false
        }
        ui.onNodeWithTag("login").performClick()
        ui.onNodeWithTag("workspace").assertExists()
        scenario.onActivity { activity ->
            assertBars(activity, true)
            activity.onBackPressedDispatcher.onBackPressed()
        }
        ui.onNodeWithTag("login").assertExists()
        scenario.onActivity { assertBars(it, nativeLightTheme(it)) }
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
