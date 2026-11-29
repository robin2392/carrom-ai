package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.screen.PlayerSide
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.min

/**
 * The pure geometry of one shot: ghost-ball contact, cut angle, and the striker's legal baseline
 * placement.
 *
 * ### The model, stated honestly
 * M5 uses the **ghost-ball** construction, which is the standard aim-point model and is exact for two
 * equal-height, frictionless discs on a plane: at the moment of contact the striker's centre and the
 * coin's centre are `rs + rc` apart, and a struck coin leaves along the line of centres. So to send a
 * coin at a pocket, the striker must arrive with its centre at
 *
 * ```
 * u = unit(pocket - coin)              // the coin's travel direction
 * G = coin - u * (coinRadius + strikerRadius)
 * ```
 *
 * and the shot is aimed from the striker's centre at `G`. The cut angle is the angle between that
 * aim and `u`: 0° is a full-ball hit (all of the striker's speed along the coin's line), 90° cannot
 * move the coin at all.
 *
 * What the model deliberately does not claim: no spin, no cushion rebound, no friction-dependent
 * throw, no pocket-jaw collision. Those are the reasons [ShotPlan.power] and the pocket-approach
 * test are marked as estimates/approximations rather than measurements.
 *
 * Pure Kotlin, no Android or OpenCV types, JVM-tested in `ShotGeometryTest`.
 */
internal object ShotGeometry {

    /** Unit vector from [from] towards [to], or null when the two points coincide. */
    fun unit(from: BoardPoint, to: BoardPoint): BoardPoint? {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val length = hypot(dx, dy)
        if (length <= BoardPoint.EPSILON) return null
        return BoardPoint(dx / length, dy / length)
    }

    /**
     * The striker centre at impact for [coin] to travel towards [pocket], or null when the coin is
     * already at the pocket (no direction to speak of).
     */
    fun ghostContact(coin: ShotDisc, strikerRadius: Double, pocket: ShotPocket): BoardPoint? {
        val direction = unit(coin.center, pocket.center) ?: return null
        val reach = coin.radius + strikerRadius
        return BoardPoint(
            x = coin.center.x - direction.x * reach,
            y = coin.center.y - direction.y * reach,
        )
    }

    /**
     * Angle in degrees between two vectors; 0 for the same direction, 90 for perpendicular.
     *
     * The inputs are normalised here rather than assumed: a caller passing an unnormalised direction
     * must get the geometric angle, not an angle silently scaled by its length.
     */
    fun angleDegrees(a: BoardPoint, b: BoardPoint): Double {
        val lengthA = hypot(a.x, a.y)
        val lengthB = hypot(b.x, b.y)
        if (lengthA <= BoardPoint.EPSILON || lengthB <= BoardPoint.EPSILON) return 0.0
        val dot = ((a.x * b.x + a.y * b.y) / (lengthA * lengthB)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(dot))
    }

    /** Cut angle: 0° is a full-ball hit, 90° cannot move the coin. */
    fun cutDegrees(aim: BoardPoint, coinDirection: BoardPoint): Double = angleDegrees(aim, coinDirection)

    /**
     * The legal placement line for the player's striker.
     *
     * The measured y is trusted **when it is inside the baseline band** - that is where the game
     * actually places the striker, so aiming from there matches what the player can do. A striker
     * that is not on either baseline (it stopped mid-board after a foul or a bounce) gives no legal
     * line, so the nominal baseline is used and the caller still reports the measured position
     * separately.
     */
    fun legalBaselineY(observedY: Double?, params: ShotParams = ShotParams()): Double =
        legalBaseline(observedY, PlayerSide.BOTTOM, params)

    /**
     * The legal placement coordinate for the player's striker, on any baseline.
     *
     * For a top/bottom baseline this is the striker's legal **y**, and [observed] is its measured y;
     * for a left/right baseline it is the legal **x**, and [observed] is its measured x.
     */
    fun legalBaseline(
        observed: Double?,
        side: PlayerSide,
        params: ShotParams = ShotParams(),
    ): Double {
        val nominal = nominalBaseline(side, params)
        if (observed == null || !observed.isFinite() || side == PlayerSide.UNKNOWN) return nominal
        // The band edges count as inside: a striker measured exactly at 0.71 must not be treated as
        // off-baseline because 0.8 - 0.09 is 0.7100000000000001 in binary floating point.
        val tolerance = BAND_EPSILON
        val inBand = observed >= nominal - params.baselineBand - tolerance &&
            observed <= nominal + params.baselineBand + tolerance
        return if (inBand) observed else nominal
    }

    /** The nominal legal baseline coordinate for a side. */
    fun nominalBaseline(side: PlayerSide, params: ShotParams = ShotParams()): Double = when (side) {
        PlayerSide.TOP, PlayerSide.LEFT -> params.baselineInset
        PlayerSide.BOTTOM, PlayerSide.RIGHT -> 1.0 - params.baselineInset
        PlayerSide.UNKNOWN -> params.baselineY
    }

    /**
     * Where on the baseline the striker should stand to make the shot as straight as possible.
     *
     * With no cut at all, the striker must lie on the line through the contact point along the coin's
     * travel direction (`S = G - u * L`, `L > 0`). Solving for the baseline row gives one ideal x;
     * when that solution is behind the contact point (the coin is closer to the player than the
     * pocket, so a straight hit from the bottom baseline is physically impossible) the fallback is
     * to stand directly in front of the contact point - the least acute legal shot.
     *
     * The result is always clamped to the legal span, so the reported cut angle is the cut the player
     * will actually have after placing the striker where the plan says.
     */
    fun strikerPlacement(
        contact: BoardPoint,
        coinDirection: BoardPoint,
        baselineY: Double,
        minX: Double,
        maxX: Double,
    ): BoardPoint = strikerPlacement(
        contact = contact,
        coinDirection = coinDirection,
        side = PlayerSide.BOTTOM,
        baseline = baselineY,
        minAlong = minX,
        maxAlong = maxX,
    )

    /**
     * Side-aware striker placement: the straightest legal position on the player's own baseline.
     *
     * `S = contact - direction * t`, with `t` chosen so the striker lies on the baseline line. For a
     * top/bottom baseline that line fixes **y** and the answer varies in x; for a left/right baseline
     * it fixes **x** and the answer varies in y. The free coordinate is clamped to the legal span, so
     * the cut angle reported is the cut the player will actually have after moving the striker there.
     */
    fun strikerPlacement(
        contact: BoardPoint,
        coinDirection: BoardPoint,
        side: PlayerSide,
        baseline: Double,
        minAlong: Double,
        maxAlong: Double,
    ): BoardPoint {
        if (side == PlayerSide.UNKNOWN) return contact
        if (side.horizontal) {
            var idealX = contact.x
            if (abs(coinDirection.y) > BoardPoint.EPSILON) {
                val distance = (contact.y - baseline) / coinDirection.y
                if (distance.isFinite() && distance > 0.0) {
                    idealX = contact.x - coinDirection.x * distance
                }
            }
            return BoardPoint(idealX.coerceIn(minAlong, maxAlong), baseline)
        }
        var idealY = contact.y
        if (abs(coinDirection.x) > BoardPoint.EPSILON) {
            val distance = (contact.x - baseline) / coinDirection.x
            if (distance.isFinite() && distance > 0.0) {
                idealY = contact.y - coinDirection.y * distance
            }
        }
        return BoardPoint(baseline, idealY.coerceIn(minAlong, maxAlong))
    }

    /** True when a disc of [radius] at [point] stays inside the playable surface. */
    fun insideBoard(point: BoardPoint, radius: Double, tolerance: Double = 0.0): Boolean =
        point.x - radius >= -tolerance &&
            point.y - radius >= -tolerance &&
            point.x + radius <= 1.0 + tolerance &&
            point.y + radius <= 1.0 + tolerance

    /**
     * How flat the coin's entry into the corner is, in degrees: 0 means the coin travels along the
     * corner's inward diagonal, i.e. straight through the mouth.
     *
     * **Approximation.** A carrom pocket is a round hole cut into the corner, and this planner does
     * not model its jaws: the test exists to refuse shots that would have to graze the rail to enter,
     * and its thresholds must be validated against real pocket openings before being trusted.
     */
    fun approachDegrees(pocket: ShotPocket, coinDirection: BoardPoint): Double {
        val diagonal = BoardPoint(pocket.corner.inwardX, pocket.corner.inwardY)
        val length = hypot(diagonal.x, diagonal.y)
        if (length <= BoardPoint.EPSILON) return 90.0
        val inward = BoardPoint(diagonal.x / length, diagonal.y / length)
        // The corner's diagonal is a line, not an arrow: a coin entering the pocket travels *outwards*
        // along it, which is 180 degrees from the inward direction. Fold the angle back so "straight
        // into the mouth" is 0 and "across the mouth" is 90, whichever way the corner points.
        val raw = angleDegrees(coinDirection, inward)
        return min(raw, 180.0 - raw)
    }

    /** Smaller of two numbers, for readability where a margin has several contributions. */
    fun worse(a: Double, b: Double): Double = min(a, b)

    /** Tolerance for band membership, so a boundary value cannot fall out because of float rounding. */
    private const val BAND_EPSILON = 1e-9

    override fun toString(): String = String.format(Locale.ROOT, "ShotGeometry(ghost-ball, baseline %.2f)", ShotParams().baselineY)
}
