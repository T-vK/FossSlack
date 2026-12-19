package io.github.tvk.fossslack

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PushDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Only run by explicit instrumentation argument on an isolated device. Never logs a token. */
    @Test fun liveProviderRegistration() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveProvider") == "true")
        val provider = GmsRegistration(context, SLACK_SENDER)
        assertTrue("No eligible Play services or microG provider", provider.available())
        val token = runBlocking { provider.register() }
        assertTrue("No installation address", token.length in 16..4096)
    }

    @Suppress("DEPRECATION")
    @Test fun onlyPrivilegedSendersCanWakeFossSlack() {
        val info = context.packageManager.getReceiverInfo(ComponentName(context, PushReceiver::class.java), 0)
        assertTrue(info.exported)
        assertEquals("com.google.android.c2dm.permission.SEND", info.permission)
        assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(info.permission))
    }

    @Test fun encryptedRegistrationIsBoundToLoginAndOnlyRecoveryPersists() {
        val store = SessionStore(context)
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val jobs = PushJobs(context)
        fun registered() = scheduler.allPendingJobs.filter { it.service == ComponentName(context, PushJob::class.java) }
        check(store.load() == null && registered().isEmpty()) { "Use an isolated debug installation" }
        val a = Session("xoxc-testfixture", "TTEST", "d=fakesession")
        val b = Session("xoxc-otherfixture", "TTEST", "d=othersession")
        val push = PushRegistration("private-fixture-token", "private-installation", 123L)
        try {
            store.save(a)
            store.savePush(a, push)
            assertEquals(push.token, SessionStore(context).loadPush(a)?.token)
            assertNull(store.loadPush(b))
            val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE).all.toString()
            assertFalse(prefs.contains(push.token))
            assertFalse(prefs.contains(push.deviceId))
            jobs.recovery(true)
            jobs.recovery(true)
            val check = registered().single()
            assertTrue(check.isPeriodic && check.isPersisted && check.extras.isEmpty)
            store.save(b)
            assertNull(store.loadPush(a))
            assertNull(store.loadPush(b))
            jobs.recovery(false)
            assertTrue(registered().isEmpty())
        } finally {
            jobs.recovery(false)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
        }
    }
}
