package io.github.tvk.fossslack

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SlackClientTest {
    private val auth = """{"team_id":"T1","user_id":"W2","team":"Field","user":"me"}"""
    private val users = """{"members":[
        {"id":"U3","name":"wrong","profile":{"real_name":"Ada Lovelace","display_name":"Ada"}},
        {"id":"U4","profile":{"display_name":"","real_name":"Lin"}},
        {"id":"U5","name":"alex"}
    ]}"""

    /** Asserts call order, exact method names, relevant payloads, and call budget. */
    private class Script : Rpc {
        val steps = ArrayDeque<Pair<String, (Map<String, String>) -> JsonObject>>()
        fun expect(method: String, result: String = "{}", check: (Map<String, String>) -> Unit = {}) {
            steps.addLast(method to { args ->
                check(args)
                Json.parseToJsonElement(result).jsonObject
            })
        }
        fun failWith(method: String, code: String, retry: Int? = null) {
            steps.addLast(method to { throw SlackError(code, retry) })
        }
        override suspend fun call(method: String, args: Map<String, String>): JsonObject {
            yield()
            val (expected, answer) = steps.removeFirstOrNull() ?: error("Unexpected call: $method")
            assertEquals(expected, method)
            return answer(args)
        }
        fun done() = assertTrue("Unused responses: ${steps.map { it.first }}", steps.isEmpty())
    }

    private suspend fun errorCode(code: String, action: suspend () -> Any?): SlackError {
        try {
            action()
            throw AssertionError("Expected $code")
        } catch (e: SlackError) {
            assertEquals(code, e.code)
            return e
        }
    }

    @Test fun authenticatedAccountRequiredAndSharedByConcurrentCallers() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", """{"team_id":"T1"}""")
            expect("auth.test", """{"team_id":"T1","user_id":"U1","bot_id":"B1"}""")
            expect("auth.test", auth)
        }
        val client = SlackClient(rpc)
        errorCode("invalid_response") { client.account() }
        errorCode("not_allowed_token_type") { client.account() }
        val calls = List(4) { async { client.account() } }.awaitAll()
        assertEquals(listOf(Account("Field", "T1", "me", "W2")), calls.distinct())
        rpc.done()
    }

    @Test fun loadsPagedWorkspaceThenReadsRepliesMarksAndChangesPresence() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", """{"members":[], "response_metadata":{"next_cursor":"page two"}}""")
            expect("users.list", users) { assertEquals("page two", it["cursor"]) }
            expect("users.conversations", """{"channels":[
                {"id":"C1","name":"team"},{"id":"C9","name":"old","is_archived":true},
                {"id":"G2","name":"private","is_private":true}
            ],"response_metadata":{"next_cursor":"next="}}""") {
                assertEquals("public_channel,private_channel,im,mpim", it["types"])
                assertEquals("true", it["exclude_archived"])
            }
            expect("users.conversations", """{"channels":[
                {"id":"D3","user":"U3","is_im":true},
                {"id":"G4","is_mpim":true,"members":["U4","W2","U5"]},
                {"id":"G5","is_mpim":true,"name":"mpdm-Ada--Lin-1"}
            ]}""") { assertEquals("next=", it["cursor"]) }
            expect("client.counts", """{
                "channels":[{"id":"C1","latest":"11.000002","last_read":"11.000001","has_unreads":true,"mention_count":1}],
                "groups":[{"id":"G2","has_unreads":true,"mention_count":0}],
                "ims":[{"id":"D3","has_unreads":true,"unread_count_display":3}],
                "mpims":[{"id":"G4","latest":{"ts":"10.123"},"last_read":"9.99"}]
            }""")
            expect("users.getPresence", """{"presence":"away","auto_away":true,"manual_away":false}""")
            expect("conversations.history", """{"messages":[
                {"ts":"11.000002","user":"U3","text":"Hi <@W2>, check <#G2> &amp; <https://example.org|this>"},
                {"ts":"11.000001","user":"W2","text":"Hello"},
                {"ts":"11.000000","hidden":true,"text":"hidden"},
                {"ts":"10.999999","subtype":"message_deleted"},
                {"ts":"10.999998","bot_profile":{"name":"Build"},"files":[{"name":"log.txt"}]}
            ]}""") { assertEquals("C1", it["channel"]) }
            expect("conversations.mark") { assertEquals(mapOf("channel" to "C1", "ts" to "11.000002"), it) }
            expect("chat.postMessage") {
                assertEquals("C1", it["channel"])
                assertFalse("thread_ts" in it)
                assertEquals("Hey &lt;@U3&gt; &amp; hello\n☀", it["text"])
                assertEquals("false", it["unfurl_links"])
                assertEquals("false", it["unfurl_media"])
            }
            expect("users.setPresence") { assertEquals("away", it["presence"]) }
            expect("client.counts", """{"channels":[]}""")
            expect("users.getPresence", """{"presence":"away","manual_away":true}""")
            expect("users.setPresence") { assertEquals("auto", it["presence"]) }
            expect("client.counts", """{"channels":[]}""")
            expect("users.getPresence", """{"presence":"active","manual_away":false}""")
        }
        val client = SlackClient(rpc)
        val inbox = client.inbox()
        assertEquals(Presence.AUTO, inbox.presence)
        assertFalse(inbox.active)
        assertEquals(listOf("team", "private", "Ada", "Lin, alex", "Ada, Lin"), inbox.rooms.map { it.title })
        assertEquals(listOf(false, false, true, true, true), inbox.rooms.map { it.direct })
        assertEquals(listOf(1, 1, 3, 1, 0), inbox.rooms.map { it.unread })
        assertEquals("11.000002", inbox.rooms.first().latest)
        assertEquals("11.000001", inbox.rooms.first().lastRead)
        assertEquals(1, inbox.rooms.first().mentions)
        assertTrue(inbox.rooms[1].mentionsKnown)
        val messages = client.history("C1")
        assertEquals(
            listOf(
                Message("10.999998", "Build", "log.txt", false),
                Message("11.000001", "me", "Hello", true),
                Message("11.000002", "Ada", "Hi @me, check #private & this", false, true),
            ),
            messages.map { it.copy(markup = null) },
        )
        assertEquals(messages.last().text, messages.last().markup?.text)
        client.mark("C1", messages.last().id)
        client.send("C1", "Hey <@U3> & hello\n☀")
        client.presence(Presence.AWAY)
        val away = client.inbox()
        assertEquals(Presence.AWAY, away.presence)
        assertTrue(away.rooms.all { it.unread == 0 })
        client.presence(Presence.AUTO)
        val back = client.inbox()
        assertEquals(Presence.AUTO, back.presence)
        assertTrue(back.active)
        rpc.done()
    }

    @Test fun pollingCachesMetadataButIncludesNewDMsAndExpires() = runBlocking {
        var clock = 0L
        val newDM = """{"ims":[{"id":"D3","has_unreads":true,"latest":"1.0","last_read":"0"}]}"""
        val rooms = """{"channels":[{"id":"D3","user":"U3"}]}"""
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", users)
            expect("users.conversations", """{"channels":[]}""")
            expect("client.counts", """{"ims":[]}""")
            expect("users.getPresence", """{"presence":"active"}""")
            expect("client.counts", newDM)
            expect("users.conversations", rooms)
            expect("client.counts", newDM)
            expect("users.conversations", rooms)
            expect("client.counts", newDM)
            expect("users.getPresence", """{"presence":"away"}""")
            expect("users.list", """{"members":[{"id":"U3","name":"Renamed"}]}""")
            expect("users.conversations", rooms)
            expect("client.counts", newDM)
            expect("users.getPresence", """{"presence":"active"}""")
        }
        val client = SlackClient(rpc) { clock }
        assertTrue(client.inbox().rooms.isEmpty())
        assertEquals("Ada", client.inbox().rooms.single().title)
        assertTrue(client.inbox().active)
        clock = 200_000
        assertFalse(client.inbox().active)
        clock = 1_900_000
        assertEquals("Renamed", client.inbox().rooms.single().title)
        rpc.done()
    }

    @Test fun helloBypassesPresenceCacheAndNormalPollsReuseTheNewServerAnswer() = runBlocking {
        var clock = 0L
        val counts = """{"channels":[]}"""
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", users)
            expect("users.conversations", counts)
            expect("client.counts", counts)
            expect("users.getPresence", """{"presence":"away","manual_away":false}""")
            expect("users.getPresence", """{"presence":"active","manual_away":false}""")
            expect("client.counts", counts)
            expect("users.getPresence", """{"presence":"away","manual_away":true}""")
            expect("client.counts", counts)
            failWith("users.getPresence", "offline")
            expect("client.counts", counts)
            expect("users.getPresence", """{"presence":"active","manual_away":false}""")
        }
        val socket = object : PresenceConnection {
            override suspend fun connect(onConnected: () -> Unit) = error("Controller owns connection lifetime")
        }
        val client = SlackClient(rpc, connection = socket) { clock }
        assertSame(socket, client.connection)
        assertFalse(client.inbox().active)
        clock = 100
        assertEquals(PresenceStatus(Presence.AUTO, true), client.refreshPresence())
        assertTrue(client.inbox().active)
        clock = 2_100
        assertEquals(PresenceStatus(Presence.AWAY, false), client.refreshPresence())
        clock = 31_000
        assertEquals(Presence.AWAY, client.inbox().presence)
        errorCode("offline") { client.refreshPresence() }
        assertTrue(client.inbox().active)
        rpc.done()
    }

    @Test fun startsFirstDirectMessageInEmptyWorkspaceThenRefreshesMembership() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", users)
            expect("users.conversations", """{"channels":[]}""")
            expect("client.counts", """{"ims":[]}""")
            expect("users.getPresence", """{"presence":"active"}""")
            expect("conversations.open", """{"channel":{"id":"D5","is_im":true,"user":"U3"}}""") {
                assertEquals(mapOf("users" to "U3", "return_im" to "true"), it)
            }
            expect("chat.postMessage") {
                assertEquals("D5", it["channel"])
                assertEquals("First message", it["text"])
            }
            expect("users.conversations", """{"channels":[{"id":"D5","is_im":true,"user":"U3"}]}""")
            expect("client.counts", """{"ims":[{"id":"D5","latest":"102","has_unreads":false}]}""")
        }
        val client = SlackClient(rpc)
        val inbox = client.inbox()
        assertTrue(inbox.rooms.isEmpty())
        assertEquals(listOf("me", "Ada", "alex", "Lin"), inbox.contacts.map { it.name })
        val room = client.openDirect("U3")
        assertEquals("D5", room.id)
        assertEquals("Ada", room.title)
        assertTrue(room.direct)
        client.send(room.id, "First message")
        assertEquals(room.id, client.inbox().rooms.single().id)
        rpc.done()
    }

    @Test fun contactPickerOmitsBotsAndUnavailableUsersButKeepsHistoricalAuthors() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", """{"members":[
                {"id":"USLACKBOT","name":"slackbot"},
                {"id":"U3","name":"bot","is_bot":true},
                {"id":"U4","name":"deleted","deleted":true},
                {"id":"U5","name":"guest","is_restricted":true},
                {"id":"U6","name":"single","is_ultra_restricted":true},
                {"id":"U7","name":"invited","is_invited_user":true},
                {"id":"U8","name":"app","is_app_user":true},
                {"id":"W2","name":"myself","is_restricted":true},
                {"id":"U1,U2","name":"malformed"}
            ]}""")
            expect("users.conversations", """{"channels":[{"id":"D1","is_im":true,"user":"W2"}]}""")
            expect("client.counts", """{"ims":[]}""")
            expect("users.getPresence", """{"presence":"active"}""")
            expect("conversations.history", """{"messages":[{"ts":"10","user":"U4","text":"old message"}]}""")
        }
        val client = SlackClient(rpc)
        assertEquals(listOf(Contact("W2", "myself")), client.inbox().contacts)
        for (blocked in listOf("USLACKBOT", "U3", "U4", "U5", "U6", "U7", "U8", "U9")) {
            errorCode("user_not_found") { client.openDirect(blocked) }
        }
        assertEquals("D1", client.openDirect("W2").id)
        assertEquals("deleted", client.history("C1").single().author)
        rpc.done()
    }

    @Test fun opensSelfWithoutRosterAndValidatesReturnedRoomBeforeSending() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("conversations.open", """{"channel":{"id":"C1"}}""")
            expect("conversations.open", """{"channel":{"id":"D1","user":"U3"}}""")
            expect("conversations.open", """{"channel":{"id":"D2"}}""") { assertEquals("W2", it["users"]) }
        }
        val client = SlackClient(rpc)
        errorCode("invalid_user") { client.openDirect("U1,U2") }
        errorCode("invalid_response") { client.openDirect("W2") }
        errorCode("invalid_response") { client.openDirect("W2") }
        val notes = client.openDirect("W2")
        assertEquals("D2", notes.id)
        assertEquals("me", notes.title)
        assertEquals(notes, client.openDirect("W2"))
        rpc.done()
    }

    @Test fun incrementalHistoryUsesCursorAndTimePaginationDeduplicatesAndExcludesBoundary() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("conversations.history", """{"messages":[{"ts":"10.3","text":"last"}],
                "response_metadata":{"next_cursor":"one"}}""") {
                assertEquals("9.3", it["oldest"])
            }
            expect("conversations.history", """{"messages":[{"ts":"10.3"},{"ts":"10.2"}],"has_more":true}""") {
                assertEquals("one", it["cursor"])
                assertEquals("9.3", it["oldest"])
            }
            expect("conversations.history", """{"messages":[{"ts":"9.4"},{"ts":"9.3"}]}""") {
                assertEquals("10.2", it["latest"])
                assertNull(it["cursor"])
            }
        }
        val client = SlackClient(rpc)
        val messages = client.history("D3", "9.3")
        assertEquals(listOf("9.4", "10.2", "10.3"), messages.map { it.id })
        assertEquals("last", messages.last().text)
        rpc.done()
    }

    @Test fun threadPagesKeepOneParentAttachmentsAndReplyWithoutBroadcasting() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("conversations.history", """{"messages":[
                {"ts":"10.0","thread_ts":"10.0","text":"Parent","reply_count":2}
            ]}""")
            expect("conversations.replies", """{"messages":[
                {"ts":"10.0","thread_ts":"10.0","text":"Parent","reply_count":2},
                {"ts":"10.1","thread_ts":"10.0","text":"Hi <@W2>"},
                {"ts":"10.3","thread_ts":"7.2","text":"Wrong thread"}
            ],"response_metadata":{"next_cursor":"page2"}}""") {
                assertEquals("10.0", it["ts"])
                assertEquals("C1", it["channel"])
                assertNull(it["oldest"])
            }
            expect("conversations.replies", """{"messages":[
                {"ts":"10.0","thread_ts":"10.0","text":"Parent","reply_count":2},
                {"ts":"10.1","thread_ts":"10.0","text":"Hi <@W2>"},
                {"ts":"10.2","thread_ts":"10.0","text":"","files":[
                    {"mimetype":"image/png","url_private":"https://files.slack.com/photo.png"}
                ]}
            ]}""") {
                assertEquals("page2", it["cursor"])
                assertEquals("10.0", it["ts"])
            }
            expect("chat.postMessage") {
                assertEquals("C1", it["channel"])
                assertEquals("10.0", it["thread_ts"])
                assertEquals("&lt;yes&gt;", it["text"])
                assertNull(it["reply_broadcast"])
            }
            expect("conversations.replies", """{"messages":[
                {"ts":"10.0","thread_ts":"10.0","reply_count":3,"text":"Parent"},
                {"ts":"10.2","thread_ts":"10.0","text":"already seen"},
                {"ts":"10.4","thread_ts":"10.0","text":"&lt;yes&gt;","user":"W2"}
            ]}""") { assertEquals("10.2", it["oldest"]) }
        }
        val client = SlackClient(rpc)
        val parent = client.history("C1").single()
        assertEquals(2, parent.replyCount)
        val thread = client.replies("C1", parent.id)
        assertEquals(listOf("10.0", "10.1", "10.2"), thread.map { it.id })
        assertTrue(thread[1].mentionsMe)
        assertEquals("10.0", thread[1].threadTs)
        assertEquals("https://files.slack.com/photo.png", thread[2].images.single().original)
        client.send("C1", "<yes>", parent.id)
        val updates = client.replies("C1", parent.id, thread.last().id)
        assertEquals(listOf("10.0", "10.4"), updates.map { it.id })
        assertEquals(3, updates.first().replyCount)
        assertTrue(updates.last().mine)
        rpc.done()
    }

    @Test fun longThreadIsBoundedAndCatchUpStartsAfterLastLoadedTimestamp() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            repeat(5) { index ->
                val ts = 2 + index
                expect("conversations.replies", """{"messages":[{"ts":"$ts","thread_ts":"1","text":"Reply"}],
                    "response_metadata":{"next_cursor":"page$ts"}}""")
            }
            expect("conversations.replies", """{"messages":[{"ts":"7","text":"new"}]}""") {
                assertEquals("6", it["oldest"])
                assertNull(it["cursor"])
            }
        }
        val client = SlackClient(rpc)
        val page = client.replies("G2", "1")
        assertEquals(5, page.size)
        assertEquals("7", client.replies("G2", "1", page.last().id).single().id)
        rpc.done()
    }

    @Test fun staleUnknownCountsNeitherExposeArchivedRoomsNorDefeatDirectoryCache() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", users)
            expect("users.conversations", """{"channels":[
                {"id":"C1","name":"open"},
                {"id":"G9","name":"archived","is_archived":true},
                {"id":"D1/invalid"}
            ]}""")
            repeat(3) { tick ->
                expect("client.counts", """{"channels":[
                    {"id":"C1","has_unreads":true,"latest":"1.$tick","last_read":"0","mention_count":0},
                    {"id":"G9","has_unreads":true}
                ]}""")
                if (tick == 0) expect("users.getPresence", """{"presence":"active"}""")
            }
        }
        val client = SlackClient(rpc)
        repeat(3) { tick ->
            val room = client.inbox().rooms.single()
            assertEquals("C1", room.id)
            assertEquals(1, room.unread)
            assertEquals("1.$tick", room.latest)
        }
        rpc.done()
    }

    @Test fun revokedSessionFailsInsteadOfSilentlySwitchingToFallback() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", users)
            expect("users.conversations", """{"channels":[{"id":"D3","user":"U3"}]}""")
            failWith("client.counts", "invalid_auth")
        }
        errorCode("invalid_auth") { SlackClient(rpc).inbox() }
        rpc.done()
    }

    @Test fun unavailableCountsUseRotatingBudgetAndDoNotConfuseTimestampPrefixes() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            failWith("users.list", "missing_scope")
            expect("users.conversations", """{"channels":[{"id":"C1"},{"id":"C2"},{"id":"D3"},{"id":"C4"}]}""")
            failWith("client.counts", "team_is_restricted")
            expect("conversations.info", """{"channel":{"last_read":"9.9999"}}""")
            expect("conversations.history", """{"messages":[{"ts":"10.01"}]}""") { assertEquals("1", it["limit"]) }
            expect("conversations.info", """{"channel":{"last_read":"100.9","latest":"99.1"}}""")
            expect("conversations.info", """{"channel":{"unread_count":3,"latest":{"ts":"2.2"}}}""")
            expect("users.getPresence", """{"presence":"active"}""")
            for (id in listOf("C4", "C1", "C2")) {
                expect("conversations.info", """{"channel":{"unread_count":0,"latest":"1"}}""") {
                    assertEquals(id, it["channel"])
                }
            }
        }
        val client = SlackClient(rpc)
        val first = client.inbox().rooms
        assertFalse(first[0].mentionsKnown)
        assertEquals(listOf(1, 0, 3, 0), first.map { it.unread })
        assertEquals(listOf(0, 0, 3, 0), client.inbox().rooms.map { it.unread })
        rpc.done()
    }

    @Test fun transientErrorsArePropagatedAndDoNotDisableCounts() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            expect("users.list", users)
            expect("users.conversations", """{"channels":[]}""")
            failWith("client.counts", "ratelimited", 58)
            expect("client.counts", """{"channels":[]}""")
            expect("users.getPresence", """{"presence":"active"}""")
            failWith("chat.postMessage", "channel_not_found")
        }
        val client = SlackClient(rpc)
        assertEquals(58, errorCode("ratelimited") { client.inbox() }.retrySeconds)
        assertTrue(client.inbox().active)
        errorCode("channel_not_found") { client.send("C2", "never silently retry") }
        rpc.done()
    }

    @Test fun cyclicCursorFailsRatherThanLooping() = runBlocking {
        val rpc = Script().apply {
            expect("auth.test", auth)
            repeat(2) { expect("users.list", """{"members":[],"response_metadata":{"next_cursor":"stuck"}}""") }
        }
        errorCode("invalid_response") { SlackClient(rpc).inbox() }
        rpc.done()
    }

    @Test fun malformedArgumentsNeverReachTheNetwork() = runBlocking {
        val client = SlackClient(Script())
        errorCode("invalid_channel") { client.send("C1/../evil", "hello") }
        errorCode("no_text") { client.send("D1", "  \t") }
        errorCode("invalid_ts") { client.history("C1", "1e90") }
        errorCode("invalid_ts") { client.replies("C1", "NaN") }
        errorCode("invalid_ts") { client.send("C1", "ok", "1.2&reply_broadcast=true") }
        errorCode("invalid_ts") { client.mark("C1", "NaN") }
        Unit
    }

    @Test fun textDecodingDoesNotPromoteEscapedMentionOrTreatIdsAsPrefixes() {
        val users = mapOf("U3" to "Ada")
        fun render(raw: String) = slackMarkup(buildJsonObject { put("text", raw) }, "U2", users, emptyMap())
            .let { it.text to it.mentionsMe }
        assertEquals(("<@U2> &lt; @U22 @Ada #roadmap" to false),
            render("&lt;@U2&gt; &amp;lt; <@U22> <@U3|ignore> <#C1|roadmap>"))
        assertEquals(("@here @channel @everyone" to true), render("<!here> <!channel> <!everyone>"))
        assertEquals(("x@example.org <other>" to false), render("<mailto:x@example.org> <other>"))
    }
}
