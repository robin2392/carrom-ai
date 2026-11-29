package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardPoint

/**
 * Every physical constant of the S1 board model, in one validated place.
 *
 * ### Units
 * The simulator works entirely in **board coordinates**: the playable surface is the unit square, so
 * lengths are shares of the board side, times are seconds, and speeds are board sides per second.
 * That keeps the model independent of the screen resolution and of the capture scale, exactly like
 * the shot planner's geometry.
 *
 * ### Status: uncalibrated
 * Nothing here has been fitted to recorded Carrom Pool shots. The values are plausible
 * (a coin is ~3.1 cm across on a ~74 cm playing surface, so a radius near 0.021; the striker is the
 * larger disc) and physically consistent, but [rollingDeceleration], [restitutionDisc],
 * [restitutionRail] and the strike-speed mapping are **estimates**. Anything derived from them -
 * predicted travel, predicted pocketing - must be labelled an estimate until S9 records real shots
 * and replaces these numbers. [calibrated] exists so callers can say so instead of guessing.
 *
 * ### Rails are a configurable model, not a law
 * Carrom rails are cushioned and not perfectly elastic, so [restitutionRail] is deliberately below
 * 1 and is expected to be revised by calibration. A value of 1.0 is supported for idealized tests
 * only.
 */
internal data class PhysicsParams(
    /** Striker radius as a share of the playable side. */
    val strikerRadius: Double = 0.0338,
    /** Coin radius as a share of the playable side. */
    val coinRadius: Double = 0.0217,
    /** Normal restitution of a disc-disc impact: 1 is perfectly elastic, 0 fully inelastic. */
    val restitutionDisc: Double = 0.92,
    /** Normal restitution of a disc-rail impact. */
    val restitutionRail: Double = 0.72,
    /**
     * Rolling deceleration, in board sides per second squared.
     *
     * Modelled as *constant* deceleration along the direction of travel (the disc's heading does not
     * change while it rolls), which is the simplest model that makes a disc stop. Real deceleration
     * depends on the board's polish and the disc's speed; calibration replaces this.
     */
    val rollingDeceleration: Double = 1.60,
    /** Speed below which a disc is treated as stopped, in board sides per second. */
    val minSpeed: Double = 0.004,
    /** Share of a pocket's measured radius at which a disc is captured. */
    val pocketCaptureFactor: Double = 0.85,
    /** Integrator tick, in seconds. Collisions are solved exactly *within* a tick. */
    val timeStepSeconds: Double = 1.0 / 240.0,
    /** Longest simulated time for one shot, in seconds. */
    val timeLimitSeconds: Double = 10.0,
    /** Upper bound on recorded collision events; a bound, not a quality target. */
    val maxEvents: Int = 400,
    /** Extra separation applied after resolving an impact, to stop re-contact chatter. */
    val penetrationSlop: Double = 1e-9,
    /** Strike speed at power 0. Estimated. */
    val minStrikeSpeed: Double = 0.40,
    /** Strike speed at power 1. Estimated. */
    val maxStrikeSpeed: Double = 6.00,
    /** Times closer than this are treated as simultaneous and resolved together. */
    val eventTimeEpsilon: Double = 1e-9,
) {

    init {
        require(strikerRadius > 0.0 && strikerRadius < 0.5) { "strikerRadius must be a fraction of the board" }
        require(coinRadius > 0.0 && coinRadius < 0.5) { "coinRadius must be a fraction of the board" }
        require(restitutionDisc in 0.0..1.0) { "restitutionDisc must be in 0..1" }
        require(restitutionRail in 0.0..1.0) { "restitutionRail must be in 0..1" }
        require(rollingDeceleration >= 0.0) { "rollingDeceleration cannot be negative" }
        require(minSpeed >= 0.0) { "minSpeed cannot be negative" }
        require(pocketCaptureFactor in 0.0..1.0) { "pocketCaptureFactor must be a share" }
        require(timeStepSeconds > 0.0) { "timeStepSeconds must be positive" }
        require(timeLimitSeconds > 0.0) { "timeLimitSeconds must be positive" }
        require(maxEvents >= 1) { "maxEvents must allow at least one impact" }
        require(penetrationSlop >= 0.0) { "penetrationSlop cannot be negative" }
        require(minStrikeSpeed >= 0.0) { "minStrikeSpeed cannot be negative" }
        require(maxStrikeSpeed >= minStrikeSpeed) { "maxStrikeSpeed must not be below minStrikeSpeed" }
        require(eventTimeEpsilon > 0.0) { "eventTimeEpsilon must be positive" }
    }

    /**
     * Speed in board sides per second for a planner power in 0..1.
     *
     * Linear on purpose: until S9 measures real shots there is no evidence for a curve, and a
     * straight mapping is the one that can be inverted when calibration starts. **Estimated.**
     */
    fun strikeSpeed(power: Double): Double {
        val clamped = power.coerceIn(0.0, 1.0)
        return minStrikeSpeed + (maxStrikeSpeed - minStrikeSpeed) * clamped
    }

    /** True when these constants came from recorded shots. Always false until S9. */
    val calibrated: Boolean
        get() = false

    /** The velocity of a strike: [power] along the unit [direction]. */
    fun strikeVelocity(direction: BoardPoint, power: Double): BoardPoint {
        val length = kotlin.math.hypot(direction.x, direction.y)
        if (length <= BoardPoint.EPSILON) return BoardPoint(0.0, 0.0)
        val speed = strikeSpeed(power)
        return BoardPoint(direction.x / length * speed, direction.y / length * speed)
    }
}
