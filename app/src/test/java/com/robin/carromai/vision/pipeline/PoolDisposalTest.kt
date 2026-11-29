package com.robin.carromai.vision.pipeline

import com.robin.carromai.vision.buffer.RgbaFramePool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [PoolDisposal], the rule that decides when the RGBA pool may be dropped.
 *
 * `VisionEngine` needs a `HandlerThread` and cannot be constructed on the JVM, but the decision it
 * follows is pure, and that decision is the whole safety property: never dispose while a thread that
 * might be decoding is still alive.
 */
class PoolDisposalTest {

    @Test
    fun `a dead thread disposes inline whatever the post did`() {
        assertEquals(
            DisposeAction.INLINE,
            PoolDisposal.decide(DisposePost.FAILED, threadStillAlive = false),
        )
        assertEquals(
            DisposeAction.INLINE,
            PoolDisposal.decide(DisposePost.ACCEPTED, threadStillAlive = false),
        )
        assertEquals(
            "nothing can be decoding yet, so nothing is at risk",
            DisposeAction.INLINE,
            PoolDisposal.decide(DisposePost.NOT_ATTEMPTED, threadStillAlive = false),
        )
    }

    @Test
    fun `an accepted post lets the queued runnable dispose after the final drain`() {
        assertEquals(
            DisposeAction.POSTED,
            PoolDisposal.decide(DisposePost.ACCEPTED, threadStillAlive = true),
        )
    }

    @Test
    fun `a failed post never disposes under a live thread`() {
        assertEquals(
            "a failed post is not proof that no decode is running",
            DisposeAction.ABANDONED,
            PoolDisposal.decide(DisposePost.FAILED, threadStillAlive = true),
        )
        assertEquals(
            DisposeAction.ABANDONED,
            PoolDisposal.decide(DisposePost.NOT_ATTEMPTED, threadStillAlive = true),
        )
        assertEquals(
            DisposeAction.ABANDONED,
            PoolDisposal.decide(DisposePost.ATTEMPTING, threadStillAlive = true),
        )
    }

    @Test
    fun `a lease outlives a closed pool without its buffer being disturbed`() {
        // Models what the queued disposal runnable does: it closes the pool. A decode that had
        // already acquired a lease keeps reading a valid, private buffer, and its release is inert
        // instead of re-pooling the buffer.
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(2, 2)!!
        lease.buffer.put(0, 0x42.toByte())

        pool.close()

        assertTrue(pool.isClosed)
        assertTrue("no borrow is open, so the free list is already dropped", pool.isDisposed)
        assertEquals("the lease still owns its pixels", 0x42, lease.buffer.get(0).toInt() and 0xFF)

        pool.release(lease)

        assertEquals("a post-close release is inert", 0, pool.available)
        assertEquals(0x42, lease.buffer.get(0).toInt() and 0xFF)
    }

    @Test
    fun `an outstanding borrow keeps the free list alive until it ends`() {
        // The sink holds a borrow for a whole capture session; the analysis side closing the pool
        // must not yank the buffers out from under it.
        val pool = RgbaFramePool(capacity = 2)
        pool.release(pool.tryAcquire(2, 2)!!)
        assertTrue(pool.tryBorrow())

        pool.close()

        assertTrue(pool.isClosed)
        assertEquals("the buffers are still there for the borrower", 2, pool.available)
        assertTrue("but no new lease is granted", pool.tryAcquire(2, 2) == null)

        pool.endBorrow()

        assertTrue(pool.isDisposed)
        assertEquals(0, pool.available)
    }

    @Test
    fun `a lease's buffer is still readable after disposal`() {
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(1, 1)!!
        lease.buffer.put(0, 0x7F.toByte())

        pool.close()

        val copy = ByteArray(4)
        lease.buffer.duplicate().get(copy)
        assertEquals(0x7F, copy[0].toInt() and 0xFF)
    }
}
