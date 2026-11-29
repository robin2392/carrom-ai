package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardPoint
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.min

/**
 * Whether a disc can travel along a straight corridor without touching anything.
 *
 * ### Two independent corridors
 * A shot has two legs and they are **not** the same question:
 *
 * - **incoming**: the striker travels from its baseline position to the ghost/contact point. The
 *   moving disc is the striker ([ShotPlan.strikerRadius] wide), and the target coin is *not* an
 *   obstacle - hitting it is the point.
 * - **outgoing**: the struck coin travels from its position to the pocket. The moving disc is the
 *   coin, and the striker stays out of its way only if it physically does.
 *
 * Both are computed against every other piece on the board, and the worse of the two decides the
 * shot. A corridor with a negative margin does not merely score badly: the plan is refused, because a
 * brush with another piece changes the coin's direction completely.
 *
 * ### What a "margin" is, exactly
 * `distance(obstacle centre, corridor centre line) - obstacle radius - moving radius`: the free gap
 * between the two discs at the closest approach. Zero means they graze; negative means they overlap on
 * the line, i.e. the shot is obstructed.
 *
 * ### Rails
 * Only the **incoming** corridor's rail clearance is tested, at its two endpoints: the playable surface
 * is convex, so for a straight segment a disc's minimum distance to an edge is attained at an
 * endpoint. The outgoing corridor runs from one interior point (the coin) to the pocket, which is
 * itself inside the square, so it cannot leave the board; a coin resting against a rail is a normal
 * board state and must not be refused. The pocket *mouth* is a separate, explicitly approximate test
 * ([ShotGeometry.approachDegrees]), not a rail test.
 *
 * Pure Kotlin, JVM-tested in `PathClearanceTest`.
 */
internal object PathClearance {

    /** One corridor's verdict: its worst free gap, what caused it, and whether a rail was involved. */
    internal class Corridor(
        val margin: Double,
        /** Id of the piece at the closest approach, or null when the rail is the constraint. */
        val blockerId: Int?,
        val railLimited: Boolean,
    ) {

        val blocked: Boolean
            get() = margin < 0.0

        fun describe(): String = String.format(
            Locale.ROOT,
            "margin %.3f%s%s",
            margin,
            blockerId?.let { " blocked by #$it" } ?: "",
            if (railLimited) " (rail)" else "",
        )
    }

    /** Shortest distance from [point] to the segment [a]-[b] (not the infinite line). */
    fun distanceToSegment(point: BoardPoint, a: BoardPoint, b: BoardPoint): Double {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared <= BoardPoint.EPSILON) return hypot(point.x - a.x, point.y - a.y)
        val t = (((point.x - a.x) * dx + (point.y - a.y) * dy) / lengthSquared).coerceIn(0.0, 1.0)
        val px = a.x + t * dx
        val py = a.y + t * dy
        return hypot(point.x - px, point.y - py)
    }

    /** Free gap between the moving disc and one obstacle along the corridor. */
    fun margin(start: BoardPoint, end: BoardPoint, movingRadius: Double, obstacle: ShotDisc): Double =
        distanceToSegment(obstacle.center, start, end) - obstacle.radius - movingRadius

    /** Worst gap over [obstacles], with the piece that caused it. */
    fun corridor(
        start: BoardPoint,
        end: BoardPoint,
        movingRadius: Double,
        obstacles: List<ShotDisc>,
    ): Corridor {
        var best = Double.POSITIVE_INFINITY
        var blocker: Int? = null
        for (obstacle in obstacles) {
            val gap = margin(start, end, movingRadius, obstacle)
            if (gap < best) {
                best = gap
                blocker = obstacle.id
            }
        }
        if (!best.isFinite()) best = Double.POSITIVE_INFINITY
        return Corridor(best, blocker, railLimited = false)
    }

    /** How far a disc of [radius] at [point] is from the nearest playable edge. */
    fun railMargin(point: BoardPoint, radius: Double): Double = min(
        min(point.x - radius, 1.0 - radius - point.x),
        min(point.y - radius, 1.0 - radius - point.y),
    )

    /**
     * The incoming corridor: pieces **and** the rails at both endpoints.
     *
     * The contact point is deliberately included in the rail test: a ghost point hanging off the
     * board's edge is not a place the striker's centre can be.
     */
    fun incoming(
        striker: BoardPoint,
        contact: BoardPoint,
        strikerRadius: Double,
        obstacles: List<ShotDisc>,
    ): Corridor {
        val pieces = corridor(striker, contact, strikerRadius, obstacles)
        val rail = min(railMargin(striker, strikerRadius), railMargin(contact, strikerRadius))
        if (rail < pieces.margin) {
            return Corridor(rail, blockerId = null, railLimited = true)
        }
        return pieces
    }
}
