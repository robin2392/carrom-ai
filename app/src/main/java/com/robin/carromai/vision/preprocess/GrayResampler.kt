package com.robin.carromai.vision.preprocess

import com.robin.carromai.vision.model.GrayImage
import com.robin.carromai.vision.model.IntSize
import com.robin.carromai.vision.model.Roi
import kotlin.math.floor

/**
 * Crops and shrinks a grayscale image without allocating.
 *
 * ### Never upscales
 * The output is at most [outputSize]'s long edge: shrinking is what saves time, enlarging would
 * only interpolate detail that was never captured. A region smaller than the budget is copied at
 * its own size, which is why the current 480 px preview source passes through at 1:1.
 *
 * ### Sampling
 * When the destination is exactly the size of the source region, rows are copied (see [copyRows]):
 * bilinear interpolation at scale 1 reduces to `src == dst + origin`, so the copy is not an
 * approximation but the same result without the arithmetic - 4 samples, 6 multiplies and 2 Double
 * divisions per pixel, which measured ~62 ms per frame on the device for a 220x480 image.
 *
 * Any real shrink is bilinear, with the source coordinate mapped through pixel centres
 * (`src = (dst + 0.5) / scale - 0.5`); averaging neighbours instead of point-sampling every n-th
 * pixel matters for the edges the board detector will look for later.
 *
 * ### Bounds
 * Reads are clamped to the region, so border pixels are replicated instead of sampling out of the
 * image or into row padding. Writes address `y * stride + x`, so both a padded source (GPU frames)
 * and a padded destination are supported; destination padding is left untouched.
 *
 * Plain Kotlin, unit-tested on the JVM.
 */
internal object GrayResampler {

    /** The region of [source] that [crop] actually covers; the whole image when [crop] is null. */
    fun effectiveRegion(source: GrayImage, crop: Roi?): Roi =
        crop?.clippedTo(source.width, source.height) ?: Roi.full(source.width, source.height)

    /**
     * Size [resample] will produce for [region], never larger than [maxEdgePx] on its long edge.
     *
     * @throws IllegalArgumentException when the region is empty or the budget is not positive.
     */
    fun outputSize(region: Roi, maxEdgePx: Int): IntSize {
        require(!region.isEmpty) { "region must not be empty, was $region" }
        require(maxEdgePx > 0) { "maxEdgePx must be positive, was $maxEdgePx" }

        val longEdge = maxOf(region.width, region.height)
        if (longEdge <= maxEdgePx) return IntSize(region.width, region.height)

        val scale = maxEdgePx.toDouble() / longEdge
        return IntSize(
            Math.round(region.width * scale).toInt().coerceAtLeast(1),
            Math.round(region.height * scale).toInt().coerceAtLeast(1),
        )
    }

    /** Everything that would make [resample] fail, or null when it can run. */
    fun problem(
        source: GrayImage,
        destination: GrayImage,
        crop: Roi?,
        maxEdgePx: Int,
    ): String? {
        if (maxEdgePx <= 0) return "maxEdgePx must be positive, was $maxEdgePx"
        val region = effectiveRegion(source, crop)
        if (region.isEmpty) {
            return "crop ${crop ?: "full"} leaves no pixels in ${source.width}x${source.height}"
        }
        val expected = outputSize(region, maxEdgePx)
        if (destination.width != expected.width || destination.height != expected.height) {
            return "destination is ${destination.width}x${destination.height}, expected $expected"
        }
        return null
    }

    /**
     * Resamples [effectiveRegion] of [source] into [destination].
     *
     * @return false when [problem] is not null; nothing is written in that case.
     */
    fun resample(
        source: GrayImage,
        destination: GrayImage,
        crop: Roi?,
        maxEdgePx: Int,
    ): Boolean {
        if (problem(source, destination, crop, maxEdgePx) != null) return false

        val region = effectiveRegion(source, crop)
        if (destination.width == region.width && destination.height == region.height) {
            copyRows(source, region, destination)
            return true
        }

        val scaleX = destination.width.toDouble() / region.width
        val scaleY = destination.height.toDouble() / region.height

        val lastColumn = region.right - 1
        val lastRow = region.bottom - 1

        var y = 0
        while (y < destination.height) {
            val sampleY = ((y + 0.5) / scaleY - 0.5 + region.top)
                .coerceIn(region.top.toDouble(), lastRow.toDouble())
            val top = floor(sampleY).toInt().coerceIn(region.top, lastRow)
            val bottom = (top + 1).coerceAtMost(lastRow)
            val fy = sampleY - top

            val destinationRow = destination.rowOffset(y)

            var x = 0
            while (x < destination.width) {
                val sampleX = ((x + 0.5) / scaleX - 0.5 + region.left)
                    .coerceIn(region.left.toDouble(), lastColumn.toDouble())
                val leftColumn = floor(sampleX).toInt().coerceIn(region.left, lastColumn)
                val rightColumn = (leftColumn + 1).coerceAtMost(lastColumn)
                val fx = sampleX - leftColumn

                val topLeft = source.sample(leftColumn, top)
                val topRight = source.sample(rightColumn, top)
                val bottomLeft = source.sample(leftColumn, bottom)
                val bottomRight = source.sample(rightColumn, bottom)

                val topRow = topLeft + (topRight - topLeft) * fx
                val bottomRow = bottomLeft + (bottomRight - bottomLeft) * fx
                val value = (topRow + (bottomRow - topRow) * fy + 0.5).toInt()

                destination.buffer.put(destinationRow + x, value.toByte())
                x++
            }
            y++
        }
        return true
    }

    /**
     * Copies [region] of [source] into [destination] row by row, byte for byte.
     *
     * Used when no scaling is needed, where bilinear interpolation is pure overhead. Each row is
     * addressed through both strides, so a padded source (GPU planes) and a padded destination are
     * both fine: only `region.width` bytes are touched per row, starting at the region's left edge
     * on the source and at column 0 on the destination, which leaves destination padding untouched.
     *
     * The copy goes through `ByteBuffer.put(ByteBuffer)` rather than a per-byte loop: for direct
     * buffers that is a bulk memory move, and it keeps the per-row cost independent of the pixel
     * count while staying inside the destination's limit.
     */
    private fun copyRows(source: GrayImage, region: Roi, destination: GrayImage) {
        val rowBytes = region.width
        val from = source.buffer.duplicate()
        val to = destination.buffer.duplicate()

        var y = 0
        while (y < destination.height) {
            val sourceStart = source.rowOffset(region.top + y) + region.left
            val destinationStart = destination.rowOffset(y)

            from.limit(sourceStart + rowBytes).position(sourceStart)
            to.limit(destinationStart + rowBytes).position(destinationStart)
            to.put(from)
            y++
        }
    }
}
