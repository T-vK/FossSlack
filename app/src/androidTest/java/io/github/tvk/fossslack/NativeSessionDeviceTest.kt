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
    @Test fun deliveryDefaultsAndLegacyChoicesAreScopedToTheSignedInMember() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SessionStore(context)
        val choices = context.getSharedPreferences("notification_choices", Context.MODE_PRIVATE)
        check(store.load() == null) { "Run on an isolated test install." }
        val session = Session.native("xoxs-delivery-fixture", "TDELIVERY")
        val first = Account("Example", session.teamId, "A", "UDELIVERY1")
        val second = first.copy(userId = "UDELIVERY2")
        val third = first.copy(userId = "UDELIVERY3")
        try {
            store.save(session)
            assertEquals(DeliveryMethod.CLOUD, store.initialDelivery(first, PushState.OFF))
            assertFalse(store.warnOnDisconnect)
            store.alerts = false // permission denied or explicit opt-out
            assertNull(store.initialDelivery(first, PushState.OFF))
            store.save(session)
            assertNull(store.initialDelivery(first, PushState.OFF))

            store.save(session)
            store.alerts = true // old format without a method preference
            store.realTime = true
            assertNull(store.initialDelivery(second, PushState.OFF))
            assertEquals(DeliveryMethod.WEBSOCKETS, store.preferredDelivery)
            store.warnOnDisconnect = true
            store.saveActive(true, System.currentTimeMillis() + 60_000)
            val cold = SessionStore(context)
            cold.endPreviousActiveSession()
            assertFalse(cold.keepActive)
            assertNull(cold.activeUntil)
            assertTrue(cold.alerts && cold.realTime && cold.warnOnDisconnect)

            store.save(session)
            store.alerts = true
            assertNull(store.initialDelivery(third, PushState.OFF))
            assertEquals(DeliveryMethod.POLLING, store.preferredDelivery)
            assertFalse(store.warnOnDisconnect)
            store.save(session)
            assertEquals(DeliveryMethod.WEBSOCKETS, store.initialDelivery(second, PushState.OFF))
            assertTrue(store.warnOnDisconnect)
            assertFalse(choices.all.toString().contains(session.teamId))
            assertFalse(choices.all.toString().contains(session.token))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            for (member in listOf(first, second, third)) {
                val key = store.roomHash(member, "delivery")
                choices.edit().remove("$key.enabled").remove("$key.method").remove("$key.warn").apply()
            }
        }
    }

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
