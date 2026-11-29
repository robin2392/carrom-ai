package com.robin.carromai.vision.objects

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The splitting rules, against masks drawn by the test.
 *
 * These are the tests that decide whether "one big contour" becomes one giant coin - the failure the
 * milestone must not have - so every case is geometry the game actually produces: a single coin, two
 * touching coins, a row, a dense cluster, two overlapping coins, a ring (the printed corner circles),
 * a speck (the aiming dots) and an elongated smear (the aiming arrow).
 */
class ObjectSplitterTest {

    /**
     * A radius band wide enough for the drawn masks (the production band is measured in warp pixels of
     * a 512 px board, and these scenes are 256 px).
     */
    private val params = ObjectParams(minRadius = 0.012, maxRadius = 0.08)

    /** A square warp with discs painted into it, plus their colours. */
    private class Scene(val size: Int = 256) {
        val mask = ByteArray(size * size)
        val bgr = ByteArray(size * size * 3)

        fun disc(cx: Double, cy: Double, radius: Double, b: Int = 120, g: Int = 120, r: Int = 200) {
            val minY = (cy - radius).toInt().coerceAtLeast(0)
            val maxY = (cy + radius).toInt().coerceAtMost(size - 1)
            val minX = (cx - radius).toInt().coerceAtLeast(0)
            val maxX = (cx + radius).toInt().coerceAtMost(size - 1)
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy > radius * radius) continue
                    val pixel = y * size + x
                    mask[pixel] = 255.toByte()
                    bgr[pixel * 3] = b.toByte()
                    bgr[pixel * 3 + 1] = g.toByte()
                    bgr[pixel * 3 + 2] = r.toByte()
                }
            }
        }

        fun ring(cx: Double, cy: Double, radius: Double, thickness: Double) {
            val minY = (cy - radius - 1).toInt().coerceAtLeast(0)
            val maxY = (cy + radius + 1).toInt().coerceAtMost(size - 1)
            val minX = (cx - radius - 1).toInt().coerceAtLeast(0)
            val maxX = (cx + radius + 1).toInt().coerceAtMost(size - 1)
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    val dx = x - cx
                    val dy = y - cy
                    val d = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (d > radius || d < radius - thickness) continue
                    mask[y * size + x] = 255.toByte()
                }
            }
        }

        fun split(params: ObjectParams = ObjectParams(minRadius = 0.012, maxRadius = 0.08)) =
            ObjectSplitter.split(size, size, mask, bgr, params)
    }

    @Test
    fun `a single disc is one piece at its centre with its radius`() {
        val scene = Scene()
        scene.disc(128.0, 128.0, 12.0)

        val clusters = scene.split()

        assertEquals(1, clusters.size)
        val cluster = clusters.first()
        assertEquals(128.0, cluster.centerX, 1.0)
        assertEquals(128.0, cluster.centerY, 1.0)
        assertEquals(12.0, cluster.radiusPx, 1.5)
        assertEquals(120.0, cluster.meanB, 2.0)
        assertEquals(200.0, cluster.meanR, 2.0)
    }

    @Test
    fun `two touching discs are two pieces, not one long coin`() {
        val scene = Scene()
        scene.disc(110.0, 128.0, 12.0)
        scene.disc(134.0, 128.0, 12.0)

        val clusters = scene.split()

        assertEquals(2, clusters.size)
        val centres = clusters.map { it.centerX }.sorted()
        assertEquals(110.0, centres[0], 2.0)
        assertEquals(134.0, centres[1], 2.0)
        clusters.forEach { assertEquals(12.0, it.radiusPx, 2.0) }
    }

    @Test
    fun `a row of four touching coins is four coins`() {
        val scene = Scene()
        for (index in 0 until 4) {
            scene.disc(80.0 + index * 24.0, 128.0, 12.0)
        }

        val clusters = scene.split()

        assertEquals(4, clusters.size)
    }

    @Test
    fun `a dense centre cluster is not one giant coin`() {
        val scene = Scene()
        // Two touching rows of three: the shape a freshly opened board forms.
        for (row in 0 until 2) {
            for (column in 0 until 3) {
                scene.disc(104.0 + column * 23.0, 112.0 + row * 22.0, 11.5)
            }
        }

        val clusters = scene.split()

        assertEquals(6, clusters.size)
        clusters.forEach { assertTrue("radius ${it.radiusPx}", it.radiusPx in 9.0..14.0) }
    }

    @Test
    fun `two badly overlapping coins are still two coins`() {
        val scene = Scene()
        // Centres 1.4 radii apart: one merged outline, two discs of evidence.
        scene.disc(120.0, 128.0, 12.0)
        scene.disc(137.0, 128.0, 12.0)

        val clusters = scene.split()

        assertEquals(2, clusters.size)
        val centres = clusters.map { it.centerX }.sorted()
        assertEquals(120.0, centres[0], 3.0)
        assertEquals(137.0, centres[1], 3.0)
    }

    @Test
    fun `a thin printed ring is not a piece`() {
        val scene = Scene()
        scene.ring(128.0, 128.0, 20.0, 2.0)

        assertTrue(scene.split().isEmpty())
    }

    @Test
    fun `an aiming dot below the minimum radius is ignored`() {
        val scene = Scene()
        scene.disc(128.0, 128.0, 1.5)

        assertTrue(scene.split().isEmpty())
    }

    @Test
    fun `a blob larger than any coin is rejected`() {
        val scene = Scene()
        // 30 px of a 256 px board = 0.117, well above maxRadius.
        scene.disc(128.0, 128.0, 30.0)

        assertTrue(scene.split().isEmpty())
    }

    @Test
    fun `an elongated smear is refused by the upper fill bound`() {
        val scene = Scene()
        // A 40 x 8 bar: radius from the transform is ~4, area is ~320, i.e. fill ~6.
        for (y in 124 until 132) {
            for (x in 100 until 140) {
                scene.mask[y * scene.size + x] = 255.toByte()
            }
        }

        assertTrue(scene.split().isEmpty())
    }

    @Test
    fun `an empty mask has no pieces`() {
        assertTrue(Scene().split().isEmpty())
    }

    @Test
    fun `the distance transform measures a disc radius from its centre`() {
        val scene = Scene()
        scene.disc(128.0, 128.0, 10.0)

        val distance = ObjectSplitter.distanceTransform(scene.size, scene.size, scene.mask)

        assertEquals(10.0, distance[128 * scene.size + 128], 1.0)
        assertEquals(0.0, distance[0], 0.0)
    }
}
