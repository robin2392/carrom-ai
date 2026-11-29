package com.robin.carromai.vision.shots

/**
 * Every tunable of shot calculation, in one place.
 *
 * The geometry numbers are **not** new measurements of the game; they restate the contracts M3/M4.5
 * already established, in the units the planner works in (board normalised to the playable surface):
 *
 * - the striker's baseline is `1 - baselineInset`, i.e. y = 0.80, with the band ±0.09 that
 *   [com.robin.carromai.vision.objects.ObjectParams] already uses to decide ownership (measured
 *   striker positions: 0.84 for the player, 0.21 for the opponent);
 * - a striker may not stand closer than `baselineEdgeMargin` to the left/right rail;
 * - a pocket is only aimed at when its own measured confidence clears [minPocketConfidence].
 *
 * The scoring weights are a design choice, kept together so they can be changed in one place and
 * re-tested. Nothing here is fitted to real shots yet: [powerReferenceTravel] is the single constant
 * that M5.5's calibration will replace, and until then every power is labelled an estimate.
 */
internal data class ShotParams(
    /** Baseline distance from the player's edge, as a fraction of the playable side. */
    val baselineInset: Double = 0.20,
    /** Half-height of the baseline band a legal striker position may use. */
    val baselineBand: Double = 0.09,
    /** Placement may not come closer than this to the left/right rail. */
    val baselineEdgeMargin: Double = 0.06,
    /** A cut sharper than this cannot be played reliably; the candidate is refused. */
    val maxCutDegrees: Double = 75.0,
    /** Pockets below this measured confidence are not offered at all. */
    val minPocketConfidence: Double = 0.35,
    /** Coin entry flatter than this to the corner diagonal is refused (grazing the rail). */
    val maxApproachDegrees: Double = 75.0,
    /** Above this approach angle the plan carries a "mouth geometry approximate" note. */
    val noteApproachDegrees: Double = 45.0,
    /**
     * Path length, in board sides, that maps to full power.
     *
     * The only uncalibrated constant in the planner: it comes from the board's size, not from
     * measured shots, so [ShotPlan.power] is an estimate until M5.5 records real shots.
     */
    val powerReferenceTravel: Double = 2.4,
    /** Clearance (board units) at which the clearance component saturates. */
    val clearanceReference: Double = 0.05,
    /** Plans returned. Three is the product decision: a choice, not a wall of options. */
    val topPlans: Int = 3,
    /**
     * Whether a coin the **opponent** owns may be aimed at when the user has no own coin to play.
     *
     * Off by default: potting an opponent's coin helps them, and the live acceptance run showed the
     * planner recommending exactly that as "best" without saying whose coin it was. When a player does
     * want it, enabling it still labels the target's owner on the plan.
     */
    val allowOpponentTargets: Boolean = false,
) {

    init {
        require(baselineInset > 0.0 && baselineInset < 0.5) { "baselineInset must be a fraction" }
        require(baselineBand > 0.0 && baselineBand < 0.5) { "baselineBand must be a fraction" }
        require(baselineEdgeMargin in 0.0..0.45) { "baselineEdgeMargin must be a small fraction" }
        require(maxCutDegrees in 1.0..90.0) { "maxCutDegrees must be a playable angle" }
        require(minPocketConfidence in 0.0..1.0) { "minPocketConfidence must be a confidence" }
        require(maxApproachDegrees in 1.0..90.0) { "maxApproachDegrees must be an angle" }
        require(noteApproachDegrees in 0.0..maxApproachDegrees) {
            "noteApproachDegrees must not exceed maxApproachDegrees"
        }
        require(powerReferenceTravel > 0.0) { "powerReferenceTravel must be positive" }
        require(clearanceReference > 0.0) { "clearanceReference must be positive" }
        require(topPlans >= 1) { "at least one plan must be returned" }
    }

    /** Legal striker placement y, i.e. the player's baseline. */
    val baselineY: Double
        get() = 1.0 - baselineInset

    /** Lowest and highest legal striker centre x on that baseline. */
    val baselineMinX: Double
        get() = baselineEdgeMargin

    val baselineMaxX: Double
        get() = 1.0 - baselineEdgeMargin
}
