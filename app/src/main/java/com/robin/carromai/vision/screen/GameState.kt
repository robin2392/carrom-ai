package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.board.BoardReport
import com.robin.carromai.vision.board.BoardState
import com.robin.carromai.vision.objects.DetectedObject
import com.robin.carromai.vision.objects.GameMode
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import java.util.Locale

/**
 * Where the queen is, as far as this frame shows.
 *
 * [NOT_VISIBLE] is deliberately not "pocketed": a queen hidden under a coin, off the board because
 * the frame caught a transition, or actually potted all look the same from one frame. Claiming a pot
 * would need a transition across frames, which is a later milestone's job.
 */
internal enum class QueenState {
    ON_BOARD,
    NOT_VISIBLE,
    UNKNOWN,
    ;

    fun label(): String = when (this) {
        ON_BOARD -> "on-board"
        NOT_VISIBLE -> "not-visible"
        UNKNOWN -> "unknown"
    }
}

/**
 * The whole match state for one frame: what the screen says, what the board says, and nothing
 * invented in between.
 *
 * ### Composition, not duplication
 * [board] and [objects] are the existing M3/M4 reports, unmodified - the same types the pipeline has
 * always produced, in board-normalized coordinates, with their own ObjectStability/CoinReference
 * history. This class adds only what is derived *across* them: which slot the user is, whose turn it
 * is, whose colours are which, and which striker is whose. There is one representation of a coin and
 * one of the board, and this is not a second one.
 *
 * ### UNKNOWN is data
 * Every derived field can be unknown, and unknown is carried rather than defaulted: remaining coins
 * are `null` unless the colour mapping is established (which it is not, see
 * [PlayerColorMapping]); the turn is [ActiveTurn.UNKNOWN] whenever the HUD does not agree with
 * itself; [myStriker]/[opponentStriker] are null unless the board actually placed a striker on that
 * baseline.
 */
internal class GameState(
    /** The full-screen layer's reading, or null when the screen was not analysed this frame. */
    val screen: ScreenState?,
    /** The board as M3 presents it (temporal filter included). */
    val board: BoardReport?,
    /** The pieces as M4 presents them, already tracked. */
    val objects: ObjectReport?,
    val topLeftPlayer: PlayerHud?,
    val topRightPlayer: PlayerHud?,
    val userSlot: PlayerSlot,
    val activeTurn: ActiveTurn,
    val activeTurnConfidence: Double,
    val playerColorMapping: PlayerColorMapping,
    /**
     * Coins each player still has, when the screen and board together establish it. Null - not 0 -
     * while [playerColorMapping] is unestablished: the board knows how many pieces of each *group*
     * remain, and which group is whose is exactly what is missing.
     */
    val userRemainingCoins: Int?,
    val opponentRemainingCoins: Int?,
    val queenState: QueenState,
    val myStriker: DetectedObject?,
    val opponentStriker: DetectedObject?,
    val gameMode: GameMode,
    /** `System.nanoTime()` of the frame this state describes. */
    val frameTimestampNanos: Long,
    /**
     * Whether a shot planner could use this state, and what would stop it.
     *
     * Computed from the board, the pieces and the user's striker only. The active turn, player names,
     * OCR and avatar timers are warnings at most - the user tapping Analyze is the authority.
     */
    val readiness: ShotReadiness,
    /** Board, objects and screen combined into one 0..1 number; 0 when there is nothing to trust. */
    val overallConfidence: Double,
    /** Which baseline the **local player** shoots from, and the evidence for it. */
    val sideEvidence: SideEvidence = SideEvidence.UNKNOWN,
) {

    /** The local player's baseline. Never assumed to be the bottom edge. */
    val playerSide: PlayerSide
        get() = sideEvidence.side

    /**
     * Every detected disc with its **resolved** ownership, from the one resolution path.
     *
     * The panel's counts, the diagnostics card and the shot planner all read this list, so they
     * cannot disagree about who owns a coin. It is empty when the frame had no object list.
     */
    val ownedDiscs: List<com.robin.carromai.vision.objects.OwnedDisc> =
        com.robin.carromai.vision.objects.DiscOwnership.resolve(
            objects?.objects.orEmpty(),
            playerColorMapping,
        )

    /**
     * The discs that can be a target: everything accepted except the striker.
     *
     * The striker is the piece the shot is played *from*, so it is reported by [strikerOwner] rather
     * than being counted as a coin. Every level of the app counts the same way, which is what keeps
     * the panel's "mine / opponent / unknown / queen" line arithmetically closed.
     */
    val coinDiscs: List<com.robin.carromai.vision.objects.OwnedDisc>
        get() = ownedDiscs.filter { it.type != com.robin.carromai.vision.objects.ObjectType.STRIKER }

    /** Resolved counts, for diagnostics and the panel. */
    val mineDiscs: Int
        get() = coinDiscs.count { it.owner == com.robin.carromai.vision.objects.DiscOwner.MINE }

    val opponentDiscs: Int
        get() = coinDiscs.count { it.owner == com.robin.carromai.vision.objects.DiscOwner.OPPONENT }

    val unknownOwnerDiscs: Int
        get() = coinDiscs.count { it.owner == com.robin.carromai.vision.objects.DiscOwner.UNKNOWN }

    val queenDiscs: Int
        get() = coinDiscs.count { it.owner == com.robin.carromai.vision.objects.DiscOwner.QUEEN }

    /** Whose striker was found, from the same per-disc resolution the counts use. */
    val strikerOwner: com.robin.carromai.vision.objects.DiscOwner
        get() = ownedDiscs.firstOrNull { it.type == com.robin.carromai.vision.objects.ObjectType.STRIKER }?.owner
            ?: com.robin.carromai.vision.objects.DiscOwner.UNKNOWN

    /**
     * True when `mine + opponent + unknown + queen` equals the discs that were resolved.
     *
     * The acceptance defect reported "a detected coin's side is ambiguous" beside "mine 0, opponent 0,
     * unknown 0". This predicate is what a test (and the diagnostics log) asserts instead of trusting
     * that the four counts were computed from the same list.
     */
    val ownershipConsistent: Boolean
        get() = mineDiscs + opponentDiscs + unknownOwnerDiscs + queenDiscs == coinDiscs.size

    /** Objects whose ownership or side could not be established this frame. */
    val ambiguousObjects: List<DetectedObject>
        get() = objects?.let { report ->
            report.objects.filter {
                it.type == com.robin.carromai.vision.objects.ObjectType.UNKNOWN ||
                    (it.type == com.robin.carromai.vision.objects.ObjectType.STRIKER && it.owner == ObjectOwner.UNKNOWN)
            }
        } ?: emptyList()

    /** True when the board is locked and its pieces were read; the minimum for planning later. */
    val boardReady: Boolean
        get() = board?.state == BoardState.STABLE &&
            (objects?.status == ObjectStatus.READY || objects?.status == ObjectStatus.EMPTY)

    /**
     * True when the screen layer could name the active player with confidence.
     *
     * Diagnostic only. A tap on Analyze is what authorises a shot, so this is never a precondition:
     * [readiness] does not consult it.
     */
    val turnKnown: Boolean
        get() = activeTurn != ActiveTurn.UNKNOWN

    /** True when a shot planner could be handed this state (see [readiness]). */
    val canPlan: Boolean
        get() = readiness.canPlan

    /** The coin side the user owns, as established from the HUD puck icons. */
    val userCoinColour: PuckColour
        get() = playerColorMapping.userColour

    /** The coin side the opponent owns. */
    val opponentCoinColour: PuckColour
        get() = playerColorMapping.opponentColour

    /** The user's profile as the HUD measured it (plate, highlight, puck icon), when a screen was read. */
    val userPlayer: PlayerHud?
        get() = screen?.player(userSlot)

    /** The opponent's profile. */
    val opponentPlayer: PlayerHud?
        get() = screen?.player(userSlot.other)

    /**
     * The user's striker in **detection-image pixels**, for anything that draws on the captured frame.
     * Null when there is no striker or no board transform to convert through.
     */
    val myStrikerScreen: BoardPoint?
        get() {
            val striker = myStriker ?: return null
            val detection = board?.detection ?: return null
            return detection.normalizedToScreen(striker.center.x, striker.center.y)
        }

    fun describe(): String = buildString {
        append(screen?.describe() ?: "screen: not analysed")
        append(" || ")
        append(board?.let { String.format(Locale.ROOT, "board %s conf=%.2f", it.state.name.lowercase(Locale.ROOT), it.confidence) } ?: "board none")
        append(" | ")
        append(objects?.describe() ?: "objects: skipped")
        append(" | ")
        append(playerColorMapping.describe())
        append(" | ").append(sideEvidence.describe())
        append(" | queen ").append(queenState.label())
        append(" | my striker ").append(strikerText(myStriker))
        append(" | opponent striker ").append(strikerText(opponentStriker))
        append(" | mode ").append(gameMode.label())
        append(" | ambiguous ").append(ambiguousObjects.size)
        append(" | ").append(readiness.describe())
        append(String.format(Locale.ROOT, " | overall %.2f", overallConfidence))
    }

    private fun strikerText(striker: DetectedObject?): String = striker?.let {
        String.format(
            Locale.ROOT,
            "(%.2f,%.2f) r=%.3f %s",
            it.center.x,
            it.center.y,
            it.radius,
            it.owner.label(),
        )
    } ?: "none"

    override fun toString(): String = describe()

    companion object {

        /**
         * Joins one frame's screen, board and object results into a single state.
         *
         * Nothing here re-derives a board fact: the strikers come from the object report's own
         * ownership (`ObjectReport.myStriker` / `opponentStriker`), the mode from the object report,
         * the queen from the object report. The screen only contributes identity, turn and the
         * colour-mapping question.
         */
        fun from(
            screen: ScreenState?,
            board: BoardReport?,
            objects: ObjectReport?,
            previousMapping: PlayerColorMapping? = null,
            frameTimestampNanos: Long = System.nanoTime(),
            manualColors: ManualColors = ManualColors(),
            manualProfile: PlayerCoinProfile = PlayerCoinProfile(),
        ): GameState {
            val userSlot = screen?.userSlot ?: UserSlotResolver.CONVENTION_SLOT
            val turn = screen?.turn ?: TurnDecision(ActiveTurn.UNKNOWN, 0.0, listOf("screen not analysed"))

            // Ownership: the user's own puck icon against the opponent's, matched to the board's two
            // coin-group accents. The turn is not part of this, and never was.
            val userPuck = screen?.player(userSlot)?.puck ?: PuckIconReading.UNKNOWN
            val opponentPuck = screen?.player(userSlot.other)?.puck ?: PuckIconReading.UNKNOWN
            val freshMapping = PlayerColorMapping.derive(
                objects = objects,
                userPuck = userPuck.accent,
                opponentPuck = opponentPuck.accent,
                accents = objects?.accents,
                manualUser = manualColors.user,
                manualOpponent = manualColors.opponent,
                profile = manualProfile,
            )
            // The manual answer is authoritative: it replaces the reading *and* any mapping carried
            // from earlier frames. When the player clears it, the carried manual mapping is dropped
            // too, so the HUD reading can take over again instead of the old answer sticking forever.
            val mapping = when {
                manualColors.active -> freshMapping
                previousMapping?.source == MappingSource.MANUAL -> freshMapping
                else -> PlayerColorMapping.retain(previousMapping, freshMapping)
            }

            val queenState = when {
                objects == null -> QueenState.UNKNOWN
                objects.queenFound -> QueenState.ON_BOARD
                objects.status == ObjectStatus.READY || objects.status == ObjectStatus.EMPTY -> QueenState.NOT_VISIBLE
                else -> QueenState.UNKNOWN
            }

            // Remaining coins per player only exist once the colours are owned.
            val remaining = if (mapping.established && objects != null) {
                when (mapping.userColour) {
                    PuckColour.BRIGHTER_GROUP -> objects.whiteCount to objects.blackCount
                    PuckColour.DARKER_GROUP -> objects.blackCount to objects.whiteCount
                    else -> null
                }
            } else {
                null
            }

            val confidence = confidenceOf(board, objects, screen)
            val striker = objects?.myStriker
            // One side measurement for the whole state: the readiness verdict, the planner inputs and
            // the panel all read the same answer.
            val sideEvidence = PlayerSideDetector.resolve(
                strikers = objects?.objects.orEmpty()
                    .filter { it.type == com.robin.carromai.vision.objects.ObjectType.STRIKER }
                    .map { it.center },
                detection = board?.detection,
                layout = screen?.layout,
            )
            // Ambiguity is a property of the **resolved** ownership, not of the classifier's label: a
            // disc the classifier could not name is fine when the player's profile resolves it, and an
            // UNKNOWN owner is what actually makes the remaining set wrong.
            val resolved = com.robin.carromai.vision.objects.DiscOwnership.resolve(
                objects?.objects.orEmpty(),
                mapping,
            )
            val unresolved = resolved.count {
                if (it.type == com.robin.carromai.vision.objects.ObjectType.STRIKER) {
                    false
                } else if (mapping.profile.configured) {
                    // A configured profile is authoritative: a disc it cannot place is the ambiguity.
                    it.owner == com.robin.carromai.vision.objects.DiscOwner.UNKNOWN
                } else {
                    // Without a profile, the classifier's own "unnamed" answer is the ambiguity. An
                    // unestablished HUD mapping stays a warning, as before: the counts are relative
                    // but every disc still has a group.
                    it.type == com.robin.carromai.vision.objects.ObjectType.UNKNOWN
                }
            }
            val readiness = ShotReadiness.evaluate(
                board = board,
                objects = objects,
                striker = striker,
                mapping = mapping,
                turnKnown = turn.turn != ActiveTurn.UNKNOWN,
                unresolvedDiscs = unresolved,
                playerSide = sideEvidence.side,
            )

            return GameState(
                screen = screen,
                board = board,
                objects = objects,
                topLeftPlayer = screen?.topLeft,
                topRightPlayer = screen?.topRight,
                userSlot = userSlot,
                activeTurn = turn.turn,
                activeTurnConfidence = turn.confidence,
                playerColorMapping = mapping,
                userRemainingCoins = remaining?.first,
                opponentRemainingCoins = remaining?.second,
                queenState = queenState,
                myStriker = striker,
                opponentStriker = objects?.opponentStriker,
                gameMode = objects?.mode ?: GameMode.UNKNOWN,
                frameTimestampNanos = frameTimestampNanos,
                readiness = readiness,
                overallConfidence = confidence,
                sideEvidence = sideEvidence,
            )
        }

        /**
         * One number for "how much of this frame do we believe".
         *
         * Weighted by what a shot planner would need: the board (0.4) and its pieces (0.4)
         * dominate. The screen's 0.2 is for the HUD being readable at all - a supported layout and a
         * known user slot - and deliberately not for knowing whose turn it is, which is not evidence
         * about the board and must not change how much the state is trusted.
         */
        fun confidenceOf(board: BoardReport?, objects: ObjectReport?, screen: ScreenState?): Double {
            val boardScore = when {
                board == null -> 0.0
                board.state == BoardState.STABLE -> board.confidence
                else -> board.confidence * 0.5
            }
            val objectScore = when {
                objects == null -> 0.0
                objects.status == ObjectStatus.READY -> objects.confidence
                objects.status == ObjectStatus.EMPTY -> 0.3
                else -> 0.0
            }
            val screenScore = when {
                screen == null -> 0.0
                !screen.layout.aspectSupported -> screen.userSlotConfidence * 0.5
                else -> screen.userSlotConfidence
            }
            return (0.4 * boardScore + 0.4 * objectScore + 0.2 * screenScore).coerceIn(0.0, 1.0)
        }
    }
}
