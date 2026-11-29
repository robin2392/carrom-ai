package com.robin.carromai.vision.board

import java.util.Locale
import kotlin.math.hypot

/**
 * A point in one of the three coordinate systems this milestone uses.
 *
 * The systems are named where they are used, never guessed from the numbers:
 *
 * - **screen** (or *analysis*) coordinates: pixels of the captured frame (or of the scaled analysis
 *   image the detector ran on), `x` right, `y` down, origin top-left, size `imageWidth x imageHeight`;
 * - **board** coordinates: normalized 0..1 over the **playable surface**, `(0,0)` top-left,
 *   `(1,0)` top-right, `(1,1)` bottom-right, `(0,1)` bottom-left, in the board's own reading
 *   orientation - so the same physical pocket has the same board coordinate in portrait and in
 *   landscape;
 * - **rectified** coordinates: pixels of the top-down warp of the playable surface, `0..warpSize`.
 *
 * Plain Kotlin on purpose: all the geometry, validation and transform arithmetic is unit-tested on
 * the JVM, without OpenCV or a device.
 */
internal data class BoardPoint(val x: Double, val y: Double) {

    fun distanceTo(other: BoardPoint): Double = hypot(x - other.x, y - other.y)

    fun isFinite(): Boolean = x.isFinite() && y.isFinite()

    operator fun plus(other: BoardPoint): BoardPoint = BoardPoint(x + other.x, y + other.y)

    operator fun minus(other: BoardPoint): BoardPoint = BoardPoint(x - other.x, y - other.y)

    operator fun times(scale: Double): BoardPoint = BoardPoint(x * scale, y * scale)

    /** Unit vector towards [other], or null when the two points coincide. */
    fun directionTo(other: BoardPoint): BoardPoint? {
        val dx = other.x - x
        val dy = other.y - y
        val length = hypot(dx, dy)
        if (length <= EPSILON) return null
        return BoardPoint(dx / length, dy / length)
    }

    /** True when this point is within [tolerance] pixels of an image of [width] x [height]. */
    fun isInside(width: Int, height: Int, tolerance: Double = 0.0): Boolean =
        x >= -tolerance && y >= -tolerance &&
            x <= width - 1 + tolerance && y <= height - 1 + tolerance

    override fun toString(): String = String.format(Locale.ROOT, "(%.1f, %.1f)", x, y)

    companion object {
        const val EPSILON = 1e-9
    }
}

/**
 * The four corners of a rectangle in perspective, always in the same order:
 * [topLeft], [topRight], [bottomRight], [bottomLeft].
 *
 * The order is the contract every other part of the milestone relies on: a `BoardQuad` is never
 * built from an unordered set (see `QuadGeometry.order`), so "corner 0" always means the board's
 * top-left corner in its reading orientation.
 */
internal data class BoardQuad(
    val topLeft: BoardPoint,
    val topRight: BoardPoint,
    val bottomRight: BoardPoint,
    val bottomLeft: BoardPoint,
) {

    /** The corners in order, for loops and logging. */
    val corners: List<BoardPoint>
        get() = listOf(topLeft, topRight, bottomRight, bottomLeft)

    /** Mean of the top and bottom edge lengths: the quad's horizontal extent. */
    val width: Double
        get() = (topLeft.distanceTo(topRight) + bottomLeft.distanceTo(bottomRight)) / 2.0

    /** Mean of the left and right edge lengths: the quad's vertical extent. */
    val height: Double
        get() = (topLeft.distanceTo(bottomLeft) + topRight.distanceTo(bottomRight)) / 2.0

    /** Longest edge, used for the "is this large enough to matter" checks. */
    val longestEdge: Double
        get() = listOf(
            topLeft.distanceTo(topRight),
            topRight.distanceTo(bottomRight),
            bottomRight.distanceTo(bottomLeft),
            bottomLeft.distanceTo(topLeft),
        ).max()

    val centroid: BoardPoint
        get() = BoardPoint(
            (topLeft.x + topRight.x + bottomRight.x + bottomLeft.x) / 4.0,
            (topLeft.y + topRight.y + bottomRight.y + bottomLeft.y) / 4.0,
        )

    /** Shoelace area in pixels squared; positive for the TL,TR,BR,BL winding in a y-down image. */
    val area: Double
        get() = QuadGeometry.areaOf(corners)

    /** Ratio of the longer to the shorter mean side; 1.0 for a square seen face on. */
    val sideRatio: Double
        get() {
            val w = width
            val h = height
            if (w <= BoardPoint.EPSILON || h <= BoardPoint.EPSILON) return Double.POSITIVE_INFINITY
            return maxOf(w, h) / minOf(w, h)
        }

    fun allFinite(): Boolean = corners.all { it.isFinite() }

    /**
     * The same quad shrunk towards its centroid by [fraction] of each side.
     *
     * This is the **fallback** playable region, used only when no inner boundary is visible in the
     * image. It is deliberately not the primary method: a real carrom board's frame has a definite
     * width that this ratio only approximates.
     */
    fun insetTowardsCentre(fraction: Double): BoardQuad {
        val centre = centroid
        fun shrink(point: BoardPoint): BoardPoint =
            BoardPoint(
                x = point.x + (centre.x - point.x) * fraction,
                y = point.y + (centre.y - point.y) * fraction,
            )
        return BoardQuad(
            topLeft = shrink(topLeft),
            topRight = shrink(topRight),
            bottomRight = shrink(bottomRight),
            bottomLeft = shrink(bottomLeft),
        )
    }

    fun scaled(scale: Double): BoardQuad = BoardQuad(
        topLeft = topLeft * scale,
        topRight = topRight * scale,
        bottomRight = bottomRight * scale,
        bottomLeft = bottomLeft * scale,
    )

    override fun toString(): String = "BoardQuad[$topLeft $topRight $bottomRight $bottomLeft]"

    companion object {
        /** The unit square in board coordinates: the target of the perspective transform. */
        val UNIT: BoardQuad = BoardQuad(
            topLeft = BoardPoint(0.0, 0.0),
            topRight = BoardPoint(1.0, 0.0),
            bottomRight = BoardPoint(1.0, 1.0),
            bottomLeft = BoardPoint(0.0, 1.0),
        )
    }
}
