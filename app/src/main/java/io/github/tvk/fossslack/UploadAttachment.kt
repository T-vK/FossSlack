package io.github.tvk.fossslack

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal const val MAX_UPLOAD_FILES = 10
internal const val MAX_UPLOAD_BYTES = 25L * 1024 * 1024
internal const val MAX_SNIPPET_BYTES = 1_000_000

private val extensions = linkedMapOf(
    "text" to "txt", "c" to "c", "cpp" to "cpp", "csharp" to "cs", "css" to "css",
    "diff" to "diff", "go" to "go", "html" to "html", "java" to "java", "javascript" to "js",
    "json" to "json", "kotlin" to "kt", "markdown" to "md", "php" to "php", "python" to "py",
    "ruby" to "rb", "rust" to "rs", "shell" to "sh", "sql" to "sql", "swift" to "swift",
    "xml" to "xml", "yaml" to "yaml",
)
internal val snippetTypes = extensions.keys.toList()
internal fun defaultSnippetName(syntax: String) = "snippet." + (extensions[syntax] ?: "txt")

/** In-memory draft handle. No persistent URI grant, disk copy or password-bearing HTTP client. */
class UploadAttachment internal constructor(
    val filename: String,
    val size: Long,
    val isImage: Boolean,
    val snippetType: String?,
    internal val open: () -> InputStream,
) {
    override fun toString() = "UploadAttachment(<redacted>)"
}

private val hiddenCharacters = Regex("""[\p{Cntrl}\p{Cf}]""")

// A provider's display name is untrusted. Never use it to create a path on the device.
private fun safeFilename(raw: String, fallback: String): String {
    val name = raw.substringAfterLast('/').substringAfterLast('\\').replace(hiddenCharacters, "").trim()
    if (name.isBlank() || name == "." || name == "..") return fallback
    if (name.length > 255 || name.toByteArray().size > 255) throw SlackError("upload_bad_name")
    return name
}

internal fun snippetAttachment(filename: String, content: String, syntax: String = "text"): UploadAttachment {
    if (syntax !in snippetTypes) throw SlackError("unknown_snippet_type")
    if (content.isBlank()) throw SlackError("upload_empty")
    if (content.length > MAX_SNIPPET_BYTES) throw SlackError("snippet_too_large")
    val bytes = content.toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_SNIPPET_BYTES) throw SlackError("snippet_too_large")
    return UploadAttachment(safeFilename(filename, defaultSnippetName(syntax)), bytes.size.toLong(), false, syntax) {
        bytes.inputStream()
    }
}

/** Input for OpenMultipleDocuments. The app only needs the temporary read grant from Android. */
internal suspend fun selectedAttachment(resolver: ContentResolver, uri: Uri): UploadAttachment =
    runInterruptible(Dispatchers.IO) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
            throw SlackError("upload_unreadable")
        }
        try {
            var name = ""
            var size: Long? = null
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val title = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val length = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (title >= 0 && !cursor.isNull(title)) name = cursor.getString(title).orEmpty()
                    if (length >= 0 && !cursor.isNull(length)) size = cursor.getLong(length)
                }
            }
            val mime = resolver.getType(uri).orEmpty()
            val suffix = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            val fallback = if (suffix == null) "attachment" else "attachment.$suffix"
            documentAttachment(name, size, mime.startsWith("image/"), fallback) {
                resolver.openInputStream(uri) ?: throw IOException()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            throw SlackError("upload_unreadable")
        } catch (_: RuntimeException) {
            // A provider can revoke access, fail its query or return malformed columns.
            throw SlackError("upload_unreadable")
        }
    }

internal fun documentAttachment(
    name: String, declaredSize: Long?, image: Boolean, fallback: String = "attachment", open: () -> InputStream,
): UploadAttachment {
    val filename = safeFilename(name, fallback)
    // Cloud providers may omit SIZE. Count without buffering the file. At send time,
    // verify the stream still has exactly the declared or measured length.
    val size = declaredSize?.takeIf { it >= 0 } ?: open().use { source ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var length = 0L
        while (length <= MAX_UPLOAD_BYTES) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val count = source.read(buffer)
            if (count < 0) break
            if (count == 0) throw IOException()
            length += count
        }
        length
    }
    if (size == 0L) throw SlackError("upload_empty")
    if (size > MAX_UPLOAD_BYTES) throw SlackError("upload_too_large")
    return UploadAttachment(filename, size, image, null, open)
}
