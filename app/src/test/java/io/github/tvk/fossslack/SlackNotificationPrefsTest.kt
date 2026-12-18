package io.github.tvk.fossslack

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SlackNotificationPrefsTest {
    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test fun explicitMobileOverridesBeatDesktopButMutesWinAndGlobalDefaultsAreIgnored() {
        val channels = """{"global":{"mobile":"mentions_dms"},"channels":{
            "C1":{"desktop":"everything","mobile":"mentions_dms","muted":false},
            "C2":{"desktop":"mentions_dms","mobile":"everything"},
            "G3":{"desktop":"mentions_dms","mobile":"default"},
            "D4":{"muted":true,"mobile":"everything"},
            "C5":{"mobile":"nothing"},
            "C6":{"suppress_at_channel":true},
            "C7":{"desktop":"new_setting"},
            "invalid":{"muted":true}
        }}"""
        val expected = mapOf("C1" to NotifyMode.MENTIONS, "C2" to NotifyMode.ALL,
            "G3" to NotifyMode.MENTIONS, "D4" to NotifyMode.MUTED, "C5" to NotifyMode.MUTED)
        assertEquals(expected, buildJsonObject { put("all_notifications_prefs", channels) }.notificationModes())
        assertEquals(expected, buildJsonObject { put("all_notifications_prefs", json(channels)) }.notificationModes())
        assertNull(json("""{"all_notifications_prefs":"{"}""").notificationModes())
        assertNull(json("{}").notificationModes())
        assertEquals(emptyMap<String, NotifyMode>(), json("""{"muted_channels":""}""").notificationModes())
    }

    @Test fun cachedMutesSurviveTemporaryFailureAndManualRefreshRespectsRetryAfter() = runTest {
        var calls = 0
        val prefs = SlackNotificationPrefs(Rpc { method, args ->
            assertEquals("users.prefs.get", method)
            assertTrue(args.isEmpty())
            when (++calls) {
                1 -> json("""{"prefs":{"muted_channels":"C1, G3,invalid","muted_users":["U4"]}}""")
                2 -> throw SlackError("ratelimited", 30)
                3 -> json("""{"prefs":{"all_notifications_prefs":"broken"}}""")
                else -> json("""{"prefs":{"all_notifications_prefs":{"channels":{}}}}""")
            }
        })
        val channel = Room("C1", "test", false)
        val dm = Room("D4", "Ada", true)
        prefs.refresh(0)
        prefs.refresh(179_999)
        assertEquals(1, calls)
        assertEquals(NotifyMode.MUTED, prefs.mode(channel, null))
        assertEquals(NotifyMode.MUTED, prefs.mode(dm, "U4"))
        prefs.refresh(180_000)
        prefs.refresh(209_999, force = true)
        assertEquals(2, calls)
        prefs.refresh(210_000)
        assertEquals(NotifyMode.MUTED, prefs.mode(channel, null))
        prefs.refresh(270_000)
        assertEquals(4, calls)
        assertEquals(NotifyMode.ALL, prefs.mode(channel, null))
        assertEquals(NotifyMode.ALL, prefs.mode(dm, "U4"))
    }

    @Test fun pollAndPreviewKeepLatestSeparateFromTheLastIncomingMentionAndRefreshUnmutes() = runTest {
        var refresh = false
        val rpc = Rpc { method, args -> json(when (method) {
            "auth.test" -> """{"user_id":"U1","team_id":"T1"}"""
            "users.list" -> """{"members":[{"id":"U2","name":"Ada"}]}"""
            "users.conversations" -> """{"channels":[{"id":"C1"},{"id":"D2","user":"U2"},{"id":"D3"},{"id":"C4"}]}"""
            "users.prefs.get" -> if (refresh) """{"prefs":{"muted_channels":""}}""" else
                """{"prefs":{"all_notifications_prefs":{"channels":{
                    "C1":{"mobile":"mentions_dms"},"D2":{"muted":true},"D3":{"mobile":"mentions_dms"}
                }}}}"""
            "client.counts" -> """{"channels":[
                {"id":"C1","latest":"10.03","last_read":"9","mention_count":1,"unread_count":3},
                {"id":"C4","last_read":"7","latest":{"ts":"8","text":"Hi <@U1>","user":"U2"}}
            ]}"""
            "users.getPresence" -> """{"presence":"active"}"""
            "conversations.open" -> """{"channel":{"id":"D2","user":"U2"}}"""
            "conversations.history" -> {
                assertEquals("9", args["oldest"])
                jsonHistory
            }
            else -> error("Unexpected RPC: $method")
        }) }
        val client = SlackClient(rpc, notificationPrefs = SlackNotificationPrefs(rpc)) { 0L }
        val rooms = client.inbox().rooms.associateBy { it.id }
        assertEquals(NotifyMode.MENTIONS, rooms.getValue("C1").notifyMode)
        assertEquals(NotifyMode.MUTED, rooms.getValue("D2").notifyMode)
        assertEquals(NotifyMode.ALL, rooms.getValue("D3").notifyMode)
        assertEquals("8", rooms.getValue("C4").lastMention)
        assertEquals(1, rooms.getValue("C4").mentions)
        assertFalse(rooms.getValue("C4").mentionsKnown)
        assertEquals(NotifyMode.MUTED, client.openDirect("U2").notifyMode)
        val preview = checkNotNull(client.preview("C1"))
        assertEquals("10.03", preview.latest)
        assertEquals("10.01", preview.lastMention)
        assertEquals("10.01", client.inbox().rooms.first().lastMention)
        refresh = true
        assertTrue(client.inbox(forcePresence = true).rooms.all { it.notifyMode == NotifyMode.ALL })
    }

    @Test fun directMessageProfilesFollowMutesAndExpireWithoutPerPersonRequests() = runTest {
        var clock = 0L
        var rosters = 0
        val rpc = Rpc { method, _ -> json(when (method) {
            "auth.test" -> """{"user_id":"U1","team_id":"T1"}"""
            "users.list" -> {
                rosters++
                val status = if (rosters == 1) ":working_remote:" else ""
                """{"members":[
                    {"id":"U2","name":"Ada","profile":{"status_emoji":":house:","status_expiration":105}},
                    {"id":"W3","name":"Jo","profile":{"status_emoji":"$status","status_expiration":0}},
                    {"id":"U4","name":"Ben","profile":{"status_emoji":":bus:","status_expiration":99}},
                    {"id":"U5","name":"Jia","profile":{"status_emoji":"bad"}},
                    {"id":"U6","name":"Lin","deleted":true,"profile":{"status_emoji":":books:"}},
                    {"id":"U7","name":"Ali","profile":{"status_emoji":":book:","status_expiration":"unknown"}}
                ]}"""
            }
            "users.conversations" -> """{"channels":[
                {"id":"D2","user":"U2"},{"id":"D3","user":"W3"},{"id":"D4","user":"U4"},
                {"id":"D5","user":"U5"},{"id":"D6","user":"U6"},{"id":"D7","user":"U7"},
                {"id":"D8","user":"bad"},{"id":"G9","is_mpim":true,"user":"W3"},{"id":"C1","user":"W3"}
            ]}"""
            "users.prefs.get" -> """{"prefs":{"muted_users":["U2"]}}"""
            "client.counts" -> """{"channels":[]}"""
            "users.getPresence" -> """{"presence":"active"}"""
            "conversations.open" -> """{"channel":{"id":"D2","user":"U2"}}"""
            else -> error("Unexpected RPC: $method")
        }) }
        val client = SlackClient(rpc, notificationPrefs = SlackNotificationPrefs(rpc),
            epochSeconds = { 100L + clock / 1000 }) { clock }
        val rooms = client.inbox().rooms.associateBy { it.id }
        val muted = rooms.getValue("D2")
        assertEquals(NotifyMode.MUTED, muted.notifyMode)
        assertEquals("U2", muted.memberId)
        assertEquals(":house:", muted.statusEmoji)
        assertEquals(":house:", client.openDirect("U2").statusEmoji)
        val ordinary = rooms.getValue("D3")
        assertEquals(NotifyMode.ALL, ordinary.notifyMode)
        assertEquals("W3", ordinary.memberId)
        assertEquals(":working_remote:", ordinary.statusEmoji)
        for (id in listOf("D4", "D5", "D6", "D7", "D8", "G9", "C1")) {
            assertEquals("", rooms.getValue(id).statusEmoji)
        }
        for (id in listOf("D8", "G9", "C1")) assertNull(rooms.getValue(id).memberId)
        clock = 5000
        assertEquals("", client.inbox().rooms.first { it.id == "D2" }.statusEmoji)
        assertEquals(1, rosters)
        clock = 60_000
        assertTrue(client.inbox(forcePresence = true).rooms.all { it.statusEmoji.isEmpty() })
        assertEquals(2, rosters)
    }

    private val jsonHistory = """{"messages":[
        {"ts":"10.03","user":"U2","text":"later"},
        {"ts":"10.02","user":"U1","text":"self <@U1>"},
        {"ts":"10.01","user":"U2","text":"hello <@U1>"}
    ]}"""
}
