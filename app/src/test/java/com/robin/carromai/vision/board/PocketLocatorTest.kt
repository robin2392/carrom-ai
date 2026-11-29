package com.robin.carromai.vision.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pocket localization on rectified boards.
 *
 * The fixture is the rectified square the detector produces: a plain wooden surface with four dark
 * discs near its corners. That is exactly what the locator sees on the device once the warp has
 * removed rotation and perspective, so these tests exercise the real decision rule - darkness
 * contrast against the surrounding surface - with fully deterministic pixels.
 *
 * These are **synthetic** fixtures. They prove the localization rule, not that the target game's
 * pockets look like this; the device verification measures that separately.
 */
class PocketLocatorTest {

    private val params = BoardParams()

    private class Image(val size: Int, val pixels: ByteArray) : GraySampler {
        override val width: Int get() = size
        override val height: Int get() = size

        override fun sample(x: Int, y: Int): Int = pixels[y * size + x].toInt() and 0xFF

        fun disc(cx: Int, cy: Int, radius: Int, value: Int) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy <= radius * radius) pixels[y * size + x] = value.toByte()
                }
            }
        }
    }

    private fun board(size: Int = 200, background: Int = 205) =
        Image(size, ByteArray(size * size) { background.toByte() })

    private fun Image.cornerPockets(radius: Int = 8, inset: Int = 14, value: Int = 40) {
        disc(inset, inset, radius, value)
        disc(size - inset, inset, radius, value)
        disc(size - inset, size - inset, radius, value)
        disc(inset, size - inset, radius, value)
    }

    @Test
    fun `all four corner pockets are found on a plain board`() {
        val image = board().apply { cornerPockets() }

        val pockets = PocketLocator.locateAll(image, params)

        assertEquals(4, pockets.found)
        val expected = 14.0 / 200.0
        listOf(
            pockets.topLeft to BoardCorner.TOP_LEFT,
            pockets.topRight to BoardCorner.TOP_RIGHT,
            pockets.bottomRight to BoardCorner.BOTTOM_RIGHT,
            pockets.bottomLeft to BoardCorner.BOTTOM_LEFT,
        ).forEach { (pocket, corner) ->
            assertNotNull("$corner pocket missing", pocket)
            val centre = pocket!!.center
            assertTrue(
                "$corner at $centre is not near its corner",
                abs(centre.x - corner.normalized.x) < 0.12 && abs(centre.y - corner.normalized.y) < 0.12,
            )
            assertTrue(
                "the pocket must be inside the playable square",
                centre.x in 0.0..1.0 && centre.y in 0.0..1.0,
            )
            assertTrue("radius ${pocket.radius}", pocket.radius in params.minPocketRadius..params.maxPocketRadius)
            assertTrue("confidence ${pocket.confidence}", pocket.confidence > 0.3)
        }
        assertTrue(
            "the found centre is near the drawn one ($expected)",
            abs(pockets.topLeft!!.center.x - expected) < 0.06,
        )
    }

    @Test
    fun `a plain board reports no pockets instead of inventing them`() {
        val pockets = PocketLocator.locateAll(board(), params)

        assertEquals(0, pockets.found)
        assertNull(pockets.topLeft)
        assertNull(pockets.bottomRight)
    }

    @Test
    fun `three pockets are found when one corner is empty`() {
        val image = board().apply {
            disc(14, 14, 8, 40)
            disc(186, 14, 8, 40)
            disc(186, 186, 8, 40)
        }

        val pockets = PocketLocator.locateAll(image, params)

        assertEquals(3, pockets.found)
        assertNull("the empty corner must stay empty", pockets.bottomLeft)
        assertNotNull(pockets.topLeft)
    }

    @Test
    fun `a bright disc is not a pocket`() {
        // Pockets are dark: a light disc on a dark board must not be reported as one.
        val image = board(background = 60).apply {
            disc(14, 14, 8, 230)
            disc(186, 14, 8, 230)
            disc(186, 186, 8, 230)
            disc(14, 186, 8, 230)
        }

        assertEquals(0, PocketLocator.locateAll(image, params).found)
    }

    @Test
    fun `a fine texture without a dark region reports nothing`() {
        val size = 200
        val pixels = ByteArray(size * size) { index ->
            val x = index % size
            val y = index / size
            if ((x / 3 + y / 3) % 2 == 0) 190.toByte() else 175.toByte()
        }
        val image = Image(size, pixels)

        assertEquals(0, PocketLocator.locateAll(image, params).found)
    }

    @Test
    fun `pockets away from the expected spot are still found`() {
        // Perspective and inner-frame variation move pockets by a few percent; the search window
        // must absorb that rather than snap to a hardcoded position.
        val image = board().apply {
            disc(5, 5, 7, 35)
            disc(195, 7, 7, 35)
            disc(193, 193, 7, 35)
            disc(7, 194, 7, 35)
        }

        val pockets = PocketLocator.locateAll(image, params)

        assertEquals(4, pockets.found)
        assertTrue(pockets.topLeft!!.center.x < 0.10)
        assertTrue(pockets.bottomRight!!.center.y > 0.90)
    }

    @Test
    fun `an image too small to search reports nothing`() {
        val tiny = Image(16, ByteArray(16 * 16) { 0 })

        assertEquals(0, PocketLocator.locateAll(tiny, params).found)
    }

    @Test
    fun `the expected centre sits one radius inside the corner`() {
        val expected = PocketLocator.expectedCentre(BoardCorner.TOP_LEFT, params)

        assertTrue(expected.x > 0.0 && expected.x < 0.1)
        assertTrue(expected.y > 0.0 && expected.y < 0.1)

        val bottomRight = PocketLocator.expectedCentre(BoardCorner.BOTTOM_RIGHT, params)
        assertTrue(bottomRight.x < 1.0 && bottomRight.x > 0.9)
        assertTrue(bottomRight.y < 1.0 && bottomRight.y > 0.9)
    }

    @Test
    fun `the score of a dark disc clearly exceeds the score of a uniform patch`() {
        val image = board().apply { disc(30, 30, 8, 40) }

        val pocketScore = PocketLocator.score(image, BoardCorner.TOP_LEFT, 0.15, 0.15, 0.045, params)
        val plainScore = PocketLocator.score(image, BoardCorner.TOP_LEFT, 0.5, 0.5, 0.045, params)

        assertNotNull(pocketScore)
        assertNotNull(plainScore)
        assertTrue("pocket=$pocketScore plain=$plainScore", pocketScore!! > plainScore!! * 5)
        assertTrue(pocketScore > params.minPocketContrast)
        assertTrue(plainScore < params.minPocketContrast)
    }

    @Test
    fun `the inward arcs point at the middle of the board`() {
        // TL samples +x/+y, BR samples -x/-y, and so on: comparing a corner pocket with the wood
        // just inside it is only meaningful if the arc really is the inward quarter.
        assertEquals(0.0, PocketLocator.inwardArc(BoardCorner.TOP_LEFT).start, 1e-9)
        assertEquals(Math.PI / 2.0, PocketLocator.inwardArc(BoardCorner.TOP_RIGHT).start, 1e-9)
        assertEquals(Math.PI, PocketLocator.inwardArc(BoardCorner.BOTTOM_RIGHT).start, 1e-9)
        assertEquals(3.0 * Math.PI / 2.0, PocketLocator.inwardArc(BoardCorner.BOTTOM_LEFT).start, 1e-9)
    }
}
