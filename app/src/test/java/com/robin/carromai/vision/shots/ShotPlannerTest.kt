package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardCorner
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
import com.robin.carromai.vision.objects.GameMode
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.screen.GameState
import com.robin.carromai.vision.screen.PlanningBlocker
import com.robin.carromai.vision.screen.PuckColour
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * The planner's public contract: refusals are explicit, plans are complete, and the M4.5 readiness
 * verdict is never re-litigated.
 */
class ShotPlannerTest {

    private val params = ShotParams()

    // --- Refusals ---------------------------------------------------------------------------

    @Test
    fun `M4_5 blockers are repeated, not replaced`() {
        val result = ShotPlanner.plan(
            ShotFixtures.inputs(blockers = listOf(PlanningBlocker.STRIKER_MISSING)),
            params,
        )

        assertFalse(result.canShoot)
        assertEquals(listOf(ShotRefusal.READINESS_BLOCKED), result.refusals)
        assertTrue(result.notes.first().contains(PlanningBlocker.STRIKER_MISSING.label()))
    }

    @Test
    fun `no striker is a refusal even without readiness blockers`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(striker = null), params)

        assertEquals(listOf(ShotRefusal.NO_STRIKER), result.refusals)
    }

    @Test
    fun `no pockets is a refusal`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(pockets = emptyList()), params)

        assertEquals(listOf(ShotRefusal.NO_POCKETS), result.refusals)
    }

    @Test
    fun `an empty board is a refusal`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(coins = emptyList(), queen = null), params)

        assertEquals(listOf(ShotRefusal.NO_DISCS_DETECTED), result.refusals)
    }

    @Test
    fun `an unvalidated mode is refused`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(mode = GameMode.DISC_POOL), params)

        assertEquals(listOf(ShotRefusal.MODE_UNVALIDATED), result.refusals)
        assertTrue(result.plans.isEmpty())
    }

    @Test
    fun `when every candidate fails, the refusal explains why`() {
        val result = ShotPlanner.plan(
            ShotFixtures.inputs(
                pockets = BoardCorner.entries.map {
                    ShotFixtures.pocket(it, radius = 0.01)
                },
            ),
            params,
        )

        assertEquals(listOf(ShotRefusal.ALL_PATHS_BLOCKED), result.refusals)
        assertTrue(result.rejections.isNotEmpty())
        assertTrue(result.notes.any { it.contains("does not fit the pocket") })
        // The targets existed and were solved against: reporting "eligible 0" here made the panel
        // read "nothing to aim at" for a frame whose every path was blocked instead.
        assertEquals(1, result.eligibleTargets)
    }

    // --- Plans ------------------------------------------------------------------------------

    @Test
    fun `a readable board yields complete plans`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(), params)

        assertTrue(result.canShoot)
        assertTrue(result.plans.size in 1..3)
        val best = result.best!!
        assertEquals(0.84, best.striker.y, 1e-9)
        assertEquals(1.0, hypot(best.aim.x, best.aim.y), 1e-9)
        assertTrue(best.power in 0.0..1.0)
        assertTrue(best.confidence in 0.0..1.0)
        assertTrue(best.score in 0.0..1.0)
        assertTrue("the aim angle must be finite", best.aimAngleDegrees.isFinite())
    }

    @Test
    fun `an unknown mode is planned but damped and annotated`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(mode = GameMode.UNKNOWN), params)

        assertTrue(result.canShoot)
        assertTrue(result.notes.any { it.contains("mode not established") })
        assertTrue(result.plans.all { it.confidence <= 0.90 + 1e-9 })
    }

    @Test
    fun `unestablished ownership is stated, and both groups stay playable`() {
        val result = ShotPlanner.plan(
            ShotFixtures.inputs(
                coins = listOf(
                    ShotFixtures.coin(1, 0.5, 0.5, ObjectType.WHITE_COIN),
                    ShotFixtures.coin(2, 0.45, 0.55, ObjectType.BLACK_COIN),
                ),
                userColour = PuckColour.UNKNOWN,
            ),
            params,
        )

        assertTrue(result.canShoot)
        assertTrue(result.notes.any { it.contains("ownership not established") })
    }

    @Test
    fun `the plan always carries the power-estimate and no-automation notes`() {
        val result = ShotPlanner.plan(ShotFixtures.inputs(), params)

        assertTrue(result.notes.any { it.contains("power is an estimate") })
        assertTrue(result.notes.any { it.contains("does not move the slider") })
    }

    @Test
    fun `a queen-only board can still be planned, with the cover flag`() {
        val result = ShotPlanner.plan(
            ShotFixtures.inputs(coins = emptyList(), queen = ShotFixtures.queen(x = 0.5, y = 0.5)),
            params,
        )

        assertTrue(result.canShoot)
        val queenPlan = result.plans.firstOrNull { it.targetType == ObjectType.QUEEN }
        if (queenPlan != null) {
            assertTrue(queenPlan.queenCoverRequired)
        } else {
            assertTrue(result.notes.any { it.contains("queen is on the board") })
        }
    }

    // --- Integration with GameState ---------------------------------------------------------

    private fun detection(pocketConfidence: Double): BoardDetection {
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
                topLeft = Pocket(BoardPoint(0.05, 0.05), 0.04, pocketConfidence),
                topRight = Pocket(BoardPoint(0.95, 0.05), 0.04, pocketConfidence),
                bottomRight = Pocket(BoardPoint(0.95, 0.95), 0.04, pocketConfidence),
                bottomLeft = Pocket(BoardPoint(0.05, 0.95), 0.04, pocketConfidence),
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

    private fun gameState(pocketConfidence: Double = 0.8): GameState {
        val striker = DetectedObject(
            id = 9,
            type = ObjectType.STRIKER,
            center = BoardPoint(0.5, 0.84),
            radius = 0.033,
            detectionConfidence = 0.95,
            classificationConfidence = 0.9,
            owner = ObjectOwner.MINE,
            ownerConfidence = 0.9,
        )
        val coins = listOf(
            DetectedObject(
                id = 1,
                type = ObjectType.WHITE_COIN,
                center = BoardPoint(0.5, 0.5),
                radius = 0.024,
                detectionConfidence = 0.95,
                classificationConfidence = 0.9,
            ),
            DetectedObject(
                id = 2,
                type = ObjectType.BLACK_COIN,
                center = BoardPoint(0.62, 0.42),
                radius = 0.024,
                detectionConfidence = 0.95,
                classificationConfidence = 0.9,
            ),
        )
        val objects = ObjectReport(
            status = ObjectStatus.READY,
            objects = coins + striker,
            queen = null,
            striker = striker,
            unknown = emptyList(),
            reference = null,
            candidateCount = 3,
            maskRatio = 0.05,
            detectNanos = 1_000_000L,
            myStriker = striker,
            mode = GameMode.CARROM,
        )
        val board = BoardReport(
            state = BoardState.STABLE,
            stable = true,
            confidence = 0.9,
            reason = null,
            detection = detection(pocketConfidence),
            streak = 3,
            accepted = 3,
            rejected = 0,
        )
        return GameState.from(screen = null, board = board, objects = objects)
    }

    @Test
    fun `ShotInputs reduces a GameState without inventing anything`() {
        val state = gameState()

        val inputs = ShotInputs.from(state, params)

        assertEquals(2, inputs.coins.size)
        assertNull(inputs.queen)
        assertEquals(4, inputs.pockets.size)
        assertEquals(0.84, inputs.strikerSideY, 1e-9)
        assertEquals(PuckColour.UNKNOWN, inputs.userColour)
        assertTrue("a readable frame must not be blocked", inputs.blockers.isEmpty())
        assertEquals(BoardCorner.TOP_LEFT, inputs.pockets.first().corner)
    }

    @Test
    fun `low-confidence pockets are dropped, never filled in`() {
        val inputs = ShotInputs.from(gameState(pocketConfidence = 0.2), params)

        assertTrue(inputs.pockets.isEmpty())
        assertEquals(
            listOf(ShotRefusal.NO_POCKETS),
            ShotPlanner.plan(inputs, params).refusals,
        )
    }

    @Test
    fun `planning straight from a GameState produces a shootable plan`() {
        val result = ShotPlanner.from(gameState(), params)

        assertTrue(result.describe(), result.canShoot)
        assertTrue(result.plans.size <= 3)
        val best = result.best!!
        assertEquals(0.84, best.striker.y, 1e-9)
        assertTrue(best.targetCoinId == 1 || best.targetCoinId == 2)
        assertTrue(best.describe(), best.confidence > 0.0)
    }

    @Test
    fun `a blocked GameState is refused before any geometry runs`() {
        val state = gameState()

        val result = ShotPlanner.from(
            GameState.from(screen = null, board = BoardReport.NONE, objects = null),
            params,
        )

        assertTrue(state.canPlan)
        assertFalse(result.canShoot)
        assertEquals(listOf(ShotRefusal.READINESS_BLOCKED), result.refusals)
    }
}
