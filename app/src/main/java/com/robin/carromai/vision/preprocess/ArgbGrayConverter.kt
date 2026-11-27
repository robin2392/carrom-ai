package com.robin.carromai.vision.preprocess

import com.robin.carromai.vision.model.GrayImage

/**
 * Converts `ARGB_8888` pixels into the 8-bit analysis image.
 *
 * ### Why this exists next to `FrameConverter`
 * `FrameConverter` (capture package) turns an `Image.Plane` into an RGBA buffer for the preview.
 * Analysis needs the same kind of cheap, allocation-free pass but with one channel, and from
 * `Bitmap` pixels for now, so it lives here rather than growing the capture converter's job. Both
 * follow the same rules: no allocation, stride-aware, validation returned as a message instead of
 * thrown so a bad frame is logged and dropped rather than killing a looper.
 *
 * ### Luminance
 * BT.601 luma with the usual integer weights (77, 150, 29; summing to 256), rounded to nearest so
 * a saturated primary yields its full weight. Alpha is ignored: captured screen frames are opaque,
 * and `Bitmap.getPixels` returns colours with alpha applied, so nothing is lost. This is a
 * **derived** representation - the source `Bitmap` stays alive for future colour classification
 * (black / white / queen), which must not go through this converter.
 *
 * Colour order: `Bitmap.getPixels` always returns packed ARGB ints regardless of the bitmap's
 * internal layout, so there is no byte-order assumption here, unlike the plane path.
 */
internal object ArgbGrayConverter {

    const val WEIGHT_RED = 77
    const val WEIGHT_GREEN = 150
    const val WEIGHT_BLUE = 29
    const val WEIGHT_SUM = 256

    /** Rounds to nearest instead of truncating, so 0xFF0000 maps to exactly [WEIGHT_RED]. */
    private const val ROUNDING = WEIGHT_SUM / 2

    /** Luma of one packed ARGB pixel, 0..255. */
    fun grayOf(argb: Int): Int {
        val red = (argb ushr 16) and 0xFF
        val green = (argb ushr 8) and 0xFF
        val blue = argb and 0xFF
        return (WEIGHT_RED * red + WEIGHT_GREEN * green + WEIGHT_BLUE * blue + ROUNDING) / WEIGHT_SUM
    }

    /**
     * Everything that would make [convert] fail, or null when it can run.
     *
     * `argbCount` is the number of readable entries in the source array, which may exceed
     * `width * height` because callers reuse one scratch array across frame sizes.
     */
    fun problem(argbCount: Int, width: Int, height: Int, destination: GrayImage): String? {
        if (width <= 0 || height <= 0) return "invalid source size ${width}x$height"
        if (destination.width != width || destination.height != height) {
            return "destination is ${destination.width}x${destination.height}, expected ${width}x$height"
        }
        val needed = width.toLong() * height
        if (argbCount.toLong() < needed) {
            return "source exposes $argbCount pixels, $needed required"
        }
        return null
    }

    /**
     * Writes the luma of every source pixel into [destination], honouring its stride.
     *
     * Row padding in the destination is never written, so a padded buffer can be reused without
     * stale bytes from a previous frame leaking into the next one's padding.
     *
     * @return false when [problem] is not null; nothing is written in that case.
     */
    fun convert(argb: IntArray, width: Int, height: Int, destination: GrayImage): Boolean {
        if (problem(argb.size, width, height, destination) != null) return false

        var index = 0
        var y = 0
        while (y < height) {
            val rowStart = destination.rowOffset(y)
            var x = 0
            while (x < width) {
                destination.buffer.put(rowStart + x, grayOf(argb[index]).toByte())
                index++
                x++
            }
            y++
        }
        return true
    }
}
