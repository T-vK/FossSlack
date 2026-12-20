package io.github.tvk.fossslack

import java.net.Proxy
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SlackUploadsTest {
    private val session = Session("xoxc-localfixture", "T1", "d=fixture")
    private val sample = snippetAttachment("sample.txt", "Example")
    private val validUrl = "https://files.slack.com/upload/v1/opaque?sig=example"

    private fun ticket(id: String, url: String = validUrl) = buildJsonObject {
        put("ok", true)
        put("file_id", id)
        put("upload_url", url)
    }

    private fun localClient(server: MockWebServer) = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY).addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps && request.url.host in setOf("slack.com", "files.slack.com"))
            check(requireNotNull(request.body).isOneShot())
            val path = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
            chain.proceed(request.newBuilder().url(server.url(path)).build())
        }.build()

    private fun MockWebServer.fields(method: String, login: Session): Map<String, String> {
        val request = requireNotNull(takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/api/$method", request.path)
        assertEquals("POST", request.method)
        assertEquals("Bearer " + login.token, request.getHeader("Authorization"))
        assertEquals(if (login.isNative) null else login.workspaceCookie, request.getHeader("Cookie"))
        return request.body.readUtf8().split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
    }

    private fun MockWebServer.expectTransfer(bytes: ByteArray) {
        val request = requireNotNull(takeRequest(2, TimeUnit.SECONDS))
        assertEquals("POST", request.method)
        assertEquals("/upload/v1/opaque?sig=example", request.path)
        assertNull(request.getHeader("Cookie"))
        assertNull(request.getHeader("Authorization"))
        assertEquals("application/octet-stream", request.getHeader("Content-Type"))
        assertEquals(bytes.size.toString(), request.getHeader("Content-Length"))
        assertArrayEquals(bytes, request.body.readByteArray())
    }

    @Test fun imageAndSnippetAreSharedOnceInTheSpecifiedThreadWithOneComment() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = localClient(server)
            val api = SlackUploads(SlackRpc(session, client), client)
            val bytes = byteArrayOf(0, 1, -1, 0, 10)
            val photo = documentAttachment("../../folder/équipe.png", bytes.size.toLong(), true) { bytes.inputStream() }
            val code = "  print(\"Héllo & friends\")\n"
            val snippet = snippetAttachment("", code, "python")
            for (id in listOf("F1", "F2")) {
                server.enqueue(MockResponse().setBody(ticket(id).toString()))
                server.enqueue(MockResponse().setBody("OK"))
            }
            server.enqueue(MockResponse().setBody("""{"ok":true,"files":[{"id":"F2"},{"id":"F1"}]}"""))

            api.send("C123", "*Hello* <@U1> & team\n> <https://example.org|Example>", "123.456", listOf(photo, snippet))
            assertEquals(5, server.requestCount)
            assertEquals(mapOf("filename" to "équipe.png", "length" to "5"),
                server.fields("files.getUploadURLExternal", session))
            server.expectTransfer(bytes)
            assertEquals(mapOf("filename" to "snippet.py", "snippet_type" to "python",
                "length" to code.toByteArray().size.toString()), server.fields("files.getUploadURLExternal", session))
            server.expectTransfer(code.toByteArray())
            val share = server.fields("files.completeUploadExternal", session)
            assertEquals(setOf("files", "initial_comment", "thread_ts", "channel_id"), share.keys)
            assertEquals("C123", share["channel_id"])
            assertEquals("123.456", share["thread_ts"])
            assertEquals("*Hello* &lt;@U1&gt; &amp; team\n> <https://example.org|Example>", share["initial_comment"])
            val files = Json.parseToJsonElement(share.getValue("files")).jsonArray
            assertEquals(listOf("F1", "F2"), files.map { it.jsonObject.getValue("id").jsonPrimitive.content })
            assertEquals(listOf("équipe.png", "snippet.py"), files.map { it.jsonObject.getValue("title").jsonPrimitive.content })
        }
    }

    @Test fun nativeDirectMessageAllowsAttachmentWithoutTextAndUnknownLength() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val native = Session.native("xoxp-localfixture", "T1")
            val client = localClient(server)
            val api = SlackUploads(SlackRpc(native, client), client)
            val original = ByteArray(17011) { it.toByte() }
            var opened = 0
            val file = documentAttachment("file.pdf", null, false) { opened++; original.inputStream() }
            assertEquals(original.size.toLong(), file.size)
            assertEquals(1, opened)
            server.enqueue(MockResponse().setBody(ticket("F123").toString()))
            server.enqueue(MockResponse().setBody("OK"))
            server.enqueue(MockResponse().setBody("""{"ok":true,"files":[{"id":"F123"}]}"""))

            api.send("D1", "", null, listOf(file))
            assertEquals(2, opened)
            assertEquals(3, server.requestCount)
            assertEquals(mapOf("filename" to "file.pdf", "length" to "17011"),
                server.fields("files.getUploadURLExternal", native))
            server.expectTransfer(original)
            val share = server.fields("files.completeUploadExternal", native)
            assertEquals(setOf("files", "channel_id"), share.keys)
            assertEquals("D1", share["channel_id"])
        }
    }

    private fun fails(code: String, action: suspend () -> Unit) {
        val thrown = assertThrows(SlackError::class.java) { runBlocking { action() } }
        assertEquals(code, thrown.code)
        assertEquals(code, thrown.message)
    }

    @Test fun theClientNeverReplaysAnUploadOrChatMessageOnServiceErrors() {
        MockWebServer().use { server ->
            server.start()
            val api = SlackClient(SlackRpc(session, localClient(server)))
            server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setBody("""{"ok":false,"error":"file_uploads_disabled"}"""))
            fails("http_503") { api.send("C1", "*Hello*") }
            assertEquals(1, server.requestCount)
            assertEquals("*Hello*", server.fields("chat.postMessage", session)["text"])
            fails("http_503") { api.upload("C1", "", null, listOf(sample)) }
            assertEquals(2, server.requestCount)
            assertEquals("sample.txt", server.fields("files.getUploadURLExternal", session)["filename"])
            fails("file_uploads_disabled") { api.upload("C1", "", null, listOf(sample)) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun rejectsInvalidTargetsAndSizesBeforeRequestingATicket() {
        val api = SlackUploads(Rpc { _, _ -> error("No request expected") })
        fails("invalid_channel") { api.send("C1,C2", "", null, listOf(sample)) }
        fails("invalid_ts") { api.send("C1", "", "1&thread_ts=2", listOf(sample)) }
        fails("upload_command") { api.send("D1", " /remind me in 5 minutes", null, listOf(sample)) }
        fails("upload_empty") { api.send("D1", "text", null, emptyList()) }
        fails("upload_too_many") { api.send("D1", "", null, List(MAX_UPLOAD_FILES + 1) { sample }) }
        fails("upload_empty") { documentAttachment("empty", 0, false) { error("Do not read") } }
        fails("upload_too_large") { documentAttachment("big", MAX_UPLOAD_BYTES + 1, false) { error("Do not read") } }
        fails("upload_empty") { snippetAttachment("", " \n ") }
        fails("unknown_snippet_type") { snippetAttachment("code", "hello", "unknown") }
        fails("snippet_too_large") { snippetAttachment("", "é".repeat(MAX_SNIPPET_BYTES / 2 + 1)) }
        fails("upload_bad_name") { snippetAttachment("é".repeat(128), "hello") }
        val safe = snippetAttachment("C:\\private\\test\u202E\n.kt", "private snippet", "kotlin")
        assertEquals("test.kt", safe.filename)
        assertFalse(safe.toString().contains("private"))
        assertFalse(safe.toString().contains("test.kt"))
    }

    @Test fun malformedTicketsCannotReadAnAttachmentOrUploadToUntrustedDestinations() {
        val file = documentAttachment("file.pdf", 16, false) { error("Do not open file") }
        val noNetwork = OkHttpClient.Builder().addInterceptor { throw java.io.IOException() }.build()
        for (url in listOf(
            "http://files.slack.com/upload/v1/test", "https://files.slack.com.evil.example/upload/v1/test",
            "https://name:secret@files.slack.com/upload/v1/test", "https://files.slack.com:8443/upload/v1/test",
            "https://files.slack.com/files-pri/abc", "https://files.slack.com/upload/v1/",
            "https://files.slack.com/upload/v1/../v1/test", "https://files.slack.com/upload/v1/token#test",
            "https://slack.com/api/files.completeUploadExternal", "private server text",
        )) {
            val api = SlackUploads(Rpc { _, _ -> ticket("F123", url) }, noNetwork)
            fails("upload_ticket") { api.send("C1", "", null, listOf(file)) }
        }
        fails("upload_ticket") {
            SlackUploads(Rpc { _, _ -> ticket("T123") }, noNetwork).send("C1", "", null, listOf(file))
        }
    }

    @Test fun changedAndRevokedFilesAreNeverCompleted() {
        val sink = OkHttpClient.Builder().addInterceptor { chain ->
            requireNotNull(chain.request().body).writeTo(okio.Buffer())
            throw java.io.IOException("Should have failed before transfer")
        }.build()
        for (size in listOf(2L, 4L)) {
            val api = SlackUploads(Rpc { _, _ -> ticket("F1") }, sink)
            val changed = documentAttachment("changed.pdf", size, false) { "abc".byteInputStream() }
            fails("upload_unreadable") { api.send("G1", "", null, listOf(changed)) }
            val revoked = documentAttachment("old.pdf", size, false) { throw SecurityException("private") }
            fails("upload_unreadable") { api.send("G1", "", null, listOf(revoked)) }
        }
    }

    @Test fun oneFailedTransferAbortsTheBatchAndDoesNotFollowRedirectsOrRetry() {
        MockWebServer().use { server ->
            server.start()
            val client = localClient(server)
            val api = SlackUploads(SlackRpc(session, client), client)
            for (status in listOf(307, 503, 204)) {
                val before = server.requestCount
                server.enqueue(MockResponse().setBody(ticket("F1").toString()))
                server.enqueue(MockResponse().setBody("OK"))
                server.enqueue(MockResponse().setBody(ticket("F2").toString()))
                server.enqueue(MockResponse().setResponseCode(status)
                    .addHeader("Location", "https://other.invalid").addHeader("Retry-After", "0"))
                fails("upload_transfer") { api.send("D1", "", null, listOf(sample, sample)) }
                assertEquals(before + 4, server.requestCount)
            }
        }
    }

    @Test fun ambiguousCompletionIsNotReplayedOrReportedAsSuccess() {
        MockWebServer().use { server ->
            server.start()
            val client = localClient(server)
            val api = SlackUploads(SlackRpc(session, client), client)
            for (response in listOf(
                MockResponse().setBody("""{"ok":true,"files":[{"id":"F2"}]}"""),
                MockResponse().setResponseCode(503).addHeader("Retry-After", "0"),
            )) {
                val before = server.requestCount
                server.enqueue(MockResponse().setBody(ticket("F1").toString()))
                server.enqueue(MockResponse().setBody("OK"))
                server.enqueue(response)
                fails("upload_unconfirmed") { api.send("D1", "", null, listOf(sample)) }
                assertEquals(before + 3, server.requestCount)
            }
        }
    }

    @Test fun cancellationDuringTransferNeverTriggersCompletion() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val proceed = java.util.concurrent.CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(Unit)
            proceed.await(3, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).code(200).message("OK")
                .protocol(Protocol.HTTP_1_1).body("OK".toResponseBody()).build()
        }.build()
        val calls = mutableListOf<String>()
        val api = SlackUploads(Rpc { method, _ -> calls.add(method); ticket("F1") }, client)
        val job = launch { api.send("C1", "", null, listOf(sample)) }
        try {
            withTimeout(3_000) { started.await() }
            job.cancelAndJoin()
            assertEquals(listOf("files.getUploadURLExternal"), calls)
        } finally {
            proceed.countDown()
        }
    }
}
