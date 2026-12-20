package io.github.tvk.fossslack

import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SlashCommandTest {
    private val me = Account("Example", "T1", "sam.dev", "U1")
    private val room = Room("C1", "general", false)
    private val joined = Room("G2", "notifications", false)
    private val inbox = Inbox(
        listOf(room, joined, Room("D3", "Ada", true)), Presence.AUTO, true,
        listOf(Contact("U1", "Sam", "sam.dev"), Contact("W2", "Ada Lovelace", "ada.l")),
    )
    private fun parse(s: String, data: Inbox = inbox, thread: String? = null) =
        parseCommand(s, room, thread, me, data)

    @Test fun resolvesChannelAndSelfWithDisplayNameOrHandle() {
        for (alias in listOf("@me", "@Sam", "@SAM.dev", "@U1", "<@U1>")) {
            val command = parse("   /remind #Notifications $alias Check in 3 minutes ")
            assertEquals("/remind", command.name)
            assertEquals("notifications", command.reminderChannel)
            assertEquals("<#G2> <@U1> Check in 3 minutes", command.arguments)
            assertEquals("/remind #notifications @Sam Check in 3 minutes", command.preview)
        }
        assertEquals("<@W2> hi", parse("/msg @\"Ada Lovelace\" hi").arguments)
        assertEquals("<@W2> hi", parse("/msg @ada.l hi").arguments)
        assertEquals("<#C1> test", parse("/remind <#C1> test").arguments)
    }

    @Test fun leavesUrlsEmailAndCodeAloneAndEscapesLiteralMarkup() {
        val text = "me call ada@example.org https://example.org/#123 `@not-a-user`"
        val command = parse("/remind $text & <tag> in 3 minutes")
        assertEquals("$text &amp; &lt;tag&gt; in 3 minutes", command.arguments)
        assertNull(command.reminderChannel)
        assertEquals("", parse("/help").arguments)
        assertFalse("a / b".startsCommand())
        assertFalse("`/remind`".startsCommand())
        assertTrue("   \n /remind".startsCommand())
    }

    @Test fun malformedOrAmbiguousReferencesNeverGuessARecipient() {
        val collision = inbox.copy(
            contacts = inbox.contacts + Contact("U3", "ADA.L"),
            rooms = inbox.rooms + joined.copy(id = "C4"),
        )
        for ((request, code) in mapOf(
            "/remind #notifications hello" to "command_channel",
            "/remind #missing hello" to "command_channel",
            "/remind #Ada hello" to "command_channel",
            "/remind @ada.l hi" to "command_user",
            "/msg @nobody test" to "command_user",
            "/msg <@U7> unknown" to "command_user",
            "/remind" to "command_remind",
            "/" to "command_syntax",
            "/bad?name" to "command_syntax",
        )) assertEquals(code, assertThrows(SlackError::class.java) { parse(request, collision) }.code)
    }

    private fun sessionClient(server: MockWebServer, session: Session): SlackClient {
        val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).addInterceptor { chain ->
            val request = chain.request()
            check(request.url.toString() == "https://slack.com/api/chat.command")
            check(requireNotNull(request.body).isOneShot())
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
        return SlackClient(SlackRpc(session, client))
    }

    @Test fun requestsAreEncodedOnceForNativeAndWebSessionsIncludingThreadContext() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (session in listOf(Session.native("xoxp-testfixture", "T1"), Session("xoxc-testfixture", "T1", "d=fixture"))) {
                val slack = sessionClient(server, session)
                server.enqueue(MockResponse().setBody("""{"ok":true,"text":"Receipt &amp; more"}"""))
                val command = parse("/remind #notifications @me Test in 3 minutes", thread = "112.000001")
                val response = slack.command(command)
                assertEquals("/remind", response.name)
                assertEquals("Receipt & more", response.message)
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/chat.command", request.path)
                assertEquals("Bearer " + session.token, request.getHeader("Authorization"))
                assertEquals(if (session.isNative) null else session.workspaceCookie, request.getHeader("Cookie"))
                val form = request.body.readUtf8().split('&').associate {
                    it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
                }
                assertEquals(mapOf(
                    "command" to "/remind", "channel" to room.id, "thread_ts" to "112.000001",
                    "text" to "<#G2> <@U1> Test in 3 minutes",
                ), form)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun commandFailuresCannotReplayOrFallBackToPostingRawText() {
        MockWebServer().use { server ->
            server.start()
            val slack = sessionClient(server, Session.native("xoxp-testfixture", "T1"))
            assertThrows(SlackError::class.java) { runBlocking { slack.send("C1", "  /remind me test") } }
            assertThrows(SlackError::class.java) { runBlocking { slack.command(parse("/me Hi", thread = "bad")) } }
            assertEquals(0, server.requestCount)
            val command = parse("/unavailable test")
            server.enqueue(MockResponse().setResponseCode(503).addHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setBody("""{"ok":false,"error":"unknown_command"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            for (code in listOf("http_503", "unknown_command")) {
                assertEquals(code, assertThrows(SlackError::class.java) { runBlocking { slack.command(command) } }.code)
            }
            assertEquals(2, server.requestCount)
            assertEquals("", runBlocking { slack.command(command) }.message)
            assertEquals(3, server.requestCount)
        }
    }
}
