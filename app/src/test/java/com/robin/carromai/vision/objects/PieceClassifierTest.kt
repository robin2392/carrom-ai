package com.robin.carromai.vision.objects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Naming the discs: which side a coin plays for, which one is the queen, which one is the striker.
 *
 * The colours are the ones measured from Carrom Pool on the device (violet coins against
 * white-with-green-striped coins, a crimson queen, a gold striker), not the classic black/white board,
 * because that is what the target game actually draws and because the classifier must not depend on
 * either palette.
 */
class PieceClassifierTest {

    private val params = ObjectParams()

    private fun piece(
        index: Int,
        b: Double,
        g: Double,
        r: Double,
        radius: Double = 0.024,
        x: Double = 0.5,
        y: Double = 0.5,
    ) = PieceSample(
        index = index,
        centerX = x,
        centerY = y,
        radius = radius,
        meanB = b,
        meanG = g,
        meanR = r,
        fillRatio = 0.95,
    )

    private val violet = { index: Int, x: Double -> piece(index, 145.0, 65.0, 135.0, x = x) }
    private val pale = { index: Int, x: Double -> piece(index, 215.0, 235.0, 225.0, x = x) }
    private val crimson = { index: Int, x: Double -> piece(index, 50.0, 45.0, 190.0, x = x) }
    private val gold = { index: Int, x: Double -> piece(index, 30.0, 180.0, 230.0, radius = 0.033, x = x) }

    @Test
    fun `the brighter coin side is white and the darker is black`() {
        val samples = listOf(
            pale(0, 0.2), pale(1, 0.4), pale(2, 0.6),
            violet(3, 0.3), violet(4, 0.5), violet(5, 0.7),
        )

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(3, classified.count { it.type == ObjectType.WHITE_COIN })
        assertEquals(3, classified.count { it.type == ObjectType.BLACK_COIN })
        // The pale discs are the white side whichever way round the palette is.
        assertEquals(ObjectType.WHITE_COIN, classified.first { it.sample.index == 0 }.type)
        assertEquals(ObjectType.BLACK_COIN, classified.first { it.sample.index == 3 }.type)
        classified.filter { it.type.isCoin }.forEach {
            assertTrue("confidence ${it.confidence}", it.confidence > 0.7)
        }
    }

    @Test
    fun `the queen is the crimson disc and never the gold striker`() {
        val samples = listOf(
            pale(0, 0.2), pale(1, 0.8), violet(2, 0.3), violet(3, 0.7),
            crimson(4, 0.5),
            gold(5, 0.5),
        )

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(ObjectType.QUEEN, classified.first { it.sample.index == 4 }.type)
        assertEquals(ObjectType.STRIKER, classified.first { it.sample.index == 5 }.type)
        assertNotNull(classified.firstOrNull { it.type == ObjectType.QUEEN })
    }

    @Test
    fun `a larger gold disc is a striker with high confidence`() {
        val samples = listOf(pale(0, 0.2), violet(1, 0.4), pale(2, 0.6), gold(3, 0.5))

        val striker = PieceClassifier.classify(samples, params).first { it.sample.index == 3 }

        assertEquals(ObjectType.STRIKER, striker.type)
        // Size and colour both back it; only a coin the striker happens to share a colour with, or a
        // barely-larger one, drops below this.
        assertTrue("confidence ${striker.confidence}", striker.confidence >= 0.7)
    }

    @Test
    fun `size alone makes a striker but with lower confidence than size and colour`() {
        val coins = listOf(pale(0, 0.2), violet(1, 0.4), pale(2, 0.6))
        val colourless = piece(3, 220.0, 232.0, 228.0, radius = 0.033)

        val withColour = PieceClassifier.classify(coins + gold(3, 0.5), params).first { it.sample.index == 3 }
        val sizeOnly = PieceClassifier.classify(coins + colourless, params).first { it.sample.index == 3 }

        assertEquals(ObjectType.STRIKER, sizeOnly.type)
        assertTrue(
            "size-only ${sizeOnly.confidence} should be below colour-backed ${withColour.confidence}",
            sizeOnly.confidence < withColour.confidence,
        )
        assertTrue("size-only confidence ${sizeOnly.confidence}", sizeOnly.confidence < 0.75)
    }

    @Test
    fun `equally sized coins produce no striker`() {
        val samples = listOf(pale(0, 0.2), violet(1, 0.4), pale(2, 0.6), violet(3, 0.8))

        val classified = PieceClassifier.classify(samples, params)

        assertTrue(classified.none { it.type == ObjectType.STRIKER })
    }

    @Test
    fun `a single coin without a reference is unknown rather than guessed`() {
        val classified = PieceClassifier.classify(listOf(pale(0, 0.5)), params)

        assertEquals(1, classified.size)
        assertEquals(ObjectType.UNKNOWN, classified.first().type)
        assertTrue(classified.first().confidence <= 0.5)
    }

    @Test
    fun `a single coin is named from the sides seen in previous frames`() {
        val reference = PieceClassifier.CoinReference(
            whiteBgr = Triple(215.0, 235.0, 225.0),
            blackBgr = Triple(145.0, 65.0, 135.0),
        )

        val classified = PieceClassifier.classify(listOf(violet(0, 0.5)), params, reference)

        assertEquals(ObjectType.BLACK_COIN, classified.first().type)
    }

    @Test
    fun `no queen when nothing is red`() {
        val samples = listOf(pale(0, 0.2), violet(1, 0.4), pale(2, 0.6), violet(3, 0.8))

        val analysis = PieceClassifier.analyse(samples, params)

        assertTrue(analysis.pieces.none { it.type == ObjectType.QUEEN })
    }

    @Test
    fun `the board's painted discs are uncertain objects and never coins`() {
        // The game paints eight amber discs on the board. Their brightness sits between the two coin
        // sides, and their colour matches neither, so they must stay out of both coin counts.
        val amber = { index: Int, x: Double -> piece(index, 8.0, 117.0, 222.0, x = x) }
        val samples = listOf(
            pale(0, 0.2), pale(1, 0.4), violet(2, 0.6), violet(3, 0.8),
            amber(4, 0.1), amber(5, 0.3), amber(6, 0.7), amber(7, 0.9),
        )

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(2, classified.count { it.type == ObjectType.WHITE_COIN })
        assertEquals(2, classified.count { it.type == ObjectType.BLACK_COIN })
        assertEquals(4, classified.count { it.type == ObjectType.UNKNOWN })
        assertTrue(classified.filter { it.sample.index >= 4 }.all { it.type == ObjectType.UNKNOWN })
    }

    @Test
    fun `the reference from a rich frame names a later sparse frame`() {
        val rich = listOf(pale(0, 0.2), pale(1, 0.8), violet(2, 0.3), violet(3, 0.7))

        val first = PieceClassifier.analyse(rich, params)
        assertNotNull(first.reference)

        val sparse = PieceClassifier.analyse(listOf(pale(0, 0.5)), params, first.reference)
        assertEquals(ObjectType.WHITE_COIN, sparse.pieces.first().type)
    }

    @Test
    fun `an empty frame has no pieces and no reference`() {
        val analysis = PieceClassifier.analyse(emptyList(), params)

        assertTrue(analysis.pieces.isEmpty())
        assertNull(analysis.reference)
    }
}
