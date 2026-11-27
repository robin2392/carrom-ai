package com.robin.carromai.capture

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plane arithmetic that screen capture actually depends on: GPU row padding, pixel stride,
 * the source buffer's position and limit, downsampling and colour order.
 */
class FrameConverterTest {

    @Test
    fun tightlyPackedFrameIsCopiedVerbatim() {
        val frame = frameInfo(width = 2, height = 2)
        val source = buffer(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 1))

        val written = FrameConverter.copyPacked(frame, source, step = 1, destination = destination)

        assertEquals(16, written)
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16),
            drain(destination),
        )
    }

    @Test
    fun rowPaddingIsSkipped() {
        // Two 4-byte pixels per row, but the GPU pads each row to 12 bytes.
        val frame = frameInfo(width = 2, height = 2, rowStride = 12)
        val source = buffer(
            1, 2, 3, 4, 5, 6, 7, 8, PAD, PAD, PAD, PAD,
            9, 10, 11, 12, 13, 14, 15, 16, PAD, PAD, PAD, PAD,
        )
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 1))

        FrameConverter.copyPacked(frame, source, step = 1, destination = destination)

        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16),
            drain(destination),
        )
        assertTrue(frame.hasRowPadding)
        assertEquals(4, frame.rowPaddingBytes)
    }

    @Test
    fun paddedLastRowNeedsOnlyItsPixels() {
        // The final row of a plane is commonly shorter than rowStride; it must still convert.
        val frame = frameInfo(width = 2, height = 2, rowStride = 12)
        val source = buffer(
            1, 2, 3, 4, 5, 6, 7, 8, PAD, PAD, PAD, PAD,
            9, 10, 11, 12, 13, 14, 15, 16,
        )
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 1))

        assertNull(FrameConverter.validationProblem(frame, source, 1, destination))
        FrameConverter.copyPacked(frame, source, step = 1, destination = destination)

        assertEquals(16, destination.position())
    }

    @Test
    fun pixelStrideAboveFourIsRespected() {
        // Interleaved pixels: four colour bytes followed by four bytes we must ignore.
        val frame = frameInfo(width = 2, height = 1, rowStride = 16, pixelStride = 8)
        val source = buffer(1, 2, 3, 4, FILL, FILL, FILL, FILL, 5, 6, 7, 8, FILL, FILL, FILL, FILL)
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 1))

        FrameConverter.copyPacked(frame, source, step = 1, destination = destination)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), drain(destination))
    }

    @Test
    fun swapRedBlueLeavesAlphaAlone() {
        val frame = frameInfo(width = 1, height = 1)
        val source = buffer(10, 20, 30, 40)
        val destination = ByteBuffer.allocate(4)

        FrameConverter.copyPacked(
            frame = frame,
            source = source,
            step = 1,
            destination = destination,
            swapRedBlue = true,
        )

        assertArrayEquals(byteArrayOf(30, 20, 10, 40), drain(destination))
    }

    @Test
    fun downsampleSamplesEveryNthPixel() {
        val frame = frameInfo(width = 4, height = 4)
        val source = ByteBuffer.allocate(frame.packedByteCount)
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                val value = (row * 10 + column).toByte()
                source.put(value)
                source.put(value)
                source.put(value)
                source.put(ALPHA)
            }
        }
        source.position(0)
        val step = FrameConverter.downsampleStep(4, 4, maxEdge = 2)
        assertEquals(2, step)
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, step))

        val written = FrameConverter.copyPacked(frame, source, step, destination)

        assertEquals(16, written)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, ALPHA, 2, 2, 2, ALPHA, 20, 20, 20, ALPHA, 22, 22, 22, ALPHA),
            drain(destination),
        )
    }

    @Test
    fun oddSizesRoundTheOutputUp() {
        val frame = frameInfo(width = 3, height = 3)
        val source = ByteBuffer.allocate(frame.packedByteCount)
        for (row in 0 until 3) {
            for (column in 0 until 3) {
                val value = (row * 10 + column).toByte()
                source.put(value)
                source.put(value)
                source.put(value)
                source.put(ALPHA)
            }
        }
        source.position(0)
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 2))

        val written = FrameConverter.copyPacked(frame, source, step = 2, destination = destination)

        assertEquals(2, FrameConverter.outputWidth(3, 2))
        assertEquals(2, FrameConverter.outputHeight(3, 2))
        assertEquals(16, written)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, ALPHA, 2, 2, 2, ALPHA, 20, 20, 20, ALPHA, 22, 22, 22, ALPHA),
            drain(destination),
        )
    }

    @Test
    fun sourcePositionIsHonouredAndLeftUntouched() {
        val frame = frameInfo(width = 1, height = 1)
        val source = buffer(FILL, FILL, FILL, FILL, 1, 2, 3, 4)
        source.position(4)
        val destination = ByteBuffer.allocate(4)

        FrameConverter.copyPacked(frame, source, step = 1, destination = destination)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4), drain(destination))
        assertEquals("the caller's position must not move", 4, source.position())
    }

    @Test
    fun finalRowNeedsOnlyFourBytesOfItsLastPixel() {
        // width 2, pixelStride 8, rowStride 16: the plane ends immediately after the last pixel's
        // four RGBA bytes, so neither the interleave padding after it nor the row padding behind
        // it exists. This is the minimum a plane can legally expose.
        val frame = frameInfo(width = 2, height = 2, rowStride = 16, pixelStride = 8)
        val source = buffer(
            1, 2, 3, 4, PAD, PAD, PAD, PAD, 5, 6, 7, 8, PAD, PAD, PAD, PAD,
            9, 10, 11, 12, PAD, PAD, PAD, PAD, 13, 14, 15, 16,
        )
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 1))

        // (2 - 1) * 16 + (2 - 1) * 8 + 4 = 28, not the 32 a full final pixelStride would demand.
        assertEquals(28L, FrameConverter.requiredSourceBytes(frame))
        assertEquals(28, source.limit())
        assertNull(FrameConverter.validationProblem(frame, source, 1, destination))

        FrameConverter.copyPacked(frame, source, step = 1, destination = destination)

        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16),
            drain(destination),
        )
    }

    @Test
    fun finalRowOneByteShortIsStillRejected() {
        val frame = frameInfo(width = 2, height = 2, rowStride = 16, pixelStride = 8)
        val source = buffer(
            1, 2, 3, 4, PAD, PAD, PAD, PAD, 5, 6, 7, 8, PAD, PAD, PAD, PAD,
            9, 10, 11, 12, PAD, PAD, PAD, PAD, 13, 14, 15, 16,
        )
        source.limit(27)
        val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, 1))

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("source exposes 27 readable bytes, 28 required"))
    }

    @Test
    fun sourceLimitIsHonoured() {
        val frame = frameInfo(width = 2, height = 2)
        val source = buffer(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)
        val destination = ByteBuffer.allocate(16)

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("source exposes"))
        assertThrows(IllegalArgumentException::class.java) {
            FrameConverter.copyPacked(frame, source, step = 1, destination = destination)
        }
    }

    @Test
    fun destinationTooSmallIsRejected() {
        val frame = frameInfo(width = 2, height = 2)
        val source = buffer(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val destination = ByteBuffer.allocate(15)

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("destination"))
        assertThrows(IllegalArgumentException::class.java) {
            FrameConverter.copyPacked(frame, source, step = 1, destination = destination)
        }
    }

    @Test
    fun unsupportedPixelFormatIsRejected() {
        val frame = frameInfo(width = 1, height = 1, pixelFormat = FramePixelFormat.RGB_565)
        val source = buffer(1, 2, 3, 4)
        val destination = ByteBuffer.allocate(4)

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("RGB_565"))
    }

    @Test
    fun rowStrideShorterThanARowIsRejected() {
        val frame = frameInfo(width = 2, height = 1, rowStride = 4)
        val source = buffer(1, 2, 3, 4, 5, 6, 7, 8)
        val destination = ByteBuffer.allocate(8)

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("rowStride"))
    }

    @Test
    fun pixelStrideSmallerThanFourIsRejected() {
        val frame = frameInfo(width = 2, height = 1, rowStride = 4, pixelStride = 2)
        val source = buffer(1, 2, 3, 4)
        val destination = ByteBuffer.allocate(8)

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("pixelStride"))
    }

    @Test
    fun invalidFrameSizeIsRejected() {
        val frame = frameInfo(width = 0, height = 0)
        val source = buffer(1, 2, 3, 4)
        val destination = ByteBuffer.allocate(16)

        val problem = FrameConverter.validationProblem(frame, source, 1, destination)

        assertNotNull(problem)
        assertTrue(problem!!.contains("invalid frame size"))
    }

    @Test
    fun zeroStepIsRejected() {
        val frame = frameInfo(width = 1, height = 1)
        val source = buffer(1, 2, 3, 4)
        val destination = ByteBuffer.allocate(4)

        assertNotNull(FrameConverter.validationProblem(frame, source, 0, destination))
        assertThrows(IllegalArgumentException::class.java) {
            FrameConverter.copyPacked(frame, source, step = 0, destination = destination)
        }
    }

    @Test
    fun requiredBytesMatchesBytesWritten() {
        val frame = frameInfo(width = 108, height = 240)
        val source = ByteBuffer.allocate(frame.packedByteCount)
        repeat(frame.packedByteCount) { source.put(ALPHA) }
        source.position(0)

        for (step in listOf(1, 5)) {
            val destination = ByteBuffer.allocate(FrameConverter.requiredBytes(frame, step))
            val written = FrameConverter.copyPacked(frame, source, step, destination)
            assertEquals(FrameConverter.requiredBytes(frame, step), written)
        }

        assertEquals(22, FrameConverter.outputWidth(108, 5))
        assertEquals(48, FrameConverter.outputHeight(240, 5))
    }

    @Test
    fun downsampleStepKeepsTheLongEdgeWithinTheBudget() {
        assertEquals(5, FrameConverter.downsampleStep(1080, 2400, maxEdge = 480))
        assertEquals(1, FrameConverter.downsampleStep(480, 480, maxEdge = 480))
        assertEquals(2, FrameConverter.downsampleStep(481, 300, maxEdge = 480))
        assertEquals(1, FrameConverter.downsampleStep(0, 0, maxEdge = 480))
        assertEquals(1, FrameConverter.downsampleStep(100, 100, maxEdge = 0))
    }

    @Test
    fun outputSizesRoundUpAndNeverHitZero() {
        assertEquals(2, FrameConverter.outputWidth(3, 2))
        assertEquals(3, FrameConverter.outputWidth(3, 1))
        assertEquals(1, FrameConverter.outputWidth(4, 4))
        assertEquals(0, FrameConverter.outputWidth(0, 4))
        assertThrows(IllegalArgumentException::class.java) {
            FrameConverter.outputWidth(10, 0)
        }
    }

    // --- helpers ---------------------------------------------------------------------------

    private fun frameInfo(
        width: Int,
        height: Int,
        rowStride: Int = width * FrameConverter.BYTES_PER_PIXEL,
        pixelStride: Int = FrameConverter.BYTES_PER_PIXEL,
        pixelFormat: Int = FramePixelFormat.RGBA_8888,
    ) = FrameInfo(
        width = width,
        height = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
        timestampNanos = 1_000_000L,
        pixelFormat = pixelFormat,
    )

    private fun buffer(vararg values: Int): ByteBuffer =
        ByteBuffer.allocate(values.size).apply {
            values.forEach { put(it.toByte()) }
            position(0)
        }

    private fun drain(destination: ByteBuffer): ByteArray {
        destination.position(0)
        val out = ByteArray(destination.remaining())
        destination.get(out)
        return out
    }

    private companion object {
        /** Not a valid signal value; stands in for GPU row/interleave padding. */
        const val PAD = 0xEE
        const val FILL = 0xAA
        const val ALPHA = 0xFF.toByte()
    }
}
