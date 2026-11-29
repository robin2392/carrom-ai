package com.robin.carromai.vision.board

/**
 * Every tunable of board detection, validated in one place.
 *
 * The numbers are **starting points measured as far as the device allowed**, not claims about the
 * target game: the carrom app's board rendering (frame width, pocket size, contrast) is measured from
 * detected geometry, and each value below is documented with what it controls so the measurement can
 * move it.
 */
internal data class BoardParams(
    /**
     * Long edge of the image board detection runs on, in pixels.
     *
     * Larger than [OpenCvParams.analysisMaxEdgePx] on purpose (1200 vs 720): the board occupies only
     * part of the screen, so at 720 the playable square of a phone-sized board is only ~150 px wide
     * and pockets are ~12 px - too coarse to localize. The extra cost is one resize plus one Canny
     * over ~1.2 MP, still far under the 500 ms frame budget.
     */
    val detectionMaxEdgePx: Int = 1200,
    /** Gaussian blur applied before Canny, on the detection image. */
    val blurKernelSize: Int = 5,
    /** Canny hysteresis for the board's edges. */
    val cannyLowThreshold: Double = 60.0,
    val cannyHighThreshold: Double = 180.0,
    val cannyApertureSize: Int = 3,
    /** Morphological closing that joins broken board edges into one contour. */
    val closeKernelSize: Int = 3,
    /** `approxPolyDP` epsilon as a fraction of the contour perimeter. */
    val polygonEpsilonRatio: Double = 0.02,
    /** Smallest board area accepted, as a fraction of the detection image. */
    val minAreaFraction: Double = 0.03,
    /** Largest accepted board area fraction; a full-frame "quad" is the image, not a board. */
    val maxAreaFraction: Double = 0.97,
    /** Area fraction at which the "is it big enough" score saturates. */
    val saturatedAreaFraction: Double = 0.35,
    /** Shortest accepted board side, as a fraction of the image diagonal. */
    val minEdgeFraction: Double = 0.08,
    /** Largest accepted long-edge / short-edge ratio (perspective foreshortening allowance). */
    val maxSideRatio: Double = 1.9,
    /** Smallest accepted quad area / bounding-box area: rejects edge-on candidates. */
    val minBoxFill: Double = 0.55,
    /** How far outside the image a corner may sit, as a fraction of the long edge. */
    val boundsTolerance: Double = 0.02,
    /**
     * How close to the frame edge a corner may sit before it counts as clipped, as a fraction of the
     * shorter image side. Two or more such corners mean the contour followed the frame, not the board.
     */
    val borderHugFraction: Double = 0.005,
    /** Below this geometric+image score a candidate is not a board. */
    val minConfidence: Double = 0.45,
    /**
     * Fallback playable inset, as a fraction of each side, when no inner boundary is visible.
     *
     * Measured on the target game: the detected outer quad already sits on the edge of the wooden
     * playing area (the orange rim is outside it), so any inset shrinks the surface past the pockets
     * that are cut into its corners. With 0 the playable surface *is* the detected board, which is the
     * truthful answer when no separate inner boundary exists, and the pockets stay inside the warp.
     */
    val fallbackInset: Double = 0.0,
    /** Smallest accepted playable/outer area ratio. */
    val minPlayableAreaRatio: Double = 0.55,
    /** Largest accepted playable/outer area ratio. */
    val maxPlayableAreaRatio: Double = 0.95,
    /** How much the playable surface's side ratio may differ from the outer board's. */
    val playableAspectTolerance: Double = 1.25,
    /**
     * Largest rotation, in degrees, allowed between the playable surface and the frame.
     *
     * The playing surface is printed parallel to the frame. Measured on a real browser game: without
     * this check the detector adopted an inner quad rotated ~5 deg and displaced 30-60 px, which made
     * the rectified board (and therefore the piece geometry) wrong even though the outer board and the
     * pockets were right.
     */
    val maxPlayableRotationDeg: Double = 5.0,
    /** Side of the rectified, top-down board image in pixels (square). */
    val warpSize: Int = 512,
    /** Half-width of the pocket search window, in normalized board units. */
    val pocketSearchRadius: Double = 0.085,
    /**
     * Where a pocket's centre is expected, in board units from the corner.
     *
     * A carrom pocket is a hole cut into the corner: its centre sits about one radius inside the
     * playable edge (a 22 mm radius pocket on a 740 mm surface is ~0.03), so 0.04 is the expected
     * value with room for the game's own rendering.
     */
    val pocketExpectedInset: Double = 0.040,
    /**
     * Smallest and largest plausible pocket radius, normalized to the playable side.
     *
     * The lower bound is a physical one: a carrom pocket is roughly 3 % of the playable side, so
     * anything near 1.5 % is a printed corner mark or a frame-line corner, not a pocket.
     */
    val minPocketRadius: Double = 0.022,
    val maxPocketRadius: Double = 0.075,
    /** Darkness contrast (0..1 of full scale) a pocket must show against its surround. */
    val minPocketContrast: Double = 0.10,
    /** How many consistent detections make a board "stable". */
    val stableFrames: Int = 3,
    /**
     * Confidence a detection needs before it may be reported as stable.
     *
     * Since pocket evidence moves the confidence in a 0.55..1.0 band, this floor is what keeps a
     * shapely but pocketless quadrilateral - a menu card, a page background, a blurred screen - out
     * of the stable state. Measured real matches on three different games sat at 0.87..0.92.
     */
    val minStableConfidence: Double = 0.60,
    /**
     * Smallest fraction of the frame a stable board must cover.
     *
     * A board being played fills a substantial part of the screen (measured 0.30..0.37 on three
     * games); thumbnail-sized quads in a game list or a menu can be detected but must never count as
     * the board in play.
     */
    val minStableAreaFraction: Double = 0.08,
    /**
     * How many of the four pockets must be found before a detection may be called stable.
     *
     * This is the recognition half of the milestone's rule: four corners prove a quadrilateral, four
     * pockets prove a carrom board. A board *in play* shows all four (measured: 4/4 on every real
     * match of all three games), while a store page's promotional artwork - a board drawn at an angle
     * with two pockets occluded - reached only 2/4 on the device and must stay unstable.
     */
    val minPocketsForStable: Int = 3,
    /** Largest corner jump, relative to the board diagonal, still considered the same board. */
    val maxCornerJump: Double = 0.20,
    /** Consecutive failures after which a previous detection is forgotten. */
    val failureResetFrames: Int = 3,
    /** How many detection attempts between periodic board log lines. */
    val logEveryDetections: Int = 10,
    /** How often the debug overlay may be rebuilt, in milliseconds. */
    val debugEveryMillis: Long = 1500L,
) {

    init {
        require(detectionMaxEdgePx > 0) { "detectionMaxEdgePx must be positive" }
        require(blurKernelSize >= 1 && blurKernelSize % 2 == 1) { "blurKernelSize must be odd" }
        require(cannyHighThreshold > cannyLowThreshold) { "canny thresholds must be ordered" }
        require(cannyApertureSize in APERTURES) { "cannyApertureSize must be 3, 5 or 7" }
        require(closeKernelSize >= 1 && closeKernelSize % 2 == 1) { "closeKernelSize must be odd" }
        require(polygonEpsilonRatio > 0.0 && polygonEpsilonRatio < 0.25) {
            "polygonEpsilonRatio must be a small positive fraction"
        }
        require(minAreaFraction > 0.0 && minAreaFraction < maxAreaFraction) {
            "area fractions must be ordered"
        }
        require(saturatedAreaFraction > minAreaFraction) { "saturatedAreaFraction must exceed the minimum" }
        require(minEdgeFraction > 0.0 && minEdgeFraction < 1.0) { "minEdgeFraction must be a fraction" }
        require(maxSideRatio >= 1.0) { "maxSideRatio cannot be below 1" }
        require(minBoxFill in 0.0..1.0) { "minBoxFill must be a fraction" }
        require(boundsTolerance >= 0.0) { "boundsTolerance must not be negative" }
        require(minConfidence in 0.0..1.0) { "minConfidence must be a fraction" }
        require(fallbackInset >= 0.0 && fallbackInset < 0.5) { "fallbackInset must be a small fraction" }
        require(minPlayableAreaRatio > 0.0 && minPlayableAreaRatio < maxPlayableAreaRatio) {
            "playable area ratios must be ordered"
        }
        require(playableAspectTolerance >= 1.0) { "playableAspectTolerance cannot be below 1" }
        require(maxPlayableRotationDeg > 0.0 && maxPlayableRotationDeg < 45.0) {
            "maxPlayableRotationDeg must be a small angle"
        }
        require(warpSize >= 32) { "warpSize must be at least 32 px" }
        require(pocketSearchRadius > 0.0 && pocketSearchRadius < 0.25) {
            "pocketSearchRadius must be a small fraction"
        }
        require(pocketExpectedInset > 0.0 && pocketExpectedInset < 0.25) {
            "pocketExpectedInset must be a small fraction"
        }
        require(minPocketRadius > 0.0 && minPocketRadius < maxPocketRadius) {
            "pocket radii must be ordered"
        }
        require(minPocketContrast in 0.0..1.0) { "minPocketContrast must be a fraction" }
        require(stableFrames >= 1) { "stableFrames must be positive" }
        require(minStableConfidence in 0.0..1.0) { "minStableConfidence must be a confidence" }
        require(minStableAreaFraction > 0.0 && minStableAreaFraction < 1.0) {
            "minStableAreaFraction must be a fraction"
        }
        require(minPocketsForStable in 0..4) { "minPocketsForStable must be 0..4" }
        require(maxCornerJump > 0.0) { "maxCornerJump must be positive" }
        require(failureResetFrames >= 1) { "failureResetFrames must be positive" }
        require(logEveryDetections >= 1) { "logEveryDetections must be positive" }
        require(debugEveryMillis >= 0L) { "debugEveryMillis must not be negative" }
    }

    private companion object {
        val APERTURES = setOf(3, 5, 7)
    }
}
