package io.github.tvk.fossslack

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UploadControllerTest {
    private val channel = Room("C1", "projects", false)
    private val dm = Room("D1", "Sam", true)
    private val first = Message("20.1", "Sam", "First", false)
    private val second = Message("20.2", "Sam", "Second", false)
    private val snippet = snippetAttachment("test.py", "print(42)", "python")
    private val image = documentAttachment("work.png", 4, true) { error("Unexpected read") }

    private data class Upload(val room: String, val text: String, val thread: String?, val files: List<UploadAttachment>)

    private inner class Fixture(scope: TestScope) : Slack {
        val app = Controller(scope.backgroundScope, { _, _ -> }, {}, {}, {})
        val state get() = app.state.value
        val uploads = mutableListOf<Upload>()
        var gate: CompletableDeferred<Unit>? = null
        var failure: String? = null

        override suspend fun account() = Account("Workspace", "T1", "Sam", "U1")
        override suspend fun inbox(forcePresence: Boolean) = Inbox(listOf(channel, dm), Presence.AUTO, true)
        override suspend fun history(roomId: String, after: String?) = listOf(first, second)
        override suspend fun replies(roomId: String, threadTs: String, after: String?) =
            listOf(first, second).filter { it.id == threadTs }
        override suspend fun openDirect(userId: String) = dm
        override suspend fun refreshPresence() = PresenceStatus(Presence.AUTO, true)
        override suspend fun presence(value: Presence) {}
        override suspend fun mark(roomId: String, timestamp: String) {}

        override suspend fun send(roomId: String, text: String, threadTs: String?) {
            error("Attachments must never be split into a separate chat message")
        }

        override suspend fun upload(roomId: String, text: String, threadTs: String?, files: List<UploadAttachment>) {
            uploads.add(Upload(roomId, text, threadTs, files))
            gate?.await()
            failure?.let { throw SlackError(it) }
        }
    }

    private fun TestScope.open(): Fixture {
        val f = Fixture(this)
        f.app.restore(f)
        runCurrent()
        f.app.open(channel)
        runCurrent()
        return f
    }

    @Test fun attachmentOnlySendIsSingleAndImmutableUntilItFinishes() = runTest {
        val f = open()
        val files = mutableListOf(snippet, image)
        f.app.addAttachments(files)
        files.clear()
        f.app.removeAttachment(snippet)
        f.gate = CompletableDeferred()
        f.app.send()
        f.app.send()
        f.app.addAttachments(listOf(snippet))
        f.app.removeAttachment(image)
        f.app.draft("Too late")
        runCurrent()
        assertTrue(f.state.sending)
        assertEquals("", f.state.draft)
        assertEquals(listOf(image), f.state.attachments)
        assertEquals(Upload(channel.id, "", null, listOf(image)), f.uploads.single())
        f.gate!!.complete(Unit)
        runCurrent()
        assertFalse(f.state.sending)
        assertTrue(f.state.attachments.isEmpty())
        f.app.send()
        runCurrent()
        assertEquals(1, f.uploads.size)
    }

    @Test fun roomAndThreadDraftsAreIndependentEvenDuringAnUpload() = runTest {
        val f = open()
        f.app.draft("Room caption")
        f.app.addAttachments(listOf(image))
        f.app.openThread(first)
        runCurrent()
        assertTrue(f.state.attachments.isEmpty())
        f.app.addAttachments(listOf(snippet))
        f.app.draft("*Reply*")
        f.app.back()
        runCurrent()
        f.app.openThread(second)
        runCurrent()
        assertTrue(f.state.attachments.isEmpty())
        f.app.back()
        f.app.openThread(first)
        runCurrent()
        assertEquals("*Reply*", f.state.draft)
        assertEquals(listOf(snippet), f.state.attachments)
        f.gate = CompletableDeferred()
        f.app.send()
        runCurrent()
        assertEquals(Upload(channel.id, "*Reply*", first.id, listOf(snippet)), f.uploads.single())
        f.app.back()
        runCurrent()
        f.gate!!.complete(Unit)
        runCurrent()
        assertEquals("Room caption", f.state.draft)
        assertEquals(listOf(image), f.state.attachments)
        f.app.openThread(first)
        runCurrent()
        assertEquals("", f.state.draft)
        assertTrue(f.state.attachments.isEmpty())
    }

    @Test fun failuresKeepCaptionAndOriginalFilesUntilTheUserRetries() = runTest {
        val f = open()
        val files = listOf(image, snippet)
        f.app.addAttachments(files)
        f.app.draft("My draft")
        f.failure = "upload_unconfirmed"
        f.app.send()
        runCurrent()
        assertEquals(R.string.upload_unconfirmed, f.state.error?.resource)
        assertFalse(f.state.sending)
        assertEquals("My draft", f.state.draft)
        assertEquals(files, f.state.attachments)
        assertEquals(1, f.uploads.size)
        f.failure = null
        f.app.send()
        runCurrent()
        assertEquals(f.uploads.first(), f.uploads.last())
        assertEquals(2, f.uploads.size)
        assertNull(f.state.error)
        assertEquals("", f.state.draft)
        assertTrue(f.state.attachments.isEmpty())
    }

    @Test fun leavingARoomDropsFilesAndTheirCaptionsIncludingThreadDrafts() = runTest {
        val f = open()
        f.app.addAttachments(listOf(image))
        f.app.draft("Room caption")
        f.app.openThread(second)
        runCurrent()
        f.app.addAttachments(listOf(snippet))
        f.app.draft("Reply")
        f.app.open(dm)
        runCurrent()
        assertEquals("", f.state.draft)
        assertTrue(f.state.attachments.isEmpty())
        f.app.open(channel)
        runCurrent()
        assertEquals("", f.state.draft)
        assertTrue(f.state.attachments.isEmpty())
        f.app.openThread(second)
        runCurrent()
        assertEquals("", f.state.draft)
        assertTrue(f.state.attachments.isEmpty())
        f.app.back()
        f.app.addAttachments(listOf(image))
        f.app.back()
        runCurrent()
        assertNull(f.state.room)
        assertTrue(f.state.attachments.isEmpty())
        f.app.open(channel)
        runCurrent()
        assertTrue(f.state.attachments.isEmpty())
    }

    @Test fun accountChangesCancelOutstandingWorkAndNeverReinstatePrivateDrafts() = runTest {
        val f = open()
        f.gate = CompletableDeferred()
        f.app.addAttachments(listOf(snippet))
        f.app.draft("Private")
        f.app.send()
        runCurrent()
        val replacement = Fixture(this)
        f.app.restore(replacement)
        f.app.open(channel)
        runCurrent()
        assertTrue(f.state.attachments.isEmpty())
        assertEquals("", f.state.draft)
        f.app.addAttachments(listOf(image))
        f.gate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf(image), f.state.attachments)
        f.app.logout()
        assertNull(f.state.account)
        assertTrue(f.state.attachments.isEmpty())
        f.app.addAttachments(listOf(snippet))
        assertTrue(f.state.attachments.isEmpty())
    }

    @Test fun cannotAttachToACommandOrBypassTheFileCountLimit() = runTest {
        val f = open()
        f.app.draft("/help")
        f.app.send()
        val command = requireNotNull(f.state.pendingCommand)
        f.app.addAttachments(listOf(image))
        f.app.confirmCommand(command)
        f.app.send()
        runCurrent()
        assertNull(f.state.pendingCommand)
        assertEquals(R.string.upload_command, f.state.error?.resource)
        f.app.addAttachments(List(MAX_UPLOAD_FILES) { snippet })
        assertEquals(R.string.upload_too_many, f.state.error?.resource)
        assertEquals(listOf(image), f.state.attachments)
        assertTrue(f.uploads.isEmpty())
    }
}
