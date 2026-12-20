package io.github.tvk.fossslack

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageActionTest {
    private val source = Room("C1", "Support", false)
    private val destination = Room("D1", "Mika", true)
    private val mine = Message("100.01", "Luca", "Before", true, authorId = "U1")
    private val other = Message("101.02", "Mika", "Hi", false, authorId = "U2")
    private val calls = mutableListOf<Pair<String, Map<String, String>>>()
    private var permalink = "https://team.slack.com/archives/C1/p10001?thread_ts=80.00"
    private val rpc = Rpc { method, fields ->
        calls += method to fields
        buildJsonObject {
            put("ok", true)
            if (method == "chat.getPermalink") put("permalink", permalink)
        }
    }

    private suspend fun act(message: Message, action: MessageAction) =
        rpc.changeMessage(source.id, message, action, "U1", emptyMap(), emptyMap())

    private fun rejects(code: String, message: Message, action: MessageAction) {
        val failure = assertThrows(SlackError::class.java) { runBlocking { act(message, action) } }
        assertEquals(code, failure.code)
    }

    @Test fun ownMessagesUseTimestampAndEscapedEditSource() = runBlocking {
        val updated = requireNotNull(act(mine, MessageAction.Edit("*New* & <@U2>")))
        assertEquals("New & <@U2>", updated.text)
        assertEquals("*New* & <@U2>", updated.editSource)
        val fields = mapOf("channel" to "C1", "ts" to mine.id)
        assertEquals("chat.update" to (fields + ("text" to "*New* &amp; &lt;@U2&gt;")), calls.single())
        assertNull(act(updated, MessageAction.Delete))
        assertEquals("chat.delete" to fields, calls.last())
    }

    @Test fun cannotMutateOtherPeoplesMessagesOrSubmitMalformedTargets() {
        rejects("no_permission", other, MessageAction.Delete)
        rejects("no_permission", other.copy(mine = true), MessageAction.Edit("x"))
        rejects("invalid_ts", mine.copy(id = "100&ts=23"), MessageAction.Delete)
        rejects("invalid_name", mine, MessageAction.React("a:b", true))
        rejects("no_text", mine, MessageAction.Edit(" \n "))
        rejects("invalid_channel", mine, MessageAction.Forward(source))
        assertTrue(calls.isEmpty())
    }

    @Test fun userIdReactionsAndPinnedStateSurviveParsingAndRoundTrips() = runBlocking {
        val client = SlackClient(rpc)
        val data = Json.parseToJsonElement("""{"type":"message","ts":"10.2","user":"U2","text":"Hi",
            "pinned_to":["C1"],"reactions":[{"name":"wave","count":3,"users":["U1","U3"]},
            {"name":"invalid code","count":1},{"name":"eyes","count":0}]}""").jsonObject
        val row = requireNotNull(client.liveMessage(data, "U1"))
        assertEquals("U2", row.authorId)
        assertEquals(listOf(MessageReaction("wave", 3, true)), row.reactions)
        assertTrue(row.pinned)
        val removed = requireNotNull(act(row, MessageAction.React("wave", false)))
        assertEquals(listOf(MessageReaction("wave", 2, false)), removed.reactions)
        assertEquals(row, act(removed, MessageAction.React("wave", true)))
        val unpinned = requireNotNull(act(row, MessageAction.Pin(false)))
        assertFalse(unpinned.pinned)
        assertEquals(row, act(unpinned, MessageAction.Pin(true)))
        val target = mapOf("channel" to "C1", "timestamp" to "10.2")
        val reaction = target + ("name" to "wave")
        assertEquals(listOf("reactions.remove" to reaction, "reactions.add" to reaction,
            "pins.remove" to target, "pins.add" to target), calls)
    }

    @Test fun forwardingSharesOnlyTheVerifiedSlackLink() {
        runBlocking { act(mine, MessageAction.Forward(destination)) }
        assertEquals("chat.getPermalink" to mapOf("channel" to "C1", "message_ts" to mine.id), calls.first())
        assertEquals("chat.postMessage" to mapOf("channel" to "D1", "text" to permalink,
            "unfurl_links" to "false", "unfurl_media" to "false"), calls.last())
        for (invalid in listOf("https://team.slack.com.evil.example/archives/C1/p10001",
            "https://team.slack.com/archives/C2/p10001", "https://team.slack.com/archives/C1/p123")) {
            permalink = invalid
            rejects("invalid_response", mine, MessageAction.Forward(destination))
        }
        assertEquals(1, calls.count { it.first == "chat.postMessage" })
    }

    private inner class Fixture(scope: TestScope) : Slack by SlackClient(rpc) {
        val app = Controller(scope.backgroundScope, { _, _ -> }, {}, {}, {})
        val state get() = app.state.value
        var gate: CompletableDeferred<Unit>? = null
        var failure: String? = null
        override suspend fun account() = Account("Example", "T1", "Luca", "U1")
        override suspend fun inbox(forcePresence: Boolean) = Inbox(listOf(source, destination), Presence.AUTO, true)
        override suspend fun history(roomId: String, after: String?) =
            if (roomId == source.id) listOf(mine, other) else listOf(other)
        override suspend fun changeMessage(roomId: String, message: Message, action: MessageAction): Message? {
            gate?.await()
            failure?.let { throw SlackError(it) }
            return act(message, action)
        }
    }

    private fun TestScope.open(): Fixture {
        val f = Fixture(this)
        f.app.restore(f)
        runCurrent()
        f.app.open(source)
        runCurrent()
        return f
    }

    @Test fun controllerOnlyAppliesConfirmedChangesAndKeepsComposerDraft() = runTest {
        val f = open()
        f.app.draft("Unrelated")
        f.app.changeMessage(other, MessageAction.Delete)
        f.app.changeMessage(mine, MessageAction.Forward(destination.copy(title = "Other")))
        runCurrent()
        assertTrue(calls.isEmpty())
        f.failure = "cant_update_message"
        f.app.changeMessage(mine, MessageAction.Edit("New"))
        runCurrent()
        assertEquals(mine, f.state.messages.first())
        assertEquals(R.string.error_denied, f.state.error?.resource)
        f.failure = null
        f.app.changeMessage(mine, MessageAction.Edit("New"))
        runCurrent()
        assertEquals("New", f.state.messages.first().text)
        f.app.changeMessage(f.state.messages.first(), MessageAction.Delete)
        runCurrent()
        assertEquals(listOf(other), f.state.messages)
        assertEquals("Unrelated", f.state.draft)
    }

    @Test fun staleActionsNeverAffectAnotherRoomAndRepeatedTapsSendOnce() = runTest {
        val f = open()
        f.gate = CompletableDeferred()
        f.app.changeMessage(other, MessageAction.Pin(true))
        f.app.changeMessage(other, MessageAction.Pin(true))
        runCurrent()
        assertEquals(other.id, f.state.changingMessage)
        f.app.open(destination)
        runCurrent()
        f.gate!!.complete(Unit)
        runCurrent()
        assertEquals(1, calls.size)
        assertNull(f.state.changingMessage)
        assertFalse(f.state.messages.single().pinned)
        f.app.changeMessage(mine, MessageAction.Delete)
        runCurrent()
        assertEquals(1, calls.size)
    }
}
