package com.robin.carromai.vision.preprocess

import com.robin.carromai.vision.model.GrayImage
import com.robin.carromai.vision.model.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Correctness tests for [RgbaGraySampler] (proposal J1): known patterns, `rowStride`/`pixelStride`
 * handling, steps 1 and 4, exact output dimensions, no read past `limit()`, and luma equality with
 * [ArgbGrayConverter] so downstream thresholds keep their meaning.
 */
class RgbaGraySamplerTest {

    // --- helpers ------------------------------------------------------------------------------

    /** RGBA plane of [width] x [height] with the given strides, filled by [pixel]. */
    private fun rgba(
        width: Int,
        height: Int,
        stride: Int = width * 4,
        pixelStride: Int = 4,
        alpha: Int = 0xFF,
        pixel: (x: Int, y: Int) -> IntArray = { x, y -> intArrayOf(x * 17, y * 29, 0) },
    ): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(stride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (r, g, b) = pixel(x, y)
                val index = y * stride + x * pixelStride
                buffer.put(index, r.toByte())
                buffer.put(index + 1, g.toByte())
                buffer.put(index + 2, b.toByte())
                buffer.put(index + 3, alpha.toByte())
            }
        }
        buffer.clear()
        return buffer
    }

    private fun gray(width: Int, height: Int, stride: Int = width): GrayImage =
        GrayImage(width, height, stride, ByteBuffer.allocateDirect(stride * height))

    private fun luma(r: Int, g: Int, b: Int): Int = ArgbGrayConverter.grayOf(
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b,
    )

    private fun sample(
        source: ByteBuffer,
        width: Int,
        height: Int,
        stride: Int = width * 4,
        step: Int = 1,
        destination: GrayImage,
        pixelStride: Int = 4,
    ): Boolean = RgbaGraySampler.sample(
        source, width, height, stride, step, destination, pixelStride,
    )

    // --- dimensions ---------------------------------------------------------------------------

    @Test
    fun `the device frame maps to the documented step four size`() {
        // step = ceil(2772 / 720) = 4, and 2772 / 4 = 693 exactly, 1272 / 4 = 318 exactly.
        assertEquals(IntSize(318, 693), RgbaGraySampler.outputSize(1272, 2772, 4))
        assertEquals(4, (2772 + 720 - 1) / 720)
    }

    @Test
    fun `output dimensions round up and never hit zero`() {
        assertEquals(IntSize(3, 2), RgbaGraySampler.outputSize(9, 7, 4))
        assertEquals(IntSize(1, 1), RgbaGraySampler.outputSize(3, 3, 4))
        assertEquals(IntSize(1, 1), RgbaGraySampler.outputSize(4, 4, 8))
        assertEquals(IntSize(5, 4), RgbaGraySampler.outputSize(5, 4, 1))
        assertEquals(0, RgbaGraySampler.outputWidth(0, 4))
        assertEquals(0, RgbaGraySampler.outputHeight(0, 4))
    }

    @Test
    fun `a step of zero is rejected`() {
        assertNotNull(
            RgbaGraySampler.problem(rgba(4, 4), 4, 4, 16, 0, gray(4, 4)),
        )
        assertFalse(sample(rgba(4, 4), 4, 4, step = 0, destination = gray(4, 4)))
        try {
            RgbaGraySampler.outputSize(4, 4, 0)
            throw AssertionError("outputSize accepted step 0")
        } catch (expected: IllegalArgumentException) {
            // reported instead of guessed
        }
    }

    // --- luma ---------------------------------------------------------------------------------

    @Test
    fun `step one reproduces ArgbGrayConverter exactly`() {
        val width = 7
        val height = 5
        val source = rgba(width, height) { x, y ->
            intArrayOf((x * 37 + y * 11) and 0xFF, (x * 91 + y * 53) and 0xFF, (x * 13 + y * 71) and 0xFF)
        }
        val destination = gray(width, height)

        assertTrue(sample(source, width, height, destination = destination))

        val argb = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            (0xFF shl 24) or (((x * 37 + y * 11) and 0xFF) shl 16) or
                (((x * 91 + y * 53) and 0xFF) shl 8) or ((x * 13 + y * 71) and 0xFF)
        }
        val expected = gray(width, height)
        assertTrue(ArgbGrayConverter.convert(argb, width, height, expected))

        for (y in 0 until height) {
            for (x in 0 until width) {
                assertEquals("pixel ($x,$y)", expected.sample(x, y), destination.sample(x, y))
            }
        }
    }

    @Test
    fun `saturated primaries keep the documented weights`() {
        val colours = listOf(
            Triple(0, 0, 0) to 0,
            Triple(255, 255, 255) to 255,
            Triple(255, 0, 0) to ArgbGrayConverter.WEIGHT_RED,
            // 150 / 256 of 255 rounds to 149, not to the weight itself. ArgbGrayConverterTest
            // pins the same value, and this decoder must agree with the converter it replaces.
            Triple(0, 255, 0) to 149,
            Triple(0, 0, 255) to ArgbGrayConverter.WEIGHT_BLUE,
        )

        for ((rgb, expected) in colours) {
            val (r, g, b) = rgb
            val destination = gray(1, 1)

            assertTrue(sample(rgba(1, 1) { _, _ -> intArrayOf(r, g, b) }, 1, 1, destination = destination))

            assertEquals("rgb($r,$g,$b)", expected, destination.sample(0, 0))
            assertEquals("matches ArgbGrayConverter", luma(r, g, b), destination.sample(0, 0))
        }
    }

    @Test
    fun `alpha is ignored`() {
        val opaque = gray(1, 1)
        val transparent = gray(1, 1)
        val colour = intArrayOf(40, 80, 120)

        assertTrue(sample(rgba(1, 1, alpha = 0xFF) { _, _ -> colour }, 1, 1, destination = opaque))
        assertTrue(sample(rgba(1, 1, alpha = 0x00) { _, _ -> colour }, 1, 1, destination = transparent))

        assertEquals(opaque.sample(0, 0), transparent.sample(0, 0))
        assertEquals(luma(40, 80, 120), opaque.sample(0, 0))
    }

    // --- strides ------------------------------------------------------------------------------

    @Test
    fun `rows are read through the source row stride`() {
        val width = 5
        val height = 4
        val stride = 5 * 4 + 12 // 5120-style padding: 12 bytes of dirt after every row
        val source = rgba(width, height, stride = stride)
        // Fill the padding with values that would corrupt the image if it were read as pixels.
        for (y in 0 until height) {
            for (offset in width * 4 until stride) source.put(y * stride + offset, 0xEE.toByte())
        }
        val destination = gray(width, height)

        assertTrue(sample(source, width, height, stride = stride, destination = destination))

        for (y in 0 until height) {
            for (x in 0 until width) {
                assertEquals("pixel ($x,$y)", luma(x * 17, y * 29, 0), destination.sample(x, y))
            }
        }
    }

    @Test
    fun `a pixel stride wider than four is honoured`() {
        val width = 3
        val height = 2
        val pixelStride = 8
        val stride = width * pixelStride
        val source = rgba(width, height, stride = stride, pixelStride = pixelStride)
        // Dirt in the interleave padding: read only if pixelStride were ignored.
        for (y in 0 until height) {
            for (x in 0 until width) {
                val base = y * stride + x * pixelStride
                for (extra in 4 until pixelStride) source.put(base + extra, 0xFF.toByte())
            }
        }
        val destination = gray(width, height)

        assertTrue(
            sample(source, width, height, stride, destination = destination, pixelStride = pixelStride),
        )

        for (y in 0 until height) {
            for (x in 0 until width) {
                assertEquals("pixel ($x,$y)", luma(x * 17, y * 29, 0), destination.sample(x, y))
            }
        }
    }

    // --- decimation ---------------------------------------------------------------------------

    @Test
    fun `step four samples every fourth pixel and keeps the partial last row`() {
        val source = rgba(9, 7)
        val destination = gray(
            RgbaGraySampler.outputWidth(9, 4),
            RgbaGraySampler.outputHeight(7, 4),
        )
        assertEquals(3, destination.width)
        assertEquals(2, destination.height)

        assertTrue(sample(source, 9, 7, step = 4, destination = destination))

        // Last output row samples source row 4; the frame has 7 rows, so rows 5 and 6 are unused.
        for (y in 0 until destination.height) {
            for (x in 0 until destination.width) {
                assertEquals(
                    "output ($x,$y) comes from source (${x * 4},${y * 4})",
                    luma(x * 4 * 17, y * 4 * 29, 0),
                    destination.sample(x, y),
                )
            }
        }
    }

    @Test
    fun `a step larger than the frame keeps one pixel`() {
        val destination = gray(1, 1)

        assertTrue(sample(rgba(3, 2), 3, 2, step = 8, destination = destination))

        assertEquals(luma(0, 0, 0), destination.sample(0, 0))
    }

    @Test
    fun `destination padding is never written`() {
        val width = 3
        val height = 2
        val destination = gray(width, height, stride = width + 2)
        val sentinel = 0x7F
        for (y in 0 until height) {
            for (x in width until destination.stride) destination.buffer.put(y * destination.stride + x, sentinel.toByte())
        }

        assertTrue(sample(rgba(width, height), width, height, destination = destination))

        for (y in 0 until height) {
            for (x in width until destination.stride) {
                assertEquals(
                    "padding ($x,$y)",
                    sentinel,
                    destination.buffer.get(y * destination.stride + x).toInt() and 0xFF,
                )
            }
        }
    }

    // --- bounds -------------------------------------------------------------------------------

    @Test
    fun `a source whose limit is exactly enough is accepted`() {
        val source = rgba(4, 3)

        // Nothing to spare, and nothing missing.
        source.limit(3 * 16)
        val destination = gray(4, 3)

        assertNull(RgbaGraySampler.problem(source, 4, 3, 16, 1, destination))
        assertTrue(sample(source, 4, 3, destination = destination))
    }

    @Test
    fun `one byte short of the limit is rejected and nothing is written`() {
        val source = rgba(4, 3)
        source.limit(3 * 16 - 1)
        val destination = gray(4, 3)

        assertNotNull("reads must stop at limit(), not capacity", RgbaGraySampler.problem(source, 4, 3, 16, 1, destination))
        assertFalse(sample(source, 4, 3, destination = destination))
        for (y in 0 until 3) {
            for (x in 0 until 4) assertEquals("pixel ($x,$y)", 0, destination.sample(x, y))
        }
    }

    @Test
    fun `a row stride shorter than a row is rejected`() {
        val source = rgba(4, 2, stride = 4 * 4)

        assertNotNull(
            "15 bytes cannot hold four 4-byte pixels",
            RgbaGraySampler.problem(source, 4, 2, srcStride = 15, step = 1, destination = gray(4, 2)),
        )
        assertNull(
            "the last pixel needs four bytes, not a whole extra stride",
            RgbaGraySampler.problem(source, 4, 2, srcStride = 16, step = 1, destination = gray(4, 2)),
        )
    }

    @Test
    fun `a pixel stride below four is rejected`() {
        val source = rgba(4, 4)

        assertNotNull(
            RgbaGraySampler.problem(source, 4, 4, 16, 1, gray(4, 4), srcPixelStride = 3),
        )
    }

    @Test
    fun `a destination of the wrong size is rejected`() {
        val source = rgba(8, 8)

        assertNotNull("step 2 needs 4x4", RgbaGraySampler.problem(source, 8, 8, 32, 2, gray(8, 8)))
        assertFalse(sample(source, 8, 8, step = 2, destination = gray(8, 8)))
        assertNull(RgbaGraySampler.problem(source, 8, 8, 32, 2, gray(4, 4)))
    }

    @Test
    fun `invalid source sizes are rejected`() {
        val source = rgba(4, 4)

        assertNotNull(RgbaGraySampler.problem(source, 0, 4, 16, 1, gray(4, 4)))
        assertNotNull(RgbaGraySampler.problem(source, 4, -1, 16, 1, gray(4, 4)))
    }

    @Test
    fun `the source position is left untouched`() {
        val source = rgba(4, 3)
        source.position(7)

        assertTrue(sample(source, 4, 3, destination = gray(4, 3)))

        assertEquals("decoding must not consume the caller's buffer", 7, source.position())
    }
}
