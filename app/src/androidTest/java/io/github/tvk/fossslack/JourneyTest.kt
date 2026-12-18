package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val DM = "DJOURNEY"
private const val CHANNEL = "CJOURNEY"

/** Real activity, client, controller, service and notification delivery. Only Slack's RPC boundary is local. */
@RunWith(AndroidJUnit4::class)
class JourneyTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<FossSlackApp>()
    private val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))

    private fun listener() = manager.activeNotifications.firstOrNull {
        it.notification.category == Notification.CATEGORY_SERVICE
    }?.notification

    private fun alert(room: String) = manager.activeNotifications.firstOrNull {
        it.tag == room && it.id == ALERT_ID
    }?.notification

    @Test fun readReplyChangePresenceReceiveBackgroundAlertAndSignOut() {
        val fixture = WorkspaceRpc()
        val controller = app.controller
        check(controller.state.value.let { it.account == null && !it.checkingLogin }) {
            "Use a clean debug installation for the offline journey"
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        try {
            instrumentation.runOnMainSync { controller.restore(SlackClient(fixture)) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                ui.onNodeWithTag("profile").assertIsDisplayed().performClick()
                ui.onNodeWithText("Example Studio · Active").assertIsDisplayed()
                ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()
                ui.onNodeWithText("Example Studio", substring = true).assertDoesNotExist()
                ui.onNodeWithTag("room-$DM").assertIsDisplayed()
                ui.onNodeWithTag("new-dm").performClick()
                ui.onNodeWithTag("contact-U2").performClick()
                ui.onNodeWithText("Can you review?").assertIsDisplayed()
                ui.runOnIdle { assertEquals(fixture.initial, fixture.read[DM]) }
                ui.onNodeWithTag("draft").performTextInput("Yes & tomorrow")
                ui.onNodeWithTag("send").performClick()
                ui.runOnIdle {
                    assertEquals(listOf("Yes &amp; tomorrow"), fixture.posts)
                    assertTrue(controller.state.value.draft.isEmpty())
                    assertEquals(fixture.reply, fixture.read[DM])
                }
                ui.onNodeWithText("Yes & tomorrow").assertIsDisplayed()
                ui.onNodeWithTag("back").performClick()
                ui.onNodeWithTag("more").performClick()
                ui.onNodeWithTag("account").performClick()
                ui.onNodeWithTag("presence-auto").performScrollTo().assertIsSelected()
                ui.onNodeWithTag("presence-active").assertIsNotSelected()
                ui.onNodeWithTag("presence-away").performClick().assertIsSelected()
                ui.onNodeWithTag("presence-auto").performClick().assertIsSelected()
                ui.runOnIdle { assertEquals(listOf("away", "auto"), fixture.changes) }

                ui.onNodeWithTag("alerts").performScrollTo().assertIsOff().performClick()
                ui.waitUntil(10_000) { listener() != null }
                ui.onNodeWithTag("alerts").assertIsOn()
                ui.onNodeWithTag("back").performClick()
                assertNull(alert(DM))
                assertNull(alert(CHANNEL))

                // onStop checks the inbox immediately. Inject only after that check, then
                // wait in real time for the service's next scheduled 15-second poll.
                scenario.moveToState(Lifecycle.State.CREATED)
                instrumentation.runOnMainSync { fixture.receive() }
                val interval = fixture.incomingPollIntervalMs.get(35, TimeUnit.SECONDS)
                assertTrue("Unexpected immediate inbox check after ${interval}ms", interval >= 14_000)
                ui.waitUntil(10_000) { alert(DM) != null && alert(CHANNEL) != null }
                assertEquals(Lifecycle.State.CREATED, scenario.state)
                assertNotNull(listener())
                val dm = requireNotNull(alert(DM))
                assertEquals("Sam", dm.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals("Ready for review", dm.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                val mention = requireNotNull(alert(CHANNEL))
                assertEquals("Sam in #projects", mention.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals("@Alex please check", mention.extras.getCharSequence(Notification.EXTRA_TEXT).toString())

                scenario.moveToState(Lifecycle.State.RESUMED)
                dm.contentIntent.send()
                ui.waitUntil(10_000) { controller.state.value.room?.id == DM && alert(DM) == null }
                ui.onNodeWithText("Ready for review").assertIsDisplayed()
                ui.runOnIdle { assertEquals(fixture.latest(DM), fixture.read[DM]) }
                assertNotNull(alert(CHANNEL))
                mention.contentIntent.send()
                ui.waitUntil(10_000) { controller.state.value.room?.id == CHANNEL && alert(CHANNEL) == null }
                ui.onNodeWithText("@Alex please check").assertIsDisplayed()
                ui.runOnIdle { assertEquals(fixture.latest(CHANNEL), fixture.read[CHANNEL]) }

                requireNotNull(listener()).actions.single().actionIntent.send()
                ui.waitUntil(10_000) { !controller.state.value.alerts && listener() == null }
                ui.onNodeWithTag("back").performClick()
                ui.onNodeWithTag("more").performClick()
                ui.onNodeWithTag("account").performClick()
                ui.onNodeWithTag("alerts").performScrollTo().assertIsOff()
                ui.onNodeWithTag("logout").performScrollTo().performClick()
                ui.onNodeWithTag("confirm-logout").performClick()
                ui.onNodeWithTag("login").assertIsDisplayed()
                ui.runOnIdle { assertNull(controller.state.value.account) }
            }
        } finally {
            instrumentation.runOnMainSync {
                app.stopService(Intent(app, AlertService::class.java))
                if (controller.state.value.alerts) controller.disableAlerts()
                controller.restore(null)
                manager.cancel(DM, ALERT_ID)
                manager.cancel(CHANNEL, ALERT_ID)
            }
        }
    }

    /** Stateful Slack responses replayed newest-first, including the read cursor and escaped text. */
    private class WorkspaceRpc : Rpc {
        val initial = "${System.currentTimeMillis() / 1000 - 60}.000001"
        val reply = "${System.currentTimeMillis() / 1000 - 30}.000002"
        val incomingPollIntervalMs = CompletableFuture<Long>()
        private var lastPollAt = 0L
        val read = mutableMapOf(DM to "0", CHANNEL to "0")
        val posts = mutableListOf<String>()
        val changes = mutableListOf<String>()
        private val rows = mapOf(
            DM to mutableListOf(row(initial, "U2", "Can you review?")),
            CHANNEL to mutableListOf<JsonObject>(),
        )

        private fun row(ts: String, author: String, text: String) = buildJsonObject {
            put("ts", ts)
            put("user", author)
            put("text", text)
        }

        fun receive() {
            val seconds = System.currentTimeMillis() / 1000 + 1
            rows.getValue(DM).add(row("$seconds.000003", "U2", "Ready for review"))
            rows.getValue(CHANNEL).add(row("$seconds.000004", "U2", "<@U1> please check"))
        }

        fun latest(room: String) = rows.getValue(room).lastOrNull()?.getValue("ts")?.jsonPrimitive?.content ?: "0"

        private fun counts(room: String) = buildJsonObject {
            val latest = latest(room)
            val unread = if (latest == read.getValue(room)) 0 else 1
            put("id", room)
            put("last_read", read.getValue(room))
            put("latest", latest)
            put("unread_count_display", unread)
            put("mention_count", if (room == CHANNEL) unread else 0)
        }

        override suspend fun call(method: String, args: Map<String, String>): JsonObject = buildJsonObject {
            put("ok", true)
            when (method) {
                "auth.test" -> {
                    put("team_id", "T1")
                    put("team", "Example Studio")
                    put("user_id", "U1")
                    put("user", "Alex")
                }
                "users.profile.get" -> putJsonObject("profile") {}
                "users.list" -> putJsonArray("members") {
                    addJsonObject { put("id", "U2"); put("name", "Sam") }
                }
                "users.conversations" -> putJsonArray("channels") {
                    addJsonObject { put("id", DM); put("is_im", true); put("user", "U2") }
                    addJsonObject { put("id", CHANNEL); put("name", "projects") }
                }
                "conversations.open" -> {
                    check(args["users"] == "U2")
                    putJsonObject("channel") {
                        put("id", DM)
                        put("is_im", true)
                        put("user", "U2")
                    }
                }
                "client.counts" -> {
                    val now = SystemClock.elapsedRealtime()
                    if (rows.getValue(CHANNEL).isNotEmpty()) {
                        incomingPollIntervalMs.complete(now - lastPollAt)
                    }
                    lastPollAt = now
                    putJsonArray("ims") { add(counts(DM)) }
                    putJsonArray("channels") { add(counts(CHANNEL)) }
                }
                "users.setPresence" -> changes.add(args.getValue("presence"))
                "users.getPresence" -> {
                    val away = changes.lastOrNull() == "away"
                    put("manual_away", away)
                    put("presence", if (away) "away" else "active")
                }
                "conversations.history" -> {
                    val oldest = args.getOrDefault("oldest", "0").toBigDecimal()
                    val history = rows.getValue(args.getValue("channel"))
                    put("messages", JsonArray(history.asReversed().filter {
                        it.getValue("ts").jsonPrimitive.content.toBigDecimal() > oldest
                    }))
                }
                "conversations.mark" -> read[args.getValue("channel")] = args.getValue("ts")
                "chat.postMessage" -> {
                    check(args["channel"] == DM)
                    posts.add(args.getValue("text"))
                    rows.getValue(DM).add(row(reply, "U1", posts.last()))
                }
                else -> error("Unexpected RPC: $method")
            }
        }
    }
}
