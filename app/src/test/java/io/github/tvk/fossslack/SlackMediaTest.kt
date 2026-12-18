package io.github.tvk.fossslack

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SlackMediaTest {
    private val session = Session("xoxc-localfixture", "T1", "d=fixture")
    private val file = "https://files.slack.com/team/photo.png"
    private val thumb = "https://files-origin.slack.com/team/small.png"
    private val cdn = "https://emoji.slack-edge.com/T1/wave.png"
    private val bytes = byteArrayOf(1, 2, 3, 4)

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test fun filesChooseSafePreviewAndRetainOriginalWithoutLoggingSignedUrls() {
        val images = slackImages(json("""{"files":[
            {"mimetype":"image/png","url_private":"$file?signature=private","thumb_720":"https://example.org/a",
             "thumb_480":"$thumb","thumb_360":"$cdn","name":"pic.png","title":"Photo"},
            {"mimetype":"image/gif","url_private_download":"$cdn","name":"wave.gif"},
            {"mimetype":"application/pdf","url_private":"$file"},
            {"mimetype":"image/jpeg","url_private":"https://files.slack.com.example.org/fake"}
        ]}"""))
        assertEquals(listOf(
            SlackImage(thumb, "$file?signature=private", "Photo"),
            SlackImage(cdn, cdn, "wave.gif"),
        ), images)
        assertFalse(images.toString().contains("signature"))
        assertFalse(images.toString().contains("private"))
    }

    @Test fun supportsNestedAttachmentsBlockKitAndDeduplication() {
        val images = slackImages(json("""{
            "attachments":[{"image_url":"$file","alt_text":"First","blocks":[
                {"type":"section","accessory":{"type":"image","image_url":"$thumb","alt_text":"Section"}}
            ]}],
            "blocks":[
                {"type":"image","image_url":"$file","alt_text":"Duplicate"},
                {"type":"image","slack_file":{"url":"$cdn"},"alt_text":"Hosted"},
                {"type":"context","elements":[{"type":"image","image_url":"https://a.slack-imgs.com/screenshot"}]}
            ]
        }"""))
        assertEquals(listOf("First", "Section", "Hosted", "Shared image"), images.map { it.description })
        assertEquals(listOf(file, thumb, cdn, "https://a.slack-imgs.com/screenshot"), images.map { it.original })
    }

    @Test fun handlesMalformedEntriesAndBoundsLargeGalleries() {
        assertTrue(slackImages(json("""{"files":[null,true,{}],"blocks":"bad","attachments":false}""")).isEmpty())
        val rows = (1..30).joinToString { """{"image_url":"$cdn?id=$it","alt_text":"${"x".repeat(300)}"}""" }
        val images = slackImages(json("""{"blocks":[$rows]}"""))
        assertEquals(20, images.size)
        assertTrue(images.all { it.description.length <= 200 })
    }

    @Test fun resolvesPictureAndStandardAliasesButRejectsCyclesAndUntrustedEmoji() {
        val entries = emojiDirectory(json("""{"emoji":{
            "custom":"$cdn","alternate":"alias:custom","another":"alias:alternate","launch":"alias:rocket",
            "loop_a":"alias:loop_b","loop_b":"alias:loop_a","unknown_target":"alias:never_in_the_catalog",
            "untrusted":"https://example.org/custom.png","unsafe":"alias:untrusted"
        }}"""))
        assertEquals(setOf("custom", "alternate", "another", "launch"), entries.keys)
        assertEquals(cdn, (entries["another"] as EmojiValue.Picture).url)
        assertEquals(EmojiValue.Glyph("🚀"), entries["launch"])
        assertTrue(emojiDirectory(json("""{"emoji":false}""")).isEmpty())
    }

    // Application interceptor always returns a synthetic response, never a network request.
    private fun media(answer: (Request) -> Response): SlackMedia {
        val client = OkHttpClient.Builder().addInterceptor { answer(it.request()) }.build()
        return SlackMedia(session, client)
    }

    private fun Request.response(
        code: Int = 200,
        location: String? = null,
        body: ResponseBody = bytes.toResponseBody("image/png".toMediaType()),
    ) = Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
        .apply { if (location != null) header("Location", location) }
        .body(body).build()

    @Test fun redirectsRevalidateDestinationsAndOnlyPrivateFileHostsReceiveSession() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = media { request ->
            requests.add(request)
            when (requests.size) {
                1 -> request.response(302, thumb)
                2 -> request.response(307, cdn)
                3 -> request.response(302, "/next.png")
                else -> request.response()
            }
        }
        assertArrayEquals(bytes, client.download(file, 4))
        assertEquals(listOf(file, thumb, cdn, "https://emoji.slack-edge.com/next.png"), requests.map { it.url.toString() })
        requests.forEachIndexed { index, request ->
            assertEquals("GET", request.method)
            assertEquals("image/*", request.header("Accept"))
            assertEquals(if (index < 2) "Bearer ${session.token}" else null, request.header("Authorization"))
            assertEquals(if (index < 2) session.workspaceCookie else null, request.header("Cookie"))
        }
    }

    @Test fun directAndRedirectedUntrustedAddressesAreNeverRequested() = runBlocking {
        val rejected = listOf(
            "http://files.slack.com/image", "https://files.slack.com:8443/image",
            "https://files.slack.com.evil.example/image", "https://user@files.slack.com/image",
            "https://fake-slack-edge.com/photo.jpg", "https://other.slack-imgs.com/image",
            "file:///data/example.png",
        )
        for (address in rejected) {
            var calls = 0
            val client = media { request ->
                calls++
                request.response(302, address)
            }
            assertNull(client.download(address, 4))
            assertEquals(0, calls)
            assertNull(client.download(file, 4))
            assertEquals(1, calls)
        }
    }

    @Test fun redirectLoopsAndMissingLocationsTerminate() = runBlocking {
        var calls = 0
        val looping = media { request ->
            calls++
            request.response(302, file)
        }
        assertNull(looping.download(file, 4))
        assertEquals(4, calls)
        assertNull(media { it.response(302) }.download(file, 4))
    }

    @Test fun enforcesLimitEvenWithoutContentLengthAndHandlesFailures() = runBlocking {
        fun unknownSize() = media { request ->
            val body = Buffer().write(bytes).asResponseBody("image/png".toMediaType(), -1L)
            request.response(body = body)
        }
        assertNull(media { it.response() }.download(file, 3))
        assertNull(unknownSize().download(file, 3))
        assertArrayEquals(bytes, unknownSize().download(file, 4))
        assertNull(media { it.response(code = 403) }.download(file, 4))
        assertNull(media { it.response(body = bytes.toResponseBody("text/html".toMediaType())) }.download(file, 4))
        assertNull(media { throw IOException("offline") }.download(file, 4))
    }
}
