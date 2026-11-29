package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/**
 * Glow-aware striker recovery, on frames drawn by the test.
 *
 * The failure being fixed was measured live in M4.3: the striker's turn glow merged with the disc
 * into a component of ~0.053 board side, above `ObjectParams.maxRadius = 0.048`, so the striker
 * vanished exactly while it was highlighted. These tests build that situation pixel by pixel.
 */
class StrikerGlowRecoveryTest {

    private val size = 512
    private val params = ObjectParams()

    // Colours as BGR bytes, the order the warp is read in.
    private val wood = intArrayOf(120, 170, 200)
    private val glow = intArrayOf(60, 200, 245)
    private val disc = intArrayOf(90, 50, 40)
    private val orangeCoin = intArrayOf(40, 140, 230)

    private fun frame(width: Int = size, height: Int = size, colour: IntArray = wood): ByteArray {
        val bgr = ByteArray(width * height * 3)
        for (i in 0 until width * height) {
            bgr[i * 3] = colour[0].toByte()
            bgr[i * 3 + 1] = colour[1].toByte()
            bgr[i * 3 + 2] = colour[2].toByte()
        }
        return bgr
    }

    private fun paintDisc(bgr: ByteArray, cx: Double, cy: Double, radius: Double, colour: IntArray, width: Int = size) {
        val r0 = (cy - radius).toInt()
        val r1 = (cy + radius).toInt()
        val c0 = (cx - radius).toInt()
        val c1 = (cx + radius).toInt()
        for (y in r0..r1) {
            for (x in c0..c1) {
                if (x < 0 || y < 0 || x >= width || y >= size) continue
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > radius * radius) continue
                val offset = (y * width + x) * 3
                bgr[offset] = colour[0].toByte()
                bgr[offset + 1] = colour[1].toByte()
                bgr[offset + 2] = colour[2].toByte()
            }
        }
    }

    private fun paintRing(
        bgr: ByteArray,
        cx: Double,
        cy: Double,
        inner: Double,
        outer: Double,
        colour: IntArray,
        width: Int = size,
    ) {
        for (y in (cy - outer).toInt()..(cy + outer).toInt()) {
            for (x in (cx - outer).toInt()..(cx + outer).toInt()) {
                if (x < 0 || y < 0 || x >= width || y >= size) continue
                val dx = x - cx
                val dy = y - cy
                val d = sqrt(dx * dx + dy * dy)
                if (d < inner || d > outer) continue
                val offset = (y * width + x) * 3
                bgr[offset] = colour[0].toByte()
                bgr[offset + 1] = colour[1].toByte()
                bgr[offset + 2] = colour[2].toByte()
            }
        }
    }

    /** A component the splitter would reject: the merged glow + disc, at the given position. */
    private fun oversized(cx: Double, cy: Double, radiusPx: Double = 27.0): ObjectSplitter.Cluster =
        ObjectSplitter.Cluster(
            centerX = cx,
            centerY = cy,
            radiusPx = radiusPx,
            inscribedRadiusPx = radiusPx,
            area = (Math.PI * radiusPx * radiusPx).toInt(),
            meanB = wood[0].toDouble(),
            meanG = wood[1].toDouble(),
            meanR = wood[2].toDouble(),
            fillRatio = 1.0,
        )

    private fun glowingStriker(cx: Double, cy: Double, discRadius: Double = 17.0): Pair<ByteArray, ObjectSplitter.Cluster> {
        val bgr = frame()
        paintRing(bgr, cx, cy, discRadius, discRadius + 10, glow)
        paintDisc(bgr, cx, cy, discRadius, disc)
        return bgr to oversized(cx, cy, discRadius + 10)
    }

    @Test
    fun `a glowing striker is recovered at the disc's own radius, not the glow's`() {
        val (bgr, cluster) = glowingStriker(256.0, 430.0)
        val recovered = StrikerGlowRecovery.recover(size, size, bgr, listOf(cluster), params)

        assertEquals(1, recovered.size)
        val found = recovered.first()
        assertEquals(256.0, found.centerX, 3.0)
        assertEquals(430.0, found.centerY, 3.0)
        // The recorder must report the disc (~17 px), never the 27 px glow.
        assertEquals(17.0, found.radiusPx, 3.0)
        assertTrue("glow share ${found.glowShare}", found.glowShare > params.glowMinShare)
        assertTrue(found.confidence > 0.4)
    }

    @Test
    fun `an unglowed striker shape without a glow is not recovered`() {
        // A dark blob with no gold ring: two merged dark pieces, not a highlighted striker.
        val bgr = frame()
        paintDisc(bgr, 256.0, 430.0, 27.0, disc)
        val recovered = StrikerGlowRecovery.recover(size, size, bgr, listOf(oversized(256.0, 430.0)), params)
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun `an ordinary coin is never turned into a striker`() {
        // A coin-sized bright offer with a gold-looking rim: too small to be a striker disc even if a
        // glow-inflated component were handed over.
        val bgr = frame()
        paintRing(bgr, 256.0, 430.0, 12.0, 27.0, glow)
        paintDisc(bgr, 256.0, 430.0, 12.0, orangeCoin)
        val recovered = StrikerGlowRecovery.recover(size, size, bgr, listOf(oversized(256.0, 430.0)), params)
        assertTrue("a coin-sized disc must not pass the striker band", recovered.isEmpty())
    }

    @Test
    fun `a component far too big to be a striker with a glow is refused`() {
        val bgr = frame()
        paintRing(bgr, 256.0, 256.0, 35.0, 45.0, glow)
        paintDisc(bgr, 256.0, 256.0, 35.0, disc)
        val recovered = StrikerGlowRecovery.recover(size, size, bgr, listOf(oversized(256.0, 256.0, 45.0)), params)
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun `a glow with no dark disc inside it is refused`() {
        val bgr = frame()
        paintRing(bgr, 256.0, 430.0, 4.0, 27.0, glow)
        val recovered = StrikerGlowRecovery.recover(size, size, bgr, listOf(oversized(256.0, 430.0)), params)
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun `an empty oversized list does nothing`() {
        assertTrue(StrikerGlowRecovery.recover(size, size, frame(), emptyList(), params).isEmpty())
    }

    @Test
    fun `a short buffer is refused rather than read out of bounds`() {
        assertTrue(StrikerGlowRecovery.recover(size, size, ByteArray(16), listOf(oversized(10.0, 10.0)), params).isEmpty())
    }

    @Test
    fun `a recovered striker is owned by its baseline, glow or not`() {
        val bottom = glowingStriker(256.0, 430.0)
        val bottomFound = StrikerGlowRecovery.recover(size, size, bottom.first, listOf(bottom.second), params).first()
        val mine = StrikerOwnership.assign(
            DetectedObject(
                id = 0,
                type = ObjectType.STRIKER,
                center = BoardPoint(bottomFound.centerX / size, bottomFound.centerY / size),
                radius = bottomFound.radiusPx / size,
                detectionConfidence = 0.9,
                classificationConfidence = bottomFound.confidence,
            ),
            params,
        )
        assertEquals(ObjectOwner.MINE, mine.owner)

        val top = glowingStriker(256.0, 107.0)
        val topFound = StrikerGlowRecovery.recover(size, size, top.first, listOf(top.second), params).first()
        val opponent = StrikerOwnership.assign(
            DetectedObject(
                id = 0,
                type = ObjectType.STRIKER,
                center = BoardPoint(topFound.centerX / size, topFound.centerY / size),
                radius = topFound.radiusPx / size,
                detectionConfidence = 0.9,
                classificationConfidence = topFound.confidence,
            ),
            params,
        )
        assertEquals(ObjectOwner.OPPONENT, opponent.owner)

        val middle = glowingStriker(256.0, 256.0)
        val middleFound = StrikerGlowRecovery.recover(size, size, middle.first, listOf(middle.second), params).first()
        val unknown = StrikerOwnership.assign(
            DetectedObject(
                id = 0,
                type = ObjectType.STRIKER,
                center = BoardPoint(middleFound.centerX / size, middleFound.centerY / size),
                radius = middleFound.radiusPx / size,
                detectionConfidence = 0.9,
                classificationConfidence = middleFound.confidence,
            ),
            params,
        )
        assertEquals(ObjectOwner.UNKNOWN, unknown.owner)
    }

    @Test
    fun `the size filter that refused the glow is still in force for coins`() {
        // The recovery band is narrower than the object ceiling: a disc at the ceiling itself is not
        // a striker, it is something else the splitter handed over.
        assertTrue(params.strikerDiscMaxRadius < params.maxRadius)
        assertFalse(params.strikerDiscMinRadius > params.maxRadius)
        assertTrue(params.glowRadiusFactor > 1.0)
    }
}
