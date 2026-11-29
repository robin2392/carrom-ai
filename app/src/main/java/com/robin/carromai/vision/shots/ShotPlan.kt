package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.screen.PlayerSide
import java.util.Locale
import kotlin.math.atan2

/**
 * Why no shot was offered. Each message names the **actual** reason, because "no coins on the board"
 * was reported for boards that had discs on them - they were just not eligible, not owned, or on a
 * frame the pipeline refused.
 */
internal enum class ShotRefusal(val text: String) {
    /** `ShotReadiness` refused the frame (board, transform, coins, ambiguity or striker). */
    READINESS_BLOCKED("analysis is blocked this frame"),

    /** There is no striker on the player's baseline, so there is nothing to shoot from. */
    NO_STRIKER("no striker on the bottom baseline"),

    /** The object stage found no discs at all on this frame. */
    NO_DISCS_DETECTED("no discs detected on the board"),

    /** Discs were detected but none could be given an owner, so no target is safe to name. */
    OWNERSHIP_UNCERTAIN("discs detected, but ownership is uncertain"),

    /** Discs exist, but none of them is the user's (or a queen) - so there is no shot to recommend. */
    NO_ELIGIBLE_OWN_TARGETS("no eligible own-coin targets"),

    /** No pocket cleared the confidence floor, so there is nowhere to aim. */
    NO_POCKETS("no pocket was localized with enough confidence"),

    /** The local player's baseline side could not be derived, so no placement line is legal. */
    PLAYER_SIDE_UNKNOWN("the player's baseline side is unknown"),

    /** The object stage rejected the frame as impossible for a board in play. */
    BOARD_INCOMPLETE("board analysis incomplete"),

    /** Targets and pockets exist, but every combination was refused by geometry or occlusion. */
    ALL_PATHS_BLOCKED("every target-to-pocket path is obstructed"),

    /** A mode whose board and pocket geometry has never been validated on a device. */
    MODE_UNVALIDATED("this game mode has never been validated"),
    ;

    fun label(): String = text
}

/**
 * One recommended shot, in **board coordinates**, with the target's ownership attached.
 *
 * [targetOwner] is the resolved per-disc ownership, not the classifier's relative colour name: a plan
 * for the opponent's coin says so, and nothing downstream has to re-derive it.
 */
internal data class ShotPlan(
    /** Where the player should place the striker on their baseline. */
    val striker: BoardPoint,
    val strikerRadius: Double,
    val targetCoinId: Int,
    val targetType: ObjectType,
    val targetOwner: DiscOwner,
    val pocket: ShotPocket,
    /** Unit vector from the striker towards the ghost/contact point. */
    val aim: BoardPoint,
    /** Ghost-ball contact point: where the striker's centre must be at impact. */
    val contact: BoardPoint,
    val cutDegrees: Double,
    /** Estimated power, 0..1 of the planner's own scale. Not calibrated yet. */
    val power: Double,
    /** Planning confidence, 0..1: geometry, clearance and pocket evidence only. */
    val confidence: Double,
    val score: Double,
    val incomingMargin: Double,
    val outgoingMargin: Double,
    /** True when the target is the queen: a cover coin must follow, which M5 does not enforce. */
    val queenCoverRequired: Boolean,
    val notes: List<String> = emptyList(),
    /** The baseline this plan places the striker on. */
    val side: PlayerSide = PlayerSide.BOTTOM,
) {

    /**
     * Aim angle in degrees: 0 points at the opponent's side (up on the rectified board), positive
     * turns towards the right, range (-180, 180].
     */
    val aimAngleDegrees: Double
        get() {
            val degrees = Math.toDegrees(atan2(aim.x, -aim.y))
            return if (degrees <= -180.0) 180.0 else degrees
        }

    fun describe(): String = String.format(
        Locale.ROOT,
        "%s(%d,%s)->%s striker(%.3f,%.3f) aim(%.2f,%.2f)/%.0fdeg cut %.0fdeg power %.0f%% conf %.2f%s",
        targetType.label(),
        targetCoinId,
        targetOwner.label(),
        pocket.corner.label,
        striker.x,
        striker.y,
        aim.x,
        aim.y,
        aimAngleDegrees,
        cutDegrees,
        power * 100.0,
        confidence,
        if (queenCoverRequired) " [queen: cover required, not enforced]" else "",
    )
}

/**
 * The planner's answer for one frame: up to three ranked plans, the reasons if there are none, and
 * the counts that produced that verdict.
 *
 * [discsDetected], [mineDiscs], [opponentDiscs], [unknownDiscs] and [queenDiscs] are the same
 * resolved list the planner actually used, and they are a **partition**: every accepted non-striker
 * disc is in exactly one of them, the queen separately. [ownershipConsistent] asserts exactly that, so
 * the panel can show *why* a board with discs produced no plan without contradicting the numbers
 * beside it ("a coin's side is ambiguous" beside "unknown 0" was the acceptance defect).
 */
internal class ShotPlanResult(
    val plans: List<ShotPlan>,
    val refusals: List<ShotRefusal>,
    /** Frame-level notes: unestablished ownership, unvalidated assumptions, estimates. */
    val notes: List<String>,
    /** Every candidate that geometry or occlusion refused, for the diagnostics card. */
    val rejections: List<AimRejection> = emptyList(),
    /** Accepted non-striker discs: named coins, unnamed coins and the queen. */
    val discsDetected: Int = 0,
    val mineDiscs: Int = 0,
    val opponentDiscs: Int = 0,
    /** Discs whose side could not be named: the bucket an ambiguity blocker must live in. */
    val unknownDiscs: Int = 0,
    val queenDiscs: Int = 0,
    /** How many discs passed the ownership filter and were handed to the solver. */
    val eligibleTargets: Int = 0,
) {

    /** True when the four ownership buckets add up to the discs the panel reports. */
    val ownershipConsistent: Boolean
        get() = mineDiscs + opponentDiscs + unknownDiscs + queenDiscs == discsDetected

    val best: ShotPlan?
        get() = plans.firstOrNull()

    /** True when at least one shot can be recommended. */
    val canShoot: Boolean
        get() = plans.isNotEmpty()

    /** True when the recommended shot is for a coin the opponent owns. */
    val targetsOpponentCoin: Boolean
        get() = plans.any { it.targetOwner == DiscOwner.OPPONENT }

    /** True when the frame saw discs whose side could not be named. */
    val hasAmbiguousDiscs: Boolean
        get() = unknownDiscs > 0

    fun describe(): String {
        if (plans.isEmpty()) {
            return "shot: none (" + refusals.joinToString("; ") { it.label() } + ")"
        }
        val head = plans.joinToString(" | ") { it.describe() }
        return String.format(Locale.ROOT, "shot: %d plan(s): %s", plans.size, head)
    }

    override fun toString(): String = describe()

    companion object {
        /** Nothing known yet: used before the first analysis and whenever planning abstains. */
        fun none(refusal: ShotRefusal, note: String? = null): ShotPlanResult = ShotPlanResult(
            plans = emptyList(),
            refusals = listOf(refusal),
            notes = listOfNotNull(note),
        )
    }
}
