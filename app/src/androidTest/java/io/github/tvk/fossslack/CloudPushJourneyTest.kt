package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Offline Slack and token provider. Android owns the foreground service, jobs and notifications. */
@RunWith(AndroidJUnit4::class)
class CloudPushJourneyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<FossSlackApp>()
    private val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
    private val scheduler = requireNotNull(app.getSystemService(JobScheduler::class.java))
    private val jobService = ComponentName(app, PushJob::class.java)
    private val rpc = Fixture()
    private val state get() = app.controller.state.value
    private fun jobs() = scheduler.allPendingJobs.filter { it.service == jobService }
    private fun listener() = manager.activeNotifications.any { it.id == SERVICE_ID }
    private fun message() = manager.activeNotifications.firstOrNull { it.id == ALERT_ID && it.tag == DM }

    private fun await(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $label" }
            SystemClock.sleep(100)
        }
    }

    // Call the manifest receiver directly because this fixture is not a Play services process.
    private fun receive(team: String = TEAM, sender: String = SLACK_SENDER, test: String? = null) {
        val intent = Intent(PUSH_ACTION).apply {
            putExtra("from", sender)
            putExtra("team", team)
            if (test != null) putExtra("test_id", test)
            putExtra("text", "Untrusted payload")
            putExtra("title", "Untrusted sender")
        }
        instrumentation.runOnMainSync { PushReceiver().onReceive(app, intent) }
    }

    private fun wake() {
        val before = rpc.checks
        receive()
        val start = SystemClock.elapsedRealtime()
        var forced = false
        await("Android to run the one-shot Slack check") {
            val pending = jobs().firstOrNull { !it.isPeriodic }
            if (!forced && rpc.checks == before && pending != null && SystemClock.elapsedRealtime() - start > 3_000) {
                // An offline emulator can lack NETWORK_TYPE_ANY. Run only the already
                // scheduled test job, with the same simulated RPC and real JobService.
                forced = true
                val command = "cmd jobscheduler run -f ${app.packageName} ${pending.id}"
                ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                    .use { it.readBytes() }
            }
            pending == null && rpc.checks > before
        }
        instrumentation.waitForIdleSync()
    }

    @Test fun onlyVerifiedPushStopsTheListenerAndWakesForAuthenticatedMessageContent() {
        check(state.account == null && !state.checkingLogin && !state.alerts && !state.keepActive &&
            app.cloud == null && jobs().isEmpty()) { "Run on an isolated test install." }
        check(app.store.load() == null)
        val choices = app.getSharedPreferences("notification_choices", Context.MODE_PRIVATE)
        val key = app.store.roomHash(Account("", TEAM, "", "U1"), "delivery")
        var supported = false
        val receiver = app.packageManager.getReceiverInfo(ComponentName(app, PushReceiver::class.java), 0)
        assertEquals("com.google.android.c2dm.permission.SEND", receiver.permission)
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            instrumentation.runOnMainSync {
                app.store.save(Session.native("xoxs-offline-fixture", TEAM))
                app.cloud = CloudPush(
                    scope, TEAM, SlackPushApi(rpc), available = { supported }, register = { "offline-fixture" },
                    workProfile = { false }, save = {}, schedule = app.pushJobs::recovery,
                    changed = app.controller::pushState,
                )
                app.controller.restore(SlackClient(rpc))
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                await("the DM room") { state.inbox?.rooms?.singleOrNull()?.id == DM }
                await("automatic FCM fallback to polling") {
                    state.alerts && listener() && state.push == PushState.UNAVAILABLE && !state.realTime
                }
                assertFalse(rpc.requested)
                scenario.onActivity { supported = true; it.cloudPush(true) }
                await("a test challenge") { state.push == PushState.TESTING && rpc.requested }
                receive(team = "TOTHER", test = TEST)
                receive(test = "wrong-challenge")
                assertEquals(PushState.TESTING, state.push)
                assertTrue(listener())
                assertNull(rpc.ack)
                receive(test = TEST)
                await("verified push and listener shutdown") { state.push == PushState.VERIFIED && !listener() }
                assertEquals(TEST, rpc.ack)
                assertFalse(state.needsService)
                assertTrue(jobs().any { it.isPeriodic })
                rpc.requested = false
                rpc.ack = null
                val started = SystemClock.elapsedRealtime()
                scenario.onActivity { it.testPush() }
                scenario.moveToState(Lifecycle.State.CREATED)
                await("private test") { rpc.requested && state.deliveryTest == DeliveryTest.WAITING }
                assertTrue(SystemClock.elapsedRealtime() - started >= 9900)
                receive(test = "other-request")
                assertNull(manager.activeNotifications.firstOrNull { it.id == TEST_ALERT_ID })
                receive(test = TEST)
                await("a visible FCM confirmation") {
                    state.deliveryTest == DeliveryTest.RECEIVED && manager.activeNotifications.any { it.id == TEST_ALERT_ID }
                }
                assertEquals(TEST, rpc.ack)
                assertFalse(listener())
                assertEquals(PushState.VERIFIED, state.push)
                manager.cancel(TEST_ALERT_ID)
                // Isolate the wake path from periodic recovery and foreground polling.
                scenario.moveToState(Lifecycle.State.CREATED)
                instrumentation.runOnMainSync { app.pushJobs.recovery(false) }
                await("periodic recovery cancellation") { jobs().isEmpty() }
                assertNull(message())
                rpc.timestamp = "${System.currentTimeMillis() / 1000 + 1}.000001"
                receive(team = "TOTHER")
                receive(sender = "unrelated")
                assertTrue(jobs().isEmpty())
                assertNull(message())

                wake()
                await("the DM notification") { message() != null }
                val note = requireNotNull(message()).notification
                assertEquals("Sam", note.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals(TEXT, note.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                assertEquals(1, rpc.messageReads)
                manager.cancel(DM, ALERT_ID)
                await("dismissal") { message() == null }
                wake()
                assertEquals(1, rpc.messageReads)
                assertNull(message())
                assertFalse(listener())
                assertEquals(Lifecycle.State.CREATED, scenario.state)
                scenario.moveToState(Lifecycle.State.RESUMED)
            }
        } finally {
            instrumentation.runOnMainSync {
                app.controller.stopBackground()
                app.cloud = null
                app.pushJobs.recovery(false)
                app.stopService(Intent(app, AlertService::class.java))
                app.stopService(Intent(app, PushTestService::class.java))
                manager.cancel(TEST_ALERT_ID)
                app.controller.restore(null)
                app.store.clear()
                choices.edit().remove("$key.enabled").remove("$key.method").remove("$key.warn").apply()
                manager.cancel(DM, ALERT_ID)
                scope.cancel()
            }
        }
    }

    private companion object {
        const val TEAM = "TPUSH"
        const val DM = "DPUSH"
        const val TEST = "fixture-test-1"
        const val TEXT = "Fetched from the workspace"
    }

    private class Fixture : Rpc {
        @Volatile var requested = false
        @Volatile var ack: String? = null
        @Volatile var timestamp: String? = null
        @Volatile var checks = 0
        @Volatile var messageReads = 0

        override suspend fun call(method: String, args: Map<String, String>): JsonObject = buildJsonObject {
            put("ok", true)
            when (method) {
                "push.add", "push.remove" -> Unit
                "push.test" -> {
                    put("test_id", TEST)
                    requested = true
                }
                "push.ack" -> ack = args["unique_id"]
                "auth.test" -> {
                    put("team_id", TEAM)
                    put("user_id", "U1")
                }
                "users.list" -> putJsonArray("members") {
                    addJsonObject { put("id", "U2"); put("name", "Sam") }
                }
                "users.conversations" -> putJsonArray("channels") {
                    addJsonObject { put("id", DM); put("is_im", true); put("user", "U2") }
                }
                "users.getPresence" -> put("presence", "active")
                "users.profile.get" -> putJsonObject("profile") {}
                "client.counts" -> {
                    checks++
                    putJsonArray("ims") {
                        timestamp?.let { ts ->
                            addJsonObject { put("id", DM); put("latest", ts); put("unread_count_display", 1) }
                        }
                    }
                }
                "conversations.history" -> putJsonArray("messages") {
                    timestamp?.let { ts ->
                        messageReads++
                        addJsonObject { put("ts", ts); put("user", "U2"); put("text", TEXT) }
                    }
                }
                else -> error("Unexpected API call $method")
            }
        }
    }
}
