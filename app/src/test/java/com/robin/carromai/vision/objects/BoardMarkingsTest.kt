package com.robin.carromai.vision.objects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Board furniture - the game's painted corner discs - must never be counted as coins.
 *
 * The positions and the colour below are the ones **measured from the first live session's
 * screenshots** (`app/build/report/m4-live/raw/10.png`, the frame with two coins left): eight amber
 * discs reported as `black`, all at |dx|, |dy| >= 0.14 from the board centre.
 */
class BoardMarkingsTest {

    private val params = ObjectParams()

    private fun disc(index: Int, x: Double, y: Double, b: Double, g: Double, r: Double) = PieceSample(
        index = index,
        centerX = x,
        centerY = y,
        radius = 0.024,
        meanB = b,
        meanG = g,
        meanR = r,
        fillRatio = 0.95,
    )

    /** The eight decorations, at the positions the detector actually reported on the device. */
    private fun measuredDecorations(startIndex: Int = 0): List<PieceSample> {
        val positions = listOf(
            0.23 to 0.15,
            0.78 to 0.16,
            0.16 to 0.22,
            0.85 to 0.22,
            0.16 to 0.76,
            0.84 to 0.77,
            0.22 to 0.84,
            0.77 to 0.84,
        )
        return positions.mapIndexed { offset, (x, y) ->
            // Amber as sampled from the live frame: strongly red, mid green, almost no blue.
            disc(startIndex + offset, x, y, 8.0, 117.0, 222.0)
        }
    }

    @Test
    fun `the eight measured board decorations are identified as printing`() {
        val result = BoardMarkings.find(measuredDecorations(), params)

        assertEquals(8, result.found)
        assertEquals((0..7).toSet(), result.indices)
        assertTrue("prototype ${result.prototype}", result.prototype != null)
    }

    @Test
    fun `two leftover coins are kept while the eight decorations are rejected`() {
        val coins = listOf(
            disc(8, 0.40, 0.35, 215.0, 228.0, 220.0),
            disc(9, 0.78, 0.66, 120.0, 95.0, 70.0),
        )

        val result = BoardMarkings.find(measuredDecorations() + coins, params)

        assertEquals(8, result.found)
        assertFalse("a real coin was called printing", result.indices.contains(8) || result.indices.contains(9))
    }

    @Test
    fun `the opening coin flower is never furniture`() {
        // Every disc of the opening arrangement sits inside |dx| < 0.14 of the centre on both axes.
        val flower = listOf(
            disc(0, 0.50, 0.38, 215.0, 228.0, 220.0),
            disc(1, 0.44, 0.42, 120.0, 95.0, 70.0),
            disc(2, 0.56, 0.42, 215.0, 228.0, 220.0),
            disc(3, 0.50, 0.46, 120.0, 95.0, 70.0),
            disc(4, 0.44, 0.50, 215.0, 228.0, 220.0),
            disc(5, 0.56, 0.50, 120.0, 95.0, 70.0),
            disc(6, 0.50, 0.54, 215.0, 228.0, 220.0),
            disc(7, 0.50, 0.62, 120.0, 95.0, 70.0),
        )

        val result = BoardMarkings.find(flower, params)

        assertEquals(0, result.found)
    }

    @Test
    fun `three corner discs of one colour are not enough to be printing`() {
        val few = listOf(
            disc(0, 0.20, 0.20, 8.0, 117.0, 222.0),
            disc(1, 0.80, 0.20, 8.0, 117.0, 222.0),
            disc(2, 0.20, 0.80, 8.0, 117.0, 222.0),
        )

        assertEquals(0, BoardMarkings.find(few, params).found)
    }

    @Test
    fun `four similar corner discs at asymmetric positions are not printing`() {
        val asymmetric = listOf(
            disc(0, 0.18, 0.17, 8.0, 117.0, 222.0),
            disc(1, 0.83, 0.19, 8.0, 117.0, 222.0),
            disc(2, 0.21, 0.79, 8.0, 117.0, 222.0),
            disc(3, 0.86, 0.23, 8.0, 117.0, 222.0),
        )

        assertEquals(0, BoardMarkings.find(asymmetric, params).found)
    }

    @Test
    fun `furniture of a different colour than the coins is still recognised`() {
        // The rule is "repeated, symmetric, in the corner band", not "amber": a future board palette
        // must not need a code change.
        val teal = measuredDecorations().map { it.copy(meanB = 190.0, meanG = 150.0, meanR = 60.0) }

        assertEquals(8, BoardMarkings.find(teal, params).found)
    }
}
