package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The temporal filter for objects: a detection becomes trustworthy by being repeated, and nothing is
 * ever reported from an older frame than the one being described.
 */
class ObjectStabilityTest {

    private val params = ObjectParams()
    private val filter = ObjectStability(params)

    private fun coin(x: Double, y: Double, id: Int = 0, radius: Double = 0.024) = DetectedObject(
        id = id,
        type = ObjectType.WHITE_COIN,
        center = BoardPoint(x, y),
        radius = radius,
        detectionConfidence = 0.9,
        classificationConfidence = 0.9,
    )

    @Test
    fun `an object seen once is tentative and twice is confirmed`() {
        val first = filter.update(listOf(coin(0.5, 0.5)))
        assertEquals(TrackState.TENTATIVE, first.first().track)
        assertEquals(1, first.first().hits)

        val second = filter.update(listOf(coin(0.5, 0.5)))
        assertEquals(TrackState.CONFIRMED, second.first().track)
        assertEquals(2, second.first().hits)
    }

    @Test
    fun `a coin that moves a little is the same object`() {
        filter.update(listOf(coin(0.5, 0.5, id = 7)))

        val moved = filter.update(listOf(coin(0.52, 0.51)))

        assertEquals(1, moved.size)
        assertEquals(TrackState.CONFIRMED, moved.first().track)
        assertEquals(7, moved.first().id)
    }

    @Test
    fun `a coin that jumped is a new object`() {
        filter.update(listOf(coin(0.5, 0.5, id = 7)))

        val jumped = filter.update(listOf(coin(0.7, 0.5)))

        assertEquals(TrackState.TENTATIVE, jumped.first().track)
        assertEquals(1, jumped.first().hits)
    }

    @Test
    fun `a coin missing from this frame is not reported`() {
        filter.update(listOf(coin(0.4, 0.5, id = 1), coin(0.6, 0.5, id = 2)))

        val current = filter.update(listOf(coin(0.4, 0.5)))

        assertEquals(1, current.size)
        assertEquals(1, current.first().id)
        // The vanished coin is not remembered as a stale position.
        assertTrue(current.none { it.center.x > 0.5 })
    }

    @Test
    fun `an object entering the board is tentative while the old one stays confirmed`() {
        filter.update(listOf(coin(0.3, 0.3, id = 1)))

        val current = filter.update(listOf(coin(0.3, 0.3), coin(0.7, 0.7)))

        assertEquals(2, current.size)
        assertEquals(TrackState.CONFIRMED, current.first { it.center.x < 0.5 }.track)
        assertEquals(TrackState.TENTATIVE, current.first { it.center.x > 0.5 }.track)
    }

    @Test
    fun `one previous object is never matched twice`() {
        filter.update(listOf(coin(0.5, 0.5)))

        val current = filter.update(listOf(coin(0.51, 0.5), coin(0.49, 0.5)))

        assertEquals(2, current.size)
        assertEquals(1, current.count { it.track == TrackState.CONFIRMED })
    }

    @Test
    fun `a new board state after a shot starts tentative`() {
        filter.update(listOf(coin(0.5, 0.5)))
        filter.update(listOf(coin(0.5, 0.5)))
        filter.reset()

        val after = filter.update(listOf(coin(0.5, 0.5)))

        assertEquals(TrackState.TENTATIVE, after.first().track)
        assertEquals(1, after.first().hits)
    }

    @Test
    fun `the coin sides survive a frame that cannot rebuild them`() {
        filter.update(
            emptyList(),
            PieceClassifier.CoinReference.fromLuminance(white = 220.0, black = 90.0),
        )

        filter.update(emptyList(), null)

        val reference = filter.coinReference()
        assertTrue(reference != null && reference.whiteLuminance == 220.0)
    }
}
