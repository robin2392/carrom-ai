package com.robin.carromai.vision.opencv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The measurement half of the milestone: one count per frame, stage averages that ignore frames that
 * never reached a stage, and a rate derived from the frames that actually completed.
 */
class OpenCvMetricsTest {

    private fun OpenCvMetrics.process(
        convert: Long = 10,
        resize: Long = 20,
        blur: Long = 30,
        canny: Long = 40,
        total: Long = 100,
        at: Long = 1_000,
    ) = onProcessed(convert, resize, blur, canny, total, at)

    @Test
    fun `nothing is reported before a frame is processed`() {
        val metrics = OpenCvMetrics()

        assertEquals(0, metrics.processedCount)
        assertEquals(0.0, metrics.framesPerSecond(), 0.0)
        assertTrue(metrics.summary().contains("processed=0"))
    }

    @Test
    fun `every completed frame contributes one count and its stage timings`() {
        val metrics = OpenCvMetrics()

        metrics.process(total = 100, at = 1_000)
        metrics.process(total = 300, at = 2_000)

        assertEquals(2, metrics.processedCount)
        val summary = metrics.summary()
        assertTrue(summary.contains("processed=2"))
        assertTrue("the worst frame must be reported", summary.contains("max="))
        assertTrue(summary.contains("fps="))
    }

    @Test
    fun `the rate is frames over the completed span`() {
        val metrics = OpenCvMetrics()

        // Three frames one second apart: two intervals, so 1.5 frames per second.
        metrics.process(at = 1_000_000_000)
        metrics.process(at = 2_000_000_000)
        metrics.process(at = 3_000_000_000)

        assertEquals(1.5, metrics.framesPerSecond(), 0.01)
        assertTrue(metrics.summary().contains("fps=1.50"))
    }

    @Test
    fun `failures are counted separately from successes`() {
        val metrics = OpenCvMetrics()

        metrics.process()
        metrics.onFailure("cvtColor failed")
        metrics.onUnavailable()
        metrics.onInvalid("wrong stride")

        assertEquals(1, metrics.processedCount)
        assertEquals(1, metrics.failedCount)
        assertEquals(1, metrics.unavailableCount)
        assertEquals(1, metrics.invalidCount)
        assertEquals("wrong stride", metrics.lastFailureReason)
        assertTrue(metrics.summary().contains("failed=1"))
    }

    @Test
    fun `a frame that failed does not dilute the stage averages`() {
        val metrics = OpenCvMetrics()

        metrics.process(convert = 100, at = 1_000)
        metrics.onFailure("boom")
        metrics.process(convert = 100, at = 2_000)

        // 2 frames at 100 ns each, not 3 frames: the failure contributed no timings.
        assertTrue(metrics.summary().contains("avg[convert=0.00ms"))
        assertEquals(2, metrics.processedCount)
    }

    @Test
    fun `the latest frame statistics are reported on the periodic line`() {
        val metrics = OpenCvMetrics()

        assertTrue(
            "before any frame the parity probe has not run",
            metrics.summary().contains("delta=-1"),
        )

        metrics.process()
        metrics.onStats(edgeRatio = 0.0125, deltaVsSampler = 3)

        val summary = metrics.summary()
        assertTrue(summary.contains("delta=3"))
        assertTrue("the edge share is reported as a percentage", summary.contains("edge=1.25%"))
    }

    @Test
    fun `logging is keyed on every n-th frame only`() {
        val metrics = OpenCvMetrics()

        assertFalse(metrics.shouldLog(0, 30))
        assertFalse(metrics.shouldLog(1, 30))
        assertTrue(metrics.shouldLog(30, 30))
        assertTrue(metrics.shouldLog(60, 30))
        assertFalse("a zero cadence never logs", metrics.shouldLog(30, 0))
    }
}
