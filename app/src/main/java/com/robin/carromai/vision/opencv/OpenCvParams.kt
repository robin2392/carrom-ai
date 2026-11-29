package com.robin.carromai.vision.opencv

/**
 * Every tuning value of the first OpenCV milestone, in one place and validated.
 *
 * The numbers are a starting point, not a claim about the carrom board: this milestone only has to
 * produce a stable, measurable pipeline. They stay configurable so the detection milestones can tune
 * them per stage instead of hunting for magic numbers inside the processing loop.
 */
internal data class OpenCvParams(
    /**
     * Long edge of the analysed image, in pixels. Frames are only shrunk to fit, never upscaled, and
     * the value matches `VisionConfig.analysisMaxEdgePx` so both pipelines look at the same scale.
     */
    val analysisMaxEdgePx: Int = 720,
    /** Gaussian kernel side; must be odd (OpenCV requirement) and >= 1. 1 disables the blur. */
    val blurKernelSize: Int = 5,
    /** Gaussian sigma; 0 lets OpenCV derive it from the kernel size, as usual. */
    val blurSigma: Double = 0.0,
    /** Canny lower hysteresis threshold, on the blurred 8-bit gray image. */
    val cannyLowThreshold: Double = 50.0,
    /** Canny upper hysteresis threshold; must exceed [cannyLowThreshold]. */
    val cannyHighThreshold: Double = 150.0,
    /** Canny Sobel aperture: 3, 5 or 7. */
    val cannyApertureSize: Int = 3,
    /** How many processed frames between periodic summary lines. */
    val logEveryFrames: Int = 30,
) {

    init {
        require(analysisMaxEdgePx > 0) {
            "analysisMaxEdgePx must be positive, was $analysisMaxEdgePx"
        }
        require(blurKernelSize >= 1 && blurKernelSize % 2 == 1) {
            "blurKernelSize must be odd and positive, was $blurKernelSize"
        }
        require(blurSigma >= 0.0) { "blurSigma must not be negative, was $blurSigma" }
        require(cannyLowThreshold >= 0.0) {
            "cannyLowThreshold must not be negative, was $cannyLowThreshold"
        }
        require(cannyHighThreshold > cannyLowThreshold) {
            "cannyHighThreshold ($cannyHighThreshold) must exceed the low one ($cannyLowThreshold)"
        }
        require(cannyApertureSize in VALID_APERTURES) {
            "cannyApertureSize must be 3, 5 or 7, was $cannyApertureSize"
        }
        require(logEveryFrames > 0) {
            "logEveryFrames must be positive, was $logEveryFrames"
        }
    }

    private companion object {
        val VALID_APERTURES = setOf(3, 5, 7)
    }
}
