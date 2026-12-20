package io.github.tvk.fossslack

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink

// The two ticket operations use the workspace RPC client. File bytes only go to
// a signed upload URL, over a separate connection with no session credentials.
internal class SlackUploads(private val rpc: Rpc, client: OkHttpClient = OkHttpClient()) {
    private val http = client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(2, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun send(roomId: String, text: String, threadTs: String?, files: List<UploadAttachment>) {
        if (!conversationId.matches(roomId)) throw SlackError("invalid_channel")
        if (threadTs != null && !slackTimestamp.matches(threadTs)) {
            throw SlackError("invalid_ts")
        }
        if (files.isEmpty()) throw SlackError("upload_empty")
        if (files.size > MAX_UPLOAD_FILES) throw SlackError("upload_too_many")
        if (text.startsCommand()) throw SlackError("upload_command")

        val ids = linkedMapOf<String, String>()
        for (file in files.toList()) {
            currentCoroutineContext().ensureActive()
            val args = buildMap {
                put("filename", file.filename)
                put("length", file.size.toString())
                file.snippetType?.let { put("snippet_type", it) }
            }
            val ticket = rpc.call("files.getUploadURLExternal", args)
            val id = ticket.stringField("file_id")
            val url = uploadUrl(ticket.stringField("upload_url"))
            if (!id.matches(Regex("F[A-Z0-9]+")) || id in ids || url == null) throw SlackError("upload_ticket")
            currentCoroutineContext().ensureActive()
            transfer(url, file)
            ids[id] = file.filename
        }
        currentCoroutineContext().ensureActive()
        val filesJson = buildJsonArray {
            ids.forEach { (id, title) -> addJsonObject { put("id", id); put("title", title) } }
        }
        val fields = buildMap {
            put("files", filesJson.toString())
            put("channel_id", roomId)
            threadTs?.let { put("thread_ts", it) }
            if (text.isNotBlank()) {
                put("initial_comment", messageMrkdwn(text))
            }
        }
        // Complete once for the whole group. Never publish a partial set after an error.
        val result = try {
            rpc.call("files.completeUploadExternal", fields)
        } catch (e: SlackError) {
            if (e.code in setOf("offline", "invalid_response", "internal_error", "fatal_error", "request_timeout") ||
                e.code.startsWith("http_5")
            ) throw SlackError("upload_unconfirmed")
            throw e
        }
        val shared = (result["files"] as? JsonArray)?.map { (it as? JsonObject)?.stringField("id") }
        if (shared == null || shared.size != ids.size || shared.toSet() != ids.keys) {
            throw SlackError("upload_unconfirmed")
        }
    }

    private suspend fun transfer(url: HttpUrl, file: UploadAttachment) = suspendCancellableCoroutine<Unit> { result ->
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = file.size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                val input = readDocument { file.open() }
                try {
                    var remaining = file.size
                    while (remaining > 0) {
                        if (!result.isActive) throw IOException()
                        val count = readDocument { input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt()) }
                        if (count <= 0) throw DocumentError()
                        remaining -= count
                        if (remaining == 0L && readDocument { input.read() } != -1) throw DocumentError()
                        sink.write(buffer, 0, count)
                    }
                } finally {
                    readDocument { input.close() }
                }
            }
        }
        val request = Request.Builder().url(url).header("User-Agent", SLACK_USER_AGENT).post(body).build()
        val call = http.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val code = if (e is DocumentError) "upload_unreadable" else "offline"
                result.resumeWithException(SlackError(code))
            }

            override fun onResponse(call: Call, response: Response) {
                val code = response.use { it.code }
                if (code == 200) result.resume(Unit)
                else result.resumeWithException(SlackError("upload_transfer"))
            }
        })
    }
}

private fun JsonObject.stringField(name: String): String =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

private class DocumentError : IOException()

private inline fun <T> readDocument(block: () -> T): T = try {
    block()
} catch (_: IOException) {
    throw DocumentError()
} catch (_: RuntimeException) {
    throw DocumentError()
}

private fun uploadUrl(raw: String): HttpUrl? {
    if (raw.length !in 1..8192) return null
    val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
    if (uri.rawUserInfo != null || uri.rawFragment != null || uri.rawPath == null) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.host != "files.slack.com" || url.port != 443 || uri.rawPath != url.encodedPath) return null
    if (!url.encodedPath.startsWith("/upload/v1/") || url.encodedPath == "/upload/v1/") return null
    return url
}
