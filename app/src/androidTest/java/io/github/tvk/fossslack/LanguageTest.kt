package io.github.tvk.fossslack

import android.app.Notification
import android.content.res.Configuration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LanguageTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun choose(language: Language, expected: String) {
        ui.onNodeWithTag("language").performScrollTo().performClick()
        ui.onNodeWithTag("language-" + language.tag.ifEmpty { "system" }).performScrollTo().performClick()
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(language, ui.activity.selectedLanguage())
    }

    @Test fun welcomeUsesAllLocalesAndListenerActionsFollowTheSelectedLanguage() {
        val app = ui.activity.application as FossSlackApp
        val initial = app.selectedLanguage()
        check(app.controller.state.value.account == null)
        try {
            for ((language, label) in listOf(
                Language.GERMAN to "Mit Slack anmelden",
                Language.FRENCH to "Se connecter avec Slack",
                Language.SPANISH to "Iniciar sesión con Slack",
                Language.ENGLISH to "Sign in with Slack",
            )) {
                choose(language, label)
                val note = listenerNotification(app, Screen(keepActive = true))
                val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                    setLocale(java.util.Locale.forLanguageTag(language.tag))
                })
                assertEquals(context.getString(R.string.chat_active_on), note.extras.getString(Notification.EXTRA_TITLE))
                assertEquals(context.getString(R.string.chat_use_auto), note.actions.single().title)
            }
            choose(Language.SYSTEM, "Follow system")
            ui.onNodeWithTag("language").assertTextContains("Follow system")
        } finally {
            ui.activityRule.scenario.onActivity { it.selectLanguage(initial) }
        }
    }

    @Test fun languageSurvivesRecreationAndLocalizesDefaultsButLeavesWorkspaceContentIntact() {
        val scenario = ui.activityRule.scenario
        val app = ui.activity.application as FossSlackApp
        val initial = app.selectedLanguage()
        check(app.controller.state.value.account == null)
        val rpc = Rpc { method, _ -> buildJsonObject {
            when (method) {
                "auth.test" -> {
                    put("team_id", "T1")
                    put("team", "Northwind")
                    put("user_id", "U1")
                }
                "users.list" -> putJsonArray("members") {}
                "users.conversations", "client.counts" -> putJsonArray("channels") {}
                "users.getPresence" -> put("presence", "active")
                "users.profile.get" -> putJsonObject("profile") { put("status_text", "Working from home") }
                "team.prefs.get" -> putJsonObject("prefs") { putJsonArray("custom_status_presets") {} }
                else -> error("Unexpected RPC: $method")
            }
        } }
        try {
            scenario.onActivity { app.controller.restore(SlackClient(rpc)) }
            ui.onNodeWithTag("more").performClick()
            ui.onNodeWithTag("account").performClick()
            choose(Language.GERMAN, "Sprache")
            scenario.recreate()
            ui.onNodeWithTag("language").performScrollTo().assertTextContains("Deutsch")
            ui.onNodeWithTag("back").performClick()
            ui.onNodeWithTag("profile").performClick()
            ui.onNodeWithTag("edit-status").performScrollTo().assertTextContains("Working from home").performClick()
            ui.onNodeWithTag("preset-house").performScrollTo().assertTextContains("Im Homeoffice").performClick()
            ui.onNodeWithTag("status-text").assertTextContains("Im Homeoffice")
            ui.onNodeWithTag("duration").performScrollTo().assertTextContains("8")
        } finally {
            scenario.onActivity {
                app.controller.restore(null)
                it.selectLanguage(initial)
            }
        }
    }
}
