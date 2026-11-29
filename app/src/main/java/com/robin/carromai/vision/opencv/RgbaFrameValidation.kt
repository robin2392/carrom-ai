package com.robin.carromai.vision.opencv

import com.robin.carromai.vision.buffer.RGBA_BYTES_PER_PIXEL

/**
 * Everything that would make an RGBA frame unusable as an OpenCV `CV_8UC4` input, or null.
 *
 * The pipeline hands OpenCV a *lease*, whose buffer is packed by construction (the copy in
 * `RawFrameSink` writes exactly `width * 4` bytes per row). OpenCV's Java wrapper, on the other hand,
 * takes a `ByteBuffer` plus a row step, and a wrong step produces a silently skewed image rather than
 * an exception - so the mismatch is rejected here, with a reason, before a single pixel is read.
 *
 * Returned as a message rather than thrown, matching `ArgbGrayConverter.problem` and
 * `RgbaGraySampler.problem`: one malformed frame must be logged and dropped, never end the stream.
 *
 * Plain Kotlin, unit-tested on the JVM (`RgbaFrameValidationTest`).
 */
internal object RgbaFrameValidation {

    /**
     * @param width frame width in pixels.
     * @param height frame height in pixels.
     * @param rowStride bytes between the starts of two rows.
     * @param pixelStride bytes between two pixels; must be 4 for an RGBA input.
     * @param limit bytes the buffer may be read up to.
     * @param capacity bytes the buffer actually owns.
     */
    fun problem(
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        limit: Long,
        capacity: Long,
    ): String? {
        if (width <= 0 || height <= 0) return "invalid size ${width}x$height"
        if (pixelStride != RGBA_BYTES_PER_PIXEL) {
            return "pixelStride $pixelStride cannot be an RGBA pixel"
        }
        if (rowStride < width.toLong() * RGBA_BYTES_PER_PIXEL) {
            return "rowStride $rowStride cannot hold a row of $width RGBA pixels"
        }

        val required = rowStride.toLong() * height
        if (limit < required) return "buffer limit $limit is short of $required bytes"
        if (capacity < required) return "buffer capacity $capacity is short of $required bytes"
        return null
    }
}
