package com.robin.carromai.vision.pipeline

import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.FramePixelFormat
import com.robin.carromai.vision.buffer.RgbaFramePool
import com.robin.carromai.vision.preprocess.ArgbGrayConverter
import com.robin.carromai.vision.source.RawFrameSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Step 9's integration contract: the sink offers, the drain polls, the sampler converts, the pool
 * gets its lease back.
 *
 * Every test uses the real [RawFrameSink], [RawFrameSlot] and [RgbaFramePool] - only the looper is
 * missing - so "every acquisition is released exactly once" is checked against the pool's own
 * counters instead of a mock.
 */
class RawFrameDrainTest {

    private fun info(width: Int, height: Int, frameIndex: Long = 0L) = FrameInfo(
        width = width,
        height = height,
        rowStride = width * 4,
        pixelStride = 4,
        timestampNanos = 0L,
        pixelFormat = FramePixelFormat.RGBA_8888,
        frameIndex = frameIndex,
    )

    /** A plane whose every pixel is one colour, so one luma value checks the whole image. */
    private fun flatPlane(width: Int, height: Int, red: Int, green: Int, blue: Int): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(width * 4 * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = (y * width + x) * 4
                buffer.put(index, red.toByte())
                buffer.put(index + 1, green.toByte())
                buffer.put(index + 2, blue.toByte())
                buffer.put(index + 3, 0xFF.toByte())
            }
        }
        buffer.clear()
        return buffer
    }

    private fun sink(
        pool: RgbaFramePool,
        width: Int,
        height: Int,
        onQueued: () -> Unit = {},
    ) = RawFrameSink(
        pool = pool,
        sourceWidth = width,
        sourceHeight = height,
        intervalNanos = 0L,
        logEveryCopies = 0L,
        drainImmediately = false,
        onQueued = onQueued,
    )

    private fun drain(
        pool: RgbaFramePool,
        maxEdgePx: Int = 720,
        schedule: () -> Boolean = { true },
        onDecoded: (RawAnalysis) -> Unit = {},
    ) = RawFrameDrain(
        pool = pool,
        maxEdgePx = maxEdgePx,
        logEveryFrames = 0L,
        schedule = schedule,
        onDecoded = onDecoded,
    )

    @Test
    fun `a copied frame is sampled and its lease returns to the pool`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 8, 8)
        var decoded: RawAnalysis? = null
        val drain = drain(pool, onDecoded = { decoded = it })
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(8, 8), flatPlane(8, 8, 255, 0, 0)))
        assertTrue(drain.drain())

        val result = decoded!!
        assertEquals(8, result.analysis.width)
        assertEquals(8, result.analysis.height)
        // Red is 0xFF0000 through ArgbGrayConverter's weights: the sampler's promise from Step 3.
        val expected = ArgbGrayConverter.grayOf(0xFF0000)
        assertEquals(expected, result.analysis.buffer.get(0).toInt() and 0xFF)
        assertEquals("the lease must be back", 2, pool.available)
        assertEquals(1, drain.decoded)
    }

    @Test
    fun `the consumer sees a live lease and the pool only after the callback`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        var availableInside = -1
        var checkedOutInside = false

        val drain = drain(
            pool,
            onDecoded = { result ->
                availableInside = pool.available
                checkedOutInside = result.lease.checkedOut
            },
        )
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), flatPlane(4, 4, 0, 255, 0)))
        assertTrue(drain.drain())

        assertTrue("the lease is still checked out during the callback", checkedOutInside)
        assertEquals("one buffer is out until the callback returns", 1, availableInside)
        assertEquals(2, pool.available)
    }

    @Test
    fun `a newer frame displaces the waiting one and the displaced lease returns`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        val drain = drain(pool)
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4, frameIndex = 1), flatPlane(4, 4, 255, 0, 0)))
        assertTrue(sink.onFrame(info(4, 4, frameIndex = 2), flatPlane(4, 4, 0, 0, 255)))

        assertEquals("the first frame is displaced, not queued", 1, sink.evicted)
        assertEquals("one buffer waits in the slot", 1, pool.available)

        assertTrue(drain.drain())

        assertEquals(1, drain.decoded)
        assertEquals(2, pool.available)
        // A second drain finds nothing: newest-wins leaves at most one frame to take.
        assertFalse(drain.drain())
        assertEquals(2, pool.available)
    }

    @Test
    fun `a frame from a retired session is released without decoding`() {
        val pool = RgbaFramePool(capacity = 2)
        val lease = pool.tryAcquire(2, 2)!!
        val source = FakeSource(RawFrame(lease, info(2, 2), session = 7L), open = false)
        var calls = 0

        val drain = drain(pool, onDecoded = { calls++ })
        drain.start()
        drain.attach(source)

        assertFalse(drain.drain())
        assertEquals(0, calls)
        assertEquals(1, drain.stale)
        assertEquals("the stale frame's lease must come back", 2, pool.available)
    }

    @Test
    fun `a frame that cannot be sampled is counted, released, and the next one still decodes`() {
        val pool = RgbaFramePool(capacity = 2)
        // A 2x2 lease described as 4x4: the sampler's bounds check must refuse it.
        val undersized = pool.tryAcquire(2, 2)!!
        val source = FakeSource(RawFrame(undersized, info(4, 4), session = 1L))

        val drain = drain(pool)
        drain.start()
        drain.attach(source)

        assertFalse(drain.drain())
        assertEquals(1, drain.failures)
        assertEquals(2, pool.available)

        val sink = sink(pool, 4, 4)
        drain.attach(sink)
        assertTrue(sink.onFrame(info(4, 4), flatPlane(4, 4, 10, 20, 30)))
        assertTrue("one bad frame must not stop the stream", drain.drain())
        assertEquals(1, drain.decoded)
        assertEquals(2, pool.available)
    }

    @Test
    fun `a stopping drain releases its pending frame without decoding`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        val drain = drain(pool)
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), flatPlane(4, 4, 1, 2, 3)))
        assertEquals(1, pool.available)

        // The drain was queued but analysis stopped first: the frame is released, not decoded.
        drain.stop()

        assertFalse(drain.drain())
        assertEquals(0, drain.decoded)
        assertEquals(1, drain.inactive)
        assertEquals(2, pool.available)
    }

    @Test
    fun `a throwing consumer still releases the lease`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 4, 4)
        val drain = drain(pool, onDecoded = { error("consumer failed") })
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(4, 4), flatPlane(4, 4, 5, 5, 5)))

        assertFalse("a failing consumer must not propagate", drain.drain())
        assertEquals(1, drain.failures)
        assertEquals(2, pool.available)
    }

    @Test
    fun `requesting a drain posts once per call, and never after stop`() {
        val pool = RgbaFramePool(capacity = 2)
        val posts = AtomicInteger()
        val drain = drain(pool, schedule = { posts.incrementAndGet(); true })

        assertFalse("a stopped drain never posts", drain.requestDrain())
        assertEquals(0, posts.get())

        drain.start()

        assertTrue(drain.requestDrain())
        assertTrue(drain.requestDrain())
        assertEquals("every call is one post", 2, posts.get())

        drain.stop()

        assertFalse(drain.requestDrain())
        assertEquals(2, posts.get())
    }

    @Test
    fun `a refused post is reported and costs nothing`() {
        val pool = RgbaFramePool(capacity = 2)
        val drain = drain(pool, schedule = { false })
        drain.start()

        assertFalse(drain.requestDrain())
    }

    @Test
    fun `the analysis image keeps the long edge within the configured maximum`() {
        val pool = RgbaFramePool(capacity = 2)
        val sink = sink(pool, 40, 20)
        var size: Pair<Int, Int>? = null

        val drain = drain(pool, maxEdgePx = 10, onDecoded = { size = it.analysis.width to it.analysis.height })
        drain.start()
        drain.attach(sink)

        assertTrue(sink.onFrame(info(40, 20), flatPlane(40, 20, 200, 100, 50)))
        assertTrue(drain.drain())

        assertNotNull(size)
        assertEquals("step 4 of 40x20", 10 to 5, size)
        assertEquals(2, pool.available)
    }

    /** A source with one frame and a fixed "is this session open" answer. */
    private class FakeSource(
        private var next: RawFrame?,
        private val open: Boolean = true,
    ) : RawFrameSource {

        override fun poll(): RawFrame? {
            val frame = next
            next = null
            return frame
        }

        override fun isOpen(session: Long): Boolean = open
    }
}
