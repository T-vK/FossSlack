package io.github.tvk.fossslack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionTest {
    @Test fun encryptedStorageDetectsTamperingAndLogoutClearsSession() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SessionStore(context)
        val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE)
        check(store.load() == null) { "Run on an isolated test install." }
        val example = Session("xoxc-testfixture", "TTEST", "d=fakesession")
        try {
            store.save(example)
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
        assertFalse(store.alerts)
    }
}
