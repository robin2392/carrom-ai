package com.robin.carromai.vision.shots

import com.robin.carromai.overlay.ShotText
import com.robin.carromai.vision.board.BoardDetection
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.board.BoardPockets
import com.robin.carromai.vision.board.BoardQuad
import com.robin.carromai.vision.board.BoardReport
import com.robin.carromai.vision.board.BoardState
import com.robin.carromai.vision.board.Homography
import com.robin.carromai.vision.board.PlayableSource
import com.robin.carromai.vision.board.Pocket
import com.robin.carromai.vision.objects.DetectedObject
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.GameMode
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.screen.GameState
import com.robin.carromai.vision.screen.ManualColors
import com.robin.carromai.vision.screen.PlanningBlocker
import com.robin.carromai.vision.screen.PuckColour
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ownership counts are a **partition** of the accepted discs.
 *
 * The reported defect was a panel that said `Blocked: a detected coin's side is ambiguous` beside
 * `Detected 1 disc(s): mine 0, opponent 0, unknown 0`. That is only possible when the blocker and the
 * counters read different collections: `discsDetected` counted every non-striker disc while the
 * ownership buckets counted only discs the classifier had *named*, so an unnamed disc raised the
 * ambiguity blocker and then vanished from the counts.
 *
 * Every test here ends at the panel's own text, not at an intermediate value, because the panel is
 * what the player reads.
 */
class OwnershipInvariantTest {

    private val params = ShotParams()

    private fun detection(): BoardDetection {
        val outer = BoardQuad(
            topLeft = BoardPoint(100.0, 100.0),
            topRight = BoardPoint(500.0, 100.0),
            bottomRight = BoardPoint(500.0, 500.0),
            bottomLeft = BoardPoint(100.0, 500.0),
        )
        val playable = outer.insetTowardsCentre(0.06)
        val boardToScreen = Homography.squareToQuad(playable)!!
        return BoardDetection(
            outer = outer,
            playable = playable,
            playableSource = PlayableSource.INNER_BOUNDARY,
            confidence = 0.9,
            pockets = BoardPockets(
                topLeft = Pocket(BoardPoint(0.05, 0.05), 0.04, 0.8),
                topRight = Pocket(BoardPoint(0.95, 0.05), 0.04, 0.8),
                bottomRight = Pocket(BoardPoint(0.95, 0.95), 0.04, 0.8),
                bottomLeft = Pocket(BoardPoint(0.05, 0.95), 0.04, 0.8),
            ),
            detectionWidth = 600,
            detectionHeight = 800,
            warpSize = 512,
            screenToBoard = boardToScreen.inverse()!!,
            boardToScreen = boardToScreen,
            detectNanos = 1_000_000L,
            candidateCount = 3,
        )
    }

    private val board: BoardReport = BoardReport(
        state = BoardState.STABLE,
        stable = true,
        confidence = 0.9,
        reason = null,
        detection = detection(),
        streak = 3,
        accepted = 3,
        rejected = 0,
    )

    private fun disc(
        id: Int,
        type: ObjectType,
        x: Double,
        y: Double,
        luminance: Double = 90.0,
    ): DetectedObject = DetectedObject(
        id = id,
        type = type,
        center = BoardPoint(x, y),
        radius = if (type == ObjectType.STRIKER) 0.033 else 0.024,
        detectionConfidence = 0.95,
        classificationConfidence = 0.9,
        colourB = luminance,
        colourG = luminance,
        colourR = luminance,
    )

    private val striker: DetectedObject =
        disc(9, ObjectType.STRIKER, 0.5, 0.84).copy(owner = ObjectOwner.MINE, ownerConfidence = 0.9)

    private fun report(
        coins: List<DetectedObject>,
        queen: DetectedObject? = null,
        withStriker: Boolean = true,
        status: ObjectStatus = ObjectStatus.READY,
    ): ObjectReport {
        val all = coins + listOfNotNull(queen) + (if (withStriker) listOf(striker) else emptyList())
        return ObjectReport(
            status = status,
            objects = all,
            queen = queen,
            striker = if (withStriker) striker else null,
            unknown = coins.filter { it.type == ObjectType.UNKNOWN },
            reference = null,
            candidateCount = all.size,
            maskRatio = 0.06,
            detectNanos = 1_000_000L,
            myStriker = if (withStriker) striker else null,
            mode = GameMode.CARROM,
        )
    }

    private fun state(
        coins: List<DetectedObject>,
        queen: DetectedObject? = null,
        user: PuckColour = PuckColour.BRIGHTER_GROUP,
        withStriker: Boolean = true,
    ): GameState = GameState.from(
        screen = null,
        board = board,
        objects = report(coins, queen, withStriker),
        manualColors = ManualColors(user = user, opponent = user.other),
    )

    private fun unnamed(id: Int = 3) = disc(id, ObjectType.UNKNOWN, 0.46, 0.81, luminance = 132.0)

    // --- The defect: an unnamed disc vanished from the counts -------------------------------

    @Test
    fun `an unnamed disc is counted as unknown, not as nothing`() {
        val game = state(listOf(unnamed()))

        assertEquals(1, game.coinDiscs.size)
        assertEquals(0, game.mineDiscs)
        assertEquals(0, game.opponentDiscs)
        assertEquals(1, game.unknownOwnerDiscs)
        assertTrue(game.ownershipConsistent)
    }

    @Test
    fun `an ambiguity blocker can never be shown with unknown zero`() {
        val game = state(listOf(unnamed()))
        val result = ShotPlanner.from(game, params)

        assertTrue(
            "the frame must be blocked for ambiguity: ${game.readiness.blockers}",
            game.readiness.blockers.contains(PlanningBlocker.COINS_AMBIGUOUS),
        )
        assertTrue("an ambiguity blocker must live in the unknown bucket", result.unknownDiscs > 0)
        assertEquals(1, result.discsDetected)
        assertEquals(1, result.unknownDiscs)
        assertTrue(result.ownershipConsistent)

        val line = ShotText.diagnosticsLine(result)
        assertTrue(line, line.contains("Detected 1 disc(s)"))
        assertTrue(line, line.contains("unknown 1"))
    }

    @Test
    fun `the reported frame no longer says 1 disc with no owner`() {
        // The live frame: one unnamed disc plus the striker, manual BRIGHTER/DARKER, blocked.
        val game = state(listOf(unnamed()), user = PuckColour.BRIGHTER_GROUP)
        val result = ShotPlanner.from(game, params)

        val line = ShotText.diagnosticsLine(result)
        assertFalse("a detected disc must not disappear from the counts: $line", line.contains("unknown 0"))
        assertTrue(line, line.contains("mine 0, opponent 0, unknown 1"))
        assertEquals(listOf(ShotRefusal.READINESS_BLOCKED), result.refusals)
    }

    @Test
    fun `the four buckets partition every accepted disc`() {
        val queen = disc(50, ObjectType.QUEEN, 0.5, 0.5)
        val game = state(
            listOf(
                disc(1, ObjectType.WHITE_COIN, 0.46, 0.5),
                disc(2, ObjectType.BLACK_COIN, 0.54, 0.5),
                unnamed(3),
            ),
            queen = queen,
        )
        val result = ShotPlanner.from(game, params)

        assertEquals(1, result.mineDiscs)
        assertEquals(1, result.opponentDiscs)
        assertEquals(1, result.unknownDiscs)
        assertEquals(1, result.queenDiscs)
        assertEquals(4, result.discsDetected)
        assertTrue(result.ownershipConsistent)
        assertEquals(result.discsDetected, game.coinDiscs.size)
    }

    @Test
    fun `the queen is counted apart from both sides`() {
        val queen = disc(50, ObjectType.QUEEN, 0.5, 0.5)
        val result = ShotPlanner.from(state(listOf(disc(1, ObjectType.WHITE_COIN, 0.46, 0.5)), queen = queen), params)

        assertEquals(1, result.queenDiscs)
        assertEquals(2, result.discsDetected)
        assertEquals(1, result.mineDiscs)
        assertTrue(result.ownershipConsistent)
        assertTrue(ShotText.diagnosticsLine(result).contains("queen 1"))
    }

    // --- The striker is owned, and is not a coin -------------------------------------------

    @Test
    fun `the striker's own owner is resolved and kept out of the coin counts`() {
        val game = state(listOf(disc(1, ObjectType.WHITE_COIN, 0.46, 0.5)))

        assertEquals(DiscOwner.MINE, game.strikerOwner)
        assertEquals(1, game.mineDiscs)
        assertEquals(1, game.coinDiscs.size)
        assertEquals(2, game.ownedDiscs.size)
        assertTrue(game.ownershipConsistent)
    }

    @Test
    fun `the striker keeps its ownership through the planner inputs`() {
        val inputs = ShotInputs.from(state(listOf(disc(1, ObjectType.WHITE_COIN, 0.46, 0.5))), params)

        assertEquals(DiscOwner.MINE, inputs.striker?.owner)
        assertEquals(0.84, inputs.strikerSideY, 1e-9)
        assertEquals(1, inputs.coins.size)
    }

    // --- Manual mapping is applied per disc ------------------------------------------------

    @Test
    fun `manual brighter and darker resolve every disc in the same frame`() {
        val game = state(
            listOf(
                disc(1, ObjectType.WHITE_COIN, 0.46, 0.5, luminance = 168.0),
                disc(2, ObjectType.BLACK_COIN, 0.54, 0.5, luminance = 74.0),
            ),
            user = PuckColour.BRIGHTER_GROUP,
        )
        val inputs = ShotInputs.from(game, params)

        assertEquals(PuckColour.BRIGHTER_GROUP, inputs.userColour)
        assertEquals(DiscOwner.MINE, inputs.coins.first { it.id == 1 }.owner)
        assertEquals(DiscOwner.OPPONENT, inputs.coins.first { it.id == 2 }.owner)
        // The measured brightness is what the group decision is about, and it is kept.
        assertTrue(game.ownedDiscs.first { it.id == 1 }.describe().contains("L=168"))
        assertTrue(game.ownedDiscs.first { it.id == 2 }.describe().contains("L=74"))
    }

    @Test
    fun `reversing the manual configuration reverses ownership without touching the groups`() {
        val coins = listOf(
            disc(1, ObjectType.WHITE_COIN, 0.46, 0.5),
            disc(2, ObjectType.BLACK_COIN, 0.54, 0.5),
        )
        val reversed = ShotInputs.from(state(coins, user = PuckColour.DARKER_GROUP), params)

        assertEquals(DiscOwner.OPPONENT, reversed.coins.first { it.id == 1 }.owner)
        assertEquals(DiscOwner.MINE, reversed.coins.first { it.id == 2 }.owner)
        assertEquals(PuckColour.DARKER_GROUP, reversed.coins.first { it.id == 2 }.group)
    }

    @Test
    fun `an unnamed disc stays unknown under a manual mapping`() {
        val inputs = ShotInputs.from(state(listOf(unnamed())), params)

        assertEquals(DiscOwner.UNKNOWN, inputs.coins.single().owner)
        assertEquals(PuckColour.UNKNOWN, inputs.coins.single().group)
    }

    // --- No shot without a striker ---------------------------------------------------------

    @Test
    fun `no plan is produced when the striker is missing`() {
        val game = state(listOf(disc(1, ObjectType.WHITE_COIN, 0.46, 0.5)), withStriker = false)
        val result = ShotPlanner.from(game, params)

        assertFalse(result.canShoot)
        assertTrue(game.readiness.blockers.contains(PlanningBlocker.STRIKER_MISSING))
        assertTrue(result.refusals.contains(ShotRefusal.READINESS_BLOCKED))
        assertTrue(result.plans.isEmpty())
    }
}
