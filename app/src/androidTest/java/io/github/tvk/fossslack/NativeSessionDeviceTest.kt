package io.github.tvk.fossslack

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSessionDeviceTest {
    @Test fun nativeAndLegacyRecordsReplaceEachOtherAndCannotSurviveTamperingOrLogout() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SessionStore(context)
        val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE)
        check(!prefs.contains("workspace") && !prefs.contains("push") && !prefs.contains("scheduled")) {
            "Run on an isolated test install."
        }
        val web = Session("xoxc-localfixture", "TEXAMPLE", "d=webfixture")
        val native = Session.native("xoxs-synthetic-token", "TNATIVE")
        try {
            store.save(web)
            store.alerts = true
            store.savePush(web, PushRegistration("fixture", "id", 1L))
            store.save(native)
            val reopened = SessionStore(context)
            val restored = requireNotNull(reopened.load())
            assertTrue(restored.isNative)
            assertEquals(native.token, restored.token)
            assertEquals(native.teamId, restored.teamId)
            assertEquals("", restored.workspaceCookie)
            assertFalse(reopened.alerts)
            assertFalse(prefs.contains("push"))

            val encoded = requireNotNull(prefs.getString("workspace", null))
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            for (value in listOf(web.workspaceCookie, native.token, native.teamId, web.token)) {
                assertFalse(prefs.all.toString().contains(value))
                assertFalse(bytes.decodeToString().contains(value))
            }
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            prefs.edit().putString("workspace", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
            assertTrue(runCatching { reopened.load() }.isFailure)

            store.save(web)
            val legacy = requireNotNull(SessionStore(context).load())
            assertFalse(legacy.isNative)
            assertEquals(web.token, legacy.token)
            assertEquals(web.workspaceCookie, legacy.workspaceCookie)
            store.save(native)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
        }
        assertNull(SessionStore(context).load())
    }
}
