package com.robin.carromai.vision.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * The HUD puck icon: the game's own statement of which coins a player owns.
 *
 * Frames are drawn by hand here - a dark backdrop, a score, and a puck drawn in the band the layout
 * says to read - so the assertions are about the reader's rules, not about the camera. The two icon
 * designs match the real captures this project holds: a green/white puck beside the user's score and
 * a silver/red one beside the opponent's.
 */
class PuckIconTest {

    private val width = 300
    private val height = 650
    private val layout = ScreenLayout.derive(width, height, boardPlayableTop = 0.28)

    private val backdrop = intArrayOf(96, 30, 30)
    private val goldPlate = intArrayOf(232, 190, 74)
    private val scoreInk = intArrayOf(240, 236, 220)
    private val greenAccent = intArrayOf(46, 142, 60)
    private val redAccent = intArrayOf(170, 30, 35)
    private val silver = intArrayOf(205, 205, 210)

    private fun frame(fill: (Int, Int) -> IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocate(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val c = fill(x, y)
                val offset = (y * width + x) * 4
                buffer.put(offset, c[0].toByte())
                buffer.put(offset + 1, c[1].toByte())
                buffer.put(offset + 2, c[2].toByte())
                buffer.put(offset + 3, 0xFF.toByte())
            }
        }
        return buffer
    }

    /** A HUD frame: backdrop, both score digits, and one puck per supplied band. */
    private fun hud(pucks: List<Pair<ScreenRect, Pair<IntArray, IntArray>>>): ByteBuffer {
        // The score digit sits outside the puck band, so only the puck contributes ink and accent.
        val scoreLeft = ScreenRect(0.02, 0.15, 0.05, 0.21)
        val scoreRight = ScreenRect(0.95, 0.15, 0.98, 0.21)
        return frame { x, y ->
            val fx = x.toDouble() / width
            val fy = y.toDouble() / height
            val inScore = inside(scoreLeft, fx, fy) || inside(scoreRight, fx, fy)
            if (inScore) return@frame scoreInk
            for ((band, colours) in pucks) {
                val cx = band.centerX
                val cy = band.centerY
                val rx = 0.042
                val ry = rx * width / height
                val dx = (fx - cx) / rx
                val dy = (fy - cy) / ry
                if (dx * dx + dy * dy <= 1.0) {
                    // A vertical stripe of the puck's accent over its metallic body.
                    return@frame if (kotlin.math.abs(dx) <= 0.45) colours.second else colours.first
                }
            }
            backdrop
        }
    }

    private fun inside(rect: ScreenRect, fx: Double, fy: Double): Boolean =
        fx >= rect.left && fx <= rect.right && fy >= rect.top && fy <= rect.bottom

    private fun sample(buffer: ByteBuffer): ScreenSampler = RgbaScreenSampler(buffer, width, height)

    private fun read(buffer: ByteBuffer, slot: PlayerSlot): PuckIconReading =
        PuckIconReader.read(sample(buffer), layout.puckBand(slot))

    @Test
    fun `the green puck beside the user's score reads green`() {
        val buffer = hud(listOf(layout.leftPuckBand to (silver to greenAccent)))
        val reading = read(buffer, PlayerSlot.TOP_LEFT)
        assertEquals(PuckAccent.GREEN, reading.accent)
        assertTrue(reading.confidence >= 0.55)
    }

    @Test
    fun `the red puck beside the opponent's score reads red`() {
        val buffer = hud(listOf(layout.rightPuckBand to (silver to redAccent)))
        val reading = read(buffer, PlayerSlot.TOP_RIGHT)
        assertEquals(PuckAccent.RED, reading.accent)
        assertTrue(reading.confidence >= 0.55)
    }

    @Test
    fun `both icons are read independently from the same frame`() {
        val buffer = hud(
            listOf(
                layout.leftPuckBand to (silver to greenAccent),
                layout.rightPuckBand to (silver to redAccent),
            ),
        )
        val sampler = sample(buffer)
        assertEquals(PuckAccent.GREEN, PuckIconReader.read(sampler, layout.leftPuckBand).accent)
        assertEquals(PuckAccent.RED, PuckIconReader.read(sampler, layout.rightPuckBand).accent)
    }

    @Test
    fun `a band with no puck reads unknown, never the backdrop's colour`() {
        // The backdrop is a warm maroon; a loose "red" test would call every empty band red.
        val buffer = hud(emptyList())
        val reading = read(buffer, PlayerSlot.TOP_LEFT)
        assertEquals(PuckAccent.UNKNOWN, reading.accent)
        assertFalse(reading.readable)
        assertTrue(reading.evidence.isNotEmpty())
    }

    @Test
    fun `a gold highlight plate is not a puck colour`() {
        // The reference capture highlights one profile in gold; gold is not the red family.
        val buffer = frame { x, y ->
            val fx = x.toDouble() / width
            val fy = y.toDouble() / height
            if (inside(layout.leftPuckBand, fx, fy)) goldPlate else backdrop
        }
        val reading = read(buffer, PlayerSlot.TOP_LEFT)
        assertEquals(PuckAccent.UNKNOWN, reading.accent)
    }

    @Test
    fun `a two-tone puck with equal accents chooses neither`() {
        val buffer = hud(listOf(layout.leftPuckBand to (greenAccent to redAccent)))
        val reading = read(buffer, PlayerSlot.TOP_LEFT)
        assertEquals(PuckAccent.UNKNOWN, reading.accent)
    }

    @Test
    fun `the puck band is inside its own plate and mirrored for the right player`() {
        val left = layout.leftPuckBand
        val right = layout.rightPuckBand
        assertTrue("left band inside the left plate", left.left > layout.leftPlayerPlate.left && left.right < layout.leftPlayerPlate.right)
        assertTrue("right band inside the right plate", right.left > layout.rightPlayerPlate.left && right.right < layout.rightPlayerPlate.right)
        assertEquals(left.mirrored().left, right.left, 1e-9)
        assertEquals(left.mirrored().top, right.top, 1e-9)
        assertEquals(left.mirrored().bottom, right.bottom, 1e-9)
        // Lower half of the plate, where the score row is - not over the avatar.
        val plate = layout.leftPlayerPlate
        assertTrue("band ${left.describe()}", left.top > plate.top + plate.height * 0.5)
    }

    @Test
    fun `puck bands survive both measured layouts`() {
        // 588x1280 contains no puck in these tests, but the geometry must still be sane; the icon in
        // the supplied reference screenshot sits at ~0.166 of the screen height.
        val reference = ScreenLayout.derive(588, 1280, boardPlayableTop = 0.25)
        val band = reference.puckBand(PlayerSlot.TOP_LEFT)
        assertTrue("band ${band.describe()}", band.top < 0.166 && band.bottom > 0.166)
        assertTrue(band.left < 0.102 && band.right > 0.102)
    }

    @Test
    fun `a puck outside the band is not read`() {
        // An icon drawn where an older layout put it must not be attributed to the player.
        val misplaced = ScreenRect(0.30, 0.15, 0.36, 0.21)
        val buffer = hud(listOf(misplaced to (silver to greenAccent)))
        assertEquals(PuckAccent.UNKNOWN, read(buffer, PlayerSlot.TOP_LEFT).accent)
    }

    @Test
    fun `the accent predicates separate the artwork from the furniture`() {
        assertTrue(HudColour.isGreenAccent(greenAccent[0], greenAccent[1], greenAccent[2]))
        assertTrue(HudColour.isRedAccent(redAccent[0], redAccent[1], redAccent[2]))
        assertFalse("gold is not red", HudColour.isRedAccent(goldPlate[0], goldPlate[1], goldPlate[2]))
        assertFalse("the maroon backdrop is not red", HudColour.isRedAccent(backdrop[0], backdrop[1], backdrop[2]))
        assertFalse("wood is not green", HudColour.isGreenAccent(215, 180, 140))
        assertFalse("white is neither", HudColour.isGreenAccent(240, 240, 240) || HudColour.isRedAccent(240, 240, 240))
    }

    @Test
    fun `a lattice of green pixels still needs a puck body`() {
        // Green text or a green border with no metallic icon: no puck, no accent claimed.
        val buffer = frame { x, y ->
            val fx = x.toDouble() / width
            if (fx in 0.02..0.05) greenAccent else backdrop
        }
        assertEquals(PuckAccent.UNKNOWN, read(buffer, PlayerSlot.TOP_LEFT).accent)
    }
}
