package io.github.tvk.fossslack

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentPickerTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private var visible by mutableStateOf(true)
    private var enabled by mutableStateOf(true)
    private var files by mutableStateOf(emptyList<UploadAttachment>())
    private val image = Uri.parse("content://fixture/photo.png")
    private val document = Uri.parse("content://fixture/file.pdf")
    private var result = emptyList<Uri>()
    private var mime = ""
    private val reads = mutableListOf<Uri>()

    // Exercise the real OpenMultipleDocuments contract without accessing the user's documents.
    private val registry = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                val request = contract.createIntent(InstrumentationRegistry.getInstrumentation().targetContext, input)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.action)
                assertTrue(request.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
                mime = requireNotNull(request.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)).single()
                if (result.isEmpty()) {
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                    return
                }
                val response = Intent().apply {
                    data = result.first()
                    clipData = ClipData.newRawUri("fixture", result.first()).apply {
                        result.drop(1).forEach { addItem(ClipData.Item(it)) }
                    }
                }
                dispatchResult(requestCode, Activity.RESULT_OK, response)
            }
        }
    }

    private fun show(existing: Int = 0) {
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                    if (visible) AttachmentPicker(
                        existingCount = existing,
                        onAdd = { files = files + it },
                        onDismiss = { visible = false },
                        read = { uri ->
                            reads.add(uri)
                            if (uri != image && uri != document) throw SlackError("upload_unreadable")
                            documentAttachment(requireNotNull(uri.lastPathSegment), 4, uri == image) {
                                error("Selecting a document should not send or preview the bytes")
                            }
                        },
                    )
                    AttachmentStrip(files, enabled) { files = files - it }
                }
            }
        }
    }

    @Test fun cancellingPickerThenSelectingImagesStagesOnlyUniqueImages() {
        show()
        ui.onNodeWithTag("upload-file").performClick()
        ui.runOnIdle {
            assertEquals("*/*", mime)
            assertTrue(visible && files.isEmpty() && reads.isEmpty())
            result = listOf(image, image)
        }
        ui.onNodeWithTag("upload-image").performClick()
        ui.onNodeWithText("photo.png").assertIsDisplayed()
        ui.runOnIdle {
            assertFalse(visible)
            assertEquals("image/*", mime)
            assertEquals(listOf(image), reads)
            assertTrue(files.single().isImage)
        }
    }

    @Test fun failedSelectionAddsNothingAndAllowsRetry() {
        result = listOf(document, Uri.parse("content://fixture/denied"))
        show()
        ui.onNodeWithTag("upload-file").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.upload_unreadable)).assertExists()
        ui.runOnIdle {
            assertTrue(visible && files.isEmpty())
            result = listOf(document, image)
        }
        ui.onNodeWithTag("upload-file").performClick()
        ui.runOnIdle {
            assertFalse(visible)
            assertEquals(listOf("file.pdf", "photo.png"), files.map { it.filename })
        }
    }

    @Test fun totalLimitCheckedBeforeReadingDocuments() {
        result = listOf(document, image)
        show(existing = MAX_UPLOAD_FILES - 1)
        ui.onNodeWithTag("upload-file").performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.upload_too_many)).assertExists()
        ui.runOnIdle { assertTrue(visible && files.isEmpty() && reads.isEmpty()) }
    }

    @Test fun snippetPreservesIndentationAndCanBeRemovedBeforeSending() {
        show()
        ui.onNodeWithTag("upload-snippet").performClick()
        ui.onNodeWithTag("snippet-attach").assertIsNotEnabled()
        ui.onNodeWithTag("snippet-syntax").performClick()
        ui.onNodeWithTag("snippet-type-python").performScrollTo().performClick()
        val code = "  print('hello')\n"
        ui.onNodeWithTag("snippet-code").performScrollTo().performTextReplacement(code)
        ui.runOnIdle { assertTrue(files.isEmpty()) }
        ui.onNodeWithTag("snippet-attach").performClick()
        ui.onNodeWithText("snippet.py").assertIsDisplayed()
        ui.runOnIdle {
            val file = files.single()
            assertEquals("python", file.snippetType)
            assertEquals(code, file.open().bufferedReader().use { it.readText() })
            enabled = false
        }
        ui.onNodeWithTag("upload-remove-0").assertIsNotEnabled()
        ui.runOnIdle { enabled = true }
        ui.onNodeWithTag("upload-remove-0").performClick()
        ui.onNodeWithText("snippet.py").assertDoesNotExist()
        ui.runOnIdle { assertTrue(files.isEmpty()) }
    }

    @Test fun cancellingASnippetDiscardsItsContents() {
        show()
        ui.onNodeWithTag("upload-snippet").performClick()
        ui.onNodeWithTag("snippet-name").performTextReplacement("example.txt")
        ui.onNodeWithTag("snippet-code").performScrollTo().performTextReplacement("secret")
        ui.onNodeWithTag("snippet-cancel").performClick()
        ui.onNodeWithTag("upload-snippet").performClick()
        ui.onNodeWithTag("snippet-attach").assertIsNotEnabled()
        ui.onNodeWithText("secret").assertDoesNotExist()
        ui.onNodeWithText("example.txt").assertDoesNotExist()
        ui.onNodeWithTag("snippet-cancel").performClick()
        ui.onNodeWithTag("upload-cancel").performClick()
        ui.runOnIdle { assertTrue(!visible && files.isEmpty()) }
    }

    @Test fun resolverRejectsNonDocumentUrisBeforeOpeningAnything() {
        val resolver = ui.activity.contentResolver
        listOf("file:///example", "https://example.invalid/", "content:///example").forEach { raw ->
            try {
                runBlocking { selectedAttachment(resolver, Uri.parse(raw)) }
                fail("A URI without a content provider was accepted")
            } catch (e: SlackError) {
                assertEquals("upload_unreadable", e.code)
            }
        }
    }
}
