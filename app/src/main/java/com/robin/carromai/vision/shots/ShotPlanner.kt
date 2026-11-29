package com.robin.carromai.vision.shots

import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.GameMode
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.screen.GameState
import com.robin.carromai.vision.screen.PuckColour
import java.util.Locale

/**
 * The M5 entry point: `GameState` in, up to three ranked shots or a stated refusal out.
 *
 * ### Target eligibility is ownership
 * The planner solves only discs whose **resolved** owner makes them a target:
 * - the user's own coins ([DiscOwner.MINE]), at full priority;
 * - the queen ([DiscOwner.QUEEN]), below a safe own coin and always flagged as needing cover;
 * - discs whose ownership is [DiscOwner.UNKNOWN] when the frame could not establish it (reported as
 *   neutral, because the tool genuinely does not know);
 * - an opponent's coin **only** when [ShotParams.allowOpponentTargets] is enabled, and then labelled.
 *
 * This is the fix for the acceptance defect where "black -> bottom-right" was presented as the best
 * shot while black was the opponent's group: the owner is now part of eligibility and of the label,
 * so an opponent coin can never be *silently* recommended.
 *
 * ### Order of decisions
 * 1. M4.5's blockers win, and are repeated rather than re-derived.
 * 2. An unvalidated mode is refused; `UNKNOWN` is planned under carrom geometry with damped confidence.
 * 3. An implausible frame says "board analysis incomplete", never "no coins".
 * 4. No discs at all says "no discs detected"; discs with no owner say "ownership is uncertain";
 *    discs that are only the opponent's say "no eligible own-coin targets".
 * 5. Solvable candidates are scored, ranked and capped at three.
 *
 * M5 never moves the striker, touches the screen or shoots.
 */
internal object ShotPlanner {

    /** Plans one already-reduced input set. */
    fun plan(inputs: ShotInputs, params: ShotParams = ShotParams()): ShotPlanResult {
        val notes = ArrayList<String>(4)
        val diagnostics = Diagnostics.of(inputs)

        // Ordered deliberately: "the board analysis is incomplete" is a more specific answer than the
        // readiness blocker it also produces, and the acceptance defect was a board with discs on it
        // being reported as having none. The specific reason wins.
        if (inputs.boardIncomplete) {
            notes.add(
                "the object stage rejected this frame (implausible board): " +
                    "${inputs.partialDiscs} disc(s) were seen but not trusted",
            )
            return result(emptyList(), listOf(ShotRefusal.BOARD_INCOMPLETE), notes, emptyList(), diagnostics)
        }

        if (inputs.blockers.isNotEmpty()) {
            notes.add(
                "blocked by " + inputs.blockers.joinToString(", ") { it.label() } +
                    ": planning needs the board, the coins and the user's striker",
            )
            return result(emptyList(), listOf(ShotRefusal.READINESS_BLOCKED), notes, emptyList(), diagnostics)
        }

        if (inputs.striker == null) {
            return result(emptyList(), listOf(ShotRefusal.NO_STRIKER), notes, emptyList(), diagnostics)
        }
        if (inputs.side == com.robin.carromai.vision.screen.PlayerSide.UNKNOWN) {
            notes.add("the player's baseline edge could not be derived from the board: no assumed baseline")
            return result(emptyList(), listOf(ShotRefusal.PLAYER_SIDE_UNKNOWN), notes, emptyList(), diagnostics)
        }
        if (inputs.pockets.isEmpty()) {
            notes.add("no pocket cleared the confidence floor: a corner with no measured pocket is not aimed at")
            return result(emptyList(), listOf(ShotRefusal.NO_POCKETS), notes, emptyList(), diagnostics)
        }
        if (inputs.mode == GameMode.DISC_POOL || inputs.mode == GameMode.FREESTYLE) {
            notes.add("only carrom board and pocket geometry has been measured on a device")
            return result(emptyList(), listOf(ShotRefusal.MODE_UNVALIDATED), notes, emptyList(), diagnostics)
        }

        // --- What may be aimed at, and why. ---
        val targets = eligibleTargets(inputs, params)
        if (targets.isEmpty()) {
            val refusal = refusalFor(inputs, params)
            notes.add(explainEmptyTargets(inputs, params))
            return result(emptyList(), listOf(refusal), notes, emptyList(), diagnostics)
        }

        val (solutions, rejections) = AimSolver.solveAll(inputs, targets, params)
        if (solutions.isEmpty()) {
            notes.add(refusalDigest(rejections))
            // The targets still existed: the panel's "eligible" count must say so, or "eligible 0 |
            // plans 0" reads as "there was nothing to aim at" when in fact every path was blocked.
            return result(emptyList(), listOf(ShotRefusal.ALL_PATHS_BLOCKED), notes, rejections, diagnostics, eligible = targets.size)
        }

        var plans = ShotScorer.rank(solutions, params, inputs.side)
        if (inputs.mode == GameMode.UNKNOWN) {
            plans = plans.map {
                it.copy(confidence = (it.confidence * UNKNOWN_MODE_DAMPING).coerceIn(0.0, 1.0))
            }
            notes.add("mode not established: carrom geometry assumed, confidence damped")
        }
        if (!inputs.ownershipKnown) {
            notes.add("coin ownership not established: targets are ranked as neutral, not as the user's")
        }
        if (inputs.queen != null && plans.none { it.targetType == ObjectType.QUEEN }) {
            notes.add("queen is on the board but no safe queen shot is in the top three")
        }
        notes.add("power is an estimate (no calibration against real shots yet)")
        notes.add("recommendation only: M5 does not move the slider or shoot")

        return result(plans, emptyList(), notes, rejections, diagnostics, eligible = targets.size)
    }

    /**
     * The targets this frame may be aimed at.
     *
     * Own coins and the queen are always eligible. Unknown-owner coins are eligible only when the
     * mapping was never established (there is nothing better to say about them); when ownership *is*
     * established, an unknown disc is not the user's and is not offered.
     */
    fun eligibleTargets(inputs: ShotInputs, params: ShotParams = ShotParams()): List<ShotDisc> {
        val own = inputs.coins.filter { it.owner == DiscOwner.MINE }
        val neutral = inputs.coins.filter { it.owner == DiscOwner.UNKNOWN }
        val theirs = inputs.coins.filter { it.owner == DiscOwner.OPPONENT }
        val queen = listOfNotNull(inputs.queen)

        val established = inputs.ownershipKnown
        return buildList {
            addAll(own)
            addAll(queen)
            if (!established) addAll(neutral)
            if (params.allowOpponentTargets) addAll(theirs)
        }
    }

    private fun refusalFor(inputs: ShotInputs, params: ShotParams): ShotRefusal {
        val discs = inputs.coins.size + if (inputs.queen != null) 1 else 0
        return when {
            discs == 0 && inputs.discsDetected == 0 -> ShotRefusal.NO_DISCS_DETECTED
            inputs.coins.isNotEmpty() && inputs.coins.all { it.owner == DiscOwner.UNKNOWN } ->
                ShotRefusal.OWNERSHIP_UNCERTAIN
            else -> ShotRefusal.NO_ELIGIBLE_OWN_TARGETS
        }
    }

    private fun explainEmptyTargets(inputs: ShotInputs, params: ShotParams): String {
        val mine = inputs.coins.count { it.owner == DiscOwner.MINE }
        val theirs = inputs.coins.count { it.owner == DiscOwner.OPPONENT }
        val unknown = inputs.coins.count { it.owner == DiscOwner.UNKNOWN }
        return String.format(
            Locale.ROOT,
            "no target: mine=%d opponent=%d unknown=%d queen=%s (opponent targets %s)",
            mine,
            theirs,
            unknown,
            if (inputs.queen != null) "present" else "absent",
            if (params.allowOpponentTargets) "enabled" else "disabled",
        )
    }

    private fun result(
        plans: List<ShotPlan>,
        refusals: List<ShotRefusal>,
        notes: List<String>,
        rejections: List<AimRejection>,
        diagnostics: Diagnostics,
        eligible: Int = 0,
    ): ShotPlanResult = ShotPlanResult(
        plans = plans,
        refusals = refusals,
        notes = notes,
        rejections = rejections,
        discsDetected = diagnostics.total,
        mineDiscs = diagnostics.mine,
        opponentDiscs = diagnostics.opponent,
        unknownDiscs = diagnostics.unknown,
        queenDiscs = diagnostics.queen,
        eligibleTargets = eligible,
    )

    /**
     * Plans one analysed frame, carrying M4.5's readiness verdict through as the blocker list.
     * This is the only function that touches [GameState]; everything downstream is pure geometry.
     */
    fun from(state: GameState, params: ShotParams = ShotParams()): ShotPlanResult =
        plan(ShotInputs.from(state, params), params)

    /** A short, ordered summary of why candidates were refused, for the diagnostics card. */
    private fun refusalDigest(rejections: List<AimRejection>): String {
        if (rejections.isEmpty()) return "no candidate was attempted"
        val counts = rejections.groupingBy { it.reason }.eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<ShotRejection, Int>> { it.value }.thenBy { it.key.ordinal })
            .take(3)
        return String.format(
            Locale.ROOT,
            "%d candidate(s) refused: %s",
            rejections.size,
            counts.joinToString(", ") { "${it.key.label()} x${it.value}" },
        )
    }

    /**
     * The resolved counts the planner actually used, carried into the result for the panel.
     *
     * [total] is derived from the four buckets rather than counted separately. That is the whole point:
     * the panel's "Detected N disc(s)" and its "mine / opponent / unknown / queen" can no longer
     * disagree, and an unnamed disc is counted as [unknown] instead of silently vanishing.
     */
    private data class Diagnostics(
        val mine: Int,
        val opponent: Int,
        val unknown: Int,
        val queen: Int,
    ) {

        val total: Int
            get() = mine + opponent + unknown + queen

        companion object {
            fun of(inputs: ShotInputs): Diagnostics = Diagnostics(
                mine = inputs.coins.count { it.owner == DiscOwner.MINE },
                opponent = inputs.coins.count { it.owner == DiscOwner.OPPONENT },
                unknown = inputs.coins.count { it.owner == DiscOwner.UNKNOWN },
                queen = if (inputs.queen != null) 1 else 0,
            )
        }
    }

    /** An unknown mode is planned under carrom geometry, but its confidence is not left untouched. */
    private const val UNKNOWN_MODE_DAMPING = 0.90
}
