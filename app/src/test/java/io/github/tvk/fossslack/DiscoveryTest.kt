package io.github.tvk.fossslack

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class DiscoveryTest {
    private val me = Account("Example", "T1", "Sam", "U1")
    private val room = Room("C1", "projects", false)
    private val dm = Room("D2", "Ada", true, memberId = "W2")
    private fun api(rpc: Rpc) = SlackDiscovery(
        rpc, { me }, { mapOf("C1" to room, "D2" to dm) },
        { listOf(Contact("U1", "Sam"), Contact("W2", "Ada", "ada.l"), Contact("U3", "Lin")) },
        { row, id, _ -> Message(id, "Ada", row.getValue("text").jsonPrimitive.content, false) }, {},
    )
    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test fun roomSearchUsesSlackModifiersAndChecksIdsAcrossPagesAndThreadResults() = runBlocking {
        val calls = mutableListOf<String>()
        val discovery = api { method, args ->
            calls.add(method)
            if (method == "conversations.replies") {
                assertEquals(mapOf("channel" to "C1", "ts" to "1.1", "oldest" to "2.2",
                    "inclusive" to "true", "limit" to "15"), args)
                json("""{"messages":[{"ts":"2.2","text":"old"},{"ts":"1.1","text":"root"}]}""")
            } else {
                assertEquals("T1", args["team_id"])
                assertEquals("timestamp", args["sort"])
                assertEquals(if (args["page"] == "1") "old in:projects" else "old in:<@W2>", args["query"])
                json("""{"messages":{"pagination":{"page_count":2},"matches":[
                    {"type":"im","channel":{"name":"W2"},"ts":"2.2","text":"private"},
                    {"channel":{"id":"C1"},"ts":"2.2","text":"old","permalink":"https://example.slack.com/p1?thread_ts=1.1&cid=C1"},
                    {"channel":{"id":"C1","context_team_id":"T9"},"ts":"2.4","text":"other"},
                    {"channel":{"id":"C1"},"ts":"3.1","hidden":true,"text":"hidden"}
                ]}}""")
            }
        }
        val first = discovery.search("old", "C1", 1)
        assertTrue(first.more)
        val hit = first.hits.single()
        assertEquals("old", hit.message.text)
        assertEquals("1.1", hit.message.threadTs)
        assertEquals(listOf("root", "old"), discovery.context(hit).map { it.text })
        val second = discovery.search("old", "D2", 2)
        assertFalse(second.more)
        assertEquals("private", second.hits.single().message.text)
        assertEquals(listOf("search.messages", "conversations.replies", "search.messages"), calls)
    }

    @Test fun groupSearchUsesTheSlackGroupNameAndNeverLeaksOtherDms() = runBlocking {
        val client = SlackClient(Rpc { method, args ->
            when (method) {
                "auth.test" -> json("""{"team_id":"T1","user_id":"U1"}""")
                "users.list" -> json("""{"members":[{"id":"W2","name":"Ada"},{"id":"U3","name":"Lin"}]}""")
                "users.conversations" -> json("""{"channels":[
                    {"id":"G1","is_mpim":true,"members":["U1","W2","U3"],"name":"mpdm-ada--lin--sam-1"}]}""")
                "client.counts" -> json("""{"mpims":[]}""")
                "users.getPresence" -> json("""{"presence":"active"}""")
                "search.messages" -> {
                    assertEquals("hello in:mpdm-ada--lin--sam-1", args["query"])
                    json("""{"messages":{"matches":[
                        {"channel":{"id":"D2"},"ts":"6.1","text":"private"},
                        {"channel":{"id":"G1"},"ts":"6.2","text":"hello team"}]}}""")
                }
                else -> error(method)
            }
        })
        val group = client.inbox().rooms.single()
        assertEquals("Ada, Lin", group.title)
        val hit = client.discovery.search("hello", group.id, 1).hits.single()
        assertEquals("hello team", hit.message.text)
    }

    @Test fun membershipReadsAllPagesAndRejectsSelfUnknownRecipientsAndDmsBeforeWriting() = runBlocking {
        val methods = mutableListOf<String>()
        val discovery = api { method, args ->
            methods.add(method)
            assertEquals("C1", args["channel"])
            when (method) {
                "conversations.members" -> if (args["cursor"] == null)
                    json("""{"members":[],"response_metadata":{"next_cursor":"more"}}""")
                    else json("""{"members":["U1","U4"]}""")
                "conversations.invite" -> {
                    assertEquals("W2,U3", args["users"])
                    json("""{"channel":{"id":"C1"}}""")
                }
                else -> error(method)
            }
        }
        assertEquals(setOf("U1", "U4"), discovery.members("C1"))
        for (invalid in listOf("U1", "U9", "W2,U3", "")) {
            try { discovery.invite("C1", listOf(invalid)); fail() }
            catch (e: SlackError) { assertEquals("invalid_user", e.code) }
        }
        try { discovery.invite("D2", listOf("U3")); fail() }
        catch (e: SlackError) { assertEquals("invalid_channel", e.code) }
        try { discovery.join(PublicChannel("C9", "forged")); fail() }
        catch (e: SlackError) { assertEquals("channel_not_found", e.code) }
        discovery.invite("C1", listOf("W2", "U3"))
        assertEquals(listOf("conversations.members", "conversations.members", "conversations.invite"), methods)
    }

    @Test fun lateJoinCannotOpenRoomOrInviteOnAnotherWorkspace() = runBlocking {
        var current = true
        val methods = mutableListOf<String>()
        val source = api { method, _ ->
            methods.add(method)
            if (method == "conversations.list") json("""{"channels":[{"id":"C2","name":"design"}]}""")
            else {
                current = false
                json("""{"channel":{"id":"C2","name":"design"}}""")
            }
        }
        val bound = ScopedDiscovery(source, { current }) { fail("Late response changed the next session") }
        val offered = bound.channels().single()
        try { bound.join(offered); fail() } catch (_: CancellationException) {}
        try { bound.invite("C1", listOf("W2")); fail() } catch (_: CancellationException) {}
        assertEquals(listOf("conversations.list", "conversations.join"), methods)
    }

    @Test fun offlineHttpSearchContextAndPublicChannelLifecycle() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath.endsWith("conversations.join")) check(request.body!!.isOneShot())
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build()
            val discovery = SlackClient(SlackRpc(Session.native("xoxp-testfixture", "T1"), http)).discovery
            fun reply(body: String) { server.enqueue(MockResponse().setBody(body)) }
            reply("""{"ok":true,"team_id":"T1","user_id":"U1"}""")
            reply("""{"ok":true,"messages":{"matches":[{"ts":"5.4","channel":{"id":"C5","name":"docs"},"text":"*Hello* &amp; world"}]}}""")
            reply("""{"ok":true,"messages":[{"ts":"5.4","text":"Hello"},{"ts":"4.0","text":"Before"}]}""")
            reply("""{"ok":true,"channels":[{"id":"C1","name":"joined","is_member":true},
                {"id":"C2","name":"private","is_private":true},{"id":"C3","name":"old","is_archived":true}],
                "response_metadata":{"next_cursor":"next"}}""")
            reply("""{"ok":true,"channels":[{"id":"C5","name":"docs","purpose":{"value":"Docs"}}]}""")
            reply("""{"ok":true,"channel":{"id":"C5","name":"docs","is_member":true}}""")
            val hit = discovery.search("Hello & world", null, 1).hits.single()
            assertEquals("Hello & world", hit.message.text)
            assertEquals("Before", discovery.context(hit).first().text)
            val offered = discovery.channels().single()
            assertEquals(PublicChannel("C5", "docs", "Docs"), offered)
            assertEquals(Room("C5", "docs", false), discovery.join(offered))
            assertEquals(6, server.requestCount)
            assertEquals("/api/auth.test", server.takeRequest().path)
            val encoded = server.takeRequest().body.readUtf8().split('&').single { it.startsWith("query=") }
            assertEquals("Hello & world", java.net.URLDecoder.decode(encoded.substringAfter('='), "UTF-8"))
            assertTrue(server.takeRequest().body.readUtf8().contains("latest=5.4"))
            assertTrue(server.takeRequest().body.readUtf8().contains("types=public_channel"))
            assertTrue(server.takeRequest().body.readUtf8().contains("cursor=next"))
            assertEquals("channel=C5", server.takeRequest().body.readUtf8())
        }
    }
}
