package io.github.tvk.fossslack

import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Public sender number (gcm_defaultSenderId), not an API key or an app identity.
internal const val SLACK_SENDER = "508767403424"

/** A hint can prioritize a joined room, never supply content or select another workspace. */
internal data class PushHint private constructor(val room: String, val thread: String?) {
    companion object {
        fun parse(room: String?, thread: String?): PushHint? {
            if (room == null || !room.matches(Regex("[CDG][A-Z0-9]{1,32}"))) return null
            return PushHint(room, thread?.takeIf { it.matches(Regex("[0-9]{1,14}([.][0-9]{1,9})?")) })
        }
    }
}

internal class PushRegistration(val token: String, val deviceId: String, val checkedAt: Long)

/** A single session, confined to Main. Only a received Slack test can suspend polling. */
internal class CloudPush(
    private val scope: CoroutineScope,
    private val team: String,
    private val api: SlackPushApi,
    private val available: () -> Boolean,
    private val register: suspend () -> String,
    private val workProfile: () -> Boolean?,
    private val save: (PushRegistration?) -> Unit,
    private val schedule: (Boolean) -> Unit,
    private val changed: (PushState) -> Unit,
    private val operations: Mutex = Mutex(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val nativeSession: Boolean = true,
) {
    var state = PushState.OFF
        private set
    private var current: PushRegistration? = null
    private var attempt: Job? = null
    private var ticket: String? = null
    private var manual: Job? = null
    private class Receipt(val id: String?, val echo: Boolean)
    private var tests: Channel<Receipt>? = null
    private var challenge: UUID? = null
    private var requestedAt = 0L

    private fun publish(next: PushState) {
        state = next
        changed(next)
    }

    /** Restore before the controller starts. A killed setup never counts as success. */
    fun restore(saved: PushRegistration?): PushState {
        if (saved == null) return PushState.OFF
        current = saved
        state = try {
            when {
                saved.checkedAt <= 0L -> PushState.FAILED
                !available() -> PushState.UNAVAILABLE
                else -> {
                    schedule(true)
                    PushState.VERIFIED
                }
            }
        } catch (_: Exception) { PushState.FAILED }
        if (state != PushState.VERIFIED) clearRegistration()
        return state
    }

    fun enable() {
        if (state.enabled) return
        // A web session cannot register a Slack push address. Avoid contacting Google.
        if (!nativeSession) {
            publish(PushState.SESSION_UNSUPPORTED)
            return
        }
        publish(PushState.TESTING)
        attempt = scope.launch { enroll() }
    }

    // Serialize registration and removal across sign-outs and quick re-enables.
    private suspend fun enroll() {
        var failure = PushState.UNAVAILABLE
        try {
            if (!available()) throw IllegalStateException()
            failure = PushState.REGISTRATION_FAILED
            val token = register()
            currentCoroutineContext().ensureActive()
            val old = current
            if (old?.token == token && state == PushState.VERIFIED) {
                val checked = PushRegistration(token, old.deviceId, clock())
                save(checked)
                current = checked
                return
            }
            if (old != null) {
                publish(PushState.TESTING)
                operations.withLock { remove(old) }
                currentCoroutineContext().ensureActive()
            }
            val pending = PushRegistration(token, UUID.randomUUID().toString(), 0)
            failure = PushState.FAILED
            save(pending)
            current = pending
            operations.withLock {
                failure = PushState.SLACK_REJECTED
                api.add(token, pending.deviceId, workProfile())
                currentCoroutineContext().ensureActive()
                verifyDelivery(token)
                failure = PushState.FAILED
                val verified = PushRegistration(token, pending.deviceId, clock())
                schedule(true)
                save(verified)
                current = verified
                publish(PushState.VERIFIED)
            }
        } catch (e: Exception) {
            // Cancellation from disable or account replacement owns its own cleanup.
            currentCoroutineContext().ensureActive()
            clearRegistration()
            val transient = e is SlackError && (e.code in setOf("offline", "ratelimited", "invalid_response") ||
                e.code.startsWith("http_5"))
            publish(when {
                e is TimeoutCancellationException -> PushState.TIMEOUT
                e is SlackError && e.code == "not_allowed_token_type" -> PushState.SESSION_UNSUPPORTED
                transient -> PushState.FAILED
                else -> failure
            })
        }
    }

    /** The receiver may race the HTTP response. Require the exact challenge or the issued test ID. */
    private suspend fun verifyDelivery(token: String) {
        val nonce = UUID.randomUUID()
        val inbox = Channel<Receipt>(capacity = 8)
        challenge = nonce
        tests = inbox
        requestedAt = clock()
        try {
            val expected = api.test(token, nonce)
            val receipt = withTimeout(20_000) {
                var value = inbox.receive()
                while (if (expected != null) value.id != expected else !value.echo) {
                    value = inbox.receive()
                }
                value
            }
            receipt.id?.let { api.acknowledge(it) }
            currentCoroutineContext().ensureActive()
        } finally {
            if (tests === inbox) {
                tests = null
                challenge = null
            }
            inbox.close()
        }
    }

    /** A ticket binds a user-initiated test to this installation and login only. */
    fun reserveTest(): String? {
        if (state != PushState.VERIFIED || current == null || ticket != null || attempt?.isActive == true) return null
        return UUID.randomUUID().toString().also { ticket = it }
    }

    fun cancelTest(id: String) {
        if (id != ticket) return
        ticket = null
        manual?.cancel()
        manual = null
    }

    // Testing a working registration must never suspend ordinary delivery or replace the address.
    suspend fun testDelivery(
        id: String, update: (DeliveryTest) -> Unit, notify: () -> Boolean,
    ) {
        val saved = current ?: return
        if (id != ticket || manual != null || state != PushState.VERIFIED) return
        manual = currentCoroutineContext().job
        try {
            update(DeliveryTest.COUNTDOWN)
            delay(10_000)
            if (!available()) {
                update(DeliveryTest.BLOCKED)
                return
            }
            update(DeliveryTest.WAITING)
            val success = withTimeoutOrNull(45_000) {
                operations.withLock {
                    verifyDelivery(saved.token)
                }
                true
            } == true
            currentCoroutineContext().ensureActive()
            if (id == ticket && current === saved) {
                update(when {
                    !success -> DeliveryTest.TIMEOUT
                    notify() -> DeliveryTest.RECEIVED
                    else -> DeliveryTest.BLOCKED
                })
            }
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                if (id == ticket) update(DeliveryTest.FAILED)
                throw e
            }
            if (id == ticket) update(if (e is TimeoutCancellationException) DeliveryTest.TIMEOUT else DeliveryTest.FAILED)
        } finally {
            if (id == ticket) {
                manual = null
                ticket = null
            }
        }
    }

    /** Invoked by the maintenance job. A changed token must pass a new delivery test. */
    suspend fun maintain() {
        val saved = current ?: return
        if (state != PushState.VERIFIED || attempt?.isActive == true || ticket != null) return
        if (available() && clock() - saved.checkedAt in 0 until 86_400_000L) return
        val refresh = scope.launch { enroll() }
        attempt = refresh
        refresh.join()
    }

    /** Return true only for a normal wake. Ignore everything in the payload except routing. */
    fun receive(
        sender: String?, workspace: String?, testId: String?, sentAt: Long?,
        isTest: Boolean = false, message: String? = null,
    ): Boolean {
        if (sender != SLACK_SENDER || workspace != team) return false
        if (testId == null && !isTest) return state == PushState.VERIFIED
        if ((state != PushState.TESTING && manual == null) || tests == null ||
            (sentAt != null && sentAt !in (requestedAt - 5_000)..(clock() + 60_000))
        ) return false
        // Slack can echo the requested message in a type=test delivery without
        // issuing a test_id. Only the exact random challenge proves this attempt.
        if (testId != null) {
            if (!testId.matches(Regex("[A-Za-z0-9._:/+=-]{1,256}"))) return false
        } else if (message == null || message != challenge?.toString()) return false
        tests?.trySend(Receipt(testId, message != null && message == challenge?.toString()))
        return false
    }

    private suspend fun remove(saved: PushRegistration) {
        try {
            api.remove(saved.token, saved.deviceId)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive() // best effort if offline or the session expired
        }
    }

    private fun clearRegistration() {
        ticket?.let(::cancelTest)
        tests = null
        challenge = null
        val saved = current
        current = null
        runCatching { save(null) }
        runCatching { schedule(false) }
        if (saved != null) scope.launch { operations.withLock { remove(saved) } }
    }

    fun disable() {
        if (state == PushState.OFF) return
        attempt?.cancel()
        clearRegistration()
        publish(PushState.OFF)
    }
}
