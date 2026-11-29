package com.robin.carromai.vision.shots

import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.ObjectType
import java.util.Locale

/**
 * Ranks solvable candidates and turns them into [ShotPlan]s.
 *
 * ### Priority is ownership, not colour
 * [priorityOf] takes the **resolved** [DiscOwner] of the target. Before this, the priority was derived
 * from `ObjectType` plus the user's colour, which meant an opponent's coin could be ranked as a normal
 * target while the panel still called it "black" - the live acceptance run recommended exactly that.
 * Now every plan carries its owner, and the panel prints it.
 *
 * ### Six components, one scale
 * | Component | Weight | What it measures |
 * |---|---|---|
 * | straightness | 0.34 | `cos²(cut)`: a full-ball hit transfers speed, a thin cut does not |
 * | clearance | 0.26 | the worse of the two corridors, saturating at [ShotParams.clearanceReference] |
 * | pocket evidence | 0.14 | the measured pocket confidence, not an assumed 1.0 |
 * | proximity | 0.11 | shorter total travel needs less power and is easier to repeat |
 * | target priority | 0.10 | own coin > unknown > queen > opponent coin |
 * | approach | 0.05 | how straight the coin enters the mouth (approximate, so lightly weighted) |
 *
 * ### Determinism
 * Score, then priority, then pocket corner order, then coin id, then corner label. Two identical
 * boards always produce the same three plans in the same order.
 */
internal object ShotScorer {

    fun priorityOf(owner: DiscOwner): Double = when (owner) {
        DiscOwner.MINE -> OWN_COIN_PRIORITY
        DiscOwner.UNKNOWN -> NEUTRAL_COIN_PRIORITY
        DiscOwner.QUEEN -> QUEEN_PRIORITY
        DiscOwner.OPPONENT -> OPPONENT_COIN_PRIORITY
    }

    /** Straightness in 0..1: full ball 1.0, a 60° cut 0.25, a 90° cut 0.0. */
    fun straightness(cutDegrees: Double): Double {
        val radians = Math.toRadians(cutDegrees.coerceIn(0.0, 90.0))
        val cosine = kotlin.math.cos(radians)
        return (cosine * cosine).coerceIn(0.0, 1.0)
    }

    fun clearanceFactor(margin: Double, params: ShotParams): Double =
        (margin / params.clearanceReference).coerceIn(0.0, 1.0)

    fun proximityFactor(solution: AimSolution, params: ShotParams): Double =
        (1.0 - (solution.strikerTravel + solution.coinTravel) / params.powerReferenceTravel).coerceIn(0.0, 1.0)

    fun approachFactor(solution: AimSolution, params: ShotParams): Double =
        (1.0 - solution.approachDegrees / params.maxApproachDegrees).coerceIn(0.0, 1.0)

    fun score(solution: AimSolution, params: ShotParams = ShotParams()): Double {
        val straight = straightness(solution.cutDegrees)
        val clearance = clearanceFactor(solution.margin, params)
        val pocket = solution.pocket.confidence.coerceIn(0.0, 1.0)
        val proximity = proximityFactor(solution, params)
        val priority = priorityOf(solution.owner)
        val approach = approachFactor(solution, params)
        return (0.34 * straight +
            0.26 * clearance +
            0.14 * pocket +
            0.11 * proximity +
            0.10 * priority +
            0.05 * approach).coerceIn(0.0, 1.0)
    }

    /**
     * Planning confidence in 0..1: a floor of 0.20, then straightness, clearance and pocket evidence.
     * It is not a probability of potting, and it does not depend on who owns the target.
     */
    fun confidenceOf(solution: AimSolution, params: ShotParams = ShotParams()): Double {
        val straight = straightness(solution.cutDegrees)
        val clearance = clearanceFactor(solution.margin, params)
        val pocket = solution.pocket.confidence.coerceIn(0.0, 1.0)
        return (0.20 + 0.35 * straight + 0.25 * clearance + 0.20 * pocket).coerceIn(0.0, 1.0)
    }

    fun plan(
        solution: AimSolution,
        params: ShotParams = ShotParams(),
        side: com.robin.carromai.vision.screen.PlayerSide = com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
    ): ShotPlan {
        val queenTarget = solution.coinType == ObjectType.QUEEN
        val notes = ArrayList<String>(4)
        if (solution.approachDegrees > params.noteApproachDegrees) {
            notes.add(
                String.format(
                    Locale.ROOT,
                    "pocket entry %.0f deg off the corner diagonal: mouth geometry is approximate and not validated",
                    solution.approachDegrees,
                ),
            )
        }
        if (queenTarget) {
            notes.add("queen first: a cover coin must follow; M5 flags this and does not enforce the rule")
        }
        if (solution.owner == DiscOwner.OPPONENT) {
            notes.add("target is an opponent coin: potting it helps them, this plan was explicitly enabled")
        }
        if (solution.margin < TIGHT_CORRIDOR) {
            notes.add(String.format(Locale.ROOT, "tight corridor: %.3f board sides of free gap", solution.margin))
        }
        return ShotPlan(
            striker = solution.striker,
            strikerRadius = solution.strikerRadius,
            targetCoinId = solution.coinId,
            targetType = solution.coinType,
            targetOwner = solution.owner,
            pocket = solution.pocket,
            aim = solution.aim,
            contact = solution.contact,
            cutDegrees = solution.cutDegrees,
            power = solution.power,
            confidence = confidenceOf(solution, params),
            score = score(solution, params),
            incomingMargin = solution.incomingMargin,
            outgoingMargin = solution.outgoingMargin,
            queenCoverRequired = queenTarget,
            notes = notes,
            side = side,
        )
    }

    /** Best-first, deterministically, capped at [ShotParams.topPlans]. */
    fun rank(
        solutions: List<AimSolution>,
        params: ShotParams = ShotParams(),
        side: com.robin.carromai.vision.screen.PlayerSide = com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
    ): List<ShotPlan> = solutions
        .map { plan(it, params, side) }
        .sortedWith(order())
        .take(params.topPlans)

    private fun order(): Comparator<ShotPlan> =
        compareByDescending<ShotPlan> { it.score }
            .thenByDescending { priorityOf(it.targetOwner) }
            .thenBy { it.pocket.corner.ordinal }
            .thenBy { it.targetCoinId }
            .thenBy { it.pocket.corner.label }

    /** Own coin: preferred target. */
    private const val OWN_COIN_PRIORITY = 1.0

    /** Ownership not established, so the disc is a legitimate but unproven target. */
    private const val NEUTRAL_COIN_PRIORITY = 0.82

    /** The queen is worth taking, but never instead of a safe own coin in this milestone. */
    private const val QUEEN_PRIORITY = 0.62

    /** Potting the opponent's coin helps them; only when explicitly enabled. */
    private const val OPPONENT_COIN_PRIORITY = 0.30

    /** Gap below which a plan carries a "tight corridor" note. */
    private const val TIGHT_CORRIDOR = 0.010
}
