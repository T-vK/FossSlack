package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

private const val LIVE_DM = "DREALTIME"

/** Only the two Slack transports are simulated. The activity, service, and notifications are real. */
@RunWith(AndroidJUnit4::class)
class RealTimeJourneyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<FossSlackApp>()
    private val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))

    private fun service() = manager.activeNotifications.firstOrNull {
        it.notification.category == Notification.CATEGORY_SERVICE && it.id != CONNECTION_ALERT_ID
    }?.notification

    private fun message() = manager.activeNotifications.firstOrNull {
        it.id == ALERT_ID && it.tag == LIVE_DM
    }?.notification

    private fun warnings() = manager.activeNotifications.filter { it.id == CONNECTION_ALERT_ID }

    private fun await(label: String, timeoutMs: Long = 10_000, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(100)
        }
    }

    @Test fun liveDeliveryInBackgroundWarnsOnlyAfterSustainedDisconnectAndRecovers() {
        val controller = app.controller
        check(controller.state.value.let { it.account == null && !it.checkingLogin && !it.alerts }) {
            "Use a clean debug installation for the offline journey"
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val socket = FakeSocket()
        try {
            instrumentation.runOnMainSync { controller.restore(SlackClient(EmptyInbox(), socket)) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("the direct message room") {
                    controller.state.value.inbox?.rooms?.any { it.id == LIVE_DM } == true
                }
                scenario.onActivity {
                    controller.enableAlerts()
                    controller.realTime(true)
                    app.startForegroundService(Intent(app, AlertService::class.java))
                }
                await("the foreground service") { service() != null && controller.state.value.realTime }
                scenario.moveToState(Lifecycle.State.CREATED)
                await("a background socket subscriber") {
                    controller.state.value.connected && socket.events.subscriptionCount.value > 0
                }
                assertNull(message())
                assertTrue(warnings().isEmpty())

                // Neither the inbox nor history ever returns this message. Only the socket can deliver it.
                assertTrue(socket.events.tryEmit(buildJsonObject {
                    put("type", "message")
                    put("channel", LIVE_DM)
                    put("user", "U2")
                    put("ts", "${System.currentTimeMillis() / 1000 + 1}.000001")
                    put("text", "Ready for live review")
                }))
                await("the live DM alert", 5_000) { message() != null }
                val dm = requireNotNull(message())
                assertEquals("Sam", dm.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals("Ready for live review", dm.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                assertEquals(Lifecycle.State.CREATED, scenario.state)

                val lostAt = SystemClock.elapsedRealtime()
                socket.connected.value = false
                await("the disconnected state") { !controller.state.value.connected }
                SystemClock.sleep(5_000)
                assertTrue("A brief outage must not raise a warning", warnings().isEmpty())
                await("the 30-second connection warning", 35_000) { warnings().isNotEmpty() }
                assertTrue("The warning arrived early", SystemClock.elapsedRealtime() - lostAt >= 30_000)
                assertEquals(1, warnings().size)
                assertNotNull(service())
                assertEquals(Lifecycle.State.CREATED, scenario.state)

                socket.connected.value = true
                await("the warning to clear") { controller.state.value.connected && warnings().isEmpty() }
                requireNotNull(service()).actions.single().actionIntent.send()
                await("Stop to disable live alerts and release the socket") {
                    val state = controller.state.value
                    !state.alerts && !state.realTime && !socket.connected.value && service() == null
                }
                assertTrue(warnings().isEmpty())
                // Finish from the visible host, not the test runner’s empty activity.
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
        } finally {
            instrumentation.runOnMainSync {
                app.stopService(Intent(app, AlertService::class.java))
                if (controller.state.value.alerts) controller.disableAlerts()
                controller.restore(null)
                manager.cancel(LIVE_DM, ALERT_ID)
                manager.cancel(CONNECTION_ALERT_ID)
            }
        }
    }

    private class FakeSocket : PresenceConnection {
        override val connected = MutableStateFlow(false)
        override val events = MutableSharedFlow<JsonObject>(extraBufferCapacity = 1)

        override suspend fun connect(onConnected: () -> Unit) {
            try {
                connected.value = true
                onConnected()
                awaitCancellation()
            } finally {
                connected.value = false
            }
        }
    }

    private class EmptyInbox : Rpc {
        override suspend fun call(method: String, args: Map<String, String>): JsonObject = buildJsonObject {
            put("ok", true)
            when (method) {
                "auth.test" -> {
                    put("team_id", "T1")
                    put("team", "Offline fixture")
                    put("user_id", "U1")
                    put("user", "Alex")
                }
                "users.list" -> putJsonArray("members") {
                    addJsonObject { put("id", "U2"); put("name", "Sam") }
                }
                "users.conversations" -> putJsonArray("channels") {
                    addJsonObject { put("id", LIVE_DM); put("is_im", true); put("user", "U2") }
                }
                "client.counts" -> putJsonArray("ims") {}
                "conversations.history" -> putJsonArray("messages") {}
                "users.getPresence" -> put("presence", "active")
                "users.profile.get" -> putJsonObject("profile") {}
                else -> error("Unexpected API call $method")
            }
        }
    }
}
