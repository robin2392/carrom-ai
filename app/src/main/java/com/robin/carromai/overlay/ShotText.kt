package com.robin.carromai.overlay

import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.CandidateStage
import com.robin.carromai.vision.shots.ShotPlan
import com.robin.carromai.vision.shots.ShotPlanResult
import com.robin.carromai.vision.screen.AnalysisResult
import com.robin.carromai.vision.screen.PlayerCoinProfile
import com.robin.carromai.vision.screen.PlayerSide
import java.util.Locale

/**
 * The panel's text, as pure functions.
 *
 * ### Why it is not inline in the composable
 * The acceptance defects were about **what the text said** - the striker position was drawn but never
 * printed, the target's ownership was never printed, and "no coins" was printed for boards that had
 * discs. Text that can only be inspected by looking at a screenshot cannot be regression-tested, so it
 * lives here where a JVM test can assert it.
 *
 * ### One source per number
 * Every value below comes from the [ShotPlan] that was selected, or from the [ShotPlanResult] that
 * selected it - never from a separately derived display value.
 */
internal object ShotText {

    /**
     * How the player should place the striker, taken straight from the plan's `striker` point.
     *
     * The baseline is the plan's **own** side, so a right-side player is never told to use the bottom
     * baseline. On a left/right baseline the free coordinate is Y, not X.
     */
    fun strikerLine(plan: ShotPlan): String = when (plan.side) {
        PlayerSide.BOTTOM, PlayerSide.TOP -> String.format(
            Locale.ROOT,
            "Place striker at X=%.2f on %s baseline (Y=%.2f)",
            plan.striker.x,
            plan.side.label(),
            plan.striker.y,
        )
        PlayerSide.LEFT, PlayerSide.RIGHT -> String.format(
            Locale.ROOT,
            "Place striker at Y=%.2f on %s baseline (X=%.2f)",
            plan.striker.y,
            plan.side.label(),
            plan.striker.x,
        )
        PlayerSide.UNKNOWN -> "Baseline side unknown: the striker placement is not shown."
    }

    /**
     * One plan, one line: owner, target, pocket, cut, power, confidence and the striker's X.
     *
     * The owner is printed even for an own coin: "black (mine)" and "black (opponent)" are the
     * difference between a correct recommendation and the acceptance defect.
     */
    fun planLine(label: String, plan: ShotPlan): String = String.format(
        Locale.ROOT,
        "%s: %s (%s) -> %s | cut %.0f deg | power ~%.0f%% | conf %.2f | striker X=%.2f",
        label,
        plan.targetType.label(),
        plan.targetOwner.label(),
        plan.pocket.corner.label,
        plan.cutDegrees,
        plan.power * 100.0,
        plan.confidence,
        plan.striker.x,
    )

    /**
     * The tamper-evident context line: which frame this plan describes, and how long ago it was taken.
     *
     * A plan without its frame is what let the acceptance run show a plan that belonged to another
     * capture: with the sequence id and the frame age printed, a stale card is visible instead of
     * plausible.
     */
    fun frameLine(result: AnalysisResult, nowNanos: Long = System.nanoTime()): String {
        val ageSeconds = ((nowNanos - result.frameTimestampNanos) / 1_000_000_000.0).coerceAtLeast(0.0)
        return String.format(
            Locale.ROOT,
            "frame #%d | analysed %.1f s ago | waited %.1f s",
            result.sequenceId,
            ageSeconds,
            result.latencyMs / 1000.0,
        )
    }

    /**
     * The counts the planner actually worked from.
     *
     * "Detected 5 disc(s): mine 2, opponent 3, unknown 0 | eligible 2" answers the question the old
     * panel could not: did the frame see discs, and why did none of them become a target?
     */
    fun diagnosticsLine(
        result: ShotPlanResult,
        side: PlayerSide = PlayerSide.UNKNOWN,
    ): String = String.format(
        Locale.ROOT,
        "Detected %d disc(s): mine %d, opponent %d, unknown %d, queen %d | eligible %d | plans %d | side %s",
        result.discsDetected,
        result.mineDiscs,
        result.opponentDiscs,
        result.unknownDiscs,
        result.queenDiscs,
        result.eligibleTargets,
        result.plans.size,
        side.label(),
    )

    /** The active coin profile and calibration state, one line. */
    fun profileLine(profile: PlayerCoinProfile, side: PlayerSide): String = String.format(
        Locale.ROOT,
        "My coins: %s | Opponent: %s | samples %d/%d | side: %s",
        profile.myDescription.ifBlank { "(auto)" },
        profile.opponentDescription.ifBlank { "(auto)" },
        profile.mySamples.size,
        profile.opponentSamples.size,
        side.label(),
    )

    /**
     * The resolved counts, the striker and the candidate accounting for one frame.
     *
     * Every number comes from the same [com.robin.carromai.vision.objects.DiscOwnership] list the
     * planner used, so the panel cannot show "ambiguous" beside "unknown 0".
     */
    fun ownershipLines(game: com.robin.carromai.vision.screen.GameState): List<String> {
        val striker = game.myStriker
        val strikerText = striker?.let {
            String.format(Locale.ROOT, "%.3f, %.3f r=%.3f", it.center.x, it.center.y, it.radius)
        } ?: "not found"
        val rejected = game.objects?.discCandidates?.count { !it.accepted } ?: 0
        return listOf(
            String.format(
                Locale.ROOT,
                "mine %d | opponent %d | unknown %d | queen %d | rejected %d",
                game.mineDiscs,
                game.opponentDiscs,
                game.unknownOwnerDiscs,
                game.queenDiscs,
                rejected,
            ),
            "Striker on ${game.playerSide.label()} baseline: $strikerText",
        )
    }

    /**
     * Why the user's striker is missing, in the baseline scan's own words.
     *
     * "user's bottom-baseline striker not found" is the M4.5 blocker label and says nothing a player
     * or a developer can act on. This returns the scan's candidates - centre, radius, fill and the test
     * that refused each - or the last thing the scan recorded, so the panel names the actual reason.
     */
    fun strikerFailureLine(game: com.robin.carromai.vision.screen.GameState): String? {
        if (game.myStriker != null) return null
        val reason = game.objects?.strikerFailure ?: return null
        return "Striker not found: $reason"
    }

    /** What happened to the frame's disc candidates: raw, accepted, and why the rest were refused. */
    fun candidatesLine(game: com.robin.carromai.vision.screen.GameState): String? {
        val report = game.objects ?: return null
        if (report.discCandidates.isEmpty()) return null
        return report.candidateSummary
    }

    /**
     * The refused candidates this frame kept, one line each, by position and radius.
     *
     * A count line cannot answer "the board shows five coins and the panel says two". The frame report
     * already keeps every candidate with its stage and reason; these lines name the ones a player can
     * check against the board, so a lost coin is a position and a failed test rather than a number.
     * Printed decorations and oversized components are expected board furniture and stay in the
     * summary: listing them would bury the discs that matter.
     */
    fun rejectedLines(
        game: com.robin.carromai.vision.screen.GameState,
        limit: Int = 6,
    ): List<String> {
        val report = game.objects ?: return emptyList()
        return report.discCandidates
            .filterNot { it.accepted }
            .filter { it.stage != CandidateStage.MARKING && it.stage != CandidateStage.OVERSIZED }
            // Biggest first: a refused coin is the largest thing the splitter dropped, while the
            // corner trim and pocket rim are small. Ordering by position put the warp's own edge
            // artefacts above the coins that were lost, which is exactly the line the panel showed.
            .sortedWith(compareByDescending<com.robin.carromai.vision.objects.DiscCandidate> { it.radius }.thenBy { it.id })
            .take(limit)
            .map { candidate ->
                String.format(
                    Locale.ROOT,
                    "refused #%d (%.3f,%.3f) r=%.3f area=%d fill=%.2f %s: %s",
                    candidate.id,
                    candidate.center.x,
                    candidate.center.y,
                    candidate.radius,
                    candidate.area,
                    candidate.fill,
                    candidate.stage.label(),
                    candidate.reason.ifEmpty { "no reason recorded" },
                )
            }
    }

    /**
     * Every accepted disc with the owner that was resolved for it, and why.
     *
     * A count cannot answer "the board shows four white coins and the panel says mine 0". This is the
     * same resolved list the counts and the planner use, one line per disc, carrying the measured
     * palette and the profile's own evidence for the verdict - so a wrong owner is visible as a colour
     * and a score, not as a number that disagrees with the board.
     */
    fun discLines(
        game: com.robin.carromai.vision.screen.GameState,
        limit: Int = 12,
    ): List<String> {
        val discs = game.ownedDiscs.filter { it.type != com.robin.carromai.vision.objects.ObjectType.STRIKER }
        if (discs.isEmpty()) return listOf("no accepted disc this frame")
        return discs.take(limit).map { disc ->
            String.format(
                Locale.ROOT,
                "#%d %s -> %s (%.2f) at (%.2f,%.2f) r=%.3f | %s%s",
                disc.id,
                disc.type.label(),
                disc.owner.label(),
                disc.classificationConfidence,
                disc.center.x,
                disc.center.y,
                disc.radius,
                disc.palette.describe(),
                if (disc.ownerReason.isEmpty()) "" else " | ${disc.ownerReason}",
            )
        }
    }

    /** The refusal, named for what actually went wrong. */
    fun refusalLine(result: ShotPlanResult): String =
        "No shot: " + result.refusals.joinToString("; ") { it.label() }

    /** Ownership of the selected target, for the note under the diagram. */
    fun targetLine(plan: ShotPlan): String = String.format(
        Locale.ROOT,
        "Target: %s disc #%d (%s) -> %s pocket",
        plan.targetType.label(),
        plan.targetCoinId,
        plan.targetOwner.label(),
        plan.pocket.corner.label,
    )

    /** True when the recommended target is not the player's coin and the panel must say so. */
    fun warnsOpponentTarget(result: ShotPlanResult): Boolean =
        result.best?.targetOwner == DiscOwner.OPPONENT
}
