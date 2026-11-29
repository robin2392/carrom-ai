package com.robin.carromai.vision.objects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * The striker scan's **diagnostics**, and the coin-reference defect that made a visible striker
 * unreachable.
 *
 * ### The production failure this pins
 * The live acceptance frame reported `Blocked: a detected coin's side is ambiguous, user's
 * bottom-baseline striker not found` with `Detected 1 disc(s): mine 0, opponent 0, unknown 0`, while a
 * glowing compass-style striker stood on the bottom baseline and two dark coins lay beside it.
 *
 * Two mechanisms are reproduced here:
 * 1. the striker floor was derived only from **named** coins, so on a frame whose coins were all
 *    `UNKNOWN` the floor fell back to a fixed 0.025 of the board side and a coin of 0.027 became a
 *    second "striker-sized" disc - the scan then refused to guess and returned nothing;
 * 2. a refusal carried no reason, so the panel said only "striker not found".
 *
 * The scan must now find the striker against a real coin reference, and must name every candidate it
 * refused with its centre, radius, fill and the test that refused it.
 */
class StrikerDiagnosticsTest {

    private val size = 512
    private val params = ObjectParams()

    private val wood = intArrayOf(140, 180, 215)
    private val strikerDisc = intArrayOf(90, 50, 40)
    private val glow = intArrayOf(60, 200, 245)
    private val coinDisc = intArrayOf(50, 60, 140)
    private val needle = intArrayOf(225, 228, 232)

    /** The measured geometry: the baseline row is y = 0.84 of the rectified board. */
    private val baselineY = 430.0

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

    /** The glowing compass striker the user reported, on the bottom baseline. */
    private fun compassStriker(bgr: ByteArray, x: Double = 256.0) {
        paintRing(bgr, x, baselineY, 17.0, 29.0, glow)
        paintDisc(bgr, x, baselineY, 17.0, strikerDisc)
        // The compass needle: two bright slivers through the disc.
        for (y in (baselineY - 15).toInt()..(baselineY + 15).toInt()) {
            for (dx in -1..1) {
                val xx = x.toInt() + dx
                val offset = (y * size + xx) * 3
                bgr[offset] = needle[0].toByte()
                bgr[offset + 1] = needle[1].toByte()
                bgr[offset + 2] = needle[2].toByte()
            }
        }
    }

    // --- The striker is found --------------------------------------------------------------

    @Test
    fun `a glowing compass striker next to a coin is found on the baseline`() {
        val bgr = frame()
        compassStriker(bgr)
        paintDisc(bgr, 196.0, baselineY, 12.4, coinDisc)

        val scan = BaselineStriker.find(size, size, bgr, coinRadius = 12.4 / size, params = params)

        assertNotNull(scan.notes.joinToString("; "), scan.found)
        assertEquals(0.5, scan.found!!.center.x, 0.02)
        assertEquals(baselineY / size, scan.found.center.y, 0.02)
        assertTrue("radius ${scan.found.radius}", scan.found.radius in 0.028..0.038)
        assertTrue(scan.records.any { it.accepted })
    }

    @Test
    fun `the striker is found at bottom-left and bottom-right of the baseline`() {
        listOf(0.18 * size, 0.82 * size).forEach { x ->
            val bgr = frame()
            compassStriker(bgr, x)
            val scan = BaselineStriker.find(size, size, bgr, coinRadius = 12.4 / size, params = params)
            assertNotNull("x=$x notes=${scan.notes}", scan.found)
            assertEquals(x / size, scan.found!!.center.x, 0.03)
        }
    }

    // --- The coin-reference defect ---------------------------------------------------------

    @Test
    fun `a coin is not striker-sized once the frame's coin radius is known`() {
        // The measured coin is 14 px, which is above the fixed 0.025 * 512 = 12.8 px fallback.
        val bgr = frame()
        paintDisc(bgr, 256.0, baselineY, 17.0, strikerDisc)
        paintDisc(bgr, 186.0, baselineY, 14.0, coinDisc)

        val reference = BaselineStriker.coinRadiusOf(listOf(14.0 / size, 13.8 / size))
        val scan = BaselineStriker.find(size, size, bgr, reference, params)

        assertNotNull("the coin must not compete with the striker: ${scan.notes}", scan.found)
        assertEquals(0.5, scan.found!!.center.x, 0.02)
        assertTrue(
            "the refused coin must be recorded with its reason: ${scan.records}",
            scan.records.any { it.verdict == BaselineStriker.Verdict.TOO_SMALL },
        )
    }

    @Test
    fun `without a coin reference the same coin is refused as ambiguous, which is the live defect`() {
        val bgr = frame()
        paintDisc(bgr, 256.0, baselineY, 17.0, strikerDisc)
        paintDisc(bgr, 186.0, baselineY, 14.0, coinDisc)

        val scan = BaselineStriker.find(size, size, bgr, coinRadius = null, params = params)

        // Documented, not desired: with no coin to measure against, a 14 px coin is inside the striker
        // band and the scan refuses to choose. This is the frame the user reported as "striker not
        // found", and the fix is the reference above - not a looser threshold.
        assertNull(scan.found)
        assertEquals(2, scan.candidates)
        assertTrue(scan.notes.any { it.contains("not guessing") })
        assertEquals(2, scan.records.count { it.verdict == BaselineStriker.Verdict.AMBIGUOUS })
    }

    @Test
    fun `the coin reference ignores discs that are not coins`() {
        assertNull(BaselineStriker.coinRadiusOf(emptyList()))
        assertNull(BaselineStriker.coinRadiusOf(listOf(0.0, -1.0, Double.NaN)))
        assertEquals(0.024, BaselineStriker.coinRadiusOf(listOf(0.027, 0.024, 0.023))!!, 1e-9)
    }

    // --- Every refusal names its reason ----------------------------------------------------

    @Test
    fun `a coin-sized disc on the baseline is refused with its radius`() {
        val bgr = frame()
        paintDisc(bgr, 256.0, baselineY, 11.0, coinDisc)

        val scan = BaselineStriker.find(size, size, bgr, coinRadius = 12.4 / size, params = params)

        assertNull(scan.found)
        assertTrue(scan.notes.any { it.contains("no dark disc of striker size") })
        val tooSmall = scan.records.single { it.verdict == BaselineStriker.Verdict.TOO_SMALL }
        assertEquals(0.5, tooSmall.center.x, 0.02)
        assertTrue(tooSmall.radius in 0.018..0.025)
        assertTrue(tooSmall.note.contains("floor"))
    }

    @Test
    fun `a striker outside the baseline ROI is not a candidate at all`() {
        val bgr = frame()
        // Mid-board, well above the band: the scan looks only at the player's baseline.
        paintDisc(bgr, 256.0, 300.0, 17.0, strikerDisc)

        val scan = BaselineStriker.find(size, size, bgr, coinRadius = 12.4 / size, params = params)

        assertNull(scan.found)
        assertTrue(scan.records.isEmpty())
        assertTrue(scan.notes.any { it.contains("no dark pixels") })
        assertTrue(scan.notes.first().contains("y=0.71..0.89"))
    }

    @Test
    fun `an oversized dark blob is recorded as above the striker ceiling`() {
        val bgr = frame()
        paintDisc(bgr, 256.0, baselineY, 30.0, strikerDisc)

        val scan = BaselineStriker.find(size, size, bgr, coinRadius = 12.4 / size, params = params)

        assertNull(scan.found)
        val record = scan.records.single { it.verdict == BaselineStriker.Verdict.TOO_LARGE }
        assertTrue(record.radius > params.strikerDiscMaxRadius)
        assertTrue(record.note.contains("ceiling"))
    }

    @Test
    fun `a found scan reports the disc it accepted`() {
        val bgr = frame()
        compassStriker(bgr)

        val scan = BaselineStriker.find(size, size, bgr, coinRadius = 12.4 / size, params = params)

        assertNotNull(scan.found)
        val accepted = scan.records.single { it.accepted }
        assertEquals(scan.found!!.center.x, accepted.center.x, 1e-9)
        assertEquals(scan.found.radius, accepted.radius, 1e-9)
        assertTrue(accepted.fill > 0.55)
        assertTrue(scan.summary().contains("striker"))
    }
}
