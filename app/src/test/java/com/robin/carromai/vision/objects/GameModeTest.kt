package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Game-mode support: the field exists, the expectations are explicit, and nothing is guessed.
 *
 * Only Carrom Pool has been measured. Disc Pool and Freestyle are carried as modes whose rules are
 * marked unvalidated, so a board in one of them is never judged against rules nobody verified.
 */
class GameModeTest {

    private fun report(white: Int, black: Int, queen: DetectedObject? = null, mode: GameMode = GameMode.UNKNOWN): ObjectReport {
        var id = 0
        val objects = ArrayList<DetectedObject>()
        repeat(white) { objects.add(coin(id++, ObjectType.WHITE_COIN)) }
        repeat(black) { objects.add(coin(id++, ObjectType.BLACK_COIN)) }
        if (queen != null) objects.add(queen)
        return ObjectReport(
            status = ObjectStatus.READY,
            objects = objects,
            queen = queen,
            striker = null,
            unknown = emptyList(),
            reference = null,
            candidateCount = objects.size,
            maskRatio = 0.02,
            detectNanos = 1_000_000L,
            mode = mode,
        )
    }

    private fun coin(id: Int, type: ObjectType) = DetectedObject(
        id = id,
        type = type,
        center = BoardPoint(0.5, 0.5),
        radius = 0.024,
        detectionConfidence = 0.9,
        classificationConfidence = 0.9,
    )

    @Test
    fun `mode is unknown by default`() {
        assertEquals(GameMode.UNKNOWN, report(2, 2).mode)
    }

    @Test
    fun `an unknown mode is never judged`() {
        assertEquals(GameModeRules.ModeCheck.UNCHECKED, GameModeRules.check(GameMode.UNKNOWN, report(2, 2)))
    }

    @Test
    fun `only carrom is marked validated`() {
        assertTrue(GameModeRules.expectation(GameMode.CARROM).validated)
        assertFalse(GameModeRules.expectation(GameMode.DISC_POOL).validated)
        assertFalse(GameModeRules.expectation(GameMode.FREESTYLE).validated)
        assertFalse(GameModeRules.expectation(GameMode.UNKNOWN).validated)
    }

    @Test
    fun `an unvalidated mode is not judged either`() {
        assertEquals(GameModeRules.ModeCheck.UNCHECKED, GameModeRules.check(GameMode.FREESTYLE, report(9, 9)))
    }

    @Test
    fun `a carrom board with a queen and two sides is consistent`() {
        val queen = DetectedObject(
            id = 99,
            type = ObjectType.QUEEN,
            center = BoardPoint(0.5, 0.5),
            radius = 0.024,
            detectionConfidence = 0.9,
            classificationConfidence = 0.8,
        )
        val state = report(9, 9, queen, GameMode.CARROM)

        assertEquals(GameModeRules.ModeCheck.CONSISTENT, GameModeRules.check(GameMode.CARROM, state))
    }

    @Test
    fun `more coins than a carrom board can hold is inconsistent`() {
        assertEquals(
            GameModeRules.ModeCheck.INCONSISTENT,
            GameModeRules.check(GameMode.CARROM, report(12, 12)),
        )
    }

    @Test
    fun `the queen rule is unstated rather than false`() {
        // null means "not established"; false would assert the mode has no queen.
        assertNull(GameModeRules.expectation(GameMode.CARROM).queenExpected)
        assertNull(GameModeRules.expectation(GameMode.DISC_POOL).queenExpected)
    }
}
