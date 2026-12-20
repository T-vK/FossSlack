package io.github.tvk.fossslack

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PushWindowTest {
    private val hint = requireNotNull(PushHint.parse("C123", null))

    @Test fun immediateReadNeedsNoNetworkJob() = runTest {
        val events = mutableListOf<String>()
        val window = PushWindow(this, fetch = {
            assertEquals(listOf(hint), it)
            events += "fetch"
            true
        }, retry = { events += "retry" })
        window.deliver(hint) { events += "finish" }
        runCurrent()
        assertEquals(listOf("fetch", "finish"), events)
    }

    @Test fun releasesTheBroadcastEvenWhenHttpIsSlowToCancel() = runTest {
        val events = mutableListOf<String>()
        val window = PushWindow(this, fetch = {
            withContext(NonCancellable) { delay(25_000) }
            true
        }, retry = {
            assertEquals(hint, it)
            events += "retry"
        })
        window.deliver(hint) { events += "finish" }
        advanceTimeBy(5999)
        assertTrue(events.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("retry", "finish"), events)
        advanceUntilIdle()
        assertEquals(2, events.size)
    }

    @Test fun offlineFallbackAlwaysFinishesAndAllowsANewAttempt() = runTest {
        val retries = mutableListOf<PushHint?>()
        var attempts = 0
        var finished = 0
        val window = PushWindow(this, fetch = { ++attempts > 1 }, retry = {
            retries.add(it)
            error("scheduler unavailable")
        })
        window.deliver(null) { finished++ }
        runCurrent()
        window.deliver(hint) { finished++ }
        runCurrent()
        assertEquals(2, finished)
        assertEquals(2, attempts)
        assertEquals(listOf<PushHint?>(null), retries)
    }

    @Test fun deliveriesDuringTheReadShareASingleFollowUp() = runTest {
        val reads = mutableListOf<List<PushHint>>()
        val ready = CompletableDeferred<Unit>()
        var finished = 0
        val window = PushWindow(this, fetch = {
            reads.add(it)
            ready.await()
            true
        }, retry = { fail("unexpected retry") })
        window.deliver(null) { finished++ }
        runCurrent()
        repeat(3) { window.deliver(hint) { finished++ } }
        ready.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(emptyList(), listOf(hint)), reads)
        assertEquals(4, finished)
    }
}
