package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.foundation.text.selection.SelectionContainer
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

    @Test fun fencedCodeHasItsOwnCopyActionAndPreservesIndentation() {
        val markup = slackMarkup(
            buildJsonObject { put("text", "Before\n```\n  x &lt; 4\n:wave:\n```\nAfter") },
            "U1", emptyMap(), emptyMap(),
        )
        val message = Message("1.0", "Lin", markup.text, false, markup = markup)
        ui.setContent { MaterialTheme { SelectionContainer { MessageText(message) } } }
        ui.onNodeWithText("Before").assertIsDisplayed()
        ui.onNodeWithTag("code-block").assertIsDisplayed()
        ui.onNodeWithText("  x < 4\n:wave:").assertIsDisplayed()
        ui.onNodeWithTag("code-copy").performClick()
        ui.onNodeWithText("After").assertIsDisplayed()
    }
}
