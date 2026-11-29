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
import com.robin.carromai.vision.screen.PuckColour
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The acceptance path, end to end: `ObjectReport` -> `GameState` (manual colours) -> `ShotInputs` ->
 * `ShotPlanner` -> panel text.
 *
 * These are the tests that would have failed before the correction: the planner ranked by the
 * classifier's relative colour name, so the opponent's "black" coin could be recommended as best.
 */
class OwnershipPlanningTest {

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
    ): DetectedObject = DetectedObject(
        id = id,
        type = type,
        center = BoardPoint(x, y),
        radius = if (type == ObjectType.STRIKER) 0.033 else 0.024,
        detectionConfidence = 0.95,
        classificationConfidence = 0.9,
    )

    private val striker = disc(9, ObjectType.STRIKER, 0.5, 0.84).copy(owner = ObjectOwner.MINE, ownerConfidence = 0.9)

    private fun objects(
        coins: List<DetectedObject>,
        queen: DetectedObject? = null,
        status: ObjectStatus = ObjectStatus.READY,
        partial: List<DetectedObject> = emptyList(),
    ): ObjectReport {
        val all = coins + listOfNotNull(queen) + striker
        return ObjectReport(
            status = status,
            objects = if (status == ObjectStatus.READY) all else emptyList(),
            queen = if (status == ObjectStatus.READY) queen else null,
            striker = if (status == ObjectStatus.READY) striker else null,
            unknown = emptyList(),
            reference = null,
            candidateCount = all.size,
            maskRatio = if (status == ObjectStatus.READY) 0.06 else 0.9,
            detectNanos = 1_000_000L,
            myStriker = if (status == ObjectStatus.READY) striker else null,
            mode = GameMode.CARROM,
            partial = partial,
        )
    }

    private fun state(
        coins: List<DetectedObject>,
        queen: DetectedObject? = null,
        user: PuckColour = PuckColour.BRIGHTER_GROUP,
        status: ObjectStatus = ObjectStatus.READY,
        partial: List<DetectedObject> = emptyList(),
    ): GameState = GameState.from(
        screen = null,
        board = board,
        objects = objects(coins, queen, status, partial),
        manualColors = ManualColors(user = user, opponent = user.other),
    )

    private fun white(id: Int = 1) = disc(id, ObjectType.WHITE_COIN, 0.46, 0.50)

    private fun black(id: Int = 2) = disc(id, ObjectType.BLACK_COIN, 0.54, 0.42)

    // --- Ownership survives the conversion --------------------------------------------------

    @Test
    fun `manual colours resolve per disc and survive into ShotInputs`() {
        val inputs = ShotInputs.from(state(listOf(white(), black())), params)

        assertEquals(2, inputs.coins.size)
        assertEquals(DiscOwner.MINE, inputs.coins.first { it.id == 1 }.owner)
        assertEquals(DiscOwner.OPPONENT, inputs.coins.first { it.id == 2 }.owner)
        assertEquals(PuckColour.BRIGHTER_GROUP, inputs.userColour)
    }

    @Test
    fun `reversing the configuration reverses the resolved owners`() {
        val inputs = ShotInputs.from(state(listOf(white(), black()), user = PuckColour.DARKER_GROUP), params)

        assertEquals(DiscOwner.OPPONENT, inputs.coins.first { it.id == 1 }.owner)
        assertEquals(DiscOwner.MINE, inputs.coins.first { it.id == 2 }.owner)
    }

    // --- The planner ------------------------------------------------------------------------

    @Test
    fun `an opponent coin is never the recommended target while an own coin exists`() {
        val result = ShotPlanner.from(state(listOf(white(), black())), params)

        assertTrue(result.describe(), result.canShoot)
        assertEquals(DiscOwner.MINE, result.best!!.targetOwner)
        assertEquals(1, result.best!!.targetCoinId)
        assertFalse(result.plans.any { it.targetOwner == DiscOwner.OPPONENT })
        assertEquals(1, result.mineDiscs)
        assertEquals(1, result.opponentDiscs)
    }

    @Test
    fun `the darker group is targeted when the configuration says it is mine`() {
        val result = ShotPlanner.from(
            state(listOf(white(), black()), user = PuckColour.DARKER_GROUP),
            params,
        )

        assertEquals(DiscOwner.MINE, result.best!!.targetOwner)
        assertEquals(2, result.best!!.targetCoinId)
    }

    @Test
    fun `an opponent-only board is refused as having no eligible target, not recommended`() {
        val result = ShotPlanner.from(state(listOf(black())), params)

        assertFalse(result.canShoot)
        assertEquals(listOf(ShotRefusal.NO_ELIGIBLE_OWN_TARGETS), result.refusals)
        assertTrue(result.notes.any { it.contains("mine=0 opponent=1") })
    }

    @Test
    fun `an opponent coin is planned and labelled when explicitly enabled`() {
        val enabled = ShotParams(allowOpponentTargets = true)

        val result = ShotPlanner.from(state(listOf(black())), enabled)

        assertTrue(result.canShoot)
        assertEquals(DiscOwner.OPPONENT, result.best!!.targetOwner)
        assertTrue(ShotText.planLine("Best", result.best!!).contains("(opponent)"))
        assertTrue(ShotText.warnsOpponentTarget(result))
    }

    @Test
    fun `the queen stays separately owned and labelled`() {
        val queen = disc(50, ObjectType.QUEEN, 0.5, 0.44)

        val inputs = ShotInputs.from(state(listOf(white()), queen = queen), params)

        assertEquals(DiscOwner.QUEEN, inputs.queen?.owner)
        assertTrue(inputs.coins.all { it.owner == DiscOwner.MINE })
    }

    @Test
    fun `alternative plans keep their own target's owner label`() {
        val result = ShotPlanner.from(state(listOf(white(), black())), params)

        assertTrue(result.canShoot)
        result.plans.forEach { plan ->
            assertTrue(
                ShotText.planLine("Alt", plan).contains("(${plan.targetOwner.label()})"),
            )
        }
    }

    // --- False zero and diagnostics ---------------------------------------------------------

    @Test
    fun `one visible coin is one detected disc, never a zero-coin board`() {
        val inputs = ShotInputs.from(state(listOf(white())), params)

        assertEquals(1, inputs.discsDetected)
        assertEquals(1, inputs.coins.size)
        val result = ShotPlanner.plan(inputs, params)
        assertFalse(
            "a board with a coin on it must never be reported as having no discs",
            result.refusals.contains(ShotRefusal.NO_DISCS_DETECTED),
        )
    }

    @Test
    fun `an implausible frame says the analysis is incomplete, not that there are no coins`() {
        val seen = white()
        val inputs = ShotInputs.from(
            state(coins = emptyList(), status = ObjectStatus.INCOMPLETE, partial = listOf(seen)),
            params,
        )

        assertTrue(inputs.boardIncomplete)
        assertEquals(1, inputs.partialDiscs)

        val result = ShotPlanner.plan(inputs, params)

        assertEquals(listOf(ShotRefusal.BOARD_INCOMPLETE), result.refusals)
        val line = ShotText.refusalLine(result)
        assertTrue(line, line.contains("board analysis incomplete"))
        assertFalse("a frame that saw a disc must not claim the board was empty", line.contains("no coins"))
        assertTrue(result.notes.any { it.contains("1 disc(s) were seen") })
    }

    @Test
    fun `the panel counts are the planner's own numbers`() {
        val result = ShotPlanner.from(state(listOf(white(), black())), params)

        val line = ShotText.diagnosticsLine(result)

        assertTrue(line, line.contains("Detected 2 disc(s)"))
        assertTrue(line, line.contains("mine 1, opponent 1"))
        assertTrue(line, line.contains("eligible 1"))
    }

    // --- Panel text -------------------------------------------------------------------------

    @Test
    fun `the striker X comes from the selected plan and is printed`() {
        val result = ShotPlanner.from(state(listOf(white(), black())), params)
        val best = result.best!!

        val line = ShotText.strikerLine(best)

        assertTrue(line, line.contains(String.format("X=%.2f", best.striker.x)))
        assertTrue(line, line.contains("bottom baseline"))
        assertTrue(ShotText.planLine("Best", best).contains(String.format("striker X=%.2f", best.striker.x)))
    }
}
