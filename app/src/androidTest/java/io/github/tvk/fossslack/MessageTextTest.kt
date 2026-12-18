package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageTextTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun packagedEmojiAndFormattedMessageRemainReadableWithoutNetwork() {
        val markup = slackMarkup(
            buildJsonObject { put("text", "*Ready* :thumbsup::skin-tone-4: <https://example.org|Details> :unknown_team:") },
            "U1", emptyMap(), emptyMap(),
        )
        val message = Message("1.0", "Lin", markup.text, false, markup = markup)
        ui.setContent { MaterialTheme { MessageText(message) } }
        ui.onNodeWithText("Ready 👍🏽 Details :unknown_team:").assertIsDisplayed()
    }
}
