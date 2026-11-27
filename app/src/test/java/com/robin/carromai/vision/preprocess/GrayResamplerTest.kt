package com.robin.carromai.vision.preprocess

import com.robin.carromai.vision.model.GrayImage
import com.robin.carromai.vision.model.IntSize
import com.robin.carromai.vision.model.Roi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class GrayResamplerTest {

    private fun image(width: Int, height: Int, stride: Int = width, fill: Int = 0): GrayImage {
        val buffer = ByteBuffer.allocate(stride * height)
        repeat(stride * height) { buffer.put(fill.toByte()) }
        buffer.position(0)
        return GrayImage(width, height, stride, buffer)
    }

    /** Distinct value per pixel, so a misplaced sample changes the result. */
    private fun textured(width: Int, height: Int, stride: Int = width): GrayImage {
        val created = image(width, height, stride)
        for (y in 0 until height) {
            for (x in 0 until width) {
                created.put(x, y, (x * 7 + y * 13 + 1) % 256)
            }
        }
        return created
    }

    private fun assertSamePixels(expected: GrayImage, actual: GrayImage, message: String = "") {
        assertEquals("$message width", expected.width, actual.width)
        assertEquals("$message height", expected.height, actual.height)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                assertEquals("$message pixel ($x,$y)", expected.sample(x, y), actual.sample(x, y))
            }
        }
    }

    @Test
    fun `an uncropped frame at the same size is copied exactly`() {
        val source = textured(5, 4)
        val destination = image(5, 4)

        assertTrue(GrayResampler.resample(source, destination, null, 1000))

        assertSamePixels(source, destination)
    }

    @Test
    fun `odd dimensions survive an identity resample`() {
        val source = textured(3, 7)
        val destination = image(3, 7)

        assertTrue(GrayResampler.resample(source, destination, null, 1000))

        assertSamePixels(source, destination)
    }

    @Test
    fun `a single pixel image is handled`() {
        val source = image(1, 1)
        source.put(0, 0, 200)
        val destination = image(1, 1)

        assertTrue(GrayResampler.resample(source, destination, null, 1000))

        assertEquals(200, destination.sample(0, 0))
    }

    @Test
    fun `rows are read through the source stride`() {
        val source = textured(4, 3, stride = 6, )
            .also { padded ->
                // Sentinel bytes in the padding must never be sampled as pixels.
                for (y in 0 until 3) {
                    for (x in 4 until 6) padded.put(x, y, 0xEE)
                }
            }
        val destination = image(4, 3)

        assertTrue(GrayResampler.resample(source, destination, null, 1000))

        for (y in 0 until 3) {
            for (x in 0 until 4) {
                assertEquals((x * 7 + y * 13 + 1) % 256, destination.sample(x, y))
            }
        }
    }

    @Test
    fun `destination row padding is never written`() {
        val source = textured(4, 3)
        val destination = image(4, 3, stride = 7, fill = 0x55)

        assertTrue(GrayResampler.resample(source, destination, null, 1000))

        for (y in 0 until 3) {
            for (x in 4 until 7) {
                assertEquals(
                    "padding at ($x,$y)",
                    0x55,
                    destination.buffer.get(y * 7 + x).toInt() and 0xFF,
                )
            }
        }
    }

    @Test
    fun `a crop copies exactly that region`() {
        val source = textured(6, 6)
        val destination = image(3, 3)

        assertTrue(GrayResampler.resample(source, destination, Roi(2, 2, 3, 3), 1000))

        for (y in 0 until 3) {
            for (x in 0 until 3) {
                assertEquals(source.sample(x + 2, y + 2), destination.sample(x, y))
            }
        }
    }

    @Test
    fun `a crop that extends past the frame is clipped`() {
        val source = textured(6, 6)
        val destination = image(2, 2)

        assertTrue(GrayResampler.resample(source, destination, Roi(4, 4, 10, 10), 1000))

        for (y in 0 until 2) {
            for (x in 0 until 2) {
                assertEquals(source.sample(x + 4, y + 4), destination.sample(x, y))
            }
        }
    }

    @Test
    fun `a crop entirely outside the frame is reported`() {
        val source = textured(6, 6)
        val destination = image(2, 2)

        assertNotNull(GrayResampler.problem(source, destination, Roi(10, 10, 5, 5), 1000))
        assertFalse(GrayResampler.resample(source, destination, Roi(10, 10, 5, 5), 1000))
    }

    @Test
    fun `an empty crop is reported`() {
        val source = textured(6, 6)
        val destination = image(1, 1)

        assertNotNull(GrayResampler.problem(source, destination, Roi(1, 1, 0, 4), 1000))
    }

    @Test
    fun `the output long edge respects the budget`() {
        assertEquals(IntSize(25, 13), GrayResampler.outputSize(Roi.full(100, 50), 25))
    }

    @Test
    fun `a small frame is never upscaled`() {
        assertEquals(IntSize(10, 10), GrayResampler.outputSize(Roi.full(10, 10), 100))
    }

    @Test
    fun `shrinking averages neighbouring pixels`() {
        val source = image(4, 1)
        source.put(0, 0, 0)
        source.put(1, 0, 255)
        source.put(2, 0, 0)
        source.put(3, 0, 255)
        val destination = image(2, 1)

        assertTrue(GrayResampler.resample(source, destination, null, 2))

        assertEquals(128, destination.sample(0, 0))
        assertEquals(128, destination.sample(1, 0))
    }

    @Test
    fun `a destination of the wrong size is reported`() {
        val source = textured(10, 10)
        val destination = image(4, 4)

        val problem = GrayResampler.problem(source, destination, null, 100)

        assertNotNull(problem)
        assertTrue("message should name the expected size: $problem", problem!!.contains("expected"))
        assertFalse(GrayResampler.resample(source, destination, null, 100))
    }

    @Test
    fun `a non positive budget is reported and rejected`() {
        val source = textured(4, 4)

        assertNotNull(GrayResampler.problem(source, image(4, 4), null, 0))
        assertThrows(IllegalArgumentException::class.java) {
            GrayResampler.outputSize(Roi.full(4, 4), 0)
        }
    }

    @Test
    fun `a valid request reports no problem`() {
        assertNull(GrayResampler.problem(textured(4, 4), image(4, 4), null, 100))
    }

    @Test
    fun `an identity copy through padded buffers writes only pixels`() {
        val source = textured(4, 3, stride = 6).also { padded ->
            for (y in 0 until 3) {
                for (x in 4 until 6) padded.put(x, y, 0xEE)
            }
        }
        val destination = image(4, 3, stride = 7, fill = 0x55)

        assertTrue(GrayResampler.resample(source, destination, null, 1000))

        for (y in 0 until 3) {
            for (x in 0 until 4) {
                assertEquals("pixel ($x,$y)", source.sample(x, y), destination.sample(x, y))
            }
            for (x in 4 until 7) {
                assertEquals(
                    "destination padding at ($x,$y)",
                    0x55,
                    destination.buffer.get(y * 7 + x).toInt() and 0xFF,
                )
            }
            for (x in 4 until 6) {
                assertEquals(
                    "source padding at ($x,$y) must not be touched",
                    0xEE,
                    source.buffer.get(y * 6 + x).toInt() and 0xFF,
                )
            }
        }
    }

    @Test
    fun `a cropped identity copy is exact through padded buffers`() {
        val source = textured(8, 6, stride = 10)
        val destination = image(4, 3, stride = 6, fill = 0x33)

        assertTrue(GrayResampler.resample(source, destination, Roi(left = 3, top = 1, width = 4, height = 3), 1000))

        for (y in 0 until 3) {
            for (x in 0 until 4) {
                assertEquals(
                    "pixel ($x,$y)",
                    source.sample(x + 3, y + 1),
                    destination.sample(x, y),
                )
            }
            for (x in 4 until 6) {
                assertEquals("padding at ($x,$y)", 0x33, destination.buffer.get(y * 6 + x).toInt() and 0xFF)
            }
        }
    }

    @Test
    fun `a one pixel identity copy is accepted`() {
        val source = image(1, 1, stride = 4, fill = 0x77)
        source.put(0, 0, 200)
        val destination = image(1, 1)

        assertTrue(GrayResampler.resample(source, destination, null, 10))

        assertEquals(200, destination.sample(0, 0))
    }

    @Test
    fun `buffer position is untouched`() {
        val source = textured(4, 4)
        val destination = image(4, 4)

        GrayResampler.resample(source, destination, null, 100)

        assertEquals(0, destination.buffer.position())
        assertEquals(0, source.buffer.position())
    }
}
