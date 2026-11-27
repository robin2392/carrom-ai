package com.robin.carromai.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the preview throttle: it must admit the first frame, then roughly [INTERVAL] apart,
 * and it must never get stuck when the platform timestamp jumps backwards (new session, recreated
 * surface, or a zero timestamp replaced by the monotonic fallback).
 */
class FrameThrottleTest {

    @Test
    fun firstFrameAlwaysEmits() {
        val throttle = FrameThrottle(INTERVAL)

        assertTrue(throttle.shouldEmit(0L))
        assertTrue("the gate should remember that it emitted", throttle.hasEmitted)
    }

    @Test
    fun frameInsideTheIntervalIsRejected() {
        val throttle = FrameThrottle(INTERVAL)
        throttle.shouldEmit(START)

        assertFalse(throttle.shouldEmit(START + INTERVAL - 1))
    }

    @Test
    fun frameExactlyOnTheIntervalEmits() {
        val throttle = FrameThrottle(INTERVAL)
        throttle.shouldEmit(START)

        assertTrue(throttle.shouldEmit(START + INTERVAL))
    }

    @Test
    fun frameAfterALongGapEmits() {
        val throttle = FrameThrottle(INTERVAL)
        throttle.shouldEmit(START)

        assertTrue(throttle.shouldEmit(START + 10 * INTERVAL))
    }

    @Test
    fun rejectionDoesNotMoveTheWindow() {
        val throttle = FrameThrottle(INTERVAL)
        throttle.shouldEmit(START)

        assertFalse(throttle.shouldEmit(START + INTERVAL / 2))
        // Still measured from the emitted frame, not from the rejected one.
        assertTrue(throttle.shouldEmit(START + INTERVAL - 1 + 1))
    }

    @Test
    fun consecutiveEmissionsAdvanceTheWindow() {
        val throttle = FrameThrottle(INTERVAL)

        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(INTERVAL))
        assertFalse(throttle.shouldEmit(INTERVAL + INTERVAL / 2))
        assertTrue(throttle.shouldEmit(2 * INTERVAL))
    }

    @Test
    fun backwardsTimestampEmitsAndRearms() {
        val throttle = FrameThrottle(INTERVAL)
        throttle.shouldEmit(10 * INTERVAL)

        // A new session or a surface that restarted its clock must not silence the preview.
        assertTrue(throttle.shouldEmit(0L))
        assertFalse(throttle.shouldEmit(INTERVAL - 1))
        assertTrue(throttle.shouldEmit(INTERVAL))
    }

    @Test
    fun zeroIntervalEmitsEveryFrame() {
        val throttle = FrameThrottle(0L)

        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(1L))
    }

    @Test
    fun negativeIntervalEmitsEveryFrame() {
        val throttle = FrameThrottle(-1L)

        assertTrue(throttle.shouldEmit(START))
        assertTrue(throttle.shouldEmit(START))
    }

    @Test
    fun invalidTimestampIsIgnored() {
        val throttle = FrameThrottle(INTERVAL)

        assertFalse("a negative timestamp is not a usable clock", throttle.shouldEmit(-1L))
        assertFalse(throttle.hasEmitted)
        assertTrue("the first valid frame must still emit", throttle.shouldEmit(0L))
    }

    @Test
    fun resetMakesTheNextFrameEmit() {
        val throttle = FrameThrottle(INTERVAL)
        throttle.shouldEmit(START)

        throttle.reset()

        assertFalse(throttle.hasEmitted)
        assertTrue(throttle.shouldEmit(START + 1))
    }

    private companion object {
        /** Two preview frames per second, the M2.2 budget. */
        const val INTERVAL = 500_000_000L
        const val START = 1_000_000_000L
    }
}
