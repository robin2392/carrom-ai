package com.robin.carromai.vision.model

import java.util.concurrent.atomic.AtomicLong

/**
 * Counters and timings for the analysis pipeline, readable from any thread.
 *
 * The point of M2.3.2 is to make the cost measurable before any detection exists: how many frames
 * were offered, how many actually reached the analysis stage, how many were dropped and why, and
 * how long conversion and resampling took. Timings are nanoseconds from `System.nanoTime()`, which
 * is monotonic and unaffected by wall-clock changes.
 *
 * Queue drop counts are *passed in* at snapshot time rather than mirrored here, so a dropped frame
 * is counted exactly once even though the queue and the engine both observe it.
 */
internal class AnalysisMetrics {

    private val offered = AtomicLong()
    private val analysed = AtomicLong()
    private val droppedNoBuffer = AtomicLong()
    private val droppedInactive = AtomicLong()
    private val failures = AtomicLong()

    private val convertTotalNanos = AtomicLong()
    private val resampleTotalNanos = AtomicLong()
    private val convertLastNanos = AtomicLong()
    private val resampleLastNanos = AtomicLong()
    private val resampleMaxNanos = AtomicLong()

    @Volatile
    private var lastFailure: String? = null

    /** A frame was handed to the engine (whether or not it is later dropped). */
    fun onOffered() {
        offered.incrementAndGet()
    }

    /** The pool had no free buffer: the frame was dropped rather than waiting. */
    fun onDroppedNoBuffer() {
        droppedNoBuffer.incrementAndGet()
    }

    /** The frame reached the analysis thread after analysis had been stopped. */
    fun onDroppedInactive() {
        droppedInactive.incrementAndGet()
    }

    /** A frame failed conversion or resampling; analysis continues with the next one. */
    fun onFailure(reason: String) {
        failures.incrementAndGet()
        lastFailure = reason
    }

    /** A frame completed analysis; [convertNanos] and [resampleNanos] are its stage costs. */
    fun onAnalysed(convertNanos: Long, resampleNanos: Long) {
        analysed.incrementAndGet()
        convertTotalNanos.addAndGet(convertNanos)
        resampleTotalNanos.addAndGet(resampleNanos)
        convertLastNanos.set(convertNanos)
        resampleLastNanos.set(resampleNanos)
        resampleMaxNanos.accumulateAndGet(resampleNanos, ::maxOf)
    }

    /**
     * @param droppedReplaced frames displaced from the single queue slot by a newer frame.
     * @param droppedStale frames rejected because their session is no longer current.
     */
    fun snapshot(droppedReplaced: Long = 0L, droppedStale: Long = 0L): Snapshot {
        val completed = analysed.get()
        return Snapshot(
            offered = offered.get(),
            analysed = completed,
            droppedReplaced = droppedReplaced,
            droppedStale = droppedStale,
            droppedNoBuffer = droppedNoBuffer.get(),
            droppedInactive = droppedInactive.get(),
            failures = failures.get(),
            lastConvertNanos = convertLastNanos.get(),
            lastResampleNanos = resampleLastNanos.get(),
            avgConvertNanos = if (completed == 0L) 0L else convertTotalNanos.get() / completed,
            avgResampleNanos = if (completed == 0L) 0L else resampleTotalNanos.get() / completed,
            maxResampleNanos = resampleMaxNanos.get(),
            lastFailure = lastFailure,
        )
    }

    /** Immutable view of the counters, safe to log or hand to a diagnostic screen. */
    data class Snapshot(
        val offered: Long,
        val analysed: Long,
        val droppedReplaced: Long,
        val droppedStale: Long,
        val droppedNoBuffer: Long,
        val droppedInactive: Long,
        val failures: Long,
        val lastConvertNanos: Long,
        val lastResampleNanos: Long,
        val avgConvertNanos: Long,
        val avgResampleNanos: Long,
        val maxResampleNanos: Long,
        val lastFailure: String?,
    ) {
        val droppedTotal: Long
            get() = droppedReplaced + droppedStale + droppedNoBuffer + droppedInactive + failures

        /** One line for Logcat; micros keep the numbers readable at these magnitudes. */
        fun describe(): String = buildString {
            append("offered=$offered analysed=$analysed")
            append(" dropped[replaced=$droppedReplaced stale=$droppedStale")
            append(" noBuffer=$droppedNoBuffer inactive=$droppedInactive failures=$failures]")
            append(" convert avg=${avgConvertNanos / 1_000}us last=${lastConvertNanos / 1_000}us")
            append(" resample avg=${avgResampleNanos / 1_000}us last=${lastResampleNanos / 1_000}us")
            append(" max=${maxResampleNanos / 1_000}us")
            lastFailure?.let { append(" lastFailure=$it") }
        }
    }
}
