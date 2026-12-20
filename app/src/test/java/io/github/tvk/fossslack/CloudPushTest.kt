package io.github.tvk.fossslack

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CloudPushTest {
    /** Exercise the real enrollment state machine and API without a device or Slack connection. */
    private class Fixture(private val time: TestScope, nativeSession: Boolean = true) : Rpc {
        val now get() = 1_800_000_000_000L + time.testScheduler.currentTime
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val methods get() = calls.map { it.first }
        val events = mutableListOf<PushState>()
        var saved: PushRegistration? = null
        var scheduled = false
        var supported = true
        var address = "fixture-A"
        var registrations = 0
        var expected: String? = "probe"
        var beforeResponse: suspend (String) -> Unit = {}

        val push = CloudPush(
            scope = time, team = "T1", api = SlackPushApi(this),
            available = { supported },
            register = { registrations++; address.ifEmpty { error("Registration failed") } },
            workProfile = { true },
            save = { saved = it },
            schedule = { scheduled = it },
            changed = { events += it },
            clock = { now },
            nativeSession = nativeSession,
        )

        override suspend fun call(method: String, args: Map<String, String>): JsonObject {
            calls += method to args
            beforeResponse(method)
            return buildJsonObject {
                put("ok", true)
                if (method == "push.test") expected?.let { put("test_id", it) }
            }
        }

        fun receive(
            test: String? = null,
            team: String? = "T1",
            sender: String? = SLACK_SENDER,
            sentAt: Long? = now,
        ) = push.receive(sender, team, test, sentAt)

        fun start() {
            push.enable()
            time.runCurrent()
        }

        fun assertInactive(state: PushState) {
            assertEquals(state, push.state)
            assertFalse(scheduled)
            assertNull(saved)
            assertFalse(receive())
            assertTrue(Screen(push = push.state, alerts = true).backgroundPolling)
        }
    }

    @Test fun privateTestWaitsTenSecondsAndOnlyTheFreshMatchingPushProducesOneNotification() = runTest {
        val f = Fixture(this)
        assertNull(f.push.reserveTest())
        f.start()
        f.receive("probe")
        runCurrent()
        val registration = f.saved
        val ticket = requireNotNull(f.push.reserveTest())
        assertNull(f.push.reserveTest())
        val updates = mutableListOf<DeliveryTest>()
        var notifications = 0
        f.expected = null
        launch { f.push.testDelivery(ticket, { updates += it }) { notifications++; true } }
        advanceTimeBy(9_999)
        assertEquals(1, f.methods.count { it == "push.test" })
        assertEquals(DeliveryTest.COUNTDOWN, updates.single())
        advanceTimeBy(1)
        runCurrent()
        assertTrue(f.receive())
        assertEquals(DeliveryTest.WAITING, updates.last())
        val nonce = f.calls.last().second.getValue("message")
        assertNotEquals(f.calls[1].second.getValue("message"), nonce)
        f.receive("stale-id")
        f.push.receive(SLACK_SENDER, "T1", null, f.now, true, "wrong")
        f.push.receive(SLACK_SENDER, "T2", null, f.now, true, nonce)
        runCurrent()
        assertEquals(0, notifications)
        repeat(2) { assertFalse(f.push.receive(SLACK_SENDER, "T1", null, f.now, true, nonce)) }
        runCurrent()
        assertEquals(1, notifications)
        assertEquals(DeliveryTest.RECEIVED, updates.last())
        assertSame(registration, f.saved)
        assertEquals(PushState.VERIFIED, f.push.state)
        assertEquals(listOf("push.add", "push.test", "push.ack", "push.test"), f.methods)
    }

    @Test fun interruptedServiceReleasesTicketAndReportsFailure() = runTest {
        val f = Fixture(this)
        f.start()
        f.receive("probe")
        runCurrent()
        var result = DeliveryTest.IDLE
        val ticket = requireNotNull(f.push.reserveTest())
        val service = launch { f.push.testDelivery(ticket, { result = it }) { false } }
        runCurrent()
        assertEquals(DeliveryTest.COUNTDOWN, result)
        service.cancel()
        runCurrent()
        assertEquals(DeliveryTest.FAILED, result)
        assertNotNull(f.push.reserveTest())
    }

    @Test fun noReceiptNeverShowsASuccessAndAnAccountSwitchCancelsTheTimer() = runTest {
        val f = Fixture(this)
        f.start()
        f.receive("probe")
        runCurrent()
        var result = DeliveryTest.IDLE
        fun begin() {
            val ticket = requireNotNull(f.push.reserveTest())
            launch { f.push.testDelivery(ticket, { result = it }) { fail("Unexpected notification"); true } }
            runCurrent()
        }
        begin()
        advanceTimeBy(30_001)
        assertEquals(DeliveryTest.TIMEOUT, result)
        assertEquals(PushState.VERIFIED, f.push.state)
        begin()
        f.push.disable()
        advanceTimeBy(31_000)
        assertEquals(2, f.methods.count { it == "push.test" })
        assertEquals(PushState.OFF, f.push.state)
    }

    @Test fun onlyAnAcknowledgedMatchingPushCanReplacePolling() = runTest {
        val f = Fixture(this)
        val ack = CompletableDeferred<Unit>()
        f.beforeResponse = { if (it == "push.ack") ack.await() }
        f.start()
        f.start()
        val pending = checkNotNull(f.saved)
        assertEquals(0L, pending.checkedAt)
        assertEquals(pending.deviceId, f.calls.first().second["device_id"])
        assertEquals("true", f.calls.first().second["is_work_profile"])
        assertFalse(f.receive())
        assertFalse(f.receive("wrong"))
        assertFalse(f.receive("probe", team = "T2"))
        assertFalse(f.receive("probe", sender = "not-slack"))
        assertFalse(f.receive("probe", sentAt = f.now - 5001))
        assertFalse(f.receive("probe", sentAt = f.now + 60001))
        runCurrent()
        assertEquals(listOf("push.add", "push.test"), f.methods)
        assertFalse(f.receive("probe"))
        runCurrent()
        assertEquals("push.ack" to mapOf("unique_id" to "probe"), f.calls.last())
        assertEquals(PushState.TESTING, f.push.state)
        assertTrue(Screen(push = f.push.state, alerts = true).backgroundPolling)
        assertFalse(f.scheduled)
        ack.complete(Unit)
        runCurrent()
        assertEquals(listOf(PushState.TESTING, PushState.VERIFIED), f.events)
        assertEquals(f.now, f.saved?.checkedAt)
        assertEquals(pending.deviceId, f.saved?.deviceId)
        assertTrue(f.scheduled)
        assertFalse(Screen(push = f.push.state, alerts = true).backgroundPolling)
        assertTrue(f.receive())
        assertFalse(f.receive(sender = null))
        assertFalse(f.receive(team = "T2"))
        assertFalse(f.receive("probe"))
        f.push.disable()
        runCurrent()
        f.assertInactive(PushState.OFF)
        assertEquals("push.remove", f.methods.last())
        assertEquals(pending.deviceId, f.calls.last().second["device_id"])
        assertEquals(pending.token, f.calls.last().second["push_token"])
    }

    @Test fun callbackRacingAnEmptyTestResponseWaitsForHttpSuccess() = runTest {
        val f = Fixture(this)
        f.expected = null
        val test = CompletableDeferred<Unit>()
        f.beforeResponse = {
            if (it == "push.test") {
                f.receive("bad id")
                f.receive("unrelated")
                f.push.receive(SLACK_SENDER, "T1", "early", f.now, true, f.calls.last().second.getValue("message"))
                test.await()
            }
        }
        f.start()
        assertEquals(PushState.TESTING, f.push.state)
        assertFalse(f.scheduled)
        test.complete(Unit)
        runCurrent()
        assertEquals(PushState.VERIFIED, f.push.state)
        assertEquals("push.ack" to mapOf("unique_id" to "early"), f.calls.last())
    }

    @Test fun targetedTestRequiresTheExactFreshEchoAndNeverWakesAsAMessage() = runTest {
        val f = Fixture(this)
        f.expected = null
        f.start()
        val challenge = f.calls.last().second.getValue("message")
        fun echo(message: String?, test: Boolean = true, team: String = "T1", sent: Long = f.now) =
            f.push.receive(SLACK_SENDER, team, null, sent, test, message)
        assertFalse(echo(null))
        assertFalse(echo("unrelated"))
        assertFalse(echo(challenge, test = false))
        assertFalse(echo(challenge, team = "T2"))
        assertFalse(echo(challenge, sent = f.now - 6_000))
        runCurrent()
        assertEquals(PushState.TESTING, f.push.state)
        f.push.disable()
        runCurrent()
        f.start()
        val fresh = f.calls.last().second.getValue("message")
        assertNotEquals(challenge, fresh)
        assertFalse(echo(challenge))
        runCurrent()
        assertEquals(PushState.TESTING, f.push.state)
        assertFalse(echo(fresh))
        runCurrent()
        assertEquals(PushState.VERIFIED, f.push.state)
        assertTrue(f.scheduled)
        assertFalse("push.ack" in f.methods)
        assertFalse(echo(fresh))
        assertTrue(f.receive())
    }

    @Test fun challengeEchoCannotReplaceAnExplicitRequiredTestId() = runTest {
        val f = Fixture(this)
        f.start()
        val challenge = f.calls.last().second.getValue("message")
        f.push.receive(SLACK_SENDER, "T1", null, f.now, true, challenge)
        runCurrent()
        assertEquals(PushState.TESTING, f.push.state)
        f.receive("probe")
        runCurrent()
        assertEquals(PushState.VERIFIED, f.push.state)
        assertEquals("push.ack", f.methods.last())
    }

    @Test fun noDeliveryTimesOutAndRemovesPendingRegistrationOnlyOnce() = runTest {
        val f = Fixture(this)
        f.expected = null
        f.start()
        advanceTimeBy(19_999)
        runCurrent()
        assertEquals(PushState.TESTING, f.push.state)
        advanceTimeBy(1)
        runCurrent()
        f.assertInactive(PushState.TIMEOUT)
        assertFalse(f.receive("too-late"))
        assertEquals(listOf("push.add", "push.test", "push.remove"), f.methods)
    }

    @Test fun browserLoginFallsBackWithoutContactingGoogleOrSlack() = runTest {
        val f = Fixture(this, nativeSession = false)
        f.start()
        f.assertInactive(PushState.SESSION_UNSUPPORTED)
        assertEquals(0, f.registrations)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun disconnectWarningsRequireAnOptInAndABackgroundSocket() {
        val live = Screen(alerts = true, realTime = true)
        assertFalse(live.needsDisconnectWarning)
        val optedIn = live.copy(warnOnDisconnect = true)
        assertTrue(optedIn.needsDisconnectWarning)
        assertFalse(optedIn.copy(connected = true).needsDisconnectWarning)
        assertFalse(optedIn.copy(realTime = false).needsDisconnectWarning)
        assertFalse(optedIn.copy(push = PushState.VERIFIED).needsDisconnectWarning)
        assertTrue(Screen(keepActive = true, warnOnDisconnect = true).needsDisconnectWarning)
    }

    @Test fun unavailableProviderAndRegistrationErrorNeverReachSlack() = runTest {
        val f = Fixture(this)
        f.supported = false
        f.start()
        f.assertInactive(PushState.UNAVAILABLE)
        assertEquals(0, f.registrations)
        f.supported = true
        f.address = ""
        f.start()
        f.assertInactive(PushState.REGISTRATION_FAILED)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun slackOrNetworkFailuresKeepPollingEvenIfAnEarlyTestArrived() = runTest {
        for (failed in listOf("push.add", "push.test", "push.ack")) {
            val f = Fixture(this)
            f.beforeResponse = {
                if (it == "push.test") f.receive("probe")
                if (it == failed) throw SlackError("invalid_auth")
            }
            f.start()
            f.assertInactive(PushState.SLACK_REJECTED)
            assertEquals("push.remove", f.methods.last())
            assertFalse(PushState.VERIFIED in f.events)
        }
        val offline = Fixture(this)
        offline.beforeResponse = { throw SlackError("offline") }
        offline.start()
        offline.assertInactive(PushState.FAILED)
    }

    @Test fun unsupportedWebSessionIsDifferentFromAProviderOrConnectivityFailure() = runTest {
        val f = Fixture(this)
        f.beforeResponse = { if (it == "push.add") throw SlackError("not_allowed_token_type") }
        f.start()
        f.assertInactive(PushState.SESSION_UNSUPPORTED)
        assertEquals(listOf("push.add", "push.remove"), f.methods)
    }

    @Test fun cancellationAndImmediateRetryCannotReuseTheOldCallback() = runTest {
        val f = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        f.beforeResponse = {
            if (it == "push.test") {
                f.receive("probe")
                gate.await()
            }
        }
        f.start()
        f.push.disable()
        f.assertInactive(PushState.OFF)
        f.beforeResponse = {}
        f.push.enable()
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("push.add", "push.test", "push.remove", "push.add", "push.test"), f.methods)
        assertEquals(PushState.TESTING, f.push.state)
        f.receive("probe")
        runCurrent()
        assertEquals(PushState.VERIFIED, f.push.state)
        assertEquals(1, f.methods.count { it == "push.ack" })
    }

    @Test fun interruptedOrUnsupportedRestoreNeverSuppressesPolling() = runTest {
        val interrupted = Fixture(this)
        interrupted.push.restore(PushRegistration("old", "device", 0))
        val unsupported = Fixture(this)
        unsupported.supported = false
        unsupported.push.restore(PushRegistration("old", "device", unsupported.now))
        runCurrent()
        interrupted.assertInactive(PushState.FAILED)
        unsupported.assertInactive(PushState.UNAVAILABLE)
        assertEquals(listOf("push.remove"), interrupted.methods)
        assertEquals(listOf("push.remove"), unsupported.methods)
    }

    @Test fun dailyRefreshReusesAnUnchangedAddressAndRetestsAReplacement() = runTest {
        val f = Fixture(this)
        val old = PushRegistration(f.address, "original", f.now)
        assertEquals(PushState.VERIFIED, f.push.restore(old))
        assertTrue(f.scheduled)
        advanceTimeBy(86_400_000L - 1)
        f.push.maintain()
        assertEquals(0, f.registrations)
        advanceTimeBy(1)
        f.push.maintain()
        assertEquals(1, f.registrations)
        assertEquals(f.now, f.saved?.checkedAt)
        assertEquals(old.deviceId, f.saved?.deviceId)
        assertTrue(f.calls.isEmpty())
        f.address = "fixture-B"
        advanceTimeBy(86_400_000L)
        val refresh = launch { f.push.maintain() }
        runCurrent()
        assertEquals(listOf("push.remove", "push.add", "push.test"), f.methods)
        assertEquals(old.token, f.calls.first().second["push_token"])
        assertEquals(f.address, f.calls[1].second["push_token"])
        assertEquals(PushState.TESTING, f.push.state)
        assertFalse(f.receive())
        assertEquals(0L, f.saved?.checkedAt)
        f.receive("probe")
        refresh.join()
        assertEquals(PushState.VERIFIED, f.push.state)
        assertEquals(f.address, f.saved?.token)
        assertEquals(f.now, f.saved?.checkedAt)
        assertEquals("push.ack", f.methods.last())
    }
}
