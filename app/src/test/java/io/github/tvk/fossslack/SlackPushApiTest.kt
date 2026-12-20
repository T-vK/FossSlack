package io.github.tvk.fossslack

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SlackPushApiTest {
    private val challenge = java.util.UUID.randomUUID()
    private val address = "fixture:token+for/testing="

    private fun testResponse(json: String): String? = runBlocking {
        SlackPushApi(Rpc { method, args ->
            assertEquals("push.test", method)
            assertEquals(mapOf("app_id" to "slackandroid", "push_token" to address, "message" to challenge.toString()), args)
            Json.parseToJsonElement(json).jsonObject
        }).test(address, challenge)
    }

    @Test fun testResponseMayOmitTheCorrelationId() {
        assertNull(testResponse("""{"ok":true}"""))
        assertNull(testResponse("""{"ok":true,"test_id":null,"id":"unrelated"}"""))
        assertEquals("probe:23", testResponse("""{"ok":true,"test_id":"probe:23"}"""))
        assertEquals("001", testResponse("""{"ok":true,"unique_id":"001"}"""))
        assertEquals("9007199254740993", testResponse("""{"ok":true,"test_id":9007199254740993}"""))
    }

    @Test fun malformedIdCannotFallBackToAnUncorrelatedTest() {
        val tooLong = "x".repeat(257)
        for (invalid in listOf("true", "[]", "{}", "-1", "3.14", "\"\"", "\"bad id\"", "\"$tooLong\"")) {
            val error = assertThrows(SlackError::class.java) {
                testResponse("""{"ok":true,"test_id":$invalid}""")
            }
            assertEquals("invalid_response", error.code)
        }
    }

    @Test fun olderAndroidOmitsUnknownWorkProfileRatherThanReportingPersonal() = runBlocking {
        SlackPushApi(Rpc { method, args ->
            assertEquals("push.add", method)
            assertFalse("is_work_profile" in args)
            Json.parseToJsonElement("""{"ok":true}""").jsonObject
        }).add(address, "device", null)
    }

    @Test fun invalidInputsStayOffTheWireAndOutOfErrors() {
        val api = SlackPushApi(Rpc { _, _ -> error("Unexpected RPC") })
        fun fails(code: String, action: suspend () -> Unit) {
            val error = assertThrows(SlackError::class.java) { runBlocking { action() } }
            assertEquals(code, error.message)
        }
        for (invalid in listOf("", "secret\naddress", "xoxc-localfixture", "d=fixture", "x".repeat(4097))) {
            fails("invalid_push_token") { api.add(invalid, "device", false) }
            fails("invalid_push_token") { api.test(invalid, challenge) }
            fails("invalid_push_token") { api.remove(invalid, "device") }
        }
        for (invalid in listOf("", "bad id", "x".repeat(257))) {
            fails("invalid_device_id") { api.add(address, invalid, false) }
            fails("invalid_device_id") { api.remove(address, invalid) }
            fails("invalid_test_id") { api.acknowledge(invalid) }
        }
    }
}
