package com.robin.carromai.vision.source

import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.FramePixelFormat
import com.robin.carromai.vision.buffer.RgbaFramePool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Ownership and copy tests for [RawFrameSink].
 *
 * `RawFrameSink` is plain Kotlin on purpose, so the whole contract - the 2 FPS gate, the size
 * rejection, the copy's stride handling, and "every acquired lease comes back" - is verified here
 * without a device. The device run then measures the same paths at 1272x2772.
 */
class RawFrameSinkTest {

    private fun info(
        width: Int,
        height: Int,
        rowStride: Int = width * 4,
        pixelStride: Int = 4,
        timestampNanos: Long = 0L,
    ) = FrameInfo(
        width = width,
        height = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
        timestampNanos = timestampNanos,
        pixelFormat = FramePixelFormat.RGBA_8888,
    )

    /** A plane filled with a deterministic per-pixel pattern, with optional padding. */
    private fun plane(
        width: Int,
        height: Int,
        rowStride: Int = width * 4,
        pixelStride: Int = 4,
    ): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * rowStride + x * pixelStride
                buffer.put(index, (x + 1).toByte())
                buffer.put(index + 1, (y + 1).toByte())
                buffer.put(index + 2, (x + y + 3).toByte())
                buffer.put(index + 3, 0xFF.toByte())
            }
        }
        buffer.clear()
        return buffer
    }

    /** The packed RGBA the sink should have produced for [width] x [height]. */
    private fun expectedPacked(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(width * height * 4)
        var index = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                bytes[index] = (x + 1).toByte()
                bytes[index + 1] = (y + 1).toByte()
                bytes[index + 2] = (x + y + 3).toByte()
                bytes[index + 3] = 0xFF.toByte()
                index += 4
            }
        }
        return bytes
    }

    /** Long interval so every frame passes; the throttle has its own tests below. */
    private fun fastSink(pool: RgbaFramePool, width: Int, height: Int) =
        RawFrameSink(pool, width, height, intervalNanos = 0L, logEveryCopies = 0L)

    @Test
    fun `a packed frame is copied with its row stride honoured`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = fastSink(pool, 3, 2)
        val padding = 12
        val source = plane(3, 2, rowStride = 3 * 4 + padding)

        assertTrue(sink.onFrame(info(3, 2, rowStride = 3 * 4 + padding), source))

        assertEquals(1, sink.accepted)
        assertEquals(0, sink.failures)
        // The log-only consumer returned the lease, so the pool is whole again.
        assertEquals(1, pool.available)
    }

    @Test
    fun `the copied bytes are exactly the packed frame, padding excluded`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = fastSink(pool, 3, 2)
        val padding = 20
        val rowStride = 3 * 4 + padding
        val source = plane(3, 2, rowStride = rowStride)
        // Dirt in the padding must never reach the destination.
        for (y in 0 until 2) {
            for (i in 3 * 4 until rowStride) source.put(y * rowStride + i, 0xEE.toByte())
        }

        assertTrue(sink.onFrame(info(3, 2, rowStride = rowStride), source))

        // The log-only consumer returned the lease, so the pool hands back the very buffer the
        // sink wrote into: its contents are the assertion.
        assertEquals(1, pool.available)
        val lease = pool.tryAcquire(3, 2)!!
        val copied = ByteArray(lease.byteCount)
        lease.buffer.duplicate().get(copied)
        pool.release(lease)

        assertEquals(expectedPacked(3, 2).toList(), copied.toList())
    }

    @Test
    fun `a wider pixel stride is copied pixel by pixel`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = fastSink(pool, 2, 2)
        val pixelStride = 8
        val rowStride = 2 * pixelStride
        val source = plane(2, 2, rowStride = rowStride, pixelStride = pixelStride)
        // Interleave padding, which a naive row copy would have copied as pixels.
        for (y in 0 until 2) {
            for (x in 0 until 2) {
                val base = y * rowStride + x * pixelStride
                for (extra in 4 until pixelStride) source.put(base + extra, 0xEE.toByte())
            }
        }

        assertTrue(sink.onFrame(info(2, 2, rowStride = rowStride, pixelStride = pixelStride), source))

        assertEquals(1, sink.accepted)
        assertEquals(0, sink.failures)

        val lease = pool.tryAcquire(2, 2)!!
        val copied = ByteArray(lease.byteCount)
        lease.buffer.duplicate().get(copied)
        pool.release(lease)

        assertEquals(expectedPacked(2, 2).toList(), copied.toList())
    }

    @Test
    fun `a plane too short for the frame is refused and the lease returns`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = fastSink(pool, 4, 4)
        val source = plane(4, 4)
        source.limit(4 * 16 - 1)

        assertFalse(sink.onFrame(info(4, 4), source))

        assertEquals(1, sink.failures)
        assertEquals("a refused copy must not keep the buffer", 1, pool.available)
    }

    @Test
    fun `the second frame inside the interval is throttled`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = RawFrameSink(pool, 2, 2, intervalNanos = 500_000_000L, logEveryCopies = 0L)
        val source = plane(2, 2)

        assertTrue(sink.onFrame(info(2, 2, timestampNanos = 1_000_000_000L), source))
        assertFalse(sink.onFrame(info(2, 2, timestampNanos = 1_300_000_000L), source))
        assertFalse(sink.onFrame(info(2, 2, timestampNanos = 1_499_999_999L), source))
        assertTrue(sink.onFrame(info(2, 2, timestampNanos = 1_500_000_000L), source))

        assertEquals(2, sink.accepted)
        assertEquals(2, sink.throttled)
    }

    @Test
    fun `a frame of the wrong geometry is rejected before a buffer is taken`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = fastSink(pool, 8, 8)

        assertFalse(sink.onFrame(info(9, 8), plane(9, 8)))

        assertEquals(1, sink.rejectedSize)
        // The pool allocates lazily, so "nothing taken" shows up as zero allocations and an empty
        // free list - not as a full one.
        assertEquals("no buffer was ever allocated", 0, pool.allocations)
        assertEquals(0, pool.available)
    }

    @Test
    fun `a frame is dropped when both buffers are busy`() {
        val pool = RgbaFramePool(capacity = 2)
        val held = listOf(pool.tryAcquire(4, 4)!!, pool.tryAcquire(4, 4)!!)
        val sink = fastSink(pool, 4, 4)

        assertFalse(sink.onFrame(info(4, 4), plane(4, 4)))

        assertEquals(1, sink.droppedNoBuffer)
        assertEquals(0, sink.accepted)

        held.forEach(pool::release)
        assertEquals(2, pool.available)
    }

    @Test
    fun `every accepted frame returns its lease and no extra allocation happens`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = fastSink(pool, 4, 3)
        val source = plane(4, 3)

        repeat(50) { sink.onFrame(info(4, 3), source) }

        assertEquals(50, sink.accepted)
        assertEquals("both buffers are back", 2, pool.available)
        assertEquals("allocated once, never per frame", 2, pool.allocations)
        assertEquals(0, sink.failures)
    }

    @Test
    fun `close returns a queued lease and ends the borrow`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = RawFrameSink(
            pool,
            4,
            4,
            intervalNanos = 0L,
            logEveryCopies = 0L,
            drainImmediately = false,
        )
        assertEquals(1, pool.borrowCount)

        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        assertEquals("the lease is waiting in the slot", 1, pool.available)

        sink.close()

        assertEquals("close hands the queued lease back", 2, pool.available)
        assertEquals("one lease was released by close", 1, sink.cleared)
        assertEquals("the borrow is ended", 0, pool.borrowCount)
        assertTrue(sink.isClosed)
        assertFalse("a closed sink takes nothing", sink.onFrame(info(4, 4), plane(4, 4)))
        assertEquals(1, sink.accepted)
    }

    @Test
    fun `close is idempotent and safe without frames`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = fastSink(pool, 2, 2)

        sink.close()
        sink.close()

        assertEquals(0, pool.borrowCount)
        assertEquals("nothing was ever allocated, so nothing is free", 0, pool.available)
        assertEquals(0, pool.allocations)
    }

    @Test
    fun `a size change retires the queued lease and accepts the new geometry`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = RawFrameSink(
            pool,
            4,
            4,
            intervalNanos = 0L,
            logEveryCopies = 0L,
            drainImmediately = false,
        )
        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        assertEquals(1, pool.available)

        sink.onSourceSizeChanged(6, 5)

        assertEquals("the old-geometry lease is released", 2, pool.available)
        assertEquals(1, sink.cleared)
        assertFalse("the old size is no longer accepted", sink.onFrame(info(4, 4), plane(4, 4)))
        assertTrue(sink.onFrame(info(6, 5), plane(6, 5)))
    }

    @Test
    fun `a sink whose analysis side already stopped stops itself`() {
        val pool = RgbaFramePool(capacity = 1)
        val sink = fastSink(pool, 2, 2)
        pool.close()

        assertFalse(sink.onFrame(info(2, 2), plane(2, 2)))

        assertTrue(sink.isClosed)
        assertEquals("the borrow ended, so disposal was not deferred forever", 0, pool.borrowCount)
        assertTrue(pool.isDisposed)
    }
}
