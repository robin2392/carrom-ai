package com.robin.carromai.vision.opencv

import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Counters and stage timings for the OpenCV path, readable from any thread.
 *
 * The purpose is the same as `AnalysisMetrics`': make the cost visible before anything is optimised.
 * A frame contributes exactly one success or one failure, and stage timings are only accumulated for
 * frames that got that far - a failed frame must not drag the averages towards zero.
 *
 * Periodic logging is the caller's job ([shouldLog]); counts only, never per frame.
 *
 * Plain Kotlin, JVM-tested (`OpenCvMetricsTest`).
 */
internal class OpenCvMetrics {

    private val processed = AtomicLong()
    private val failed = AtomicLong()
    private val unavailable = AtomicLong()
    private val invalid = AtomicLong()

    private val convertTotal = AtomicLong()
    private val resizeTotal = AtomicLong()
    private val blurTotal = AtomicLong()
    private val cannyTotal = AtomicLong()
    private val totalTotal = AtomicLong()
    private val totalMax = AtomicLong()

    private val firstNanos = AtomicLong()
    private val lastNanos = AtomicLong()

    private val boardTotalNanos = AtomicLong()
    private val boardMaxNanos = AtomicLong()
    private val boardAccepted = AtomicLong()
    private val boardRejected = AtomicLong()

    @Volatile
    private var lastBoardState: String = "none"

    @Volatile
    private var lastBoardConfidence: Double = 0.0

    @Volatile
    private var lastBoardNanos: Long = 0L

    private val objectTotalNanos = AtomicLong()
    private val objectMaxNanos = AtomicLong()
    private val objectFrames = AtomicLong()
    private val objectCountTotal = AtomicLong()

    @Volatile
    private var lastObjectState: String = "none"

    @Volatile
    private var lastObjectCount: Int = 0

    @Volatile
    private var lastObjectConfidence: Double = 0.0

    /** Frames the object stage produced a result for. */
    val objectFramesCount: Long
        get() = objectFrames.get()

    /** Sum of detected objects over those frames, for the average pieces-per-board. */
    val objectCountSum: Long
        get() = objectCountTotal.get()

    /** Detection attempts that produced a board. */
    val boardAcceptedCount: Long
        get() = boardAccepted.get()

    /** Detection attempts that found nothing usable. */
    val boardRejectedCount: Long
        get() = boardRejected.get()

    // Image statistics of the most recent frame. Kept as the last values, not averages: the delta
    // against the reference luma is a correctness signal (a wrap or stride fault changes it
    // abruptly), so the newest frame is the interesting one.
    @Volatile
    private var lastEdgeRatio: Double = 0.0

    @Volatile
    private var lastDeltaVsSampler: Int = -1

    @Volatile
    private var lastFailure: String? = null

    /** Frames that went through the whole pipeline. */
    val processedCount: Long
        get() = processed.get()

    /** Frames that failed after validation, for any reason. */
    val failedCount: Long
        get() = failed.get()

    /** Frames dropped because OpenCV could not be loaded. */
    val unavailableCount: Long
        get() = unavailable.get()

    /** Frames rejected by [RgbaFrameValidation] before touching OpenCV. */
    val invalidCount: Long
        get() = invalid.get()

    val lastFailureReason: String?
        get() = lastFailure

    /** Frames processed per second over the whole session. */
    fun framesPerSecond(): Double {
        val first = firstNanos.get()
        val last = lastNanos.get()
        val done = processed.get()
        if (done == 0L || last <= first) return 0.0
        return done * 1_000_000_000.0 / (last - first)
    }

    /** Called once per successfully processed frame. */
    fun onProcessed(
        convertNanos: Long,
        resizeNanos: Long,
        blurNanos: Long,
        cannyNanos: Long,
        totalNanos: Long,
        atNanos: Long,
    ) {
        processed.incrementAndGet()
        convertTotal.addAndGet(convertNanos)
        resizeTotal.addAndGet(resizeNanos)
        blurTotal.addAndGet(blurNanos)
        cannyTotal.addAndGet(cannyNanos)
        totalTotal.addAndGet(totalNanos)
        totalMax.accumulateAndGet(totalNanos, ::maxOf)

        lastNanos.set(atNanos)
        // First writer wins, so the rate is measured from the first frame that completed.
        if (firstNanos.compareAndSet(0L, atNanos)) lastNanos.set(atNanos)
    }

    /** Called once per frame that failed after validation. */
    fun onFailure(reason: String) {
        failed.incrementAndGet()
        lastFailure = reason
    }

    /** Called when a frame was skipped because OpenCV is not available. */
    fun onUnavailable() {
        unavailable.incrementAndGet()
    }

    /** Called when a frame was rejected before OpenCV saw it. */
    fun onInvalid(reason: String) {
        invalid.incrementAndGet()
        lastFailure = reason
    }

    /**
     * Records the statistics of one successfully processed frame, so the periodic line can report
     * them. Called before [summary]; the values are the latest frame's, not an average.
     */
    fun onStats(edgeRatio: Double, deltaVsSampler: Int) {
        lastEdgeRatio = edgeRatio
        lastDeltaVsSampler = deltaVsSampler
    }

    /**
     * Records one board detection attempt: its duration and whether it produced a board, plus the
     * temporal filter's verdict, so the periodic line can report the board without per-frame spam.
     */
    fun onBoard(nanos: Long, state: String, confidence: Double, success: Boolean) {
        boardTotalNanos.addAndGet(nanos)
        boardMaxNanos.accumulateAndGet(nanos, ::maxOf)
        if (success) boardAccepted.incrementAndGet() else boardRejected.incrementAndGet()
        lastBoardState = state
        lastBoardConfidence = confidence
        lastBoardNanos = nanos
    }

    /**
     * Records one object-detection frame: how long it took, what it found and how confident it was.
     * Kept separate from [onBoard] so board and object cost stay comparable across milestones.
     */
    fun onObjects(nanos: Long, state: String, count: Int, confidence: Double) {
        objectTotalNanos.addAndGet(nanos)
        objectMaxNanos.accumulateAndGet(nanos, ::maxOf)
        objectFrames.incrementAndGet()
        objectCountTotal.addAndGet(count.toLong())
        lastObjectState = state
        lastObjectCount = count
        lastObjectConfidence = confidence
    }

    /** True when this frame number should be logged; the caller keeps the counter. */
    fun shouldLog(count: Long, every: Int): Boolean =
        every > 0 && count > 0 && count % every == 0L

    /** One line for Logcat: counts, averages and the observed rate. */
    fun summary(): String {
        val done = processed.get()
        fun average(total: Long) = if (done == 0L) 0L else total / done

        return "opencv: processed=$done failed=${failed.get()} " +
            "unavailable=${unavailable.get()} invalid=${invalid.get()} " +
            "avg[convert=${millis(average(convertTotal.get()))} " +
            "resize=${millis(average(resizeTotal.get()))} " +
            "blur=${millis(average(blurTotal.get()))} " +
            "canny=${millis(average(cannyTotal.get()))} " +
            "total=${millis(average(totalTotal.get()))}] " +
            "max=${millis(totalMax.get())} " +
            String.format(Locale.ROOT, "fps=%.2f", framesPerSecond()) +
            String.format(Locale.ROOT, " delta=%d edge=%.2f%%", lastDeltaVsSampler, lastEdgeRatio * 100) +
            String.format(
                Locale.ROOT,
                " board[det=%d none=%d avg=%s max=%s last=%s state=%s conf=%.2f]",
                boardAccepted.get(),
                boardRejected.get(),
                millis(if (boardAccepted.get() + boardRejected.get() == 0L) {
                    0L
                } else {
                    boardTotalNanos.get() / (boardAccepted.get() + boardRejected.get())
                }),
                millis(boardMaxNanos.get()),
                millis(lastBoardNanos),
                lastBoardState,
                lastBoardConfidence,
            ) +
            String.format(
                Locale.ROOT,
                " objects[frames=%d avg=%s max=%s last=%d/%s conf=%.2f avgCount=%.1f]",
                objectFrames.get(),
                millis(if (objectFrames.get() == 0L) 0L else objectTotalNanos.get() / objectFrames.get()),
                millis(objectMaxNanos.get()),
                lastObjectCount,
                lastObjectState,
                lastObjectConfidence,
                if (objectFrames.get() == 0L) 0.0 else objectCountTotal.get().toDouble() / objectFrames.get(),
            ) +
            (lastFailure?.let { " lastFailure=$it" } ?: "")
    }

    private fun millis(nanos: Long): String =
        String.format(Locale.ROOT, "%.2fms", nanos / 1_000_000.0)
}
