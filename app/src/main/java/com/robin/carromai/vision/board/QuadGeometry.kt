package com.robin.carromai.vision.board

import kotlin.math.abs
import kotlin.math.hypot

/** Why a candidate quadrilateral was refused. Never shown as a detection. */
internal enum class BoardRejection(val message: String) {
    DEGENERATE("degenerate quadrilateral"),
    NON_CONVEX("non-convex quadrilateral"),
    SELF_INTERSECTING("self-intersecting quadrilateral"),
    OUT_OF_BOUNDS("corners outside the frame"),
    TOO_SMALL("board too small in the frame"),
    IMPLAUSIBLE_ASPECT("implausible side ratio"),
    TOO_SKEWED("quadrilateral fills too little of its box"),
    CLIPPED_AT_BORDER("quadrilateral is clipped by the frame edge"),
    ;

    fun describe(): String = message
}

/**
 * Corner ordering, quadrilateral validation and geometric scoring - the part of detection that is
 * pure arithmetic and therefore JVM-tested without an image.
 *
 * ### Why ordering is done by extremes
 * OpenCV hands back contour points in whatever order the contour happened to be traced, sometimes
 * clockwise and sometimes not. Sorting by angle around the centroid also works, but is ambiguous for
 * a nearly square quad. The extreme-point rule is deterministic and needs no tolerance:
 *
 * - smallest `x + y` -> top-left,
 * - largest `x + y` -> bottom-right,
 * - largest `x - y` -> top-right,
 * - smallest `x - y` -> bottom-left.
 *
 * It is exact for any convex quadrilateral whose corners are the four extremes, which is the case for
 * a board seen at any modest rotation and any perspective. When two roles resolve to the same point
 * (a degenerate or diamond-shaped candidate) the answer is null instead of a guessed order.
 */
internal object QuadGeometry {

    /**
     * Orders four unordered corners into a [BoardQuad], or null when they do not form a convex
     * quadrilateral.
     */
    fun order(points: List<BoardPoint>): BoardQuad? {
        if (points.size != 4) return null
        if (points.any { !it.isFinite() }) return null

        val topLeft = points.minByOrNull { it.x + it.y } ?: return null
        val bottomRight = points.maxByOrNull { it.x + it.y } ?: return null
        val topRight = points.maxByOrNull { it.x - it.y } ?: return null
        val bottomLeft = points.minByOrNull { it.x - it.y } ?: return null

        val roles = listOf(topLeft, topRight, bottomRight, bottomLeft)
        // Two roles on the same point means the shape has a collapsed corner or a diamond orientation.
        if (roles.toSet().size != 4) return null

        val quad = BoardQuad(topLeft, topRight, bottomRight, bottomLeft)
        if (!quad.allFinite()) return null
        return if (isConvex(quad)) quad else null
    }

    /** Shoelace area of an ordered polygon; positive for TL,TR,BR,BL winding in a y-down image. */
    fun areaOf(corners: List<BoardPoint>): Double {
        if (corners.size < 3) return 0.0
        var twice = 0.0
        for (index in corners.indices) {
            val current = corners[index]
            val next = corners[(index + 1) % corners.size]
            twice += current.x * next.y - next.x * current.y
        }
        return abs(twice) / 2.0
    }

    /** True when every interior angle turns the same way and none of them is flat. */
    fun isConvex(quad: BoardQuad): Boolean {
        val corners = quad.corners
        var sign = 0
        for (index in corners.indices) {
            val a = corners[index]
            val b = corners[(index + 1) % corners.size]
            val c = corners[(index + 2) % corners.size]
            val cross = cross(a, b, c)
            val scale = a.distanceTo(b) * b.distanceTo(c)
            // A flat corner (cross ~ 0) is not a quadrilateral corner at all.
            if (scale <= BoardPoint.EPSILON || abs(cross) <= scale * FLAT_CORNER_EPSILON) return false
            val current = if (cross > 0.0) 1 else -1
            if (sign == 0) sign = current else if (sign != current) return false
        }
        return true
    }

    /** True when two of the four sides cross each other (a bow-tie). */
    fun isSelfIntersecting(quad: BoardQuad): Boolean {
        val p = quad.corners
        // Opposite sides only: adjacent sides always share a corner.
        return segmentsIntersect(p[0], p[1], p[2], p[3]) ||
            segmentsIntersect(p[1], p[2], p[3], p[0])
    }

    /**
     * The first reason this candidate is not a believable board, or null when it is.
     *
     * @param imageWidth width of the image the corners were found in.
     * @param imageHeight height of that image.
     */
    fun rejection(
        quad: BoardQuad,
        imageWidth: Int,
        imageHeight: Int,
        params: BoardParams,
    ): BoardRejection? {
        if (!quad.allFinite()) return BoardRejection.DEGENERATE
        if (imageWidth <= 0 || imageHeight <= 0) return BoardRejection.DEGENERATE

        val area = quad.area
        if (!area.isFinite() || area <= 1.0) return BoardRejection.DEGENERATE
        if (!isConvex(quad)) return BoardRejection.NON_CONVEX
        if (isSelfIntersecting(quad)) return BoardRejection.SELF_INTERSECTING

        val tolerance = maxOf(imageWidth, imageHeight) * params.boundsTolerance
        if (quad.corners.any { !it.isInside(imageWidth, imageHeight, tolerance) }) {
            return BoardRejection.OUT_OF_BOUNDS
        }

        val diagonal = hypot(imageWidth.toDouble(), imageHeight.toDouble())
        if (quad.longestEdge < diagonal * params.minEdgeFraction) return BoardRejection.TOO_SMALL

        val frameArea = imageWidth.toDouble() * imageHeight
        val areaFraction = area / frameArea
        if (areaFraction < params.minAreaFraction) return BoardRejection.TOO_SMALL
        if (areaFraction > params.maxAreaFraction) return BoardRejection.DEGENERATE

        if (quad.sideRatio > params.maxSideRatio) return BoardRejection.IMPLAUSIBLE_ASPECT

        // A board that touches the frame edge in two or more corners was not traced around: the
        // contour was cut off by the image border, so its quad is the frame, not the board. A real
        // game board always leaves a margin (measured: ~2 % of the width on the target game).
        // Corners outside the frame are not counted here: they are the bounds tolerance's business.
        val borderMargin = minOf(imageWidth, imageHeight) * params.borderHugFraction
        fun hugging(value: Double, limit: Int): Boolean =
            (value >= 0.0 && value <= borderMargin) ||
                (value <= limit - 1.0 && value >= limit - 1.0 - borderMargin)
        val clipped = quad.corners.count { hugging(it.x, imageWidth) || hugging(it.y, imageHeight) }
        if (clipped >= 2) return BoardRejection.CLIPPED_AT_BORDER

        // A quad that only fills a small part of its own bounding box is extremely skewed: a board
        // seen almost edge-on is not something this stage should accept.
        val boxArea = boundingBoxArea(quad)
        if (boxArea > 0.0 && area / boxArea < params.minBoxFill) return BoardRejection.TOO_SKEWED

        return null
    }

    /**
     * How believable a validated candidate is, 0..1.
     *
     * Three independent geometric facts, weighted: how much of the frame it covers (the board is a
     * large object), how square its sides are (perspective changes this, but not without limit), and
     * how close its corners are to right angles. Purely geometric - the image evidence is scored by
     * the detector before this is applied.
     */
    fun score(quad: BoardQuad, imageWidth: Int, imageHeight: Int, params: BoardParams): Double {
        val frameArea = imageWidth.toDouble() * imageHeight
        val areaFraction = if (frameArea <= 0.0) 0.0 else quad.area / frameArea
        val areaScore = clamp01(
            (areaFraction - params.minAreaFraction) /
                (params.saturatedAreaFraction - params.minAreaFraction),
        )

        val aspectScore = clamp01(
            1.0 - (quad.sideRatio - 1.0) / (params.maxSideRatio - 1.0),
        )

        val rightAngles = (0 until 4).map { cosineAt(quad, it) }
        val angleScore = clamp01(1.0 - rightAngles.average())

        return 0.50 * areaScore + 0.20 * aspectScore + 0.30 * angleScore
    }

    /** |cos| of the angle at corner [index]; 0 for a perfect right angle. */
    fun cosineAt(quad: BoardQuad, index: Int): Double {
        val corners = quad.corners
        val corner = corners[index]
        val previous = corners[(index + 3) % 4]
        val next = corners[(index + 1) % 4]

        val a = corner.directionTo(previous) ?: return 1.0
        val b = corner.directionTo(next) ?: return 1.0
        return abs(a.x * b.x + a.y * b.y)
    }

    /**
     * Largest angle, in degrees, between corresponding sides of two quads.
     *
     * A carrom board's playing surface is a rectangle *inside* the frame, printed parallel to it (and,
     * on a game screen, drawn concentric with it). Any inner quadrilateral that is rotated relative to
     * the frame is not that surface: on a real cross-game frame the detector locked onto a quad that
     * was ~4-6 deg off and 30-60 px away from the visible inner line. Comparing side directions is
     * enough to reject it without touching the outer board - which was correct all along.
     */
    fun sideAngleDegrees(outer: BoardQuad, inner: BoardQuad): Double {
        var worst = 0.0
        for (index in 0 until 4) {
            val a = outer.corners[index]
            val b = outer.corners[(index + 1) % 4]
            val c = inner.corners[index]
            val d = inner.corners[(index + 1) % 4]
            val aDir = a.directionTo(b) ?: return Double.POSITIVE_INFINITY
            val bDir = c.directionTo(d) ?: return Double.POSITIVE_INFINITY
            val dot = (aDir.x * bDir.x + aDir.y * bDir.y).coerceIn(-1.0, 1.0)
            val degrees = Math.toDegrees(kotlin.math.acos(dot))
            val angle = minOf(degrees, 180.0 - degrees)
            if (angle > worst) worst = angle
        }
        return worst
    }

    /** True when [inner] is parallel to [outer] within [maxDegrees]. */
    fun isAligned(outer: BoardQuad, inner: BoardQuad, maxDegrees: Double): Boolean =
        sideAngleDegrees(outer, inner) <= maxDegrees

    /**
     * Largest corner displacement between two detections, relative to the diagonal of [a].
     *
     * Corner-by-corner on purpose: both quads are ordered, so comparing them pairwise is meaningful,
     * and a board that jumped gives a large number even when its area barely changed.
     */
    fun cornerDeviation(a: BoardQuad, b: BoardQuad): Double {
        val diagonal = hypot(a.width, a.height)
        if (diagonal <= BoardPoint.EPSILON) return Double.POSITIVE_INFINITY
        var worst = 0.0
        for (index in 0 until 4) {
            val distance = a.corners[index].distanceTo(b.corners[index])
            if (distance > worst) worst = distance
        }
        return worst / diagonal
    }

    /** True when every corner of [inner] lies inside [outer] (with a small tolerance). */
    fun contains(outer: BoardQuad, inner: BoardQuad, tolerance: Double = 0.0): Boolean =
        inner.corners.all { containsPoint(outer, it, tolerance) }

    /** Point-in-convex-polygon test, using the same turn direction on every edge. */
    fun containsPoint(quad: BoardQuad, point: BoardPoint, tolerance: Double = 0.0): Boolean {
        val corners = quad.corners
        var sign = 0
        for (index in corners.indices) {
            val a = corners[index]
            val b = corners[(index + 1) % corners.size]
            val cross = (b.x - a.x) * (point.y - a.y) - (b.y - a.y) * (point.x - a.x)
            if (abs(cross) <= tolerance) continue
            val current = if (cross > 0.0) 1 else -1
            if (sign == 0) sign = current else if (sign != current) return false
        }
        return true
    }

    /** Area of the axis-aligned box that encloses the quad. */
    fun boundingBoxArea(quad: BoardQuad): Double {
        val xs = quad.corners.map { it.x }
        val ys = quad.corners.map { it.y }
        return (xs.max() - xs.min()) * (ys.max() - ys.min())
    }

    private fun cross(a: BoardPoint, b: BoardPoint, c: BoardPoint): Double =
        (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)

    private fun segmentsIntersect(
        p1: BoardPoint,
        p2: BoardPoint,
        p3: BoardPoint,
        p4: BoardPoint,
    ): Boolean {
        val d1 = orientation(p3, p4, p1)
        val d2 = orientation(p3, p4, p2)
        val d3 = orientation(p1, p2, p3)
        val d4 = orientation(p1, p2, p4)

        if (((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) &&
            ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))
        ) {
            return true
        }
        return false
    }

    private fun orientation(a: BoardPoint, b: BoardPoint, c: BoardPoint): Double =
        (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)

    private fun clamp01(value: Double): Double = when {
        value.isNaN() -> 0.0
        value < 0.0 -> 0.0
        value > 1.0 -> 1.0
        else -> value
    }

    /** cos of a corner this close to flat is treated as "not a corner". */
    private const val FLAT_CORNER_EPSILON = 1e-6
}
