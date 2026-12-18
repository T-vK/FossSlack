package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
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

    private fun alert() = manager.activeNotifications.firstOrNull {
        it.tag == "DJOURNEY" && it.id == ALERT_ID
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
                ui.onNodeWithText("Example Studio").assertIsDisplayed()
                ui.onNodeWithTag("room-DJOURNEY").assertIsDisplayed()
                ui.onNodeWithTag("new-dm").performClick()
                ui.onNodeWithTag("contact-U2").performClick()
                ui.onNodeWithText("Can you review?").assertIsDisplayed()
                ui.runOnIdle { assertEquals(fixture.initial, fixture.read) }
                ui.onNodeWithTag("draft").performTextInput("Yes & tomorrow")
                ui.onNodeWithTag("send").performClick()
                ui.runOnIdle {
                    assertEquals(listOf("Yes &amp; tomorrow"), fixture.posts)
                    assertTrue(controller.state.value.draft.isEmpty())
                    assertEquals(fixture.reply, fixture.read)
                }
                ui.onNodeWithText("Yes & tomorrow").assertIsDisplayed()
                ui.onNodeWithTag("back").performClick()
                ui.onNodeWithTag("account").performClick()
                ui.onNodeWithTag("presence").performScrollTo().assertIsOff().performClick()
                ui.onNodeWithTag("presence").assertIsOn().performClick()
                ui.onNodeWithTag("presence").assertIsOff()
                ui.runOnIdle { assertEquals(listOf("away", "auto"), fixture.changes) }

                ui.onNodeWithTag("alerts").performScrollTo().assertIsOff().performClick()
                ui.waitUntil(10_000) { listener() != null }
                ui.onNodeWithTag("alerts").assertIsOn()
                ui.onNodeWithTag("back").performClick()
                assertNull(alert())

                // Stop the activity. A refresh now works only if the service owns the poll.
                scenario.moveToState(Lifecycle.State.CREATED)
                instrumentation.runOnMainSync {
                    fixture.receive()
                    controller.refresh()
                }
                ui.waitUntil(10_000) { alert() != null }
                val dm = requireNotNull(alert())
                assertEquals("Sam", dm.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals("Ready for review", dm.extras.getCharSequence(Notification.EXTRA_TEXT).toString())

                scenario.moveToState(Lifecycle.State.RESUMED)
                dm.contentIntent.send()
                ui.waitUntil(10_000) { controller.state.value.room?.id == "DJOURNEY" && alert() == null }
                ui.onNodeWithText("Ready for review").assertIsDisplayed()
                ui.runOnIdle { assertEquals(fixture.incoming, fixture.read) }

                requireNotNull(listener()).actions.single().actionIntent.send()
                ui.waitUntil(10_000) { !controller.state.value.alerts && listener() == null }
                ui.onNodeWithTag("back").performClick()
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
                manager.cancel("DJOURNEY", ALERT_ID)
            }
        }
    }

    /** Stateful Slack responses replayed newest-first, including the read cursor and escaped text. */
    private class WorkspaceRpc : Rpc {
        val initial = "${System.currentTimeMillis() / 1000 - 60}.000001"
        val reply = "${System.currentTimeMillis() / 1000 - 30}.000002"
        var incoming: String? = null
        var read = "0"
        val posts = mutableListOf<String>()
        val changes = mutableListOf<String>()
        private val rows = mutableListOf(row(initial, "U2", "Can you review?"))

        private fun row(ts: String, author: String, text: String) = buildJsonObject {
            put("ts", ts)
            put("user", author)
            put("text", text)
        }

        fun receive() {
            val ts = "${System.currentTimeMillis() / 1000 + 1}.000003"
            incoming = ts
            rows.add(row(ts, "U2", "Ready for review"))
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
                "users.list" -> putJsonArray("members") {
                    addJsonObject { put("id", "U2"); put("name", "Sam") }
                }
                "users.conversations" -> putJsonArray("channels") {
                    addJsonObject { put("id", "DJOURNEY"); put("is_im", true); put("user", "U2") }
                }
                "conversations.open" -> {
                    check(args["users"] == "U2")
                    putJsonObject("channel") {
                        put("id", "DJOURNEY")
                        put("is_im", true)
                        put("user", "U2")
                    }
                }
                "client.counts" -> putJsonArray("ims") {
                    val latest = rows.last().getValue("ts").jsonPrimitive.content
                    addJsonObject {
                        put("id", "DJOURNEY")
                        put("last_read", read)
                        put("latest", latest)
                        put("unread_count_display", if (latest == read) 0 else 1)
                        put("mention_count", 0)
                    }
                }
                "users.setPresence" -> changes.add(args.getValue("presence"))
                "users.getPresence" -> {
                    val away = changes.lastOrNull() == "away"
                    put("manual_away", away)
                    put("presence", if (away) "away" else "active")
                }
                "conversations.history" -> {
                    val oldest = args.getOrDefault("oldest", "0").toBigDecimal()
                    put("messages", JsonArray(rows.asReversed().filter {
                        it.getValue("ts").jsonPrimitive.content.toBigDecimal() > oldest
                    }))
                }
                "conversations.mark" -> read = args.getValue("ts")
                "chat.postMessage" -> {
                    check(args["channel"] == "DJOURNEY")
                    posts.add(args.getValue("text"))
                    rows.add(row(reply, "U1", posts.last()))
                }
                else -> error("Unexpected RPC: $method")
            }
        }
    }
}
