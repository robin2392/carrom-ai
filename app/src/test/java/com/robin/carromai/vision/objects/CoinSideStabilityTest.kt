package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The temporal half of the side-flapping fix.
 *
 * The first live session measured the same blue-grey coins as `white` in one frame and `black` in the
 * next (`live04` white=10 black=1, `live08` white=4 black=4). A classification may now be held across
 * frames, and a flip needs more than one frame of disagreement.
 */
class CoinSideStabilityTest {

    private val params = ObjectParams()
    private val filter = ObjectStability(params)

    private fun coin(type: ObjectType, x: Double = 0.4, y: Double = 0.4, radius: Double = 0.024) =
        DetectedObject(
            id = 0,
            type = type,
            center = BoardPoint(x, y),
            radius = radius,
            detectionConfidence = 0.9,
            classificationConfidence = 0.8,
        )

    @Test
    fun `one disagreeing frame does not relabel a coin`() {
        filter.update(listOf(coin(ObjectType.WHITE_COIN)))

        val held = filter.update(listOf(coin(ObjectType.BLACK_COIN)))

        assertEquals(ObjectType.WHITE_COIN, held.first().type)
        assertEquals(1, held.first().typeVotes)
    }

    @Test
    fun `a flapping classification never flips`() {
        filter.update(listOf(coin(ObjectType.WHITE_COIN)))

        val second = filter.update(listOf(coin(ObjectType.BLACK_COIN)))
        val third = filter.update(listOf(coin(ObjectType.WHITE_COIN)))
        val fourth = filter.update(listOf(coin(ObjectType.BLACK_COIN)))

        assertEquals(ObjectType.WHITE_COIN, second.first().type)
        assertEquals(ObjectType.WHITE_COIN, third.first().type)
        assertEquals(ObjectType.WHITE_COIN, fourth.first().type)
    }

    @Test
    fun `a persistent change is adopted`() {
        filter.update(listOf(coin(ObjectType.WHITE_COIN)))
        filter.update(listOf(coin(ObjectType.BLACK_COIN)))

        val adopted = filter.update(listOf(coin(ObjectType.BLACK_COIN)))

        assertEquals(ObjectType.BLACK_COIN, adopted.first().type)
        assertEquals(0, adopted.first().typeVotes)
    }

    @Test
    fun `gaining a type from unknown needs no hysteresis`() {
        filter.update(listOf(coin(ObjectType.UNKNOWN)))

        val named = filter.update(listOf(coin(ObjectType.BLACK_COIN)))

        assertEquals(ObjectType.BLACK_COIN, named.first().type)
    }

    @Test
    fun `the held type keeps its own confidence`() {
        filter.update(listOf(coin(ObjectType.WHITE_COIN)))

        val held = filter.update(listOf(coin(ObjectType.BLACK_COIN)))

        assertEquals(0.8, held.first().classificationConfidence, 1e-9)
    }

    @Test
    fun `the coin sides are blended instead of being re-seeded`() {
        filter.update(emptyList(), PieceClassifier.CoinReference.fromLuminance(white = 220.0, black = 90.0))
        filter.update(emptyList(), PieceClassifier.CoinReference.fromLuminance(white = 200.0, black = 80.0))

        val reference = filter.coinReference()
        assertTrue(reference != null)
        // keep = 0.6, so the held value moves a fifth of the way, not all of it.
        assertEquals(212.0, reference!!.whiteLuminance, 0.5)
        assertEquals(86.0, reference.blackLuminance, 0.5)
    }

    @Test
    fun `a moving coin keeps its side`() {
        val moved = filter.update(listOf(coin(ObjectType.WHITE_COIN, 0.40, 0.40)))
        assertEquals(ObjectType.WHITE_COIN, moved.first().type)

        val afterShot = filter.update(listOf(coin(ObjectType.BLACK_COIN, 0.43, 0.42)))

        assertEquals(ObjectType.WHITE_COIN, afterShot.first().type)
    }
}
