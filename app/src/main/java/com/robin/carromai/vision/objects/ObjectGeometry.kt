package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import kotlin.math.sqrt

/**
 * The small geometric rules of object detection, kept out of the OpenCV class so they are unit-tested.
 *
 * The normalized convention is the board's: `(0,0)` top-left, `(1,0)` top-right, `(1,1)` bottom-right,
 * `(0,1)` bottom-left of the playable surface. A piece is inside the board when its **whole disc** is,
 * which is why [insideBoard] takes the radius: a coin half off the edge is not a board position the
 * later milestones can use.
 */
internal object ObjectGeometry {

    /** Warp pixel position -> normalized board coordinates. */
    fun normalize(xPx: Double, yPx: Double, warpSize: Int): BoardPoint {
        require(warpSize > 0) { "warpSize must be positive" }
        return BoardPoint(xPx / warpSize, yPx / warpSize)
    }

    /** Normalized board coordinates -> warp pixels. */
    fun toWarp(point: BoardPoint, warpSize: Int): Pair<Double, Double> =
        point.x * warpSize to point.y * warpSize

    /** True when the disc lies fully inside the playable square, with [margin] to spare. */
    fun insideBoard(center: BoardPoint, radius: Double, margin: Double = 0.0): Boolean =
        center.x - radius >= -margin &&
            center.y - radius >= -margin &&
            center.x + radius <= 1.0 + margin &&
            center.y + radius <= 1.0 + margin

    /** Centre-to-centre distance in board units. */
    fun distance(a: BoardPoint, b: BoardPoint): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return sqrt(dx * dx + dy * dy)
    }

    /**
     * Removes duplicates: two objects whose centres are closer than [overlapFraction] of the sum of
     * their radii are the same disc reported twice (a split that produced two cores inside one coin).
     * The object with the higher detection confidence is kept, so the survivor is the better-evidenced
     * one rather than an arbitrary first entry.
     */
    fun dedupe(
        objects: List<DetectedObject>,
        overlapFraction: Double = 0.6,
    ): List<DetectedObject> {
        if (objects.size < 2) return objects
        val sorted = objects.sortedByDescending { it.detectionConfidence }
        val kept = ArrayList<DetectedObject>(sorted.size)
        for (candidate in sorted) {
            val duplicate = kept.any { existing ->
                val limit = (existing.radius + candidate.radius) * overlapFraction
                distance(existing.center, candidate.center) < limit
            }
            if (!duplicate) kept.add(candidate)
        }
        // Ids are reassigned after the filter so they stay dense and in reading order.
        return kept
            .sortedWith(compareBy({ it.center.y }, { it.center.x }))
            .mapIndexed { index, object0 -> object0.copy(id = index) }
    }

    /** Radius of a normalized disc in pixels of a [warpSize] warp. */
    fun radiusPx(radius: Double, warpSize: Int): Double = radius * warpSize
}
