package com.robin.carromai.vision.objects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The classifier must not depend on a palette.
 *
 * Two kinds of variation are covered here:
 * - **strikers**, which Carrom Pool sells as whole equipment sets (dark metallic, blue-and-gold, red,
 *   multicoloured, ...), so no fixed striker colour exists;
 * - **pucks**, which come in white, black, striped green-and-white, purple, orange, cyan and more.
 *
 * The mean colours below are stylised stand-ins for those skins, documented as such: they are not
 * claims that a specific skin measures exactly this, they are the plausible extremes the rules must
 * survive (a very dark striker, a saturated red striker, a striped mid-brightness puck).
 */
class SkinVariationTest {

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

    private val palePuck = { index: Int, x: Double -> piece(index, 215.0, 228.0, 220.0, x = x) }
    private val violetPuck = { index: Int, x: Double -> piece(index, 150.0, 60.0, 140.0, x = x) }

    /** Striker skins at the extremes of the equipment catalogue. */
    private val strikerSkins = listOf(
        "astro (dark metallic)" to Triple(45.0, 50.0, 58.0),
        "aura (black with a red flower)" to Triple(38.0, 40.0, 44.0),
        "helm (blue and gold)" to Triple(180.0, 130.0, 45.0),
        "blood (red)" to Triple(40.0, 45.0, 190.0),
        "sapphire (blue)" to Triple(190.0, 110.0, 40.0),
        "zuse (multicoloured)" to Triple(90.0, 170.0, 120.0),
    )

    @Test
    fun `every striker skin is a striker and never a coin`() {
        for ((name, colour) in strikerSkins) {
            val samples = listOf(
                palePuck(0, 0.2), violetPuck(1, 0.4), palePuck(2, 0.6), violetPuck(3, 0.8),
                piece(4, colour.first, colour.second, colour.third, radius = 0.033),
            )

            val striker = PieceClassifier.classify(samples, params).first { it.sample.index == 4 }

            assertEquals("$name should be a striker", ObjectType.STRIKER, striker.type)
        }
    }

    @Test
    fun `a red striker is never mistaken for the queen`() {
        val samples = listOf(
            palePuck(0, 0.2), violetPuck(1, 0.4), palePuck(2, 0.6),
            piece(3, 40.0, 45.0, 190.0, radius = 0.033),
        )

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(ObjectType.STRIKER, classified.first { it.sample.index == 3 }.type)
        assertTrue(classified.none { it.type == ObjectType.QUEEN })
    }

    @Test
    fun `a dark striker is not absorbed into the dark coin side`() {
        val samples = listOf(
            palePuck(0, 0.2), violetPuck(1, 0.4), palePuck(2, 0.6), violetPuck(3, 0.8),
            piece(4, 20.0, 22.0, 26.0, radius = 0.033),
        )

        val striker = PieceClassifier.classify(samples, params).first { it.sample.index == 4 }

        assertEquals(ObjectType.STRIKER, striker.type)
    }

    @Test
    fun `striped green-and-white pucks are one side against purple ones`() {
        // A striped disc samples as the average of its stripes: mid brightness, clearly green.
        val striped = { index: Int, x: Double -> piece(index, 175.0, 205.0, 190.0, x = x) }
        val samples = listOf(striped(0, 0.2), striped(1, 0.6), violetPuck(2, 0.3), violetPuck(3, 0.7))

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(2, classified.count { it.type == ObjectType.WHITE_COIN })
        assertEquals(2, classified.count { it.type == ObjectType.BLACK_COIN })
        assertEquals(0, classified.count { it.type == ObjectType.UNKNOWN })
    }

    @Test
    fun `orange and cyan pucks both keep a side`() {
        val orange = { index: Int, x: Double -> piece(index, 0.0, 140.0, 240.0, x = x) }
        val cyan = { index: Int, x: Double -> piece(index, 200.0, 190.0, 40.0, x = x) }
        val samples = listOf(orange(0, 0.2), orange(1, 0.6), cyan(2, 0.3), cyan(3, 0.7))

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(0, classified.count { it.type == ObjectType.UNKNOWN })
        assertEquals(
            classified.first { it.sample.index == 0 }.type,
            classified.first { it.sample.index == 1 }.type,
        )
        assertNotEquals(
            classified.first { it.sample.index == 0 }.type,
            classified.first { it.sample.index == 2 }.type,
        )
    }

    @Test
    fun `a full orange side is not the queen`() {
        val orange = (0..8).map { piece(it, 0.0, 140.0, 240.0, x = 0.2 + it * 0.06) }
        val cyan = (9..17).map { piece(it, 200.0, 190.0, 40.0, x = 0.2 + (it - 9) * 0.06, y = 0.6) }

        val classified = PieceClassifier.classify(orange + cyan, params)

        assertTrue(classified.none { it.type == ObjectType.QUEEN })
    }

    @Test
    fun `a black puck skin against a white one still yields two sides`() {
        val black = { index: Int, x: Double -> piece(index, 28.0, 26.0, 25.0, x = x) }
        val white = { index: Int, x: Double -> piece(index, 235.0, 238.0, 232.0, x = x) }
        val samples = listOf(black(0, 0.2), black(1, 0.6), white(2, 0.3), white(3, 0.7))

        val classified = PieceClassifier.classify(samples, params)

        assertEquals(ObjectType.WHITE_COIN, classified.first { it.sample.index == 2 }.type)
        assertEquals(ObjectType.BLACK_COIN, classified.first { it.sample.index == 0 }.type)
    }
}
