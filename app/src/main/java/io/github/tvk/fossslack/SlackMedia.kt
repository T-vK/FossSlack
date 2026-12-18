package io.github.tvk.fossslack

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Opaque in logs, including signed URL parameters. */
data class SlackImage(val preview: String, val original: String, val description: String) {
    override fun toString() = "SlackImage"
}

private val fileHosts = setOf("files.slack.com", "files-origin.slack.com")
private fun HttpUrl.trustedMedia(): Boolean {
    if (!isHttps || port != 443 || username.isNotEmpty() || password.isNotEmpty()) return false
    return host in fileHosts || host.endsWith(".slack-edge.com") || host == "slack-imgs.com" ||
        host == "a.slack-imgs.com" || host == "b.slack-imgs.com"
}

internal fun String.mediaUrl() = takeIf { length <= 8192 && toHttpUrlOrNull()?.trustedMedia() == true }
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.rows(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

internal fun slackImages(row: JsonObject): List<SlackImage> = buildList {
    fun image(item: JsonObject) {
        val thumb = listOf("thumb_720", "thumb_480", "thumb_360", "thumb_800", "thumb_1024", "thumb_160", "thumb_url")
            .firstNotNullOfOrNull { item.text(it).mediaUrl() }
        val original = item.text("image_url").mediaUrl() ?: if (item.text("mimetype").startsWith("image/")) {
            item.text("url_private").mediaUrl() ?: item.text("url_private_download").mediaUrl()
        } else null
        val preview = thumb ?: original ?: return
        val description = item.text("alt_text").ifBlank { item.text("title") }.ifBlank { item.text("name") }
        add(SlackImage(preview, original ?: preview, description.ifBlank { "Shared image" }.take(200)))
    }
    fun blocks(container: JsonObject) {
        container.rows("blocks").forEach { block ->
            image(block)
            (block["accessory"] as? JsonObject)?.let(::image)
            (block["slack_file"] as? JsonObject)?.text("url")?.mediaUrl()?.let { url ->
                add(SlackImage(url, url, block.text("alt_text").ifBlank { "Shared image" }.take(200)))
            }
            block.rows("elements").forEach(::image)
        }
    }
    row.rows("files").forEach(::image)
    row.rows("attachments").forEach { image(it); blocks(it) }
    blocks(row)
}.distinctBy { it.original }.take(20)

internal sealed interface EmojiValue {
    data class Glyph(val text: String) : EmojiValue
    class Picture(val url: String) : EmojiValue
}

internal fun emojiDirectory(data: JsonObject): Map<String, EmojiValue> {
    val items = data["emoji"] as? JsonObject ?: return emptyMap()
    fun resolve(name: String, depth: Int): EmojiValue? {
        if (depth > 8) return null
        val value = items.text(name)
        return when {
            value.startsWith("alias:") -> resolve(value.removePrefix("alias:"), depth + 1)
            value.isEmpty() -> standardEmoji(name)?.let(EmojiValue::Glyph)
            else -> value.mediaUrl()?.let(EmojiValue::Picture)
        }
    }
    return buildMap {
        for (name in items.keys) resolve(name, 0)?.let { put(name, it) }
    }
}

/** Manual, revalidated redirects. Only private file hosts receive session credentials. */
internal class SlackMedia(
    private val session: Session,
    client: OkHttpClient = OkHttpClient(),
) {
    private val http = client.newBuilder().callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()

    suspend fun download(address: String, limit: Long): ByteArray? = withContext(Dispatchers.IO) {
        var url = address.toHttpUrlOrNull() ?: return@withContext null
        try {
            repeat(4) {
                if (!url.trustedMedia()) return@withContext null
                val request = Request.Builder().url(url).header("Accept", "image/*")
                if (url.host in fileHosts) {
                    request.header("Cookie", session.workspaceCookie)
                        .header("Authorization", "Bearer ${session.token}")
                }
                http.newCall(request.build()).execute().use { response ->
                    if (response.isRedirect) {
                        val target = response.header("Location") ?: return@withContext null
                        url = url.resolve(target) ?: return@withContext null
                    } else {
                        val body = response.body ?: return@withContext null
                        if (!response.isSuccessful || body.contentLength() > limit ||
                            body.contentType()?.type !in setOf("image", "application")
                        ) return@withContext null
                        // Enforce the cap on decoded bytes even with gzip or chunked transfers.
                        val source = body.source()
                        if (source.request(limit + 1)) return@withContext null
                        return@withContext source.readByteArray()
                    }
                }
            }
        } catch (_: IOException) {
            // Inline fallback stays local to the failed image.
        }
        null
    }
}
