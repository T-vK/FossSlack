package io.github.tvk.fossslack

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CommandControllerTest {
    private class Fixture(scope: TestScope) {
        val controller = Controller(scope.backgroundScope, { _, _ -> }, {}, {}, {})
        val state get() = controller.state.value
        val commands = mutableListOf<Map<String, String>>()
        var waitForReply: CompletableDeferred<Unit>? = null
        var failure: String? = null
        val client = SlackClient(Rpc { method, args ->
            if (method == "chat.command") {
                commands.add(args)
                waitForReply?.await()
                failure?.let { throw SlackError(it) }
            }
            buildJsonObject {
                put("ok", true)
                when (method) {
                    "auth.test" -> {
                        put("team_id", "T1")
                        put("user_id", "U1")
                        put("user", "sam.dev")
                    }
                    "users.list" -> putJsonArray("members") {
                        addJsonObject {
                            put("id", "U1")
                            put("name", "sam.dev")
                            putJsonObject("profile") { put("display_name", "Sam") }
                        }
                    }
                    "users.conversations" -> putJsonArray("channels") {
                        addJsonObject { put("id", "C1"); put("name", "projects") }
                    }
                    "client.counts" -> putJsonArray("channels") {}
                    "users.getPresence" -> put("presence", "active")
                    "conversations.history", "conversations.replies" -> putJsonArray("messages") {
                        addJsonObject { put("ts", "123.4"); put("user", "U1"); put("text", "Example") }
                    }
                    "conversations.mark", "chat.command" -> Unit
                    else -> error("Unexpected RPC: $method")
                }
            }
        })
    }

    private fun TestScope.open(): Fixture {
        val fixture = Fixture(this)
        fixture.controller.foreground(true)
        fixture.controller.restore(fixture.client)
        runCurrent()
        fixture.controller.open(requireNotNull(fixture.state.inbox).rooms.single())
        runCurrent()
        return fixture
    }

    @Test fun neverExecutesAfterEditingChangingTargetOrSigningOut() = runTest {
        val f = open()
        val app = f.controller
        app.draft("/remind #projects @me Test in 1 minute")
        app.send()
        val first = requireNotNull(f.state.pendingCommand)
        app.draft("/remind #projects @me Updated in 1 minute")
        app.confirmCommand(first)
        app.send()
        val edited = requireNotNull(f.state.pendingCommand)
        app.openThread(f.state.messages.single())
        app.confirmCommand(edited)
        app.draft("/help")
        app.send()
        val third = requireNotNull(f.state.pendingCommand)
        app.logout()
        app.confirmCommand(third)
        runCurrent()
        assertTrue(f.commands.isEmpty())
        assertNull(f.state.pendingCommand)
        assertNull(f.state.commandReceipt)
    }

    @Test fun threadRunsOnceAndItsPrivateReceiptDoesNotFollowTheUserOut() = runTest {
        val f = open()
        val app = f.controller
        app.openThread(f.state.messages.single())
        runCurrent()
        f.waitForReply = CompletableDeferred()
        app.draft("/remind #projects @sam.dev Test in 3 minutes")
        app.send()
        val prompt = requireNotNull(f.state.pendingCommand)
        app.confirmCommand(prompt)
        app.confirmCommand(prompt)
        app.send()
        runCurrent()
        assertTrue(f.state.sending)
        assertEquals(mapOf("channel" to "C1", "thread_ts" to "123.4", "command" to "/remind",
            "text" to "<#C1> <@U1> Test in 3 minutes"), f.commands.single())
        app.back()
        app.draft("Unrelated")
        f.waitForReply!!.complete(Unit)
        runCurrent()
        assertEquals("Unrelated", f.state.draft)
        assertNull(f.state.commandReceipt)
        assertNull(f.state.pendingCommand)
    }

    @Test fun invalidReferencesAndUncertainNetworkFailureRetainTheDraft() = runTest {
        val f = open()
        val app = f.controller
        app.draft("/remind #projects @Unknown Test in 3 minutes")
        app.send()
        runCurrent()
        assertEquals(R.string.command_user, f.state.error?.resource)
        assertTrue(f.commands.isEmpty())
        val valid = "/remind me Test in 3 minutes"
        app.draft(valid)
        app.send()
        f.failure = "offline"
        app.confirmCommand(requireNotNull(f.state.pendingCommand))
        runCurrent()
        assertEquals(R.string.command_uncertain, f.state.error?.resource)
        assertEquals(valid, f.state.draft)
        assertEquals(1, f.commands.size)
        assertFalse(f.state.sending)
    }
}
