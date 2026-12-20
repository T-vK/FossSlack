package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FormattingToolbarTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private var draft by mutableStateOf(TextFieldValue("See notes", TextRange(4, 9)))
    private var enabled by mutableStateOf(true)

    private fun openEditor() {
        ui.setContent {
            MaterialTheme {
                Column(Modifier.width(240.dp)) {
                    FormattingToolbar(draft, { draft = it }, enabled = enabled)
                    BasicTextField(draft, { draft = it }, Modifier.testTag("editor"))
                }
            }
        }
    }

    private fun tool(name: String) = ui.onNodeWithTag("format-$name")

    @Test fun formattingChangesOnlySelectedWordAndScrollsToLists() {
        openEditor()
        tool("bold").assertContentDescriptionEquals(ui.activity.getString(R.string.format_bold)).performClick()
        ui.onNodeWithTag("editor").assertTextEquals("See *notes*")
        ui.runOnIdle { assertEquals(TextRange(5, 10), draft.selection) }
        tool("bold").performClick()
        tool("numbers").performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithTag("editor").assertTextEquals("1. See notes")
        ui.runOnIdle {
            assertEquals(TextRange(7, 12), draft.selection)
            enabled = false
        }
        tool("numbers").assertIsNotEnabled()
        tool("link").assertIsNotEnabled()
    }

    @Test fun linkDialogPreservesCancelledDraftAndValidatesBeforeInsertion() {
        openEditor()
        tool("link").performClick()
        tool("label").assertTextContains("notes")
        tool("url").performTextReplacement("javascript:alert(1)")
        tool("insert").assertIsNotEnabled()
        tool("cancel").performClick()
        ui.runOnIdle { assertEquals(TextFieldValue("See notes", TextRange(4, 9)), draft) }
        tool("link").performClick()
        tool("url").performTextReplacement("https://example.org")
        tool("label").performTextReplacement("<!here>")
        tool("insert").assertIsNotEnabled()
        tool("label").performTextReplacement("Notes & links")
        tool("insert").assertIsEnabled().performClick()
        tool("url").assertDoesNotExist()
        ui.onNodeWithTag("editor").assertTextEquals("See <https://example.org|Notes & links>")
        ui.runOnIdle { assertEquals(TextRange(draft.text.length), draft.selection) }
    }
}
