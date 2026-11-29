package com.robin.carromai.vision.opencv

/**
 * What one OpenCV frame produced: sizes, timings, a few statistics - and nothing else.
 *
 * Deliberately **not** containing a `Mat`. Native image memory is released before [process] returns,
 * so a result can be kept, logged or handed to another thread without any lifetime question. If a
 * later milestone needs the pixels, it will consume them inside the processing call, exactly like the
 * existing `RawAnalysis` callback does with its lease.
 */
internal class OpenCvFrameResult(
    /** Size of the frame as captured. */
    val inputWidth: Int,
    val inputHeight: Int,
    /** Size of the analysed (scaled) image. */
    val processedWidth: Int,
    val processedHeight: Int,
    /** Mean and population standard deviation of the analysed gray image, 0..255. */
    val grayMean: Double,
    val grayStdDev: Double,
    /** Canny edge pixels in the analysed image, and their share of it. */
    val edgeCount: Int,
    val edgeRatio: Double,
    /**
     * Largest absolute difference between OpenCV's gray value and the reference luma
     * (`ArgbGrayConverter`, the definition `RgbaGraySampler` uses) over a 5x5 probe grid.
     *
     * OpenCV's `COLOR_RGBA2GRAY` uses 14-bit integer coefficients (0.299R + 0.587G + 0.114B rounded),
     * while the reference uses `(77R + 150G + 29B + 128) / 256`. The two agree to within a couple of
     * levels by construction; a large value means the wrap or the stride is wrong, not that the
     * colours disagree.
     */
    val grayMaxDeltaVsSampler: Int,
    val convertNanos: Long,
    val resizeNanos: Long,
    val blurNanos: Long,
    val cannyNanos: Long,
    /** Whole call, including validation and the Mat releases. */
    val totalNanos: Long,
    /**
     * The board as the temporal filter currently presents it, or null when board detection was
     * skipped (for example after a failure earlier in the pipeline).
     */
    val board: com.robin.carromai.vision.board.BoardReport? = null,
    /** Time spent detecting and rectifying the board, in nanoseconds; 0 when skipped. */
    val boardNanos: Long = 0L,
    /**
     * The coins, queen and striker on the detected board, or null when object detection did not run
     * (no board yet). Carries board coordinates only - never a Mat or a Bitmap.
     */
    val objects: com.robin.carromai.vision.objects.ObjectReport? = null,
    /** Time spent warping and detecting objects, in nanoseconds; 0 when skipped. */
    val objectsNanos: Long = 0L,
    /** Board plus objects for this frame: the state a later milestone consumes. */
    val state: com.robin.carromai.vision.objects.MatchState? = null,
    /**
     * The full-screen layer's reading of this same frame (player plates, turn, slider, banner).
     * Null when the screen stage did not run or failed; it never blocks the board stages.
     */
    val screen: com.robin.carromai.vision.screen.ScreenState? = null,
    /** Screen + board + objects joined into one match state (M4.4). */
    val game: com.robin.carromai.vision.screen.GameState? = null,
    /** null on success; a short reason otherwise. */
    val failure: String?,
) {

    val success: Boolean
        get() = failure == null

    override fun toString(): String =
        if (!success) {
            "OpenCvFrameResult(failed: $failure, ${inputWidth}x$inputHeight)"
        } else {
            String.format(
                java.util.Locale.ROOT,
                "OpenCvFrameResult(%dx%d -> %dx%d, gray=%.1f±%.1f, edges=%d (%.2f%%), " +
                    "delta=%d, total=%dus)",
                inputWidth,
                inputHeight,
                processedWidth,
                processedHeight,
                grayMean,
                grayStdDev,
                edgeCount,
                edgeRatio * 100,
                grayMaxDeltaVsSampler,
                totalNanos / 1_000,
            )
        }
}
