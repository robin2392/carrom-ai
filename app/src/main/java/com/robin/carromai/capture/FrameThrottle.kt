package com.robin.carromai.capture

/**
 * Time-based gate that decides whether a captured frame is worth converting.
 *
 * A display produces frames at 60-120 Hz, but the debug preview only needs a couple per second.
 * The reader therefore acquires **every** frame (a cheap `acquireLatestImage()` + `close()`, which
 * is also what keeps the producer from stalling) and asks this gate whether the expensive copy into
 * a `Bitmap` should happen.
 *
 * The gate is deliberately clock-agnostic: the caller passes a timestamp. In practice that is
 * `Image.timestamp` (a `CLOCK_MONOTONIC` value from the display pipeline) when it is positive, and
 * `SystemClock.elapsedRealtimeNanos()` otherwise - both monotonic, so mixing them per frame is
 * harmless.
 *
 * Rules, all covered by unit tests:
 * - `intervalNanos <= 0` emits everything (useful for analysis milestones).
 * - the first valid frame always emits, so the preview appears immediately.
 * - a frame closer than [intervalNanos] to the last emitted one is rejected.
 * - a backwards timestamp (clock reset, new session, surface recreated) emits and re-arms the gate
 *   instead of stalling it forever.
 * - an invalid (negative) timestamp is ignored and never emits.
 *
 * Not thread-safe by design: it is only ever touched from the capture thread.
 */
class FrameThrottle(val intervalNanos: Long) {

    private var lastEmittedNanos: Long = NONE

    /** True once a frame has been emitted, which makes [shouldEmit] a pure interval test. */
    val hasEmitted: Boolean
        get() = lastEmittedNanos != NONE

    /**
     * @param timestampNanos monotonically non-decreasing capture time in nanoseconds.
     * @return true when the caller should convert this frame.
     */
    fun shouldEmit(timestampNanos: Long): Boolean {
        if (timestampNanos < 0L) return false

        if (intervalNanos <= 0L) {
            lastEmittedNanos = timestampNanos
            return true
        }

        val previous = lastEmittedNanos
        if (previous == NONE || timestampNanos < previous) {
            // First frame, or the clock went backwards: emit and restart the interval from here.
            lastEmittedNanos = timestampNanos
            return true
        }

        if (timestampNanos - previous < intervalNanos) return false

        lastEmittedNanos = timestampNanos
        return true
    }

    /** Forgets the last emission, so the next frame emits regardless of timing. */
    fun reset() {
        lastEmittedNanos = NONE
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}
