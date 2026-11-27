package com.robin.carromai.vision.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class GrayImageTest {

    private fun buffer(stride: Int, height: Int, fill: Int = 0): ByteBuffer =
        ByteBuffer.allocate(stride * height).apply {
            repeat(stride * height) { put(fill.toByte()) }
            position(0)
        }

    @Test
    fun `rejects non positive dimensions`() {
        assertThrows(IllegalArgumentException::class.java) {
            GrayImage(0, 4, 0, ByteBuffer.allocate(4))
        }
        assertThrows(IllegalArgumentException::class.java) {
            GrayImage(4, 0, 4, ByteBuffer.allocate(4))
        }
    }

    @Test
    fun `rejects a stride shorter than a row`() {
        assertThrows(IllegalArgumentException::class.java) {
            GrayImage(4, 2, 3, ByteBuffer.allocate(8))
        }
    }

    @Test
    fun `rejects a buffer that cannot hold the padded image`() {
        assertThrows(IllegalArgumentException::class.java) {
            // 6 x 3 = 18 bytes are needed, only 12 are available.
            GrayImage(4, 3, 6, ByteBuffer.allocate(12))
        }
    }

    @Test
    fun `reports the padded byte count`() {
        val image = GrayImage(5, 3, 8, ByteBuffer.allocate(24))

        assertEquals(24, image.byteCount)
    }

    @Test
    fun `addresses pixels through the stride`() {
        val image = GrayImage(3, 2, 5, buffer(5, 2))

        assertEquals(0, image.offset(0, 0))
        assertEquals(2, image.offset(2, 0))
        assertEquals(5, image.offset(0, 1))
        assertEquals(7, image.offset(2, 1))
        assertEquals(5, image.rowOffset(1))
    }

    @Test
    fun `stores samples as unsigned bytes`() {
        val image = GrayImage(2, 2, 2, buffer(2, 2))

        image.put(0, 0, 0)
        image.put(1, 0, 255)
        image.put(0, 1, 128)
        image.put(1, 1, 256)

        assertEquals(0, image.sample(0, 0))
        assertEquals(255, image.sample(1, 0))
        assertEquals(128, image.sample(0, 1))
        assertEquals("a byte write wraps by design", 0, image.sample(1, 1))
    }

    @Test
    fun `writes leave the buffer position untouched`() {
        val image = GrayImage(2, 2, 2, buffer(2, 2))

        image.put(1, 1, 42)

        assertEquals(0, image.buffer.position())
        assertEquals(42, image.sample(1, 1))
    }
}
