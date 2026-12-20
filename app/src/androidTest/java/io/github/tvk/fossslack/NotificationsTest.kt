package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val direct = Room("DTEST", "Sam", true)
    private val channel = Room("CTEST", "projects", false)

    @After fun clearTestAlerts() {
        manager.cancel(direct.id, ALERT_ID)
        manager.cancel(channel.id, ALERT_ID)
    }

    @Test fun backgroundChecksHaveQuietOngoingNotificationWithStopControl() {
        val notification = listenerNotification(context)
        assertEquals(Notification.CATEGORY_SERVICE, notification.category)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Stop", notification.actions.single().title.toString())
        assertNull(notification.deleteIntent)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(notification.channelId).importance)
    }

    @Test fun activeAndAlertsShareAnOngoingNotificationWithSeparateControls() {
        val notification = listenerNotification(context, Screen(keepActive = true, alerts = true, connected = true))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Active mode is on", notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(listOf("Use Auto", "Stop all"), notification.actions.map { it.title.toString() })
        assertEquals(notification.actions.first().actionIntent, notification.deleteIntent)
        assertNotEquals(notification.actions.first().actionIntent, notification.actions.last().actionIntent)
    }

    @Test fun activeNotificationNamesFcmOnlyAfterVerification() {
        val active = Screen(keepActive = true, alerts = true, connected = true)
        fun message(push: PushState) = listenerNotification(context, active.copy(push = push))
            .extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertFalse(message(PushState.TESTING).contains("FCM"))
        assertTrue(message(PushState.VERIFIED).contains("FCM"))
        assertFalse(message(PushState.OFF).contains("FCM"))
    }

    @Test fun messagePreviewsArePrivateAndKeepIndependentDestinations() {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        postAlert(context, direct, Message("1.0", "Sam", "Private text", false))
        postAlert(context, channel, Message("2.0", "Jen", "Hello", false, true))
        val first = awaitPreview(direct, "Private text")
        val second = awaitPreview(channel, "Hello")
        assertEquals(Notification.CATEGORY_MESSAGE, first.category)
        assertEquals(Notification.VISIBILITY_PRIVATE, first.visibility)
        assertEquals("New message", first.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("FossSlack", first.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Jen in #projects", second.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNotNull(first.contentIntent)
        assertNotNull(second.contentIntent)
        assertNotEquals(first.contentIntent, second.contentIntent)
        postAlert(context, direct, Message("3.0", "Sam", "Newer text", false))
        assertEquals(first.contentIntent, awaitPreview(direct, "Newer text").contentIntent)
    }

    // Posting is asynchronous, even in the app's own process.
    private fun awaitPreview(room: Room, text: String): Notification {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val current = manager.activeNotifications.singleOrNull { it.tag == room.id && it.id == ALERT_ID }
            if (current?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == text) {
                return current.notification
            }
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Missing preview for ${room.id}")
    }
}
