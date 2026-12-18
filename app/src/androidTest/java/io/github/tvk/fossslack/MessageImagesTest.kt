package io.github.tvk.fossslack

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageImagesTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val image = SlackImage("local-preview", "local-original", "Launch photo")
    private val message = Message("1.0", "Lin", "", false, images = listOf(image))
    private fun bitmap() = Bitmap.createBitmap(128, 64, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.CYAN)
    }

    private fun show(pictures: Pictures) {
        ui.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CompositionLocalProvider(LocalPictures provides pictures) { MessageImages(message) }
                }
            }
        }
    }

    @Test fun decodesOnlyImagesAndSamplesLargeBitmapsWithoutUpscaling() {
        val bytes = ByteArrayOutputStream().use { out ->
            assertTrue(bitmap().compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        }
        val original = requireNotNull(decodeImage(bytes, 1024))
        assertEquals(128, original.width)
        assertEquals(64, original.height)
        assertEquals(Color.CYAN, original.getPixel(0, 0))
        val small = requireNotNull(decodeImage(bytes, 32))
        assertEquals(32, small.width)
        assertEquals(16, small.height)
        assertThrows(IllegalArgumentException::class.java) { decodeImage(bytes, 0) }
        assertNull(decodeImage("<html>sign in</html>".encodeToByteArray(), 1024))
        assertNull(decodeImage(byteArrayOf(), 128))
    }

    @Test fun previewLoadsOnlyThumbnailUntilTappedThenClosesWithoutDownloadingAgain() {
        val calls = mutableListOf<Pair<String, Int>>()
        show(Pictures { address, maxSide ->
            calls.add(address to maxSide)
            bitmap()
        })
        ui.onNodeWithContentDescription(image.description).assertIsDisplayed().assertHasClickAction()
        ui.runOnIdle { assertEquals(listOf(image.preview to 1024), calls) }
        ui.onNodeWithContentDescription(image.description).performClick()
        ui.onNodeWithText("Close").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(image.preview to 1024, image.original to 2048), calls) }
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Close").assertDoesNotExist()
        ui.onNodeWithContentDescription(image.description).assertIsDisplayed()
        ui.runOnIdle { assertEquals(2, calls.size) }
    }

    @Test fun missingThumbnailFallsBackToOriginalAndAllowsExplicitRetry() {
        val calls = mutableListOf<String>()
        show(Pictures { address, _ ->
            calls.add(address)
            if (address == image.original && calls.size == 4) bitmap() else null
        })
        ui.onNodeWithText("Retry image", substring = true).assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription(image.description).assertIsDisplayed()
        ui.onNodeWithText("Retry image", substring = true).assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(image.preview, image.original, image.preview, image.original), calls)
        }
    }

    @Test fun customEmojiUsesSmallBitmapWhileGlyphAndMissingNameRemainText() {
        val calls = mutableListOf<Pair<String, Int>>()
        val pictures = Pictures { address, maxSide ->
            calls.add(address to maxSide)
            bitmap()
        }
        val emojis = mapOf("launch" to EmojiValue.Picture("fixture-emoji"), "plane" to EmojiValue.Glyph("✈"))
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalPictures provides pictures,
                    LocalEmojiData provides emojis,
                    LocalCustomEmoji provides emojis.keys,
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column {
                            Box(Modifier.size(48.dp)) { CustomEmoji("launch") }
                            CustomEmoji("plane")
                            CustomEmoji("unknown")
                        }
                    }
                }
            }
        }
        ui.onNodeWithContentDescription(":launch:").assertIsDisplayed()
        ui.onNodeWithText("✈").assertIsDisplayed()
        ui.onNodeWithText(":unknown:").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf("fixture-emoji" to 128), calls) }
    }
}
