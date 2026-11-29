package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * Deterministic tests for [CaptureDrainWatcher].
 *
 * The scheduler and the liveness probe are both injected, so every test drives the watcher by hand:
 * no sleep, no wall clock, no real thread. A failure here is a broken rule, never a slow machine.
 */
class CaptureDrainWatcherTest {

    /** Records what would have been posted and runs it only when the test says so. */
    private class FakeScheduler {
        private val queue = ArrayDeque<Pair<Long, Runnable>>()
        val delays = ArrayList<Long>()
        var accept = true

        fun schedule(delayMillis: Long, task: Runnable): Boolean {
            if (!accept) return false
            delays += delayMillis
            queue.addLast(delayMillis to task)
            return true
        }

        val size: Int
            get() = queue.size

        /** Runs the oldest scheduled probe and returns the delay it was scheduled with. */
        fun runNext(): Long {
            val (delay, task) = queue.removeFirst()
            task.run()
            return delay
        }
    }

    private class Harness {
        val scheduler = FakeScheduler()
        val unproven = ArrayList<String>()
        var alive = true
        var settled = 0

        val watcher = CaptureDrainWatcher(
            schedule = scheduler::schedule,
            isAlive = { alive },
            onUnproven = { unproven += it },
        )

        fun watch(label: String = "carrom-capture") {
            watcher.watch(label, Thread {}, { settled++ })
        }
    }

    @Test
    fun alreadyTerminatedThreadSettlesImmediately() {
        val h = Harness().apply { alive = false }

        h.watch()

        assertEquals("cleanup runs at once when the thread is already dead", 1, h.settled)
        assertEquals(0, h.watcher.pendingCount)
        assertEquals("nothing needs scheduling", 0, h.scheduler.size)
        assertTrue("a settled drain is never reported unproven", h.unproven.isEmpty())
    }

    @Test
    fun liveThreadIsNotSettledAndIsProbedAtTheShortCadence() {
        val h = Harness()

        h.watch()

        assertEquals("a live thread is never settled", 0, h.settled)
        assertEquals(1, h.watcher.pendingCount)
        assertEquals(listOf(50L), h.scheduler.delays)
        assertTrue("no report before the deadline", h.unproven.isEmpty())
    }

    @Test
    fun reportingDeadlineReportsOnceWithoutSettling() {
        val h = Harness()
        h.watch()

        // Ten probes: polls reaches REPORT_AFTER_POLLS on the tenth.
        var lastDelay = 0L
        repeat(CaptureDrainWatcher.REPORT_AFTER_POLLS) { lastDelay = h.scheduler.runNext() }

        assertEquals("reported exactly once", listOf("carrom-capture"), h.unproven)
        assertEquals(
            "a timeout must never settle the drain",
            0,
            h.settled,
        )
        assertEquals("still observed", 1, h.watcher.pendingCount)
        assertEquals(
            "observation continues at the slow cadence after the deadline",
            CaptureDrainWatcher.SLOW_PROBE_INTERVAL_MS,
            h.scheduler.delays.last(),
        )
        assertTrue("and it is still scheduled", h.scheduler.size > 0)
        assertEquals(
            "the deadline probe already runs at the slow cadence",
            CaptureDrainWatcher.SLOW_PROBE_INTERVAL_MS,
            lastDelay,
        )
    }

    @Test
    fun terminationAfterTheDeadlineStillSettles() {
        val h = Harness()
        h.watch()

        repeat(CaptureDrainWatcher.REPORT_AFTER_POLLS) { h.scheduler.runNext() }
        assertEquals(0, h.settled)

        h.alive = false
        val delay = h.scheduler.runNext()

        assertEquals("settles once the thread actually died", 1, h.settled)
        assertEquals(0, h.watcher.pendingCount)
        assertEquals(
            "it settled from the slow probe",
            CaptureDrainWatcher.SLOW_PROBE_INTERVAL_MS,
            delay,
        )
        assertEquals("and it is not re-reported", 1, h.unproven.size)
    }

    @Test
    fun schedulingFailureRetainsTheEntryAndRetrySettlesIt() {
        val h = Harness().apply { scheduler.accept = false }

        h.watch()

        assertEquals("a failed probe schedule proves nothing", 0, h.settled)
        assertEquals("the drain is retained instead of lost", 1, h.watcher.pendingCount)
        assertEquals(0, h.scheduler.size)

        h.alive = false
        val settledNow = h.watcher.retrySettlement()

        assertEquals("the retained drain can be settled later", 1, settledNow)
        assertEquals(1, h.settled)
        assertEquals(0, h.watcher.pendingCount)
    }

    @Test
    fun retryWithALiveThreadSettlesNothing() {
        val h = Harness()
        h.watch()

        val settledNow = h.watcher.retrySettlement()

        assertEquals(0, settledNow)
        assertEquals(0, h.settled)
        assertEquals(1, h.watcher.pendingCount)
    }

    @Test
    fun settlementIsExactlyOnceEvenWhenAProbeFiresAfterwards() {
        val h = Harness()
        h.watch()

        // Keep the probe that is already scheduled, then settle through the retry path.
        h.alive = false
        assertEquals(1, h.watcher.retrySettlement())
        assertEquals(1, h.settled)

        // The stale probe now runs: it must not settle twice, reschedule, or invent work.
        h.scheduler.runNext()

        assertEquals("cleanup runs at most once", 1, h.settled)
        assertEquals(0, h.watcher.pendingCount)
        assertEquals(0, h.watcher.retrySettlement())
        assertEquals(0, h.scheduler.size)
    }

    @Test
    fun aThrowingLivenessProbeIsTreatedAsAliveAndNeverAsSettlement() {
        var settled = 0
        val scheduler = FakeScheduler()
        val watcher = CaptureDrainWatcher(
            schedule = scheduler::schedule,
            isAlive = { throw IllegalStateException("probe failed") },
        )

        watcher.watch("carrom-capture", Thread {}, { settled++ })

        assertEquals("an unreadable state is not proof of termination", 0, settled)
        assertEquals(1, watcher.pendingCount)
    }

    @Test
    fun aThrowingUnprovenReporterDoesNotStopObservation() {
        val scheduler = FakeScheduler()
        var settled = 0
        var alive = true
        val watcher = CaptureDrainWatcher(
            schedule = scheduler::schedule,
            isAlive = { alive },
            onUnproven = { throw IllegalStateException("reporter bug") },
        )

        watcher.watch("carrom-capture", Thread {}, { settled++ })
        repeat(CaptureDrainWatcher.REPORT_AFTER_POLLS) { scheduler.runNext() }

        assertEquals("a broken reporter costs a log line, not the loop", 1, watcher.pendingCount)
        assertTrue("observation continues", scheduler.size > 0)

        alive = false
        scheduler.runNext()
        assertEquals(1, settled)
    }

}
