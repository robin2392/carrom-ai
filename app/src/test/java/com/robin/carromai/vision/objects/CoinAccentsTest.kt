package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coin-group accents: the second, independent half of ownership.
 *
 * The board layer names the groups by brightness only. These tests draw two groups - one green/white,
 * one silver/red, as the real captures show - and check that each group's accent is measured from the
 * pixels rather than assumed from its brightness.
 */
class CoinAccentsTest {

    private val size = 512

    // BGR, the order the warp is read in.
    private val wood = intArrayOf(140, 180, 215)
    private val whiteBody = intArrayOf(235, 235, 235)
    private val greenStripe = intArrayOf(60, 140, 40)
    private val silverBody = intArrayOf(205, 205, 205)
    private val redPatch = intArrayOf(35, 30, 170)

    private fun frame(): ByteArray {
        val bgr = ByteArray(size * size * 3)
        for (i in 0 until size * size) {
            bgr[i * 3] = wood[0].toByte()
            bgr[i * 3 + 1] = wood[1].toByte()
            bgr[i * 3 + 2] = wood[2].toByte()
        }
        return bgr
    }

    private fun paintCoin(
        bgr: ByteArray,
        cx: Double,
        cy: Double,
        radius: Double,
        body: IntArray,
        accent: IntArray? = null,
    ) {
        for (y in (cy - radius).toInt()..(cy + radius).toInt()) {
            for (x in (cx - radius).toInt()..(cx + radius).toInt()) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > radius * radius) continue
                val colour = if (accent != null && kotlin.math.abs(dx) <= radius * 0.45) accent else body
                val offset = (y * size + x) * 3
                bgr[offset] = colour[0].toByte()
                bgr[offset + 1] = colour[1].toByte()
                bgr[offset + 2] = colour[2].toByte()
            }
        }
    }

    private fun coin(id: Int, type: ObjectType, x: Double, y: Double): DetectedObject = DetectedObject(
        id = id,
        type = type,
        center = BoardPoint(x, y),
        radius = 0.024,
        detectionConfidence = 0.95,
        classificationConfidence = 0.9,
    )

    @Test
    fun `the brighter group's green and the darker group's red are measured`() {
        val bgr = frame()
        paintCoin(bgr, 0.30 * size, 0.40 * size, 12.0, whiteBody, greenStripe)
        paintCoin(bgr, 0.42 * size, 0.40 * size, 12.0, whiteBody, greenStripe)
        paintCoin(bgr, 0.60 * size, 0.40 * size, 12.0, silverBody, redPatch)
        paintCoin(bgr, 0.72 * size, 0.40 * size, 12.0, silverBody, redPatch)
        val objects = listOf(
            coin(0, ObjectType.WHITE_COIN, 0.30, 0.40),
            coin(1, ObjectType.WHITE_COIN, 0.42, 0.40),
            coin(2, ObjectType.BLACK_COIN, 0.60, 0.40),
            coin(3, ObjectType.BLACK_COIN, 0.72, 0.40),
        )

        val accents = CoinAccentsReader.measure(size, size, bgr, objects)
        assertEquals(CoinAccent.GREEN, accents.brighter)
        assertEquals(CoinAccent.RED, accents.darker)
        assertTrue(accents.distinguishable)
        assertEquals(4, accents.coins)
    }

    @Test
    fun `a group with no accent colour is neutral, not guessed`() {
        val bgr = frame()
        paintCoin(bgr, 0.30 * size, 0.40 * size, 12.0, whiteBody)
        paintCoin(bgr, 0.60 * size, 0.40 * size, 12.0, silverBody)
        val objects = listOf(
            coin(0, ObjectType.WHITE_COIN, 0.30, 0.40),
            coin(1, ObjectType.BLACK_COIN, 0.60, 0.40),
        )

        val accents = CoinAccentsReader.measure(size, size, bgr, objects)
        assertEquals(CoinAccent.NEUTRAL, accents.brighter)
        assertEquals(CoinAccent.NEUTRAL, accents.darker)
        assertFalse(accents.distinguishable)
    }

    @Test
    fun `a board with only one group visible cannot establish two accents`() {
        val bgr = frame()
        paintCoin(bgr, 0.30 * size, 0.40 * size, 12.0, whiteBody, greenStripe)
        val accents = CoinAccentsReader.measure(size, size, bgr, listOf(coin(0, ObjectType.WHITE_COIN, 0.30, 0.40)))
        assertFalse(accents.distinguishable)
        assertEquals(CoinAccent.NEUTRAL, accents.brighter)
    }

    @Test
    fun `the queen and the striker contribute no accent`() {
        val bgr = frame()
        paintCoin(bgr, 0.30 * size, 0.40 * size, 12.0, whiteBody, greenStripe)
        paintCoin(bgr, 0.60 * size, 0.40 * size, 12.0, silverBody, redPatch)
        val objects = listOf(
            coin(0, ObjectType.WHITE_COIN, 0.30, 0.40),
            coin(1, ObjectType.BLACK_COIN, 0.60, 0.40),
            DetectedObject(
                id = 2,
                type = ObjectType.QUEEN,
                center = BoardPoint(0.5, 0.5),
                radius = 0.024,
                detectionConfidence = 0.9,
                classificationConfidence = 0.9,
            ),
        )
        val accents = CoinAccentsReader.measure(size, size, bgr, objects)
        assertEquals(2, accents.coins)
    }

    @Test
    fun `a short buffer is refused rather than read out of bounds`() {
        val accents = CoinAccentsReader.measure(
            size,
            size,
            ByteArray(16),
            listOf(coin(0, ObjectType.WHITE_COIN, 0.3, 0.3), coin(1, ObjectType.BLACK_COIN, 0.6, 0.3)),
        )
        assertEquals(CoinAccents.NONE, accents)
    }
}
