package com.robin.carromai.vision.objects

import com.robin.carromai.vision.screen.CoinDescription
import com.robin.carromai.vision.screen.PlayerCoinProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The measured colour palette: the real visual mechanism behind a typed coin description.
 *
 * Every pixel is assigned to exactly one family, so the shares always sum to 1 and a striped coin's
 * design survives the measurement. Lighting is a brightness change, not a hue change, which is why the
 * family rules are channel relations rather than fixed colours.
 */
class CoinPaletteTest {

    private fun paint(
        width: Int = 64,
        height: Int = 64,
        step: Int = 2,
        colour: (Int, Int) -> IntArray,
    ): ByteArray {
        val bytes = ByteArray(width * height * 3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (b, g, r) = colour(x, y)
                val offset = (y * width + x) * 3
                bytes[offset] = b.toByte()
                bytes[offset + 1] = g.toByte()
                bytes[offset + 2] = r.toByte()
            }
        }
        return bytes
    }

    @Test
    fun `a near-white pixel is white, a mid grey is grey, a dark pixel is black`() {
        assertEquals(CoinColour.WHITE, CoinPaletteReader.familyOf(225, 225, 225))
        assertEquals(CoinColour.WHITE, CoinPaletteReader.familyOf(190, 200, 205))
        assertEquals(CoinColour.GREY, CoinPaletteReader.familyOf(135, 135, 135))
        assertEquals(CoinColour.BLACK, CoinPaletteReader.familyOf(30, 30, 30))
    }

    @Test
    fun `the game's violet coin is purple, not red and not blue`() {
        assertEquals(CoinColour.PURPLE, CoinPaletteReader.familyOf(166, 53, 96))
        assertEquals(CoinColour.BLUE, CoinPaletteReader.familyOf(200, 80, 45))
        assertEquals(CoinColour.GREEN, CoinPaletteReader.familyOf(60, 180, 70))
        assertEquals(CoinColour.RED, CoinPaletteReader.familyOf(45, 45, 205))
        assertEquals(CoinColour.YELLOW, CoinPaletteReader.familyOf(70, 210, 225))
        assertEquals(CoinColour.ORANGE, CoinPaletteReader.familyOf(40, 135, 230))
    }

    @Test
    fun `a striped disc's palette keeps both halves`() {
        // Left half white, right half green: the mean colour would be a pale green, the palette is not.
        val bytes = paint { x, _ -> if (x < 32) intArrayOf(230, 230, 230) else intArrayOf(60, 180, 70) }
        val palette = CoinPaletteReader.measure(64, 64, bytes, 0.5, 0.5, 0.40)

        assertTrue(palette.measured)
        assertEquals(0.5, palette.share(CoinColour.WHITE), 0.08)
        assertEquals(0.5, palette.share(CoinColour.GREEN), 0.08)
        assertTrue(palette.describe(), palette.describe().contains("white"))
        assertTrue(palette.describe(), palette.describe().contains("green"))
    }

    @Test
    fun `the shares of a measured palette sum to one`() {
        val bytes = paint { _, y -> if (y < 40) intArrayOf(225, 225, 225) else intArrayOf(50, 50, 50) }
        val palette = CoinPaletteReader.measure(64, 64, bytes, 0.5, 0.5, 0.40)

        val total = CoinColour.entries.sumOf { palette.share(it) }
        assertEquals(1.0, total, 1e-9)
    }

    @Test
    fun `a disc outside the frame measures nothing rather than guessing`() {
        val bytes = paint { _, _ -> intArrayOf(225, 225, 225) }
        val palette = CoinPaletteReader.measure(64, 64, bytes, 3.0, 3.0, 0.02)

        assertFalse(palette.measured)
        assertEquals("no colour measured", palette.describe())
    }

    @Test
    fun `the same description matches a shaded coin and a lit one`() {
        val profile = PlayerCoinProfile(myDescription = "white")
        val lit = CoinPalette(
            fractions = mapOf(CoinColour.WHITE to 0.80, CoinColour.GREY to 0.20),
            samples = 100,
        )
        val shaded = CoinPalette(
            fractions = mapOf(CoinColour.GREY to 0.82, CoinColour.WHITE to 0.18),
            samples = 100,
        )

        assertEquals(DiscOwner.MINE, profile.classify(lit).owner)
        assertEquals(DiscOwner.MINE, profile.classify(shaded).owner)
    }

    @Test
    fun `a shade shift does not change a hue family`() {
        // Violet at 70 % brightness is still violet; only a genuinely dark pixel becomes black.
        assertEquals(CoinColour.PURPLE, CoinPaletteReader.familyOf(116, 37, 67))
    }

    @Test
    fun `a palette round-trips through its encoded form`() {
        val original = CoinPalette(
            fractions = CoinColour.entries.mapIndexed { index, colour -> colour to index / 20.0 }.toMap(),
            samples = 12,
        )
        val decoded = CoinPalette.decode(original.encode(), samples = 12)

        CoinColour.entries.forEach { colour ->
            assertEquals(original.share(colour), decoded.share(colour), 1e-9)
        }
    }

    @Test
    fun `a board marking description is not a player colour`() {
        // The eight painted corner discs are amber; no player description in these tests names it.
        val amber = CoinPalette(
            fractions = mapOf(CoinColour.ORANGE to 0.62, CoinColour.YELLOW to 0.24, CoinColour.GREY to 0.14),
            samples = 100,
        )
        val profile = PlayerCoinProfile(myDescription = "white and green", opponentDescription = "violet")

        assertEquals(DiscOwner.UNKNOWN, profile.classify(amber).owner)
        assertTrue(CoinDescription.parse("amber").colours == setOf(CoinColour.ORANGE))
    }
}
