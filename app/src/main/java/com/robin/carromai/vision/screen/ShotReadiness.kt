package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardReport
import com.robin.carromai.vision.board.BoardState
import com.robin.carromai.vision.objects.DetectedObject
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.objects.TrackState
import java.util.Locale

/**
 * What stops a user-triggered analysis from being usable by a shot planner.
 *
 * This is the M4.5 product rule in code. The user tapping **Analyze** is the authority that they want
 * a shot planned, so nothing about *whose turn it is* appears here. What remains is only the geometry
 * and the pieces a planner would actually need:
 *
 * | Blocker | Why it blocks |
 * |---|---|
 * | [BOARD_NOT_READY] | No stable board means no coordinate system for a shot. |
 * | [TRANSFORM_INVALID] | A board whose screen<->board mapping does not round-trip cannot be aimed at. |
 * | [COINS_NOT_READ] | The frame produced no piece list (unstable board, failure, implausible content). |
 * | [COINS_AMBIGUOUS] | A detected coin whose side could not be named makes the remaining set wrong. |
 * | [STRIKER_MISSING] | Without the player's own striker there is nothing to shoot from. |
 *
 * Deliberately **not** blockers: `activeTurn == UNKNOWN`, an unread player name, missing OCR, an
 * avatar countdown, an opponent striker that is not on screen, an unestablished colour mapping or a
 * queen that is not visible. Those become [warnings]: recorded, shown, and ignored by eligibility.
 */
internal enum class PlanningBlocker(val text: String) {
    BOARD_NOT_READY("board geometry not stable"),
    TRANSFORM_INVALID("board coordinate transform invalid"),
    COINS_NOT_READ("coins not read this frame"),
    COINS_AMBIGUOUS("a detected coin's owner is unresolved"),
    STRIKER_MISSING("the user's striker was not found on their baseline"),

    /** The local player's baseline could not be derived, so no legal striker line exists. */
    PLAYER_SIDE_UNKNOWN("the player's baseline side is unknown"),
    ;

    fun label(): String = text
}

/** The verdict for one frame, with every reason that produced it. */
internal class ShotReadiness(
    val blockers: List<PlanningBlocker>,
    val warnings: List<String>,
) {

    /** True when a planner could be handed this state. */
    val canPlan: Boolean
        get() = blockers.isEmpty()

    fun describe(): String = String.format(
        Locale.ROOT,
        "%s blockers=[%s] warnings=%d",
        if (canPlan) "READY" else "BLOCKED",
        blockers.joinToString(",") { it.label() },
        warnings.size,
    )

    override fun toString(): String = describe()

    companion object {

        /** Evaluates one frame. Nothing here looks at the turn. */
        fun evaluate(
            board: BoardReport?,
            objects: ObjectReport?,
            striker: DetectedObject?,
            mapping: PlayerColorMapping,
            turnKnown: Boolean = false,
            /** Accepted non-striker discs whose **resolved** owner is UNKNOWN. */
            unresolvedDiscs: Int = objects?.objects.orEmpty().count { it.type == ObjectType.UNKNOWN },
            playerSide: PlayerSide = PlayerSide.BOTTOM,
        ): ShotReadiness {
            val blockers = ArrayList<PlanningBlocker>(3)
            val warnings = ArrayList<String>(4)

            val detection = board?.detection
            if (board == null || board.state != BoardState.STABLE || detection == null) {
                blockers.add(PlanningBlocker.BOARD_NOT_READY)
            } else {
                val error = detection.roundTripError()
                val limit = detection.playableSidePx * 0.02
                if (!error.isFinite() || error > limit) blockers.add(PlanningBlocker.TRANSFORM_INVALID)
            }

            when {
                objects == null -> blockers.add(PlanningBlocker.COINS_NOT_READ)
                objects.status != ObjectStatus.READY && objects.status != ObjectStatus.EMPTY ->
                    blockers.add(PlanningBlocker.COINS_NOT_READ)
                unresolvedDiscs > 0 -> blockers.add(PlanningBlocker.COINS_AMBIGUOUS)
            }

            if (striker == null || striker.type != ObjectType.STRIKER) {
                blockers.add(PlanningBlocker.STRIKER_MISSING)
            }
            // No known side means no legal placement line: aiming at an assumed bottom baseline is
            // exactly the defect this milestone fixes.
            if (playerSide == PlayerSide.UNKNOWN) {
                blockers.add(PlanningBlocker.PLAYER_SIDE_UNKNOWN)
            }

            // --- Warnings: everything the milestone says must not gate the analysis. ---
            if (!turnKnown) {
                warnings.add("active turn unknown - Analyse was user-triggered, so this does not block")
            }
            if (!mapping.established) {
                warnings.add("coin ownership not established (HUD puck icons); piece counts are relative")
            }
            if (objects != null) {
                if (objects.status == ObjectStatus.EMPTY) warnings.add("no pieces on the board this frame")
                val tentative = objects.objects.count { it.track == TrackState.TENTATIVE }
                if (tentative > 0) warnings.add("$tentative piece(s) tentative: the tracker has not confirmed them yet")
                if (!objects.queenFound && objects.status == ObjectStatus.READY) {
                    warnings.add("queen not visible this frame")
                }
            }
            warnings.add("player names are not read (no OCR in this milestone)")
            return ShotReadiness(blockers, warnings)
        }
    }
}
