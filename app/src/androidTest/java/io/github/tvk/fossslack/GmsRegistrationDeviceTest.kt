package io.github.tvk.fossslack

import android.content.Intent
import android.os.Bundle
import android.os.Message as IpcMessage
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise real Android Messenger delivery locally, without contacting any provider. */
@RunWith(AndroidJUnit4::class)
class GmsRegistrationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun boundReplyNeedsBothProviderUidAndRequestId() {
        val own = GmsReply(Process.myUid())
        val other = GmsReply(Process.myUid() + 1)
        fun send(reply: GmsReply, id: Int) {
            reply.messenger.send(IpcMessage.obtain().apply {
                arg1 = id
                data = Bundle().apply {
                    putBundle("data", Bundle().apply { putString("registration_id", "synthetic") })
                }
            })
        }
        send(other, other.id)
        send(own, own.id - 1)
        instrumentation.waitForIdleSync()
        assertFalse(other.result.isCompleted)
        assertFalse(own.result.isCompleted)
        send(own, own.id)
        assertEquals("synthetic", runBlocking { withTimeout(2_000) { own.result.await() } })
    }

    @Test fun onlyThePrivateMessengerAcceptsAnUntaggedToken() {
        val reply = GmsReply(Process.myUid())
        val intent = Intent("com.google.android.c2dm.intent.REGISTRATION")
            .putExtra("registration_id", "synthetic")
        reply.broadcast(intent)
        assertFalse(reply.result.isCompleted)
        reply.messenger.send(IpcMessage.obtain().apply { obj = intent })
        assertEquals("synthetic", runBlocking { withTimeout(2_000) { reply.result.await() } })
    }
}
