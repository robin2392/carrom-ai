package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.board.BoardPoint
import java.util.Locale
import kotlin.math.hypot

/**
 * One pocket as the simulator consumes it: where the mouth's centre is, how big it is, and how
 * firmly the vision layer measured it.
 *
 * [corner] is carried so a simulated pocket can be named the same way the shot planner names it
 * ("top-left"); it is nullable because a test (or a later mode) may place a pocket without a corner.
 */
internal data class PhysicsPocket(
    val center: BoardPoint,
    val radius: Double,
    val corner: BoardCorner? = null,
    val confidence: Double = 1.0,
) {

    init {
        require(center.isFinite()) { "a pocket needs a finite centre" }
        require(radius > 0.0 && radius < 0.5) { "a pocket radius is a fraction of the board" }
        require(confidence in 0.0..1.0) { "pocket confidence must be in 0..1" }
    }

    fun label(): String = corner?.label ?: String.format(Locale.ROOT, "(%.3f,%.3f)", center.x, center.y)

    override fun toString(): String = String.format(
        Locale.ROOT,
        "pocket %s (%.3f,%.3f r=%.3f c=%.2f)",
        label(),
        center.x,
        center.y,
        radius,
        confidence,
    )
}

/**
 * The physical board: a square playable surface, its four rails, and its pockets.
 *
 * ### Geometry, stated precisely
 * The playable surface is the unit square `0..1` in both axes, which is the same coordinate system
 * [com.robin.carromai.vision.board.BoardPoint] already defines for the rectified board. A disc of
 * radius `r` therefore stays inside while its centre is within `[r, 1-r]` on each axis; those four
 * limits **are** the rails, and the simulator reflects off them with
 * [PhysicsParams.restitutionRail].
 *
 * ### Pockets, and what is deliberately approximate
 * A pocket is modelled as a circle at the measured mouth centre with the measured radius: a disc is
 * captured when its centre enters `radius * pocketCaptureFactor`. The real mouth is a shaped hole
 * between the rails, with jaws, and a disc can rattle in one without dropping; none of that is
 * modelled yet, so capture is an **approximation** that only gets better with S9's captures.
 *
 * Capture is tested *continuously* along the disc's path and before the rails, so a disc heading for
 * a corner drops instead of bouncing off the rail behind the pocket. A disc whose radius exceeds the
 * measured pocket radius is never captured: it cannot fit, and pretending it can would fabricate a
 * pot.
 */
internal class PhysicsBoard(
    val pockets: List<PhysicsPocket> = emptyList(),
) {

    init {
        require(pockets.all { it.center.isFinite() }) { "every pocket needs a finite centre" }
    }

    /** The radius at which [pocket] captures a disc, for the given capture share. */
    fun captureRadius(pocket: PhysicsPocket, params: PhysicsParams): Double =
        pocket.radius * params.pocketCaptureFactor

    /** The pocket that would capture a disc centred at [point], if any. Nearest wins on overlap. */
    fun captureAt(point: BoardPoint, discRadius: Double, params: PhysicsParams): PhysicsPocket? {
        var best: PhysicsPocket? = null
        var bestDistance = Double.POSITIVE_INFINITY
        for (pocket in pockets) {
            if (discRadius > pocket.radius) continue
            val distance = hypot(point.x - pocket.center.x, point.y - pocket.center.y)
            if (distance <= captureRadius(pocket, params) && distance < bestDistance) {
                best = pocket
                bestDistance = distance
            }
        }
        return best
    }

    /** The four corners as pockets, for tests and as the fallback when no mouth was measured. */
    companion object {

        val EMPTY = PhysicsBoard(emptyList())

        /**
         * Four corner pockets at [inset] from each corner, with [radius].
         *
         * The defaults match the measured layouts (the mouth centre sits a little inside the corner
         * and is about two coin radii across). They are a **fallback**: a real frame should pass its
         * measured pockets, and this exists so a synthetic test can state its board in one line.
         */
        fun fourCorners(
            inset: Double = 0.045,
            radius: Double = 0.042,
            confidence: Double = 1.0,
        ): PhysicsBoard = PhysicsBoard(
            BoardCorner.entries.map { corner ->
                PhysicsPocket(
                    center = BoardPoint(
                        corner.normalized.x + corner.inwardX * inset,
                        corner.normalized.y + corner.inwardY * inset,
                    ),
                    radius = radius,
                    corner = corner,
                    confidence = confidence,
                )
            },
        )

        /** The pockets of one board without corners, e.g. a mid-table test pocket. */
        fun at(vararg pockets: PhysicsPocket): PhysicsBoard = PhysicsBoard(pockets.toList())
    }
}
