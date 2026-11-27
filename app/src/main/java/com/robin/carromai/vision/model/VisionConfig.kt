package com.robin.carromai.vision.model

/**
 * Tunables for the analysis pipeline.
 *
 * Everything here is a **configuration value, not a claim about the target game**. In particular
 * [boardReferenceMm] is a reference dimension used only to reason about expected pixel sizes: the
 * playable square of the actual carrom app being assisted has not been measured, and it must be
 * verified from detected board geometry before M2.4 rectification is finalized.
 */
internal data class VisionConfig(
    /**
     * Long edge of the analysis image, in pixels. Frames are only ever shrunk to fit, never
     * upscaled. The default matches the current preview source (which is already <= 480 px), so it
     * is a bring-up value - not a statement that this resolution is sufficient for detection.
     */
    val analysisMaxEdgePx: Int = DEFAULT_ANALYSIS_MAX_EDGE_PX,
    /**
     * Region of the **source** frame to analyse, or null for the whole frame. In source pixels,
     * i.e. preview pixels for the current source; clipped to the frame on use.
     */
    val crop: Roi? = null,
    /**
     * Side of the board's playable square, in millimetres. A configurable reference only: it is
     * used for the expected-pixel-size diagnostics below and nothing else, and it must be checked
     * against the real board (and the target game's rendering) before it drives any geometry.
     */
    val boardReferenceMm: Double = DEFAULT_BOARD_REFERENCE_MM,
    val coinDiameterMm: Double = DEFAULT_COIN_DIAMETER_MM,
    val strikerDiameterMm: Double = DEFAULT_STRIKER_DIAMETER_MM,
    /** How many analysed frames between metric summary lines. */
    val logEveryFrames: Int = DEFAULT_LOG_EVERY_FRAMES,
) {

    init {
        require(analysisMaxEdgePx > 0) {
            "analysisMaxEdgePx must be positive, was $analysisMaxEdgePx"
        }
        require(boardReferenceMm > 0.0) { "boardReferenceMm must be positive" }
        require(coinDiameterMm > 0.0) { "coinDiameterMm must be positive" }
        require(strikerDiameterMm > 0.0) { "strikerDiameterMm must be positive" }
        require(logEveryFrames > 0) { "logEveryFrames must be positive, was $logEveryFrames" }
    }

    /**
     * How many pixels wide a coin is in the **captured** frame when the board's playable square is
     * [boardSidePx] wide there.
     *
     * This is the quantity the earlier resolution reasoning got wrong by assuming the board filled
     * the analysis image: the board occupies only part of the screen, so its size in pixels decides
     * everything downstream.
     */
    fun expectedCoinPxInCapture(boardSidePx: Int): Double =
        boardSidePx * (coinDiameterMm / boardReferenceMm)

    /**
     * The same coin size after the frame is scaled so its long edge is [analysisMaxEdgePx].
     *
     * @param captureLongEdgePx long edge of the captured frame (2772 on the target phone).
     */
    fun expectedCoinPxInAnalysis(boardSidePx: Int, captureLongEdgePx: Int): Double {
        require(captureLongEdgePx > 0) { "captureLongEdgePx must be positive" }
        return expectedCoinPxInCapture(boardSidePx) * analysisMaxEdgePx / captureLongEdgePx
    }

    companion object {
        const val DEFAULT_ANALYSIS_MAX_EDGE_PX = 720
        const val DEFAULT_BOARD_REFERENCE_MM = 740.0
        const val DEFAULT_COIN_DIAMETER_MM = 32.0
        const val DEFAULT_STRIKER_DIAMETER_MM = 41.0
        const val DEFAULT_LOG_EVERY_FRAMES = 30
    }
}
