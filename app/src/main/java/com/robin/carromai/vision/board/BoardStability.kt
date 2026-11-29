package com.robin.carromai.vision.board

import java.util.Locale

/** Where the board detector currently stands, for logs, the UI and downstream milestones. */
internal enum class BoardState {
    /** No board yet: nothing has been detected since the session started or since the last reset. */
    SEARCHING,

    /** A board has been found but shown too few consecutive times to be trusted. */
    UNSTABLE,

    /** The same board has been detected `stableFrames` times in a row. */
    STABLE,

    /** A previously detected board has disappeared; the remembered geometry was dropped. */
    LOST,
}

/**
 * The board as the app should present it: the current detection (if any), whether it is trustworthy,
 * and why not when it is not.
 *
 * [detection] is the **last accepted** detection even while the state is [BoardState.UNSTABLE] after
 * an outlier, so the overlay keeps showing the last believable board instead of flickering; [stable]
 * is the flag that says whether downstream code may act on it.
 */
internal data class BoardReport(
    val state: BoardState,
    val stable: Boolean,
    val confidence: Double,
    val reason: String?,
    val detection: BoardDetection?,
    val streak: Int,
    val accepted: Long,
    val rejected: Long,
) {

    val pockets: BoardPockets
        get() = detection?.pockets ?: BoardPockets()

    fun describe(): String = String.format(
        Locale.ROOT,
        "board state=%s stable=%s conf=%.2f streak=%d reason=%s",
        state,
        stable,
        confidence,
        streak,
        reason ?: "-",
    )

    companion object {
        val NONE = BoardReport(
            state = BoardState.SEARCHING,
            stable = false,
            confidence = 0.0,
            reason = null,
            detection = null,
            streak = 0,
            accepted = 0,
            rejected = 0,
        )
    }
}

/**
 * The light temporal filter that keeps one bad frame from being shown as a board.
 *
 * ### The three rules, and why each exists
 * 1. **Consistency before trust.** A detection is only [BoardReport.stable] after
 *    `params.stableFrames` consecutive detections of the same board. One frame - a pause screen, a
 *    flash, a menu overlay - can never become "the board".
 * 2. **No teleporting.** A new detection whose corners moved further than `params.maxCornerJump`
 *    (relative to the board diagonal) is an outlier: it is counted, the streak is broken, and the
 *    previous geometry is kept. Real boards move smoothly on screen; a 40 % corner jump in 500 ms is
 *    a different quad, not the same board.
 * 3. **A resolution change is not a board change.** A rotation changes the frame dimensions, which
 *    makes every remembered coordinate meaningless; the history is reset *before* the new frame is
 *    judged, so the first frame after a rotation cannot be compared with the last one before it.
 * 4. **A board that really moved is adopted.** Rule 2 alone deadlocks: once the remembered geometry
 *    is stale, every later frame looks like a jump, so the state could never recover. A jump is
 *    therefore kept as a *pending* candidate, and if the same new geometry comes back
 *    `params.stableFrames` times in a row it becomes the board. That is a genuine scene change (the
 *    game moved its board, a browser bar collapsed, a menu closed), not an outlier.
 * 5. **Structure gates trust.** Being in the same place is not enough: a detection also needs
 *    `params.minPocketsForStable` - the recognition evidence, since four corners only prove a
 *    quadrilateral - plus `params.minStableConfidence` and `params.minStableAreaFraction` before it
 *    may be reported as stable.
 *
 * Bounded and deterministic: a fixed-size history is not even needed - only the last accepted
 * detection, a streak counter and a miss counter are kept, so memory and cost are constant. No
 * threads, no timers, no polling: [update] is called once per detection attempt, on the vision
 * thread that produced it.
 *
 * Plain Kotlin, JVM-tested (`BoardStabilityTest`).
 */
internal class BoardStability(private val params: BoardParams = BoardParams()) {

    private var imageWidth: Int = 0
    private var imageHeight: Int = 0

    private var lastAccepted: BoardDetection? = null
    private var streak: Int = 0
    private var misses: Int = 0

    /** A geometry that disagreed with the remembered board and is being watched for a real move. */
    private var pending: BoardDetection? = null
    private var pendingStreak: Int = 0

    private var acceptedCount: Long = 0
    private var rejectedCount: Long = 0

    /** The last report handed out, so the UI can render state without a new frame. */
    var report: BoardReport = BoardReport.NONE
        private set

    /**
     * Feeds one detection attempt.
     *
     * @param detection the attempt's detection, or null when nothing was accepted.
     * @param width width of the detection image this attempt ran on.
     * @param height height of that image.
     */
    fun update(detection: BoardDetection?, width: Int, height: Int): BoardReport {
        if (width != imageWidth || height != imageHeight) {
            // A rotation or a different capture size: everything remembered is in the old frame.
            resetCounters()
            imageWidth = width
            imageHeight = height
        }

        if (detection == null) {
            misses++
            if (lastAccepted != null && misses >= params.failureResetFrames) {
                lastAccepted = null
                streak = 0
                rejectedCount++
                return publish(
                    state = BoardState.LOST,
                    confidence = 0.0,
                    reason = "board lost after $misses frames without a detection",
                    detection = null,
                )
            }
            return publish(
                state = if (lastAccepted != null) BoardState.UNSTABLE else BoardState.SEARCHING,
                confidence = lastAccepted?.confidence ?: 0.0,
                reason = "no board in this frame",
                detection = lastAccepted,
            )
        }

        val previous = lastAccepted
        if (previous != null) {
            val jump = QuadGeometry.cornerDeviation(previous.outer, detection.outer)
            if (jump > params.maxCornerJump) {
                // Watch the newcomer: a board that genuinely moved shows up again in the same place.
                val repeated = pending?.let {
                    QuadGeometry.cornerDeviation(it.outer, detection.outer) <= params.maxCornerJump
                } == true
                if (repeated) {
                    pendingStreak++
                } else {
                    pending = detection
                    pendingStreak = 1
                }

                if (pendingStreak < params.stableFrames) {
                    streak = 0
                    rejectedCount++
                    return publish(
                        state = BoardState.UNSTABLE,
                        confidence = previous.confidence,
                        reason = String.format(
                            Locale.ROOT,
                            "corner jump %.2f > %.2f (new board seen %d/%d)",
                            jump,
                            params.maxCornerJump,
                            pendingStreak,
                            params.stableFrames,
                        ),
                        detection = previous,
                    )
                }

                // The same new geometry came back enough times: adopt it instead of deadlocking.
                pending = null
                pendingStreak = 0
                streak = params.stableFrames - 1
                misses = 0
            }
        }

        misses = 0
        streak++
        acceptedCount++
        lastAccepted = detection
        pending = null
        pendingStreak = 0

        val evidence = trustBlocker(detection)
        return publish(
            state = when {
                streak < params.stableFrames -> BoardState.UNSTABLE
                evidence != null -> BoardState.UNSTABLE
                else -> BoardState.STABLE
            },
            confidence = detection.confidence,
            reason = when {
                streak < params.stableFrames ->
                    "needs ${params.stableFrames - streak} more consistent frame(s)"

                else -> evidence
            },
            detection = detection,
        )
    }

    /**
     * Why a geometrically consistent detection still must not be called stable, or null when it may.
     *
     * [BoardParams.minStableConfidence] carries the pocket evidence, and
     * [BoardParams.minStableAreaFraction] rejects quads that are too small to be the board in play.
     */
    private fun trustBlocker(detection: BoardDetection): String? {
        if (detection.pockets.found < params.minPocketsForStable) {
            return "only ${detection.pockets.found}/4 pockets visible (needs ${params.minPocketsForStable})"
        }
        if (detection.confidence < params.minStableConfidence) {
            return String.format(
                Locale.ROOT,
                "confidence %.2f < %.2f",
                detection.confidence,
                params.minStableConfidence,
            )
        }
        val frameArea = detection.detectionWidth.toDouble() * detection.detectionHeight
        val fraction = if (frameArea <= 0.0) 0.0 else detection.outer.area / frameArea
        if (fraction < params.minStableAreaFraction) {
            return String.format(
                Locale.ROOT,
                "board covers %.2f of the frame < %.2f",
                fraction,
                params.minStableAreaFraction,
            )
        }
        return null
    }

    /** Forgets everything; the next update starts from [BoardState.SEARCHING]. */
    fun reset(reason: String) {
        resetCounters()
        report = BoardReport(
            state = BoardState.SEARCHING,
            stable = false,
            confidence = 0.0,
            reason = reason,
            detection = null,
            streak = 0,
            accepted = acceptedCount,
            rejected = rejectedCount,
        )
    }

    private fun resetCounters() {
        lastAccepted = null
        streak = 0
        misses = 0
        pending = null
        pendingStreak = 0
    }

    private fun publish(
        state: BoardState,
        confidence: Double,
        reason: String?,
        detection: BoardDetection?,
    ): BoardReport {
        val built = BoardReport(
            state = state,
            stable = state == BoardState.STABLE,
            confidence = confidence,
            reason = reason,
            detection = detection,
            streak = streak,
            accepted = acceptedCount,
            rejected = rejectedCount,
        )
        report = built
        return built
    }
}
