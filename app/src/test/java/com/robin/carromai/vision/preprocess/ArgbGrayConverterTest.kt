package com.robin.carromai.vision.preprocess

import com.robin.carromai.vision.model.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ArgbGrayConverterTest {

    private fun image(width: Int, height: Int, stride: Int = width, fill: Int = 0): GrayImage {
        val buffer = ByteBuffer.allocate(stride * height)
        repeat(stride * height) { buffer.put(fill.toByte()) }
        buffer.position(0)
        return GrayImage(width, height, stride, buffer)
    }

    private fun argb(alpha: Int, red: Int, green: Int, blue: Int): Int =
        (alpha shl 24) or (red shl 16) or (green shl 8) or blue

    @Test
    fun `saturated primaries map to their weights`() {
        assertEquals(ArgbGrayConverter.WEIGHT_RED, ArgbGrayConverter.grayOf(argb(255, 255, 0, 0)))
        assertEquals(149, ArgbGrayConverter.grayOf(argb(255, 0, 255, 0)))
        assertEquals(ArgbGrayConverter.WEIGHT_BLUE, ArgbGrayConverter.grayOf(argb(255, 0, 0, 255)))
    }

    @Test
    fun `black and white are the extremes`() {
        assertEquals(0, ArgbGrayConverter.grayOf(argb(255, 0, 0, 0)))
        assertEquals(255, ArgbGrayConverter.grayOf(argb(255, 255, 255, 255)))
    }

    @Test
    fun `a neutral grey stays neutral`() {
        assertEquals(128, ArgbGrayConverter.grayOf(argb(255, 128, 128, 128)))
    }

    @Test
    fun `alpha is ignored`() {
        val opaque = argb(255, 18, 52, 86)
        val transparent = argb(0, 18, 52, 86)

        assertEquals(ArgbGrayConverter.grayOf(opaque), ArgbGrayConverter.grayOf(transparent))
    }

    @Test
    fun `converts odd dimensions pixel by pixel`() {
        val width = 3
        val height = 7
        val source = IntArray(width * height) { index ->
            argb(255, (index * 37) % 256, (index * 71) % 256, (index * 113) % 256)
        }
        val destination = image(width, height)

        assertTrue(ArgbGrayConverter.convert(source, width, height, destination))

        for (y in 0 until height) {
            for (x in 0 until width) {
                assertEquals(
                    "pixel ($x,$y)",
                    ArgbGrayConverter.grayOf(source[y * width + x]),
                    destination.sample(x, y),
                )
            }
        }
    }

    @Test
    fun `converts a single pixel`() {
        val destination = image(1, 1)

        assertTrue(ArgbGrayConverter.convert(intArrayOf(argb(255, 255, 255, 255)), 1, 1, destination))

        assertEquals(255, destination.sample(0, 0))
    }

    @Test
    fun `never writes destination row padding`() {
        val width = 3
        val height = 4
        val stride = 7
        val destination = image(width, height, stride, fill = 0x7F)

        assertTrue(
            ArgbGrayConverter.convert(
                IntArray(width * height) { argb(255, 10, 20, 30) },
                width,
                height,
                destination,
            ),
        )

        for (y in 0 until height) {
            for (x in width until stride) {
                assertEquals(
                    "padding at ($x,$y) must keep its previous byte",
                    0x7F,
                    destination.buffer.get(y * stride + x).toInt() and 0xFF,
                )
            }
        }
    }

    @Test
    fun `accepts a larger scratch array`() {
        val destination = image(2, 2)

        assertTrue(
            ArgbGrayConverter.convert(
                IntArray(64) { argb(255, 0, 0, 0) },
                2,
                2,
                destination,
            ),
        )

        assertEquals(0, destination.sample(0, 0))
    }

    @Test
    fun `rejects a source that is too small`() {
        val destination = image(3, 2)

        assertNotNull(ArgbGrayConverter.problem(5, 3, 2, destination))
        assertFalse(ArgbGrayConverter.convert(IntArray(5), 3, 2, destination))
    }

    @Test
    fun `rejects a destination of the wrong size`() {
        val destination = image(2, 2)

        assertNotNull(ArgbGrayConverter.problem(9, 3, 3, destination))
        assertFalse(ArgbGrayConverter.convert(IntArray(9), 3, 3, destination))
    }

    @Test
    fun `reports no problem for a valid conversion`() {
        assertNull(ArgbGrayConverter.problem(6, 3, 2, image(3, 2)))
    }

    @Test
    fun `leaves the buffer position untouched`() {
        val destination = image(2, 2, stride = 3)

        ArgbGrayConverter.convert(IntArray(4) { argb(255, 1, 2, 3) }, 2, 2, destination)

        assertEquals(0, destination.buffer.position())
    }
}
