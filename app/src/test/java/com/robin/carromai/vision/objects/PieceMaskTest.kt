package com.robin.carromai.vision.objects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The piece mask, against images drawn by the test.
 *
 * The point of these tests is the decision that made the real-game mask work: pieces are separated
 * from the board by **hue**, not by brightness, so the game's vignetting, grain and aiming overlay -
 * all of which change brightness - cannot turn the board into "pieces".
 */
class PieceMaskTest {

    private val params = ObjectParams()
    private val size = 128

    private class Scene(val size: Int, val wood: Triple<Int, Int, Int> = Triple(115, 150, 206)) {
        val bgr = ByteArray(size * size * 3) { index ->
            when (index % 3) {
                0 -> wood.first.toByte()
                1 -> wood.second.toByte()
                else -> wood.third.toByte()
            }
        }

        fun disc(cx: Int, cy: Int, radius: Int, b: Int, g: Int, r: Int) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy > radius * radius) continue
                    val offset = (y * size + x) * 3
                    bgr[offset] = b.toByte()
                    bgr[offset + 1] = g.toByte()
                    bgr[offset + 2] = r.toByte()
                }
            }
        }

        /** A ring of colour between two radii, drawn around a point. */
        fun ring(cx: Int, cy: Int, inner: Int, outer: Int, b: Int, g: Int, r: Int) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val dx = x - cx
                    val dy = y - cy
                    val distanceSquared = dx * dx + dy * dy
                    if (distanceSquared < inner * inner || distanceSquared > outer * outer) continue
                    val offset = (y * size + x) * 3
                    bgr[offset] = b.toByte()
                    bgr[offset + 1] = g.toByte()
                    bgr[offset + 2] = r.toByte()
                }
            }
        }

        /** A printed frame enclosing the whole board, [inset] pixels from the edge. */
        fun frame(inset: Int, thickness: Int, b: Int, g: Int, r: Int) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val edge = minOf(x, y, size - 1 - x, size - 1 - y)
                    if (edge < inset || edge >= inset + thickness) continue
                    val offset = (y * size + x) * 3
                    bgr[offset] = b.toByte()
                    bgr[offset + 1] = g.toByte()
                    bgr[offset + 2] = r.toByte()
                }
            }
        }

        fun line(y: Int, thickness: Int, b: Int, g: Int, r: Int) {
            for (row in y until (y + thickness).coerceAtMost(size)) {
                for (x in 0 until size) {
                    val offset = (row * size + x) * 3
                    bgr[offset] = b.toByte()
                    bgr[offset + 1] = g.toByte()
                    bgr[offset + 2] = r.toByte()
                }
            }
        }

        fun mask(): ByteArray = PieceMask.build(size, size, bgr, ObjectParams()).mask

        fun isSet(mask: ByteArray, x: Int, y: Int): Boolean = mask[y * size + x].toInt() != 0
    }

    @Test
    fun `the board's own colour is the background`() {
        val scene = Scene(size)

        val background = PieceMask.background(scene.bgr, size * size)

        assertEquals(115, background[0])
        assertEquals(150, background[1])
        assertEquals(206, background[2])
    }

    @Test
    fun `a violet coin is a piece and the wood around it is not`() {
        val scene = Scene(size)
        scene.disc(40, 40, 8, 166, 53, 96)

        val mask = scene.mask()

        assertTrue(scene.isSet(mask, 40, 40))
        assertFalse(scene.isSet(mask, 100, 100))
    }

    @Test
    fun `a black coin is found even though it has no hue`() {
        val scene = Scene(size)
        scene.disc(64, 64, 8, 12, 12, 12)

        assertTrue(scene.isSet(scene.mask(), 64, 64))
    }

    @Test
    fun `a white coin is found on the wood`() {
        val scene = Scene(size)
        scene.disc(64, 64, 8, 240, 242, 238)

        assertTrue(scene.isSet(scene.mask(), 64, 64))
    }

    @Test
    fun `a thin printed line is removed by the opening`() {
        val scene = Scene(size)
        scene.line(60, thickness = 2, b = 25, g = 40, r = 107)

        val mask = scene.mask()

        assertFalse(scene.isSet(mask, 64, 60))
        assertFalse(scene.isSet(mask, 10, 61))
    }

    @Test
    fun `darkening the whole board does not change the mask`() {
        // The aiming overlay and the vignetting are multiplicative: same hue, less brightness.
        val plain = Scene(size)
        plain.disc(40, 40, 8, 166, 53, 96)

        val shaded = Scene(size)
        shaded.disc(40, 40, 8, 100, 32, 58)

        val first = plain.mask()
        val second = shaded.mask()

        for (y in 0 until size) {
            for (x in 0 until size) {
                assertEquals(
                    "mask differs at ($x,$y)",
                    plain.isSet(first, x, y),
                    shaded.isSet(second, x, y),
                )
            }
        }
    }

    @Test
    fun `board decorations are masked as discs and left to the radius filter`() {
        // The game paints eight amber discs on the board; they are genuine discs, so the mask keeps
        // them and the size filter downstream is what refuses them.
        val scene = Scene(size)
        scene.disc(30, 30, 5, 3, 111, 210)

        assertTrue(scene.isSet(scene.mask(), 30, 30))
    }

    // --- Sealing: one disc's own low-contrast artwork must not become several "coins" ------------

    @Test
    fun `a coin whose rim reads as wood is still one solid disc`() {
        // The reported frame's failure: a pale coin's shaded rim is close enough in hue to the lit wood
        // that the chroma test took it out, leaving a rim ring plus an inner disc. Both fragments were
        // refused as "below min radius" (eleven such refusals on one board) while the coins were there.
        val scene = Scene(size)
        scene.disc(64, 64, 16, 240, 242, 238)
        scene.ring(64, 64, inner = 8, outer = 11, b = 115, g = 150, r = 206)

        val mask = scene.mask()

        assertTrue("inner disc", scene.isSet(mask, 64, 64))
        assertTrue("sealed rim gap", scene.isSet(mask, 64 + 9, 64))
        assertTrue("rim", scene.isSet(mask, 64 + 14, 64))
    }

    @Test
    fun `a thin gap across one coin does not split it in two`() {
        val scene = Scene(size)
        scene.disc(64, 64, 12, 166, 53, 96)
        scene.line(62, thickness = 3, b = 115, g = 150, r = 206)

        assertTrue(scene.isSet(scene.mask(), 64, 64))
    }

    @Test
    fun `a gap wider than the seal is left alone`() {
        // Sealing must not glue two different pieces together.
        val scene = Scene(size)
        scene.disc(64, 64, 12, 166, 53, 96)
        scene.line(56, thickness = 9, b = 115, g = 150, r = 206)

        assertFalse(scene.isSet(scene.mask(), 60, 60))
    }

    @Test
    fun `an enclosing printed frame does not fill the board`() {
        // Filling enclosed holes must stay bounded: a frame around the whole board encloses the
        // playable surface, and filling that would turn the entire warp into one piece.
        val scene = Scene(size)
        scene.frame(inset = 4, thickness = 6, b = 25, g = 40, r = 107)

        val mask = scene.mask()

        assertFalse("board interior", scene.isSet(mask, 64, 64))
        assertTrue("frame itself", scene.isSet(mask, 6, 64))
    }

    @Test
    fun `two coins standing apart stay two pieces`() {
        val scene = Scene(size)
        scene.disc(40, 64, 6, 166, 53, 96)
        scene.disc(60, 64, 6, 166, 53, 96)

        val mask = scene.mask()

        assertTrue(scene.isSet(mask, 40, 64))
        assertTrue(scene.isSet(mask, 60, 64))
        assertFalse("sealing must not bridge an 8 px gap", scene.isSet(mask, 50, 64))
    }

    @Test
    fun `an empty board has almost no coverage`() {
        val scene = Scene(size)

        val result = PieceMask.build(size, size, scene.bgr, params)

        assertTrue("coverage ${result.coverage}", result.coverage < 0.01)
    }
}
