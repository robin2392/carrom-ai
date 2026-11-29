package com.robin.carromai.vision.preprocess

import com.robin.carromai.vision.model.GrayImage
import com.robin.carromai.vision.model.IntSize
import java.nio.ByteBuffer

/**
 * Turns one RGBA8888 plane straight into the 8-bit analysis image, decimating as it goes.
 *
 * ### Why one pass instead of three
 * The previous path was `Bitmap.getPixels` -> `IntArray` -> [ArgbGrayConverter] -> [GrayResampler]:
 * a full-resolution `IntArray` (3.5 M entries on this device), then a second pass to shrink it. Both
 * costs are proportional to *source* pixels. This decoder touches only `1/step²` of them - one
 * sample per output pixel - so the cost is proportional to the output, which is what makes the 2 FPS
 * analysis ceiling reachable with no intermediate allocation at all.
 *
 * ### Geometry
 * - `rowStride`: distance between the starts of two source rows, **in bytes**. GPU planes pad rows
 *   (the device reports 5120 bytes for a 1272-pixel RGBA row), so the row start is always
 *   `y * rowStride`, never `y * width * 4`.
 * - `pixelStride`: distance between two source pixels, in bytes. Normally 4; a plane may interleave
 *   extra bytes, in which case only the first three (R, G, B) of each group are read.
 * - `step`: nearest-neighbour decimation. Output pixel `(x, y)` reads source pixel
 *   `(x * step, y * step)`, exactly the convention [com.robin.carromai.capture.FrameConverter]
 *   already uses for the preview, so the two views of one frame stay aligned. Output dimensions are
 *   `ceil(width / step)` x `ceil(height / step)`, keeping the last partial row and column.
 *
 * ### Luminance is not a new definition
 * BT.601 integer luma with [ArgbGrayConverter]'s weights and rounding, so thresholds tuned on the
 * old path keep their meaning. Alpha is ignored: captured frames are opaque, and the analysis image
 * is derived - the colour original stays available to future classification.
 *
 * ### Bounds
 * Every read is absolute and validated before the loop: the last byte read is
 * `(height - 1) * rowStride + (width - 1) * pixelStride + 4`, and a source whose `limit()` is
 * shorter than that is rejected rather than allowed to throw mid-frame. `position()` is never
 * touched, so a lease can be decoded and handed on unchanged. Destination padding is never written.
 *
 * Plain Kotlin (`java.nio` only), unit-tested on the JVM; runs on `carrom-vision` only.
 */
internal object RgbaGraySampler {

    /** Bytes in one RGBA8888 pixel; R, G and B are read, alpha is not. */
    private const val PIXEL_BYTES = 4

    /** `ArgbGrayConverter`'s rounding, i.e. half of its weight sum. */
    private const val ROUNDING = ArgbGrayConverter.WEIGHT_SUM / 2

    /** Output width for [step]; rounds up so the last column is kept, like `FrameConverter`. */
    fun outputWidth(sourceWidth: Int, step: Int): Int {
        require(step >= 1) { "step must be >= 1, was $step" }
        if (sourceWidth <= 0) return 0
        return (sourceWidth + step - 1) / step
    }

    /** Output height for [step]; rounds up so the last row is kept. */
    fun outputHeight(sourceHeight: Int, step: Int): Int {
        require(step >= 1) { "step must be >= 1, was $step" }
        if (sourceHeight <= 0) return 0
        return (sourceHeight + step - 1) / step
    }

    /**
     * Size [sample] will produce.
     *
     * @throws IllegalArgumentException when a size or the step is not positive.
     */
    fun outputSize(sourceWidth: Int, sourceHeight: Int, step: Int): IntSize {
        require(sourceWidth > 0 && sourceHeight > 0) {
            "source must be positive, was ${sourceWidth}x$sourceHeight"
        }
        return IntSize(outputWidth(sourceWidth, step), outputHeight(sourceHeight, step))
    }

    /**
     * Everything that would make [sample] fail, or null when it can run.
     *
     * Returned as a message rather than thrown, matching [ArgbGrayConverter.problem], so one
     * malformed frame is logged and dropped instead of ending the analysis thread.
     *
     * @param srcStride bytes between source rows; may exceed `srcWidth * srcPixelStride`.
     * @param srcPixelStride bytes between source pixels; 4 for a tightly packed plane.
     */
    fun problem(
        source: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        srcStride: Int,
        step: Int,
        destination: GrayImage,
        srcPixelStride: Int = PIXEL_BYTES,
    ): String? {
        if (step < 1) return "step must be >= 1, was $step"
        if (srcWidth <= 0 || srcHeight <= 0) {
            return "invalid source size ${srcWidth}x$srcHeight"
        }
        if (srcPixelStride < PIXEL_BYTES) {
            return "pixelStride $srcPixelStride cannot hold an RGBA pixel"
        }
        // Only the four bytes of the last pixel must exist: with a wide pixel stride, the interleave
        // padding after it may simply not be there.
        val shortestRow = (srcWidth - 1).toLong() * srcPixelStride + PIXEL_BYTES
        if (srcStride.toLong() < shortestRow) {
            return "rowStride $srcStride cannot hold a row of $srcWidth x $srcPixelStride byte pixels"
        }

        val needed = (srcHeight - 1).toLong() * srcStride + shortestRow
        if (source.limit().toLong() < needed) {
            return "source exposes ${source.limit()} readable bytes, $needed required"
        }

        val expectedWidth = outputWidth(srcWidth, step)
        val expectedHeight = outputHeight(srcHeight, step)
        if (destination.width != expectedWidth || destination.height != expectedHeight) {
            return "destination is ${destination.width}x${destination.height}, " +
                "expected ${expectedWidth}x$expectedHeight"
        }
        return null
    }

    /**
     * Writes the decimated luma of [source] into [destination].
     *
     * Reads are absolute (`buffer.get(index)`) and bounded by `limit()`, so the source's position is
     * left exactly as it was found. Destination row padding is never written, so a reused padded
     * buffer cannot leak a previous frame's padding into the next one.
     *
     * @param step 1 decodes every pixel; n > 1 samples every n-th column and row.
     * @return false when [problem] is not null; nothing is written in that case.
     */
    fun sample(
        source: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        srcStride: Int,
        step: Int,
        destination: GrayImage,
        srcPixelStride: Int = PIXEL_BYTES,
    ): Boolean {
        if (problem(source, srcWidth, srcHeight, srcStride, step, destination, srcPixelStride) != null) {
            return false
        }

        // One source pixel per output pixel: across a row by `step` pixels, down the frame by
        // `step` rows. Both are in bytes, so the interleaved pixel stride is applied once.
        val columnAdvance = srcPixelStride * step

        val destinationBuffer = destination.buffer
        var sourceY = 0
        var y = 0
        while (y < destination.height) {
            val destinationRow = destination.rowOffset(y)
            var sourceIndex = sourceY * srcStride

            var x = 0
            while (x < destination.width) {
                val red = source.get(sourceIndex).toInt() and 0xFF
                val green = source.get(sourceIndex + 1).toInt() and 0xFF
                val blue = source.get(sourceIndex + 2).toInt() and 0xFF

                // Identical weights and rounding to ArgbGrayConverter.grayOf, so a threshold tuned
                // on the previous path keeps its meaning.
                val luma = (
                    ArgbGrayConverter.WEIGHT_RED * red +
                        ArgbGrayConverter.WEIGHT_GREEN * green +
                        ArgbGrayConverter.WEIGHT_BLUE * blue +
                        ROUNDING
                    ) / ArgbGrayConverter.WEIGHT_SUM

                destinationBuffer.put(destinationRow + x, luma.toByte())

                x++
                sourceIndex += columnAdvance
            }

            y++
            sourceY += step
        }
        return true
    }
}
