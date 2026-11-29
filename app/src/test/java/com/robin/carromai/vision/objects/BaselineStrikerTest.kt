package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * The bottom-baseline striker scan.
 *
 * The failure this replaces was measured live: the turn glow merged with the striker into a component
 * too large for any piece, and the halo often hid the disc from the piece mask entirely. Here the scan
 * looks only at the user's baseline and only for the **dark disc**, so a glow is simply irrelevant.
 * These tests draw that situation - with and without a halo - plus the coins that must never pass.
 */
class BaselineStrikerTest {

    private val size = 512
    private val params = ObjectParams()

    // BGR.
    private val wood = intArrayOf(140, 180, 215)
    private val strikerDisc = intArrayOf(90, 50, 40)
    private val glow = intArrayOf(60, 200, 245)
    private val coinDisc = intArrayOf(50, 60, 140)

    private fun frame(): ByteArray {
        val bgr = ByteArray(size * size * 3)
        for (i in 0 until size * size) {
            bgr[i * 3] = wood[0].toByte()
            bgr[i * 3 + 1] = wood[1].toByte()
            bgr[i * 3 + 2] = wood[2].toByte()
        }
        return bgr
    }

    private fun paintDisc(bgr: ByteArray, cx: Double, cy: Double, radius: Double, colour: IntArray) {
        for (y in (cy - radius).toInt()..(cy + radius).toInt()) {
            for (x in (cx - radius).toInt()..(cx + radius).toInt()) {
                if (x < 0 || y < 0 || x >= size || y >= size) continue
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > radius * radius) continue
                val offset = (y * size + x) * 3
                bgr[offset] = colour[0].toByte()
                bgr[offset + 1] = colour[1].toByte()
                bgr[offset + 2] = colour[2].toByte()
            }
        }
    }

    private fun paintRing(bgr: ByteArray, cx: Double, cy: Double, inner: Double, outer: Double, colour: IntArray) {
        for (y in (cy - outer).toInt()..(cy + outer).toInt()) {
            for (x in (cx - outer).toInt()..(cx + outer).toInt()) {
                if (x < 0 || y < 0 || x >= size || y >= size) continue
                val dx = x - cx
                val dy = y - cy
                val d = sqrt(dx * dx + dy * dy)
                if (d < inner || d > outer) continue
                val offset = (y * size + x) * 3
                bgr[offset] = colour[0].toByte()
                bgr[offset + 1] = colour[1].toByte()
                bgr[offset + 2] = colour[2].toByte()
            }
        }
    }

    /** The measured geometry: the user's striker on the bottom baseline, 17 px radius at 512. */
    private fun strikerFrame(withGlow: Boolean): ByteArray {
        val bgr = frame()
        if (withGlow) paintRing(bgr, 256.0, 430.0, 17.0, 28.0, glow)
        paintDisc(bgr, 256.0, 430.0, 17.0, strikerDisc)
        return bgr
    }

    @Test
    fun `the striker is found on the bottom baseline`() {
        val scan = BaselineStriker.find(size, size, strikerFrame(withGlow = false), coinRadius = null, params = params)
        val found = scan.found
        assertNotNull("scan notes: ${scan.notes}", found)
        assertEquals(0.5, found!!.center.x, 0.02)
        assertEquals(430.0 / size, found.center.y, 0.02)
        assertEquals(17.0 / size, found.radius, 0.006)
        assertTrue(found.confidence > 0.5)
    }

    @Test
    fun `a glowing striker is found at the disc, not the halo`() {
        val scan = BaselineStriker.find(size, size, strikerFrame(withGlow = true), coinRadius = null, params = params)
        val found = scan.found
        assertNotNull("scan notes: ${scan.notes}", found)
        assertEquals(0.5, found!!.center.x, 0.02)
        assertEquals(430.0 / size, found.center.y, 0.02)
        // The glow's outer edge is at 28 px; the answer must be the disc's own 17 px.
        assertTrue("radius ${found.radius}", found.radius < 22.0 / size)
    }

    @Test
    fun `a found striker is the user's`() {
        val found = BaselineStriker.find(size, size, strikerFrame(withGlow = true), null, params).found!!
        val object0 = DetectedObject(
            id = 0,
            type = ObjectType.STRIKER,
            center = BoardPoint(found.center.x, found.center.y),
            radius = found.radius,
            detectionConfidence = 0.95,
            classificationConfidence = found.confidence,
        )
        assertEquals(ObjectOwner.MINE, StrikerOwnership.assign(object0, params).owner)
    }

    @Test
    fun `an ordinary dark coin on the baseline is not a striker`() {
        val bgr = frame()
        paintDisc(bgr, 256.0, 430.0, 12.0, coinDisc)
        val scan = BaselineStriker.find(size, size, bgr, coinRadius = null, params = params)
        assertNull("a coin-sized disc must not become the striker", scan.found)
        assertTrue(scan.notes.any { it.contains("no dark disc of striker size") })
    }

    @Test
    fun `the striker floor is relative to this frame's own coins`() {
        // The disc is the measured striker (17 px). On a board whose coins are nearly as large, the
        // relative floor rises above it and the disc is refused; the same pixels pass otherwise.
        val bgr = frame()
        paintDisc(bgr, 256.0, 430.0, 17.0, strikerDisc)
        val largeCoins = 17.4 / size
        assertNull(
            "19 px floor must refuse a 17 px disc",
            BaselineStriker.find(size, size, bgr, largeCoins, params).found,
        )
        assertNotNull(BaselineStriker.find(size, size, bgr, 12.4 / size, params).found)
        assertNotNull(BaselineStriker.find(size, size, bgr, null, params).found)
    }

    @Test
    fun `a coin at the baseline is refused with no coin to compare against`() {
        val bgr = frame()
        paintDisc(bgr, 256.0, 430.0, 12.0, coinDisc)
        assertNull(BaselineStriker.find(size, size, bgr, null, params).found)
    }

    @Test
    fun `two striker-sized discs on the baseline are refused, not guessed between`() {
        val bgr = frame()
        paintDisc(bgr, 190.0, 430.0, 17.0, strikerDisc)
        paintDisc(bgr, 330.0, 430.0, 17.0, strikerDisc)
        val scan = BaselineStriker.find(size, size, bgr, null, params)
        assertNull(scan.found)
        assertEquals(2, scan.candidates)
        assertTrue(scan.notes.any { it.contains("not guessing") })
    }

    @Test
    fun `a striker that stopped mid-board is not looked for`() {
        val bgr = frame()
        paintDisc(bgr, 256.0, 300.0, 17.0, strikerDisc)
        assertNull(BaselineStriker.find(size, size, bgr, null, params).found)
    }

    @Test
    fun `a striker tucked into the corner is outside the baseline span`() {
        val bgr = frame()
        // x = 0.01 is inside baselineEdgeMargin (0.06): not a baseline position even at the right row.
        paintDisc(bgr, 5.0, 430.0, 17.0, strikerDisc)
        assertNull(BaselineStriker.find(size, size, bgr, null, params).found)
    }

    @Test
    fun `a short buffer is refused rather than read out of bounds`() {
        val scan = BaselineStriker.find(size, size, ByteArray(16), null, params)
        assertNull(scan.found)
        assertTrue(scan.notes.isNotEmpty())
    }

    @Test
    fun `an empty board says so instead of returning a disc`() {
        val scan = BaselineStriker.find(size, size, frame(), null, params)
        assertNull(scan.found)
        assertTrue(scan.notes.any { it.contains("no dark pixels") })
    }

    @Test
    fun `the bright compass needle does not split the disc`() {
        // The real artwork has a light needle through the middle. Before the mask was closed this
        // split the dark area in two, the distance-transform peak fell to half the disc, and a
        // perfectly good striker on the baseline was reported missing.
        val bgr = frame()
        paintDisc(bgr, 256.0, 430.0, 17.0, strikerDisc)
        val needle = intArrayOf(220, 220, 220)
        for (y in 412..448) {
            for (x in 254..257) {
                val offset = (y * size + x) * 3
                bgr[offset] = needle[0].toByte()
                bgr[offset + 1] = needle[1].toByte()
                bgr[offset + 2] = needle[2].toByte()
            }
        }
        val found = BaselineStriker.find(size, size, bgr, 12.4 / size, params).found
        assertNotNull("scan notes: ${BaselineStriker.find(size, size, bgr, 12.4 / size, params).notes}", found)
        assertEquals(0.5, found!!.center.x, 0.04)
        assertEquals(430.0 / size, found.center.y, 0.03)
    }
}
