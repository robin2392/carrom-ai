package com.robin.carromai.vision.pipeline

import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.FramePixelFormat
import com.robin.carromai.vision.buffer.RgbaFramePool
import com.robin.carromai.vision.source.RawFrameSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * What happens to frames and leases when the capture geometry changes underneath the pipeline
 * (proposal §9.5): the frame queued for the old configuration must be released, an old-size frame
 * must be refused before it takes a lease, and a lease that a running decode still holds must be
 * retired rather than handed to a new-configuration frame.
 */
class RawFrameReconfigurationTest {

    private fun info(width: Int, height: Int, frameIndex: Long = 0L) = FrameInfo(
        width = width,
        height = height,
        rowStride = width * 4,
        pixelStride = 4,
        timestampNanos = 0L,
        pixelFormat = FramePixelFormat.RGBA_8888,
        frameIndex = frameIndex,
    )

    private fun plane(width: Int, height: Int, value: Int = 0x40): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(width * 4 * height)
        for (index in 0 until width * height) {
            buffer.put(index * 4, value.toByte())
            buffer.put(index * 4 + 1, value.toByte())
            buffer.put(index * 4 + 2, value.toByte())
            buffer.put(index * 4 + 3, 0xFF.toByte())
        }
        buffer.clear()
        return buffer
    }

    private fun sink(pool: RgbaFramePool, width: Int, height: Int) = RawFrameSink(
        pool = pool,
        sourceWidth = width,
        sourceHeight = height,
        intervalNanos = 0L,
        logEveryCopies = 0L,
        drainImmediately = false,
    )

    private fun drain(pool: RgbaFramePool, onDecoded: (RawAnalysis) -> Unit = {}) = RawFrameDrain(
        pool = pool,
        maxEdgePx = 720,
        logEveryFrames = 0L,
        onDecoded = onDecoded,
    )

    @Test
    fun `a resize releases the frame queued for the old geometry`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)

        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        assertEquals("one frame waits in the slot", 1, pool.available)

        sink.onSourceSizeChanged(8, 8)

        assertEquals("the queued old-size frame is released", 1, sink.cleared)
        assertEquals(2, pool.available)
    }

    @Test
    fun `an old-size frame arriving after the resize is refused without a lease`() {
        val pool = RgbaFramePool(capacity = 2)
        // Warm the pool so "no buffer taken" is observable: allocation is lazy on first acquire.
        pool.release(pool.tryAcquire(4, 4)!!)
        val sink = sink(pool, 4, 4)
        val allocationsBefore = pool.allocations

        sink.onSourceSizeChanged(8, 8)

        assertFalse("the old geometry is no longer copied", sink.onFrame(info(4, 4), plane(4, 4)))
        assertEquals(1, sink.rejectedSize)
        assertEquals("a refused size takes no buffer", 2, pool.available)
        assertEquals(allocationsBefore, pool.allocations)
    }

    @Test
    fun `the new geometry is accepted and decoded at the new size`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        val drain = drain(pool)
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        assertTrue(drain.drain())
        assertEquals(2, pool.available)

        sink.onSourceSizeChanged(8, 8)

        assertTrue(sink.onFrame(info(8, 8, frameIndex = 1), plane(8, 8)))
        assertTrue(drain.drain())

        assertEquals(2, drain.decoded)
        assertEquals(2, pool.available)
        // Two buffers for the old size, two for the new one: the old generation was retired.
        assertEquals(4, pool.allocations)
    }

    @Test
    fun `the analysis image follows the new geometry`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        var size = 0 to 0
        val drain = drain(pool, onDecoded = { size = it.analysis.width to it.analysis.height })
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        assertTrue(drain.drain())
        assertEquals(4 to 4, size)

        sink.onSourceSizeChanged(12, 6)
        assertTrue(sink.onFrame(info(12, 6, frameIndex = 1), plane(12, 6)))
        assertTrue(drain.drain())
        assertEquals("the destination is reallocated for the new size", 12 to 6, size)
    }

    @Test
    fun `a lease held by a running decode is retired by the geometry change`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        var resized = false
        val drain = drain(
            pool,
            onDecoded = {
                // The resize lands while the drain still owns its lease.
                sink.onSourceSizeChanged(8, 8)
                resized = true
            },
        )
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        assertTrue(drain.drain())
        assertTrue(resized)
        assertEquals("the resize had no queued frame to clear", 0, sink.cleared)
        assertEquals("the decoded lease went back", 2, pool.available)

        // The first new-size acquire retires the old generation; nothing old-size can be handed out.
        assertTrue(sink.onFrame(info(8, 8), plane(8, 8)))
        val lease = sink.poll()!!
        assertEquals(8, lease.lease.width)
        assertEquals(8, lease.lease.height)
        assertEquals(4, pool.allocations)
        pool.release(lease.lease)
        assertEquals(2, pool.available)
        assertEquals("a released old lease is dead, not pooled twice", 2, pool.available)
    }

    @Test
    fun `a drain that runs after the resize finds nothing to decode`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        val drain = drain(pool)
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), plane(4, 4)))
        sink.onSourceSizeChanged(8, 8)

        assertFalse(drain.drain())
        assertEquals(0, drain.decoded)
        assertEquals(2, pool.available)
    }

    @Test
    fun `newest wins still holds in the new configuration`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        val drain = drain(pool)
        drain.start()
        drain.attach(sink)
        sink.onSourceSizeChanged(8, 8)

        assertTrue(sink.onFrame(info(8, 8, frameIndex = 1), plane(8, 8)))
        assertTrue(sink.onFrame(info(8, 8, frameIndex = 2), plane(8, 8)))
        assertEquals(1, sink.evicted)
        assertEquals(1, pool.available)

        assertTrue(drain.drain())
        assertFalse("the slot never holds two frames", drain.drain())
        assertEquals(2, pool.available)
    }
}
