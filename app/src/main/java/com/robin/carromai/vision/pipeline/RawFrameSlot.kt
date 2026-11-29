package com.robin.carromai.vision.pipeline

import com.robin.carromai.capture.PreviewSessionGate
import java.util.concurrent.atomic.AtomicLong

/**
 * Depth-1 newest-wins slot for frames the pipeline must be able to **give back**.
 *
 * ### Why this is not [FrameQueue]
 * `FrameQueue` is right for the preview: a stale frame is worthless, so `poll()` discards it and
 * moves on. That is exactly wrong for a pooled buffer. A `RgbaLease` stored in a `FrameQueue` and
 * discarded on the stale path is handed nowhere, so the pool loses a buffer permanently - once per
 * session change or rotation invalidation, and with a two-buffer pool the pipeline dies after two
 * such events.
 *
 * This slot keeps `FrameQueue`'s semantics (depth 1, newest wins, [PreviewSessionGate] staleness,
 * `replaced`/`droppedStale` counters) and changes one rule: **it never discards a frame**. Every
 * frame that leaves the slot leaves through a return value, so exactly one caller owns it and can
 * release it:
 *
 * | Transition | Returned by | Who releases |
 * | --- | --- | --- |
 * | displaced by a newer frame | [offer] | the offering (capture) thread |
 * | taken for analysis | [poll] | the drain's `finally` |
 * | taken while its session is stale | [poll] | the drain, after checking [isOpen] |
 * | cleared at shutdown | [clear] | the sink's `close()` |
 *
 * ### The stale contract, stated exactly
 * [poll] returns the frame whether or not its session is still open; a stale one is **counted** in
 * [droppedStale] and then handed to the caller, because only the caller knows how to free it. It is
 * therefore the caller's job to check [isOpen] before decoding - skipping the decode is what makes
 * it "dropped", releasing it is what keeps the pool whole. Returning `null` instead would have made
 * the lease unreachable.
 *
 * ### Concurrency
 * One lock, held only for the field swap - never while releasing, decoding or logging, matching
 * [FrameQueue] and `RgbaFramePool`. [offer] runs on the capture thread, [poll] on the vision thread,
 * [clear] on the service/main thread. The counters are atomics so a reading thread never takes the
 * lock.
 *
 * Plain Kotlin, so every ownership rule is unit-tested on the JVM without a lease, a looper or a
 * service.
 */
internal class RawFrameSlot<T : SessionTagged>(
    private val gate: PreviewSessionGate = PreviewSessionGate(),
) {

    private val lock = Any()

    /** The newest frame; at most one, which is what makes the ownership rules provable. */
    private var slot: T? = null

    private val replacedCount = AtomicLong()
    private val droppedStaleCount = AtomicLong()

    /** Frames displaced from the slot by a newer frame. */
    val replaced: Long
        get() = replacedCount.get()

    /** Frames handed to [poll] after their session had already ended. */
    val droppedStale: Long
        get() = droppedStaleCount.get()

    /** True while a frame is waiting. Diagnostics and tests; not a reservation. */
    val isOccupied: Boolean
        get() = synchronized(lock) { slot != null }

    /** Starts a new session and returns its token; the previous token stops being valid. */
    fun open(): Long = gate.open()

    /** Retires [session] if it is still current. @return true when it was. */
    fun close(session: Long): Boolean = gate.close(session)

    /** True while [session] may still be analysed. */
    fun isOpen(session: Long): Boolean = gate.isOpen(session)

    /**
     * Offers a frame, keeping only the newest.
     *
     * @return the displaced frame, which the caller must release; null when the slot was empty.
     */
    fun offer(frame: T): T? {
        val displaced: T?
        synchronized(lock) {
            displaced = slot
            slot = frame
        }
        if (displaced != null) replacedCount.incrementAndGet()
        return displaced
    }

    /**
     * Takes the waiting frame, or null when the slot is empty.
     *
     * A stale frame is still returned - the lease inside it must be released, and only the caller
     * can do that - and is counted in [droppedStale]. Check [isOpen] on the returned frame's session
     * and skip the decode when it is false.
     */
    fun poll(): T? {
        val frame: T?
        synchronized(lock) {
            frame = slot
            slot = null
        }
        frame ?: return null

        if (!gate.isOpen(frame.session)) droppedStaleCount.incrementAndGet()
        return frame
    }

    /** Discards the waiting frame, returning it so the caller can release what it holds. */
    fun clear(): T? {
        val pending: T?
        synchronized(lock) {
            pending = slot
            slot = null
        }
        return pending
    }
}
