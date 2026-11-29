package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.screen.GameState
import com.robin.carromai.vision.screen.PlanningBlocker
import com.robin.carromai.vision.screen.PlayerSide
import com.robin.carromai.vision.screen.PuckColour
import com.robin.carromai.vision.objects.GameMode
import java.util.Locale

/**
 * A piece as the planner needs it: identity, geometry, and the **resolved** ownership.
 *
 * [owner] comes from [com.robin.carromai.vision.objects.DiscOwnership] and is what the planner ranks
 * on. [group] keeps the classifier's relative colour group beside it, so a plan can say both what the
 * vision layer saw and what ownership was resolved from it.
 */
internal data class ShotDisc(
    val id: Int,
    val type: ObjectType,
    val center: BoardPoint,
    /** Fraction of the playable side. */
    val radius: Double,
    val owner: DiscOwner = DiscOwner.UNKNOWN,
    val group: PuckColour? = null,
) {

    override fun toString(): String = String.format(
        Locale.ROOT,
        "%s(%d,%s)(%.3f,%.3f r=%.3f)",
        type.label(),
        id,
        owner.label(),
        center.x,
        center.y,
        radius,
    )
}

/** One pocket as the planner aims at it: the measured centre and radius, plus its own confidence. */
internal data class ShotPocket(
    val corner: BoardCorner,
    val center: BoardPoint,
    val radius: Double,
    val confidence: Double,
) {

    override fun toString(): String = String.format(
        Locale.ROOT,
        "%s(%.3f,%.3f r=%.3f c=%.2f)",
        corner.label,
        center.x,
        center.y,
        radius,
        confidence,
    )
}

/**
 * The planner's whole input, reduced from [GameState].
 *
 * ### Why a second, smaller type
 * [GameState] carries the screen, the turn, the HUD, the tracker history and diagnostics - none of
 * which geometry needs. Reducing it here means every rule below can be tested on the JVM with four
 * circles and a rectangle, and means the planner cannot accidentally start depending on perception
 * state that M4.5 owns.
 *
 * ### What is carried, and what is not invented
 * - [striker] is the user's own baseline striker, exactly as M4.5 found it;
 * - [strikerSideY] is the *legal* placement line: the measured y when it falls inside the baseline
 *   band, otherwise the nominal baseline. The planner may only place the striker on this line;
 * - [coins] and [queen] are the frame's pieces, no expected count assumed;
 * - [pockets] only holds pockets that cleared the confidence floor - a corner with no measured pocket
 *   is absent, never filled in with its expected position;
 * - [userColour] is [PuckColour.UNKNOWN] unless ownership was actually established;
 * - [blockers] is M4.5's readiness verdict, passed through rather than re-derived.
 */
internal data class ShotInputs(
    val striker: ShotDisc?,
    val strikerSideY: Double,
    val coins: List<ShotDisc>,
    val queen: ShotDisc?,
    val pockets: List<ShotPocket>,
    val userColour: PuckColour,
    val mode: GameMode,
    /** The local player's baseline; the placement line is derived from it. */
    val side: PlayerSide = PlayerSide.BOTTOM,
    /** True when ownership was established (by profile or by the HUD groups). */
    val ownershipKnown: Boolean = userColour != PuckColour.UNKNOWN,
    val blockers: List<PlanningBlocker> = emptyList(),
    /** True when the object stage rejected the frame as impossible for a board in play. */
    val boardIncomplete: Boolean = false,
    /**
     * Every accepted disc except the striker: named coins, discs whose colour could not be named, and
     * the queen.
     *
     * This is the number the panel reports as "Detected N disc(s)", and it is deliberately the sum of
     * the ownership buckets the planner computed - not an independent count of the object list. A disc
     * the classifier could not name is still a disc, and the acceptance defect was exactly that: one
     * such disc made `discsDetected` 1 while mine/opponent/unknown were all 0.
     */
    val discsDetected: Int = 0,
    /** Discs the object stage found but disconnected from the board it could not trust. */
    val partialDiscs: Int = 0,
) {

    /** Every piece on the board, the striker included. */
    val pieces: List<ShotDisc>
        get() = coins + listOfNotNull(queen)

    /** Every piece except [id], which is what a path from/to that piece must ignore. */
    fun obstaclesExcluding(id: Int): List<ShotDisc> = (coins + listOfNotNull(queen) + listOfNotNull(striker))
        .filter { it.id != id }

    fun describe(): String = String.format(
        Locale.ROOT,
        "inputs: striker=%s y=%.3f coins=%d queen=%s pockets=%d user=%s mode=%s blockers=%d",
        striker?.let { String.format(Locale.ROOT, "(%.3f,%.3f r=%.3f)", it.center.x, it.center.y, it.radius) } ?: "none",
        strikerSideY,
        coins.size,
        queen?.let { String.format(Locale.ROOT, "(%.3f,%.3f)", it.center.x, it.center.y) } ?: "none",
        pockets.size,
        userColour.label(),
        mode.label(),
        blockers.size,
    )

    companion object {

        /**
         * Reduces one analysed frame to planner inputs.
         *
         * Nothing is recomputed from pixels here: the striker comes from `GameState.myStriker`, the
         * pieces from the object report, the pockets from the board detection. A frame without a
         * detection simply has no pockets.
         */
        fun from(state: GameState, params: ShotParams = ShotParams()): ShotInputs {
            val side = state.playerSide
            val striker = state.myStriker?.let {
                ShotDisc(
                    id = it.id,
                    type = it.type,
                    center = it.center,
                    radius = it.radius,
                    owner = state.strikerOwner,
                    group = null,
                )
            }

            val pockets = state.board?.detection?.pockets?.items.orEmpty()
                .mapIndexedNotNull { index, pocket ->
                    pocket?.let {
                        ShotPocket(
                            corner = BoardCorner.entries[index],
                            center = it.center,
                            radius = it.radius,
                            confidence = it.confidence,
                        )
                    }
                }
                .filter { it.confidence >= params.minPocketConfidence }

            val mapping = state.playerColorMapping
            // The panel's counts, the diagnostics card and this list are the same resolution, so a
            // plan can never name an owner the panel disagrees with.
            val owned = state.ownedDiscs
            // Named coins **and** discs whose colour did not resolve: an UNKNOWN disc is a real disc on
            // the board, and leaving it out is what made the counts contradict the ambiguity blocker.
            val coins = owned
                .filter { it.type != ObjectType.STRIKER && it.type != ObjectType.QUEEN }
                .map {
                    ShotDisc(
                        id = it.id,
                        type = it.type,
                        center = it.center,
                        radius = it.radius,
                        owner = it.owner,
                        group = it.group,
                    )
                }
            // The striker varies along the baseline: x on a top/bottom baseline, y on a left/right
            // one. The fixed coordinate is the line the player may legally place it on.
            val observedFixed = striker?.center?.let { if (side.horizontal) it.y else it.x }
            return ShotInputs(
                striker = striker,
                strikerSideY = ShotGeometry.legalBaseline(observedFixed, side, params),
                coins = coins,
                queen = owned.firstOrNull { it.type == ObjectType.QUEEN }?.let {
                    ShotDisc(
                        id = it.id,
                        type = it.type,
                        center = it.center,
                        radius = it.radius,
                        owner = DiscOwner.QUEEN,
                        group = PuckColour.QUEEN,
                    )
                },
                pockets = pockets,
                userColour = if (mapping.established) mapping.userColour else PuckColour.UNKNOWN,
                mode = state.gameMode,
                side = side,
                ownershipKnown = mapping.established,
                blockers = state.readiness.blockers,
                boardIncomplete = state.objects?.status == ObjectStatus.INCOMPLETE,
                // Discs, not pieces: the striker is where you shoot from, not something you aim at.
                discsDetected = coins.size + if (owned.any { it.type == ObjectType.QUEEN }) 1 else 0,
                partialDiscs = state.objects?.partial?.size ?: 0,
            )
        }
    }
}
