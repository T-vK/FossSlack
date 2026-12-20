package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.DatePicker
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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

    @OptIn(ExperimentalTestApi::class)
    @Test fun failedSnippetKeepsFormattedDraftAndRemovingItSendsOnlyTheMessage() {
        val controller = app.controller
        check(controller.state.value.account == null && SessionStore(app).load() == null)
        val fixture = WorkspaceRpc()
        val tickets = mutableListOf<Map<String, String>>()
        val client = SlackClient(Rpc { method, args ->
            if (method == "files.getUploadURLExternal") {
                tickets.add(args)
                throw SlackError("upload_ticket")
            }
            fixture.call(method, args)
        })
        try {
            instrumentation.runOnMainSync { controller.restore(client) }
            ActivityScenario.launch(MainActivity::class.java).use {
                ui.onNodeWithTag("room-$DM").performClick()
                val draft = ui.onNodeWithTag("draft")
                val send = ui.onNodeWithTag("send")
                draft.performTextReplacement("Review <@U2> & notes")
                ui.onNodeWithTag("format-toggle").performClick()
                draft.performTextInputSelection(androidx.compose.ui.text.TextRange(0, 6))
                ui.onNodeWithTag("format-bold").performClick()
                draft.assertTextContains("*Review* <@U2> & notes")

                ui.onNodeWithTag("attach").performClick()
                ui.onNodeWithTag("upload-snippet").performClick()
                val code = "  echo café"
                ui.onNodeWithTag("snippet-code").performScrollTo().performTextReplacement(code)
                ui.onNodeWithTag("snippet-attach").performClick()
                ui.onNodeWithText("snippet.txt").assertIsDisplayed()
                send.performClick()
                ui.onNodeWithTag("dismiss-error").performClick()
                draft.assertTextContains("*Review* <@U2> & notes")
                ui.runOnIdle {
                    assertTrue(fixture.posts.isEmpty())
                    assertEquals(mapOf("filename" to "snippet.txt", "snippet_type" to "text",
                        "length" to code.toByteArray().size.toString()), tickets.single())
                }

                ui.onNodeWithTag("upload-remove-0").performClick()
                ui.onNodeWithText("snippet.txt").assertDoesNotExist()
                send.performClick()
                ui.onNodeWithText("Review <@U2> & notes").assertExists()
                ui.runOnIdle {
                    assertEquals(1, tickets.size)
                    assertEquals(listOf("*Review* &lt;@U2&gt; &amp; notes"), fixture.posts)
                    assertTrue(controller.state.value.draft.isEmpty())
                }
            }
        } finally {
            instrumentation.runOnMainSync { controller.restore(null) }
        }
    }


    @Test fun slashDraftRequiresConfirmationAndUsesTheCommandApiWithoutPostingChatText() {
        val controller = app.controller
        check(controller.state.value.account == null && SessionStore(app).load() == null)
        val fixture = WorkspaceRpc()
        val commands = mutableListOf<Map<String, String>>()
        val client = SlackClient(Rpc { method, args ->
            if (method == "chat.command") {
                commands.add(args)
                if (args["command"] != "/remind") throw SlackError("unknown_command")
                buildJsonObject { put("ok", true); put("text", "Reminder received") }
            } else fixture.call(method, args)
        })
        try {
            instrumentation.runOnMainSync { controller.restore(client) }
            ActivityScenario.launch(MainActivity::class.java).use {
                ui.onNodeWithTag("room-$DM").performClick()
                val draft = ui.onNodeWithTag("draft")
                val send = ui.onNodeWithTag("send")
                val request = "/remind #projects @me Test in 3 minutes"
                draft.performTextReplacement(request)
                send.performClick()
                ui.onNodeWithTag("command-preview").assertTextEquals("/remind #projects @Alex Test in 3 minutes")
                ui.onNodeWithText(app.getString(R.string.command_post_channel, "projects")).assertExists()
                ui.onNodeWithTag("command-cancel").performClick()
                draft.assertTextContains(request)
                ui.runOnIdle { assertTrue(commands.isEmpty() && fixture.posts.isEmpty()) }

                send.performClick()
                ui.onNodeWithTag("command-run").performClick()
                ui.onNodeWithTag("command-result").assertTextEquals("Reminder received")
                ui.onNodeWithTag("command-close").performClick()
                ui.onNodeWithText("Reminder received").assertDoesNotExist()
                ui.runOnIdle {
                    assertEquals(mapOf("channel" to DM, "command" to "/remind",
                        "text" to "<#$CHANNEL> <@U1> Test in 3 minutes"), commands.single())
                    assertTrue(controller.state.value.draft.isEmpty())
                    assertTrue(fixture.posts.isEmpty())
                }

                draft.performTextReplacement("/missing private draft")
                send.performClick()
                ui.onNodeWithTag("command-run").performClick()
                ui.onNodeWithText(app.getString(R.string.command_unavailable)).assertExists()
                draft.assertTextContains("/missing private draft")
                ui.runOnIdle {
                    assertEquals(2, commands.size)
                    assertTrue(fixture.posts.isEmpty())
                }
            }
        } finally {
            instrumentation.runOnMainSync { controller.restore(null) }
        }
    }

    @Test fun archiveFollowsSlackAndRemembersLocalChangesAcrossAReopenedSession() {
        val controller = app.controller
        val store = SessionStore(app)
        check(controller.state.value.account == null && store.load() == null)
        val fixture = WorkspaceRpc()
        val rpc = Rpc { method, args ->
            if (method == "users.prefs.get") Json.parseToJsonElement("""{"prefs":{
                "muted_channels":"$DM","all_notifications_prefs":{"channels":{
                    "$CHANNEL":{"mobile":"mentions_dms"}
                }}
            }}""").jsonObject else fixture.call(method, args)
        }
        fun restore() = instrumentation.runOnMainSync {
            controller.restore(SlackClient(rpc, notificationPrefs = SlackNotificationPrefs(rpc)))
        }
        fun choose(mode: String) {
            ui.onNodeWithTag("chat-more").performClick()
            ui.onNodeWithTag("room-notifications").performClick()
            ui.onNodeWithTag("room-notify-$mode").performScrollTo().performClick()
            ui.onNodeWithTag("back").performClick()
        }
        try {
            restore()
            ActivityScenario.launch(MainActivity::class.java).use {
                ui.onNodeWithTag("archive").assertTextContains("2")
                ui.onNodeWithTag("room-$DM").assertDoesNotExist()
                ui.onNodeWithTag("room-$CHANNEL").assertExists()
                ui.onNodeWithTag("unread").performClick()
                ui.onNodeWithTag("room-$CHANNEL").assertDoesNotExist()
                ui.runOnIdle { fixture.receive(); controller.refresh() }
                ui.onNodeWithTag("room-$CHANNEL").performClick()
                choose("muted")
                ui.onNodeWithTag("home").performClick()
                ui.onNodeWithTag("room-$CHANNEL").assertDoesNotExist()
                ui.runOnIdle {
                    val self = controller.state.value.account!!
                    assertEquals(NotifyMode.MUTED, store.roomPreference(self, CHANNEL).mode)
                    assertNull(store.roomPreference(self.copy(userId = "U3"), CHANNEL).mode)
                    assertNull(store.roomPreference(self.copy(teamId = "T3"), CHANNEL).mode)
                }
            }
            restore()
            ActivityScenario.launch(MainActivity::class.java).use {
                ui.onNodeWithTag("room-$CHANNEL").assertDoesNotExist()
                ui.onNodeWithTag("archive").performClick()
                ui.onNodeWithTag("room-$DM").assertExists()
                ui.onNodeWithTag("room-$CHANNEL").performClick()
                choose("slack")
                ui.onNodeWithTag("archive-search").assertExists()
                ui.onNodeWithTag("back").performClick()
                ui.onNodeWithTag("room-$CHANNEL").assertExists()
                ui.onNodeWithTag("room-$DM").assertDoesNotExist()
                ui.runOnIdle { assertNull(store.roomPreference(controller.state.value.account!!, CHANNEL).mode) }
            }
        } finally {
            instrumentation.runOnMainSync { controller.logout() }
        }
    }

    @Test fun editWorkspaceStatusThenScheduleAndCancelAnAllDayPreset() {
        val controller = app.controller
        val store = SessionStore(app)
        check(controller.state.value.let { it.account == null && !it.checkingLogin } &&
            store.load() == null && store.scheduled() == null
        ) { "Use a clean debug installation for the offline journey" }
        val fixture = WorkspaceRpc()
        val writes = mutableListOf<JsonObject>()
        val rpc = Rpc { method, args ->
            when (method) {
                "team.prefs.get" -> Json.parseToJsonElement("""{"ok":true,"prefs":{
                    "uses_customized_custom_status_presets":true,
                    "custom_status_presets":[
                        [":team-cocoa:","Heiße Schokolade","Heiße Schokolade","30_minutes"],
                        [":christmas_tree:","Weihnachtsfeier","Weihnachtsfeier","all_day"],
                        [":ski:","Winterurlaub","Winterurlaub","no_expiration"]
                    ]
                }}""").jsonObject
                "users.profile.get", "users.profile.set" -> {
                    if (method == "users.profile.set") {
                        assertEquals(setOf("profile"), args.keys)
                        writes.add(Json.parseToJsonElement(args.getValue("profile")).jsonObject)
                    }
                    buildJsonObject { put("ok", true); put("profile", writes.lastOrNull() ?: buildJsonObject {}) }
                }
                else -> fixture.call(method, args)
            }
        }
        fun openEditor() {
            ui.onNodeWithTag("profile").performClick()
            ui.onNodeWithTag("edit-status").performScrollTo().performClick()
        }
        try {
            // Provision the real scheduling encryption key without connecting to Slack.
            store.save(Session("xoxc-localfixture", "T1", "d=fixture"))
            instrumentation.runOnMainSync { controller.restore(SlackClient(rpc)) }
            ActivityScenario.launch(MainActivity::class.java).use {
                openEditor()
                ui.waitUntil(10_000) { controller.state.value.statusPresets.size == 3 }
                for (fallback in listOf("calendar", "headphones", "sandwich", "house")) {
                    ui.onNodeWithTag("preset-$fallback").assertDoesNotExist()
                }
                ui.onNodeWithTag("workspace-preset-0").performScrollTo()
                    .assertTextContains("Heiße Schokolade").performClick()
                ui.onNodeWithTag("clear-after").performScrollTo().assertIsSelected()
                ui.onNodeWithTag("duration").performScrollTo().assertTextContains("30")
                ui.onNodeWithTag("duration-unit").assertTextContains(app.getString(R.string.status_minutes))
                val edited = "Heiße Schokolade mit dem Team"
                ui.onNodeWithTag("status-text").performScrollTo().assertTextContains("Heiße Schokolade")
                    .performTextReplacement(edited)
                val before = Instant.now().epochSecond
                ui.onNodeWithTag("save-status").assertIsEnabled().performClick()
                val saved = ui.runOnIdle {
                    val payload = writes.single()
                    assertEquals(edited, payload.getValue("status_text").jsonPrimitive.content)
                    assertEquals(":team-cocoa:", payload.getValue("status_emoji").jsonPrimitive.content)
                    val expiration = payload.getValue("status_expiration").jsonPrimitive.long
                    assertTrue(expiration - 1800 in before..Instant.now().epochSecond)
                    ProfileStatus(edited, ":team-cocoa:", expiration)
                }
                assertEquals(saved, controller.state.value.status)

                openEditor()
                ui.onNodeWithTag("clear-at").performScrollTo().assertIsSelected()
                ui.onNodeWithTag("workspace-preset-2").performScrollTo()
                    .assertTextContains("Winterurlaub").performClick()
                ui.onNodeWithTag("clear-never").performScrollTo().assertIsSelected()
                ui.onNodeWithTag("workspace-preset-1").performScrollTo()
                    .assertTextContains("Weihnachtsfeier").performClick()
                ui.onNodeWithTag("clear-all_day").performScrollTo().assertIsSelected()
                ui.onNodeWithTag("start-later").performScrollTo().performClick()
                val zone = ZoneId.systemDefault()
                val day = LocalDate.now(zone).plusDays(2)
                ui.onNodeWithTag("start-date").performScrollTo().performClick()
                ui.waitForIdle()
                onView(isAssignableFrom(DatePicker::class.java)).perform(object : ViewAction {
                    override fun getDescription() = "Select the future start date"
                    override fun getConstraints() = isAssignableFrom(DatePicker::class.java)
                    override fun perform(controller: UiController, view: View) {
                        (view as DatePicker).updateDate(day.year, day.monthValue - 1, day.dayOfMonth)
                        controller.loopMainThreadUntilIdle()
                    }
                })
                onView(withId(android.R.id.button1)).perform(click())
                ui.onNodeWithTag("save-status").assertIsEnabled().performClick()
                val scheduled = ui.runOnIdle { requireNotNull(controller.state.value.scheduled) }
                assertEquals(day, Instant.ofEpochSecond(scheduled.startsAt).atZone(zone).toLocalDate())
                val midnight = day.plusDays(1).atStartOfDay(zone).toEpochSecond()
                assertEquals(ProfileStatus("Weihnachtsfeier", ":christmas_tree:", midnight), scheduled.status)
                assertEquals(scheduled, store.scheduled())

                openEditor()
                ui.onNodeWithTag("cancel-scheduled").performScrollTo().performClick()
                ui.onNodeWithTag("cancel-scheduled").assertDoesNotExist()
                assertNull(store.scheduled())
                ui.runOnIdle {
                    assertNull(controller.state.value.scheduled)
                    assertEquals(saved, controller.state.value.status)
                    assertEquals(1, writes.size)
                }
            }
        } finally {
            instrumentation.runOnMainSync { controller.logout() }
        }
    }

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
                ui.onNodeWithTag("profile").performClick()
                ui.onNodeWithTag("profile-presence-auto").performScrollTo().assertIsSelected()
                ui.onNodeWithTag("profile-presence-active").assertIsNotSelected().performClick()
                ui.onNodeWithTag("active-timer").performClick()
                ui.onNodeWithTag("active-confirm").performClick()
                ui.waitUntil(10_000) { controller.state.value.keepActive && listener() != null }
                ui.onNodeWithTag("profile-presence-active").assertIsSelected()
                val deadline = requireNotNull(controller.state.value.activeUntil)
                assertEquals(deadline, SessionStore(app).activeUntil)
                ui.onNodeWithTag("profile-presence-away").performClick().assertIsSelected()
                ui.onNodeWithTag("profile-presence-auto").performClick().assertIsSelected()
                ui.waitUntil(10_000) { !controller.state.value.keepActive && listener() == null }
                assertNull(SessionStore(app).activeUntil)
                ui.runOnIdle { assertEquals(listOf("auto", "away", "auto"), fixture.changes) }
                ui.onNodeWithTag("dismiss-profile").performScrollTo().performClick()

                ui.onNodeWithTag("more").performClick()
                ui.onNodeWithTag("account").performClick()
                ui.onNodeWithText(app.getString(R.string.ws_availability)).assertDoesNotExist()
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
                ui.onNodeWithTag("logout").assertDoesNotExist()
                ui.onNodeWithTag("settings-profile").performScrollTo().performClick()
                ui.onNodeWithTag("logout").performScrollTo().performClick()
                ui.onNodeWithTag("confirm-logout").performClick()
                ui.onNodeWithTag("login").assertIsDisplayed()
                ui.runOnIdle { assertNull(controller.state.value.account) }
            }
        } finally {
            instrumentation.runOnMainSync {
                app.stopService(Intent(app, AlertService::class.java))
                if (controller.state.value.needsService) controller.stopBackground()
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
