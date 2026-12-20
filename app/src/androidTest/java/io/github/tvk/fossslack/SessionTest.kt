package io.github.tvk.fossslack

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionTest {
    @Test fun favoriteOrderIsPrivatePerMemberAndWorkspaceAndSurvivesReopening() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SessionStore(context)
        val account = Account("Example", "TEXAMPLE", "Member", "UTESTMEMBER")
        val ids = listOf("DTESTPRIVATE", "CTESTPROJECT", "DTESTNOTES")
        try {
            store.setFavoriteOrder(account, ids)
            val reopened = SessionStore(context)
            assertEquals(ids, reopened.favoriteOrder(account, ids.reversed().toSet()))
            assertEquals(ids.drop(1), reopened.favoriteOrder(account, ids.drop(1).toSet()))
            assertTrue(reopened.favoriteOrder(account.copy(userId = "UOTHER"), ids.toSet()).isEmpty())
            assertTrue(reopened.favoriteOrder(account.copy(teamId = "TOTHER"), ids.toSet()).isEmpty())
            val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE).all.toString()
            for (id in ids + account.teamId + account.userId) assertFalse(prefs.contains(id))
        } finally {
            store.setFavoriteOrder(account, emptyList())
        }
        assertTrue(store.favoriteOrder(account, ids.toSet()).isEmpty())
    }

    @Test fun scheduledStatusSurvivesReopeningWithoutPlaintextOrJobExtrasAndCanBeCancelled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE)
        val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val service = ComponentName(context, StatusJob::class.java)
        fun jobs() = scheduler.allPendingJobs.filter { it.service == service }
        check(!prefs.contains("workspace") && !prefs.contains("scheduled") && jobs().isEmpty()) {
            "Run on an isolated test install."
        }
        val store = SessionStore(context)
        val schedule = AndroidStatusSchedule(context, store)
        val start = System.currentTimeMillis() / 1000 + 86_400L
        val status = ProfileStatus("Private planning session", ":secret_fixture:", start + 3600)
        val change = ScheduledStatus(status, start)
        try {
            store.save(Session("xoxc-testfixture", "TTEST", "d=fakesession"))
            schedule.replace(change)
            val reopened = AndroidStatusSchedule(context, SessionStore(context))
            assertEquals(change, reopened.read())
            val job = jobs().single()
            assertTrue(job.isPersisted)
            assertTrue(job.minLatencyMillis > 0)
            assertTrue(job.extras.isEmpty)
            assertTrue(job.transientExtras.isEmpty)
            assertNull(job.clipData)

            val encoded = requireNotNull(prefs.getString("scheduled", null))
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            for (value in listOf(status.text, status.emoji, start.toString(), status.expiresAt.toString())) {
                assertFalse(prefs.all.toString().contains(value))
                assertFalse(bytes.decodeToString().contains(value))
            }
            // Replacing the pending change reuses the one job and authenticates a fresh payload.
            val next = change.copy(startsAt = start + 60)
            reopened.replace(next)
            assertEquals(job.id, jobs().single().id)
            assertEquals(next, schedule.read())
            bytes[0] = (bytes[0].toInt() xor 1).toByte()
            prefs.edit().putString("scheduled", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
            assertNull(reopened.read())
            reopened.replace(null)
            assertFalse(prefs.contains("scheduled"))
            assertNull(schedule.read())
            assertTrue(jobs().isEmpty())
        } finally {
            schedule.clear()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
        }
    }

    @Test fun encryptedStorageDetectsTamperingAndLogoutClearsSession() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SessionStore(context)
        val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE)
        check(store.load() == null) { "Run on an isolated test install." }
        val example = Session("xoxc-testfixture", "TTEST", "d=fakesession")
        try {
            store.save(example)
            store.alerts = true
            val deadline = System.currentTimeMillis() + 3_600_000
            store.saveActive(true, deadline)
            assertTrue(SessionStore(context).keepActive)
            assertEquals(deadline, SessionStore(context).activeUntil)
            store.alerts = false
            assertTrue(SessionStore(context).keepActive)
            store.save(example)
            assertFalse(SessionStore(context).keepActive)
            assertNull(SessionStore(context).activeUntil)
            store.saveActive(true, deadline)
            store.alerts = true
            val stored = requireNotNull(prefs.getString("workspace", null))
            assertFalse(stored.contains("testfixture"))
            assertFalse(stored.contains("fakesession"))
            val restored = requireNotNull(SessionStore(context).load())
            assertEquals(example.teamId, restored.teamId)
            assertEquals(example.token, restored.token)
            assertEquals(example.workspaceCookie, restored.workspaceCookie)
            val bad = (if (stored.startsWith("A")) "B" else "A") + stored.drop(1)
            prefs.edit().putString("workspace", bad).apply()
            assertTrue(runCatching { store.load() }.isFailure)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
        }
        assertNull(store.load())
        assertNull(store.activeUntil)
        assertFalse(store.keepActive)
        assertFalse(store.alerts)
    }
}
