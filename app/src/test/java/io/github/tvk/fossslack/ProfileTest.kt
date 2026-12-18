package io.github.tvk.fossslack

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTest {
    @Test fun ownStatusReadWriteAndClearOnlySendStatusFields() = runTest {
        val writes = mutableListOf<JsonObject>()
        val profile = SlackClient(Rpc { method, args ->
            when (method) {
                "users.profile.get" -> {
                    assertTrue(args.isEmpty())
                    Json.parseToJsonElement(
                        """{"profile":{"status_text":"Planning","status_emoji":":memo:","status_expiration":"2000000000"}}"""
                    ).jsonObject
                }
                "users.profile.set" -> {
                    assertEquals(setOf("profile"), args.keys)
                    val data = Json.parseToJsonElement(args.getValue("profile")).jsonObject
                    writes.add(data)
                    buildJsonObject { put("profile", data) }
                }
                else -> error("Unexpected API method $method")
            }
        }).profile
        assertEquals(ProfileStatus("Planning", ":memo:", 2_000_000_000), profile.get())
        val update = ProfileStatus("Read \"A & B\" 📝", ":+1::skin-tone-4:", 2_000_001_000)
        assertEquals(update, profile.set(update))
        assertEquals(ProfileStatus(), profile.set(ProfileStatus()))
        assertEquals(
            buildJsonObject {
                put("status_text", update.text)
                put("status_emoji", update.emoji)
                put("status_expiration", update.expiresAt)
            }, writes.first(),
        )
        assertEquals(
            Json.parseToJsonElement("""{"status_text":"","status_emoji":"","status_expiration":0}"""),
            writes.last(),
        )
        assertEquals(2, writes.size)
    }

    @Test fun validatesUnicodeCodePointsAndShortcodesBeforeSendingAndRejectsBadReplies() = runTest {
        var requests = 0
        val profile = Profile(Rpc { _, args ->
            requests++
            buildJsonObject { args["profile"]?.let { put("profile", Json.parseToJsonElement(it)) } }
        })
        val limit = ProfileStatus("🌱".repeat(100), ":custom-workspace_42:")
        assertEquals(limit, profile.set(limit))
        for (invalid in listOf(
            limit.copy(text = limit.text + "x"),
            limit.copy(emoji = "missing-colons"),
            limit.copy(emoji = ":wave::skin-tone-7:"),
            limit.copy(emoji = ":a: :b:"),
        )) {
            val failure = runCatching { profile.set(invalid) }.exceptionOrNull()
            assertEquals("invalid_status", (failure as? SlackError)?.code)
        }
        assertEquals(1, requests)
        val missing = runCatching { profile.get() }.exceptionOrNull()
        assertEquals("invalid_response", (missing as? SlackError)?.code)
    }

    private class Fixture(scope: TestScope) : StatusSchedule {
        var now = 2_000_000_000L
        var pending: ScheduledStatus? = null
        var current = ProfileStatus("Reading", ":books:")
        var failure: String? = null
        val writes = mutableListOf<ProfileStatus>()
        override fun read() = pending
        override fun replace(value: ScheduledStatus?) { pending = value }

        private val rpc = Rpc { method, args ->
            when (method) {
                "users.profile.get" -> Unit
                "users.profile.set" -> {
                    val value = Json.parseToJsonElement(args.getValue("profile")).jsonObject.toStatus()
                    writes.add(value)
                    failure?.let { throw SlackError(it) }
                    current = value
                }
                else -> error("Unexpected API method $method")
            }
            buildJsonObject { put("profile", current.payload()) }
        }
        private val client = object : Slack by SlackClient(rpc) {
            override suspend fun account() = Account("Fixture", "T1", "Lin", "U1")
            override suspend fun inbox(forcePresence: Boolean) = Inbox(emptyList(), Presence.AUTO, false)
        }
        val controller = Controller(
            scope.backgroundScope, post = { _, _ -> }, clear = { pending = null },
            rememberAlerts = {}, clearAlert = {}, clock = { now * 1000L }, schedule = this,
        ).apply { restore(client) }
        val screen get() = controller.state.value
    }

    @Test fun immediateStatusReflectsSlackAndClearResetsExpiration() = runTest {
        val f = Fixture(this)
        runCurrent()
        f.controller.loadStatus()
        runCurrent()
        assertEquals(f.current, f.screen.status)
        val changed = ProfileStatus("Focus", ":dart:", f.now + 1800)
        f.controller.saveStatus(changed, 0)
        runCurrent()
        assertEquals(changed, f.screen.status)
        assertFalse(f.screen.savingStatus)
        assertNull(f.pending)
        f.controller.saveStatus(ProfileStatus(), 0)
        runCurrent()
        assertEquals(listOf(changed, ProfileStatus()), f.writes)
        assertEquals(ProfileStatus(), f.screen.status)
    }

    @Test fun futureStatusCanBeReplacedAndCancelledWithoutChangingSlack() = runTest {
        val f = Fixture(this)
        runCurrent()
        val future = ProfileStatus("Lunch", ":sandwich:", f.now + 7200)
        f.controller.saveStatus(future, f.now + 3600)
        runCurrent()
        assertEquals(ScheduledStatus(future, f.now + 3600), f.pending)
        assertEquals(f.pending, f.screen.scheduled)
        f.controller.saveStatus(future.copy(text = "Late lunch"), f.now + 4500)
        runCurrent()
        assertEquals("Late lunch", f.pending?.status?.text)
        f.controller.cancelScheduledStatus()
        runCurrent()
        assertNull(f.screen.scheduled)
        assertNull(f.pending)
        f.now += 4600
        assertFalse(f.controller.deliverScheduledStatus())
        assertTrue(f.writes.isEmpty())
    }

    @Test fun dueChangeRetainsOriginalExpiryAndIsDeliveredOnlyOnceAfterOfflineRetry() = runTest {
        val f = Fixture(this)
        runCurrent()
        val future = ProfileStatus("In a meeting", ":calendar:", f.now + 3600)
        f.controller.saveStatus(future, f.now + 600)
        runCurrent()
        assertTrue(f.writes.isEmpty())
        f.now += 605
        f.failure = "offline"
        assertTrue(f.controller.deliverScheduledStatus())
        assertEquals(future, f.pending?.status)
        f.failure = null
        f.now += 120
        assertFalse(f.controller.deliverScheduledStatus())
        assertEquals(future, f.screen.status)
        assertNull(f.pending)
        assertNull(f.screen.scheduled)
        assertFalse(f.controller.deliverScheduledStatus())
        assertEquals(listOf(future, future), f.writes)
    }

    @Test fun expiredChangeIsDiscardedWithoutAProfileWrite() = runTest {
        val f = Fixture(this)
        runCurrent()
        val future = ProfileStatus("Commuting", ":train:", f.now + 1200)
        f.controller.saveStatus(future, f.now + 600)
        runCurrent()
        assertNotNull(f.pending)
        f.now += 1201
        assertFalse(f.controller.deliverScheduledStatus())
        assertNull(f.pending)
        assertNull(f.screen.scheduled)
        assertTrue(f.writes.isEmpty())
    }

    @Test fun foregroundTimerStartsAtTheRequestedSecondThenExpiresWithoutAClearRequest() = runTest {
        val f = Fixture(this)
        f.controller.foreground(true)
        runCurrent()
        val future = ProfileStatus("Break", ":coffee:", f.now + 12)
        f.controller.saveStatus(future, f.now + 10)
        runCurrent()
        advanceTimeBy(10_000)
        assertTrue(f.writes.isEmpty())
        f.now += 10
        runCurrent()
        assertEquals(future, f.screen.status)
        assertNull(f.pending)
        advanceTimeBy(2_000)
        f.now += 2
        runCurrent()
        assertEquals(ProfileStatus(), f.screen.status)
        assertEquals(listOf(future), f.writes)
    }

    @Test fun invalidEndDoesNotReplaceExistingChangeAndPermanentFailureDoesNotLoop() = runTest {
        val f = Fixture(this)
        runCurrent()
        val future = ProfileStatus("Reviewing", ":eyes:")
        f.controller.saveStatus(future, f.now + 300)
        runCurrent()
        f.controller.saveStatus(future.copy(expiresAt = f.now + 500), f.now + 500)
        runCurrent()
        assertNotNull(f.screen.error)
        assertFalse(f.screen.savingStatus)
        assertEquals(ScheduledStatus(future, f.now + 300), f.pending)
        f.failure = "no_permission"
        f.now += 300
        assertFalse(f.controller.deliverScheduledStatus())
        assertNull(f.pending)
        assertEquals(listOf(future), f.writes)
    }
}
