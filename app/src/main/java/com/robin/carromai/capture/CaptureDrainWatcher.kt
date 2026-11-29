package com.robin.carromai.capture

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches a thread whose cleanup could not be enqueued, and runs that cleanup only once the thread
 * is **proven** terminated.
 *
 * ### Why this type exists
 * `Handler.post()` returns `false` when a looper is quitting or already gone. That says nothing
 * about whether the thread is *currently inside* a callback: a capture thread stuck in
 * `handleImage`, or merely about to start one, also refuses new messages once `quitSafely()` has
 * been called. Running cleanup inline on the strength of a failed post therefore closes an
 * `ImageReader` and releases a `Surface` underneath a live frame callback.
 *
 * The only fact that proves the thread is done with its callback is `Thread.isAlive == false`:
 * `run()` has returned, so the looper has exited, so any message it was executing has completed.
 * This class polls that fact and never asserts anything else.
 *
 * ### The deadline is a reporting deadline, not a termination proof
 * At [REPORT_AFTER_POLLS] × [PROBE_INTERVAL_MS] the watcher logs the drain as unproven **once** and
 * keeps observing at a slower cadence. It never settles on a timeout, never frees anything, and
 * never waits: an unresolved drain simply stays retained, which is the correct representation of
 * "termination not proven".
 *
 * ### Ownership and retention
 * A pending entry holds the thread, its label and the cleanup lambda, so the `FrameReader`, its
 * `ImageReader` and its `Surface` stay reachable while the drain is unresolved - even though the
 * `FrameReader` itself has already been dropped by its owner. Entries are removed from [pending]
 * on settlement, so a settled drain retains nothing.
 *
 * If scheduling a probe fails, the entry stays in [pending] and [retrySettlement] can settle it
 * later. There is no cancellation path: settlement is CAS-guarded, so a probe that fires after the
 * entry was settled (by a successful `retrySettlement()`, for example) is inert.
 *
 * ### Threading
 * Probes run on whatever executor [schedule] uses; production posts them to a dedicated main-looper
 * `Handler` that no teardown step clears, because `CaptureSession` empties its own handler queue at
 * the end of teardown. [retrySettlement] may be called from any thread. All mutation of [pending]
 * is serialised by one lock, and settling is idempotent across threads.
 *
 * Plain Kotlin on purpose: the deadline, retention and settlement rules are unit-tested on the JVM
 * with an injected scheduler and an injected liveness probe.
 */
internal class CaptureDrainWatcher(
    /** Enqueues [task] after [delayMillis]; returns false when it could not be enqueued. */
    private val schedule: (delayMillis: Long, task: Runnable) -> Boolean,
    /** Termination probe. `true` means "still running", which is the safe default. */
    private val isAlive: (Thread) -> Boolean = { it.isAlive },
    /** Called exactly once per entry, on the reporting deadline, when termination is still unproven. */
    private val onUnproven: (String) -> Unit = {},
) {

    private class Entry(
        val label: String,
        val thread: Thread,
        val onTerminated: () -> Unit,
    ) {
        /** Guarantees the cleanup runs at most once, whichever thread gets there first. */
        val settled = AtomicBoolean(false)

        /** Probes performed so far; the deadline and the cadence are counted, never timed. */
        var polls = 0

        /** True once [onUnproven] has been delivered, so it is reported only once. */
        var reported = false
    }

    private val lock = Any()

    /** Unresolved drains. Held here so nothing they reference can be collected while pending. */
    private val pending = ArrayList<Entry>(2)

    /** Drains still waiting for proven termination. Diagnostics and tests. */
    val pendingCount: Int
        get() = synchronized(lock) { pending.size }

    /**
     * Starts observing [thread]. [onTerminated] runs at most once, on a thread of the scheduler's
     * choosing, and only after `isAlive(thread)` returned false.
     *
     * If the thread is already dead, the callback runs before this method returns.
     */
    fun watch(label: String, thread: Thread, onTerminated: () -> Unit) {
        val entry = Entry(label, thread, onTerminated)
        synchronized(lock) { pending += entry }
        probe(entry)
    }

    /**
     * Probes every pending drain once on the calling thread.
     *
     * This is the recovery path for an entry whose probe could not be scheduled: a later stop, or
     * any lifecycle transition, can call it and settle drains whose threads have since died.
     *
     * @return how many drains this call settled.
     */
    fun retrySettlement(): Int {
        val entries = synchronized(lock) { pending.toList() }

        var settled = 0
        for (entry in entries) {
            if (aliveOrAssumeAlive(entry)) continue
            settle(entry)
            settled++
        }
        return settled
    }

    private fun probe(entry: Entry) {
        if (entry.settled.get()) return

        if (!aliveOrAssumeAlive(entry)) {
            settle(entry)
            return
        }

        entry.polls++

        if (entry.polls >= REPORT_AFTER_POLLS && !entry.reported) {
            entry.reported = true
            try {
                onUnproven(entry.label)
            } catch (ignored: Exception) {
                // Diagnostics must not break the observation loop.
            }
        }

        val delay =
            if (entry.polls < REPORT_AFTER_POLLS) PROBE_INTERVAL_MS else SLOW_PROBE_INTERVAL_MS

        val next = Runnable { probe(entry) }
        val accepted = try {
            schedule(delay, next)
        } catch (e: Exception) {
            false
        }

        // Not accepted: the entry stays pending and retrySettlement() can still settle it. Losing
        // the probe must never be turned into a settlement.
        if (!accepted) entry.polls = maxOf(entry.polls, REPORT_AFTER_POLLS)
    }

    /** Settlement is exactly-once across threads, and removes the retention on the way out. */
    private fun settle(entry: Entry) {
        if (!entry.settled.compareAndSet(false, true)) return

        synchronized(lock) { pending.remove(entry) }

        try {
            entry.onTerminated()
        } catch (e: Exception) {
            // The cleanup itself is already guarded by its own runCatching; this is the last resort
            // so one broken cleanup cannot stop the remaining drains from settling. Errors escape.
        }
    }

    /** A probe that throws must not be mistaken for proof of death. */
    private fun aliveOrAssumeAlive(entry: Entry): Boolean =
        try {
            isAlive(entry.thread)
        } catch (e: Exception) {
            true
        }

    internal companion object {
        /** Short cadence while the drain is expected to finish quickly. */
        const val PROBE_INTERVAL_MS = 50L

        /** Ten short probes = the 500 ms reporting deadline. Not a termination proof. */
        const val REPORT_AFTER_POLLS = 10

        /** Cadence after the reporting deadline: keep observing, indefinitely. */
        const val SLOW_PROBE_INTERVAL_MS = 250L
    }
}
