package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whose striker it is, from the board's own baselines.
 *
 * The positions are the ones measured on the device: the opponent's striker at `(0.37, 0.21)` on the
 * top baseline and the player's at `(0.49, 0.84)` on the bottom one.
 */
class StrikerOwnershipTest {

    private val params = ObjectParams()

    private fun striker(x: Double, y: Double, radius: Double = 0.033) = DetectedObject(
        id = 0,
        type = ObjectType.STRIKER,
        center = BoardPoint(x, y),
        radius = radius,
        detectionConfidence = 0.9,
        classificationConfidence = 0.8,
    )

    @Test
    fun `a striker on the top baseline is the opponent's`() {
        val assignment = StrikerOwnership.assign(striker(0.37, 0.21), params)

        assertEquals(ObjectOwner.OPPONENT, assignment.owner)
        assertTrue("confidence ${assignment.confidence}", assignment.confidence > 0.7)
    }

    @Test
    fun `a striker on the bottom baseline is mine`() {
        val assignment = StrikerOwnership.assign(striker(0.49, 0.84), params)

        assertEquals(ObjectOwner.MINE, assignment.owner)
        // The measured position sits 0.04 from the derived bottom baseline, so the confidence is
        // good rather than maximal - it is a position on the line, not the line itself.
        assertTrue("confidence ${assignment.confidence}", assignment.confidence > 0.6)
    }

    @Test
    fun `a striker that stopped in mid-board has no owner rather than a guess`() {
        assertEquals(ObjectOwner.UNKNOWN, StrikerOwnership.assign(striker(0.5, 0.5), params).owner)
        assertEquals(ObjectOwner.UNKNOWN, StrikerOwnership.assign(striker(0.62, 0.58), params).owner)
    }

    @Test
    fun `a striker tucked into a corner is not on the baseline`() {
        assertEquals(ObjectOwner.UNKNOWN, StrikerOwnership.assign(striker(0.02, 0.21), params).owner)
    }

    @Test
    fun `confidence falls towards the edge of the baseline band`() {
        val onLine = StrikerOwnership.assign(striker(0.5, 0.22), params).confidence
        val nearEdge = StrikerOwnership.assign(striker(0.5, 0.30), params).confidence

        assertTrue("on-line $onLine should beat near-edge $nearEdge", onLine > nearEdge)
    }

    @Test
    fun `only strikers get an owner`() {
        val coin = DetectedObject(
            id = 1,
            type = ObjectType.BLACK_COIN,
            center = BoardPoint(0.5, 0.84),
            radius = 0.024,
            detectionConfidence = 0.9,
            classificationConfidence = 0.9,
        )

        val applied = StrikerOwnership.apply(listOf(coin, striker(0.49, 0.84)), params)

        assertEquals(ObjectOwner.NONE, applied.first { it.type == ObjectType.BLACK_COIN }.owner)
        assertEquals(ObjectOwner.MINE, applied.first { it.type == ObjectType.STRIKER }.owner)
    }

    @Test
    fun `no striker means no owner`() {
        assertEquals(ObjectOwner.NONE, StrikerOwnership.assign(null, params).owner)
    }
}
