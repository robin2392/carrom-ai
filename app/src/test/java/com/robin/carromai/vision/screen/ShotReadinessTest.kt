package com.robin.carromai.vision.screen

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
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Planning eligibility: what blocks a user-triggered analysis, and what must not.
 *
 * The decisive assertion of M4.5 is here: an unknown active turn, unread names and a missing avatar
 * timer are *warnings*; a board, ambiguous coins and a missing striker are what actually stop a shot
 * from being planned.
 */
class ShotReadinessTest {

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
                topLeft = Pocket(BoardPoint(0.04, 0.04), 0.04, 0.8),
                topRight = Pocket(BoardPoint(0.96, 0.04), 0.04, 0.8),
                bottomRight = Pocket(BoardPoint(0.96, 0.96), 0.04, 0.8),
                bottomLeft = Pocket(BoardPoint(0.04, 0.96), 0.04, 0.8),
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

    private fun board(state: BoardState = BoardState.STABLE, withDetection: Boolean = true): BoardReport =
        BoardReport(
            state = state,
            stable = state == BoardState.STABLE,
            confidence = 0.9,
            reason = null,
            detection = if (withDetection) detection() else null,
            streak = 3,
            accepted = 3,
            rejected = 0,
        )

    private fun obj(type: ObjectType, owner: ObjectOwner = ObjectOwner.NONE, id: Int = 0): DetectedObject =
        DetectedObject(
            id = id,
            type = type,
            center = BoardPoint(0.5, if (owner == ObjectOwner.MINE) 0.84 else 0.5),
            radius = if (type == ObjectType.STRIKER) 0.033 else 0.024,
            detectionConfidence = 0.95,
            classificationConfidence = 0.9,
            owner = owner,
        )

    private fun objects(
        coins: List<DetectedObject> = listOf(
            obj(ObjectType.WHITE_COIN, id = 1),
            obj(ObjectType.BLACK_COIN, id = 2),
        ),
        striker: DetectedObject? = obj(ObjectType.STRIKER, ObjectOwner.MINE, id = 9),
        status: ObjectStatus = ObjectStatus.READY,
    ): ObjectReport = ObjectReport(
        status = status,
        objects = coins + listOfNotNull(striker),
        queen = null,
        striker = striker,
        unknown = coins.filter { it.type == ObjectType.UNKNOWN },
        reference = null,
        candidateCount = coins.size,
        maskRatio = 0.05,
        detectNanos = 1_000_000L,
        myStriker = striker,
    )

    @Test
    fun `a stable board, readable coins and a bottom striker are ready`() {
        val readiness = ShotReadiness.evaluate(
            board = board(),
            objects = objects(),
            striker = obj(ObjectType.STRIKER, ObjectOwner.MINE),
            mapping = PlayerColorMapping.UNKNOWN,
        )
        assertTrue(readiness.describe(), readiness.canPlan)
        assertTrue(readiness.blockers.isEmpty())
    }

    @Test
    fun `an unknown active turn never blocks the analysis`() {
        val readiness = ShotReadiness.evaluate(
            board = board(),
            objects = objects(),
            striker = obj(ObjectType.STRIKER, ObjectOwner.MINE),
            mapping = PlayerColorMapping.UNKNOWN,
            turnKnown = false,
        )
        assertTrue("the tap is the authority, not the HUD", readiness.canPlan)
        assertTrue(readiness.warnings.any { it.contains("active turn") })
        assertTrue(readiness.warnings.any { it.contains("OCR") })
    }

    @Test
    fun `a missing striker blocks`() {
        val readiness = ShotReadiness.evaluate(board(), objects(striker = null), null, PlayerColorMapping.UNKNOWN)
        assertFalse(readiness.canPlan)
        assertEquals(listOf(PlanningBlocker.STRIKER_MISSING), readiness.blockers)
    }

    @Test
    fun `no board blocks`() {
        val missing = ShotReadiness.evaluate(null, objects(), obj(ObjectType.STRIKER, ObjectOwner.MINE), PlayerColorMapping.UNKNOWN)
        assertEquals(listOf(PlanningBlocker.BOARD_NOT_READY), missing.blockers)

        val unstable = ShotReadiness.evaluate(board(BoardState.UNSTABLE), objects(), obj(ObjectType.STRIKER, ObjectOwner.MINE), PlayerColorMapping.UNKNOWN)
        assertEquals(listOf(PlanningBlocker.BOARD_NOT_READY), unstable.blockers)
    }

    @Test
    fun `a board without a transform blocks`() {
        val readiness = ShotReadiness.evaluate(
            board(BoardState.STABLE, withDetection = false),
            objects(),
            obj(ObjectType.STRIKER, ObjectOwner.MINE),
            PlayerColorMapping.UNKNOWN,
        )
        assertEquals(listOf(PlanningBlocker.BOARD_NOT_READY), readiness.blockers)
    }

    @Test
    fun `an unread piece list blocks`() {
        val failed = ShotReadiness.evaluate(
            board(),
            objects(status = ObjectStatus.FAILED),
            obj(ObjectType.STRIKER, ObjectOwner.MINE),
            PlayerColorMapping.UNKNOWN,
        )
        assertTrue(PlanningBlocker.COINS_NOT_READ in failed.blockers)

        val none = ShotReadiness.evaluate(board(), null, obj(ObjectType.STRIKER, ObjectOwner.MINE), PlayerColorMapping.UNKNOWN)
        assertTrue(PlanningBlocker.COINS_NOT_READ in none.blockers)
    }

    @Test
    fun `a coin whose side is ambiguous blocks`() {
        val ambiguous = listOf(
            obj(ObjectType.WHITE_COIN, id = 1),
            obj(ObjectType.UNKNOWN, id = 2),
        )
        val readiness = ShotReadiness.evaluate(board(), objects(coins = ambiguous), obj(ObjectType.STRIKER, ObjectOwner.MINE), PlayerColorMapping.UNKNOWN)
        assertEquals(listOf(PlanningBlocker.COINS_AMBIGUOUS), readiness.blockers)
    }

    @Test
    fun `ownership and the queen are warnings, not conditions`() {
        val readiness = ShotReadiness.evaluate(board(), objects(), obj(ObjectType.STRIKER, ObjectOwner.MINE), PlayerColorMapping.UNKNOWN)
        assertTrue(readiness.canPlan)
        assertTrue(readiness.warnings.any { it.contains("ownership") })
        assertTrue(readiness.warnings.any { it.contains("queen") })
    }

    @Test
    fun `every blocker is reported, not just the first`() {
        val readiness = ShotReadiness.evaluate(null, null, null, PlayerColorMapping.UNKNOWN)
        assertTrue(PlanningBlocker.BOARD_NOT_READY in readiness.blockers)
        assertTrue(PlanningBlocker.COINS_NOT_READ in readiness.blockers)
        assertTrue(PlanningBlocker.STRIKER_MISSING in readiness.blockers)
        assertFalse(readiness.canPlan)
    }
}
