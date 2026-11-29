package com.robin.carromai.vision.opencv

import com.robin.carromai.vision.model.IntSize

/**
 * Where the analysed image sits inside the captured one.
 *
 * The analysis image is the captured frame scaled so its **long edge** is at most `maxEdgePx`, and
 * never upscaled - see [analysisSize]. Scaling is continuous (`INTER_AREA`) rather than the
 * sampler's integer decimation: this milestone measures OpenCV's own conversion, and a real resize
 * is what the detection stages will consume later.
 *
 * Plain Kotlin, so the arithmetic is JVM-tested without a device (`OpenCvGeometryTest`).
 */
internal object OpenCvGeometry {

    /**
     * Analysis size for a [width] x [height] frame.
     *
     * @param maxEdgePx long-edge ceiling; the result is the frame itself when it already fits.
     * @return the scaled size, or null for a frame that has no pixels to analyse.
     */
    fun analysisSize(width: Int, height: Int, maxEdgePx: Int): IntSize? {
        if (width <= 0 || height <= 0) return null
        if (maxEdgePx <= 0) return IntSize(width, height)

        val longest = maxOf(width, height)
        if (longest <= maxEdgePx) return IntSize(width, height)

        // Integer arithmetic, rounding up so a scaled-down image never loses its last row or column
        // to truncation. 1272x2772 at 720 gives 331x720 - a continuous scale, where the sampler's
        // integer step 4 gives 318x693; both keep the aspect ratio within a pixel.
        val scaledWidth = (width.toLong() * maxEdgePx + longest - 1) / longest
        val scaledHeight = (height.toLong() * maxEdgePx + longest - 1) / longest
        return IntSize(
            width = scaledWidth.toInt().coerceAtLeast(1),
            height = scaledHeight.toInt().coerceAtLeast(1),
        )
    }

    /** True when [analysisSize] would only copy the frame: no interpolation needed. */
    fun isUnscaled(width: Int, height: Int, maxEdgePx: Int): Boolean {
        val size = analysisSize(width, height, maxEdgePx) ?: return false
        return size.width == width && size.height == height
    }
}
