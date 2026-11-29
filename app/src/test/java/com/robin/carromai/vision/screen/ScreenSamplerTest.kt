package com.robin.carromai.vision.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * The pixel side of full-screen understanding: a packed RGBA frame in, region shares out.
 *
 * Frames are built by hand here, so the assertions are about the sampler's arithmetic (bounds,
 * subsampling, the gold/white/bright families) and nothing about the camera.
 */
class ScreenSamplerTest {

    private fun frame(
        width: Int,
        height: Int,
        colourAt: (x: Int, y: Int) -> IntArray,
    ): ByteBuffer {
        val buffer = ByteBuffer.allocate(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (r, g, b) = colourAt(x, y).let { Triple(it[0], it[1], it[2]) }
                buffer.put((y * width + x) * 4, r.toByte())
                buffer.put((y * width + x) * 4 + 1, g.toByte())
                buffer.put((y * width + x) * 4 + 2, b.toByte())
                buffer.put((y * width + x) * 4 + 3, 0xFF.toByte())
            }
        }
        return buffer
    }

    @Test
    fun `a gold region reports itself as gold`() {
        val buffer = frame(40, 40) { _, _ -> intArrayOf(232, 190, 74) }
        val sampler = RgbaScreenSampler(buffer, 40, 40)
        val sample = sampler.sample(ScreenRect.FULL)
        assertTrue("gold share ${sample.goldShare}", sample.goldShare > 0.95)
        assertTrue(sample.samples > 0)
    }

    @Test
    fun `the game backdrop is not gold`() {
        val buffer = frame(40, 40) { _, _ -> intArrayOf(59, 17, 8) }
        val sample = RgbaScreenSampler(buffer, 40, 40).sample(ScreenRect.FULL)
        assertEquals(0.0, sample.goldShare, 1e-9)
        assertFalse(sample.luminance > 120)
    }

    @Test
    fun `a half-gold plate reports about half`() {
        val buffer = frame(40, 40) { x, _ ->
            if (x < 20) intArrayOf(232, 190, 74) else intArrayOf(60, 20, 12)
        }
        val sample = RgbaScreenSampler(buffer, 40, 40).sample(ScreenRect.FULL)
        assertEquals(0.5, sample.goldShare, 0.05)
    }

    @Test
    fun `white text ink is counted separately from gold`() {
        val buffer = frame(20, 20) { _, y ->
            if (y < 4) intArrayOf(250, 250, 250) else intArrayOf(60, 20, 12)
        }
        val sample = RgbaScreenSampler(buffer, 20, 20).sample(ScreenRect.FULL)
        assertEquals(0.2, sample.whiteInkShare, 0.05)
        assertEquals(0.0, sample.goldShare, 1e-9)
    }

    @Test
    fun `rectangles are read in normalized screen coordinates`() {
        // Left half gold, right half dark: a rectangle over the right half must see only dark.
        val buffer = frame(64, 64) { x, _ ->
            if (x < 32) intArrayOf(232, 190, 74) else intArrayOf(60, 20, 12)
        }
        val sampler = RgbaScreenSampler(buffer, 64, 64)
        assertEquals(0.0, sampler.sample(ScreenRect(0.60, 0.0, 0.95, 1.0)).goldShare, 1e-9)
        assertTrue(sampler.sample(ScreenRect(0.02, 0.0, 0.40, 1.0)).goldShare > 0.9)
    }

    @Test
    fun `an empty rectangle samples nothing`() {
        val buffer = frame(10, 10) { _, _ -> intArrayOf(0, 0, 0) }
        val sample = RgbaScreenSampler(buffer, 10, 10).sample(ScreenRect.EMPTY)
        assertEquals(0, sample.samples)
        assertEquals(0.0, sample.goldShare, 1e-9)
    }

    @Test
    fun `subsampling keeps a large region cheap and still representative`() {
        val buffer = frame(400, 400) { _, _ -> intArrayOf(232, 190, 74) }
        val sample = RgbaScreenSampler(buffer, 400, 400, maxSamples = 256).sample(ScreenRect.FULL)
        assertTrue("samples ${sample.samples}", sample.samples <= 2000)
        assertTrue(sample.goldShare > 0.9)
    }

    @Test
    fun `a stride wider than the row is honoured`() {
        val width = 20
        val height = 20
        val stride = width * 4 + 16
        val buffer = ByteBuffer.allocate(stride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val offset = y * stride + x * 4
                buffer.put(offset, 232.toByte())
                buffer.put(offset + 1, 190.toByte())
                buffer.put(offset + 2, 74.toByte())
            }
        }
        val sample = RgbaScreenSampler(buffer, width, height, stride).sample(ScreenRect.FULL)
        assertTrue(sample.goldShare > 0.9)
    }
}
