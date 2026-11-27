package com.robin.carromai.vision.model

/**
 * A rectangular region of interest, in pixels of whichever image it is applied to.
 *
 * [right] and [bottom] are **exclusive**, matching how crops and buffer offsets are actually used:
 * a region of `Roi(0, 0, width, height)` covers every pixel of an image and never reads one past
 * the end. Nothing here is Android-specific, so crop arithmetic can be tested on the JVM.
 *
 * A region may be empty (`width` or `height` == 0) or lie partly outside its image; callers use
 * [clippedTo] rather than trusting the values they were given, because a crop configured for one
 * screen orientation or resolution will eventually be used with another.
 */
internal data class Roi(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
) {

    /** First column that is *not* part of the region. */
    val right: Int
        get() = left + width

    /** First row that is *not* part of the region. */
    val bottom: Int
        get() = top + height

    val isEmpty: Boolean
        get() = width <= 0 || height <= 0

    /**
     * This region restricted to an image of [boundsWidth] x [boundsHeight].
     *
     * Out-of-range coordinates are clamped rather than rejected: a crop that was valid for the
     * previous frame size must degrade to "less of the image" instead of dropping the frame.
     */
    fun clippedTo(boundsWidth: Int, boundsHeight: Int): Roi {
        val maxRight = boundsWidth.coerceAtLeast(0)
        val maxBottom = boundsHeight.coerceAtLeast(0)

        val clampedLeft = left.coerceIn(0, maxRight)
        val clampedTop = top.coerceIn(0, maxBottom)
        val clampedRight = right.coerceIn(clampedLeft, maxRight)
        val clampedBottom = bottom.coerceIn(clampedTop, maxBottom)

        return Roi(clampedLeft, clampedTop, clampedRight - clampedLeft, clampedBottom - clampedTop)
    }

    override fun toString(): String = "[$left,$top ${width}x$height]"

    companion object {
        /** The whole of an image of the given size. */
        fun full(width: Int, height: Int): Roi = Roi(0, 0, width, height)
    }
}
