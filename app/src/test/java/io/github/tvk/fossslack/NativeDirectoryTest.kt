package io.github.tvk.fossslack

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class NativeDirectoryTest {
    private class Directory : Rpc {
        var boot = """{"channels":[]}"""
        var counts = """{"channels":[]}"""
        val pages = mutableMapOf<String, String>()
        val calls = mutableListOf<String>()
        var clock = 0L
        val client = SlackClient(this, nativeDirectory = true) { clock }

        override suspend fun call(method: String, args: Map<String, String>): JsonObject {
            calls += method
            val response = when (method) {
                "auth.test" -> """{"team_id":"T1","user_id":"W1","user":"me"}"""
                "users.list" -> """{"members":[
                    {"id":"U2","profile":{"display_name":"Alex","image_72":"https://avatars.slack-edge.com/a.png"}},
                    {"id":"U3","name":"Sam"}
                ]}"""
                "users.getPresence" -> """{"presence":"active"}"""
                "client.userBoot", "client.counts" -> {
                    val cursor = args["cursor"]
                    if (cursor != null) {
                        assertEquals(mapOf("cursor" to cursor), args)
                        pages.getValue(cursor)
                    } else {
                        assertTrue(args.isEmpty())
                        if (method == "client.userBoot") boot else counts
                    }
                }
                else -> error("Unexpected RPC: $method")
            }
            return Json.parseToJsonElement(response).jsonObject
        }
    }

    @Test fun bootSuppliesMembershipAndCountsSupplyActivityWithoutIndividualLookups() = runBlocking {
        val rpc = Directory()
        rpc.boot = """{
            "channels":[
                {"id":"C1","name":"general","is_im":false,"is_archived":false},
                {"id":"C2","name":"private","is_private":true,"is_member":true},
                {"id":"G3","name":"mpdm-alex--sam-1","is_im":false},
                {"id":"D2","is_im":true}
            ],
            "groups":[{"id":"G4","name":"other-private"}],
            "ims":[{"id":"D2","is_im":true,"is_archived":false,"user":"U2"},{"id":"D1","user":"W1"}],
            "mpims":[{"id":"G5","members":["U2","W1","U3","U2","bad-id"]}]
        }"""
        rpc.counts = """{
            "channels":[{"id":"C1","last_read":"9.9999","latest":"10.01"}],
            "ims":[{"id":"D2","last_read":"8","latest":"8"},{"id":"D1","latest":"3"}],
            "mpims":[{"id":"G3","last_read":"4","latest":"5"}]
        }"""
        val inbox = rpc.client.inbox()
        val rooms = inbox.rooms.associateBy(Room::id)
        assertEquals(7, inbox.rooms.size)
        assertEquals(setOf("C1", "C2", "G4"), rooms.values.filterNot(Room::direct).map(Room::id).toSet())
        assertEquals("general", rooms.getValue("C1").title)
        assertEquals(1, rooms.getValue("C1").unread)
        assertFalse(rooms.getValue("C1").unreadExact)
        assertEquals("alex, sam", rooms.getValue("G3").title)
        assertEquals(1, rooms.getValue("G3").unread)
        assertEquals("Alex, Sam", rooms.getValue("G5").title)
        assertEquals("Alex", rooms.getValue("D2").title)
        assertEquals("U2", rooms.getValue("D2").memberId)
        assertEquals("https://avatars.slack-edge.com/a.png", rooms.getValue("D2").avatarUrl)
        assertEquals(0, rooms.getValue("D2").unread)
        assertEquals(0, rooms.getValue("D1").unread)
        assertEquals("D1", rpc.client.openDirect("W1").id)
        assertEquals(5, rpc.calls.size)
    }

    @Test fun staleCountsAndDuplicateRowsCannotRestoreLeftArchivedOrMalformedRooms() = runBlocking {
        val rpc = Directory()
        rpc.boot = """{"channels":[
            {"id":"C1","name":"joined"},{"id":"C1","is_member":true},
            {"id":"C2","name":"left"},{"id":"C2","is_member":false},
            {"id":"G1","is_archived":true},{"id":"G1","name":"duplicate"},
            {"id":"C3/invalid"},{"id":"C4","is_im":true,"user":"U2"},null,123
        ],"ims":[{"id":"D1","user":"not a user"},{"id":"C5","user":"U2"}]}"""
        rpc.counts = """{"channels":[
            {"id":"C2","last_read":"2","latest":"3"},{"id":"G1","has_unreads":true},
            {"id":"C6","last_read":"1","latest":"2"},{"id":"C1","latest":"1e9999"}
        ]}"""
        repeat(3) {
            val room = rpc.client.inbox().rooms.single()
            assertEquals("joined", room.title)
            assertEquals(0, room.unread)
        }
        assertEquals(1, rpc.calls.count { it == "client.userBoot" })
        assertEquals(3, rpc.calls.count { it == "client.counts" })
    }

    @Test fun newTimestampOnlyDmTriggersOneEarlyRefreshAndExpiredDirectoryDropsLeftRooms() = runBlocking {
        val rpc = Directory()
        assertTrue(rpc.client.inbox().rooms.isEmpty())
        rpc.boot = """{"ims":[{"id":"D3","is_im":true,"user":"U3"}]}"""
        rpc.counts = """{"ims":[{"id":"D3","latest":"10.02","last_read":"0"}]}"""
        repeat(2) {
            val dm = rpc.client.inbox().rooms.single()
            assertEquals("Sam", dm.title)
            assertEquals(1, dm.unread)
        }
        assertEquals(2, rpc.calls.count { it == "client.userBoot" })
        rpc.clock = 180_001L
        rpc.boot = """{"ims":[{"id":"D3","user":"U3","is_archived":true}]}"""
        assertTrue(rpc.client.inbox().rooms.isEmpty())
        assertEquals(3, rpc.calls.count { it == "client.userBoot" })
    }

    @Test fun followsIndependentCursorsAndMergesDuplicateIdsAcrossPages() = runBlocking {
        val rpc = Directory()
        rpc.boot = """{"channels":[{"id":"C1","name":"team"}],"response_metadata":{"next_cursor":"rooms"}}"""
        rpc.pages["rooms"] = """{"channels":[{"id":"C1","is_member":true}],"ims":[{"id":"D2","user":"U2"}]}"""
        rpc.counts = """{"ims":[],"response_metadata":{"next_cursor":"counts"}}"""
        rpc.pages["counts"] = """{"ims":[{"id":"D2","latest":"12","last_read":"11"}]}"""
        val rooms = rpc.client.inbox().rooms
        assertEquals(listOf("team", "Alex"), rooms.map(Room::title))
        assertEquals(1, rooms.last().unread)
        assertEquals(2, rpc.calls.count { it == "client.userBoot" })
        assertEquals(2, rpc.calls.count { it == "client.counts" })
    }

    @Test fun malformedOrCyclicResponsesFailAndRetryWithoutCachingPartialResults() = runBlocking {
        val rpc = Directory()
        suspend fun expectInvalid() {
            try {
                rpc.client.inbox()
                fail("Expected malformed response to be rejected")
            } catch (e: SlackError) {
                assertEquals("invalid_response", e.code)
            }
        }
        rpc.counts = """{"channels":{}}"""
        expectInvalid()
        rpc.counts = """{"channels":[]}"""
        rpc.boot = """{"team":{}}"""
        expectInvalid()
        rpc.boot = """{"channels":[{"id":"C1"}],"response_metadata":{"next_cursor":"cycle"}}"""
        rpc.pages["cycle"] = rpc.boot
        expectInvalid()
        rpc.boot = """{"channels":[{"id":"C2","name":"fresh"}]}"""
        assertEquals("C2", rpc.client.inbox().rooms.single().id)
    }
}
