package com.robin.carromai.vision.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RgbaFramePoolTest {

    @Test
    fun `hands out distinct tightly packed buffers up to capacity`() {
        val pool = RgbaFramePool(capacity = 2)

        val first = pool.tryAcquire(4, 3)!!
        val second = pool.tryAcquire(4, 3)!!

        assertNotSame(first.buffer, second.buffer)
        assertEquals("2 buffers allocated up front", 2, pool.allocations)
        assertEquals(0, pool.available)
        assertEquals(4 * 4, first.strideBytes)
        assertEquals(4 * 3 * 4, first.byteCount)
        assertEquals("the direct buffer is exactly the frame", first.byteCount, first.buffer.capacity())
        assertTrue("frame memory is off-heap", first.buffer.isDirect)
        assertEquals(4, first.width)
        assertEquals(3, first.height)
    }

    @Test
    fun `a fresh lease starts with the whole buffer readable`() {
        val pool = RgbaFramePool(capacity = 1)

        val lease = pool.tryAcquire(5, 2)!!

        assertEquals(0, lease.buffer.position())
        assertEquals(lease.byteCount, lease.buffer.limit())
    }

    @Test
    fun `returns null when every buffer is leased`() {
        val pool = RgbaFramePool(capacity = 2)

        pool.tryAcquire(4, 4)
        pool.tryAcquire(4, 4)

        assertNull("analysis must drop rather than wait", pool.tryAcquire(4, 4))
    }

    @Test
    fun `a released buffer is reused`() {
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!

        assertEquals(0, pool.available)
        pool.release(lease)
        assertEquals(1, pool.available)

        assertSame("the buffer itself is reused", lease.buffer, pool.tryAcquire(4, 4)!!.buffer)
    }

    @Test
    fun `does not allocate per frame`() {
        val pool = RgbaFramePool(capacity = 2)

        repeat(50) {
            val lease = pool.tryAcquire(8, 6)!!
            pool.release(lease)
        }

        assertEquals(2, pool.allocations)
        assertEquals(0, pool.reallocations)
    }

    @Test
    fun `a size change reallocates exactly once`() {
        val pool = RgbaFramePool(capacity = 2)
        pool.release(pool.tryAcquire(4, 4)!!)

        pool.release(pool.tryAcquire(8, 8)!!)

        assertEquals(1, pool.reallocations)
        assertEquals(4, pool.allocations)
        assertEquals(8, pool.tryAcquire(8, 8)!!.width)
    }

    @Test
    fun `a duplicate release does not duplicate the buffer`() {
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!

        pool.release(lease)
        pool.release(lease)
        pool.release(lease)

        assertEquals(1, pool.available)
        assertSame(lease.buffer, pool.tryAcquire(4, 4)!!.buffer)
        assertEquals(0, pool.available)
    }

    @Test
    fun `a foreign lease with matching dimensions is ignored`() {
        val mine = RgbaFramePool(capacity = 2)
        val theirs = RgbaFramePool(capacity = 2)

        // Both pools are at 8x8, so the dimensions cannot tell the two leases apart.
        val myLease = mine.tryAcquire(8, 8)!!
        val theirLease = theirs.tryAcquire(8, 8)!!
        mine.release(myLease)

        mine.release(theirLease)

        assertEquals("ownership, not size, decides a release", 2, mine.available)
        assertSame(myLease.buffer, mine.tryAcquire(8, 8)!!.buffer)

        // The foreign pool still owns its lease and can take it back normally.
        theirs.release(theirLease)
        assertEquals(2, theirs.available)
        assertSame(theirLease.buffer, theirs.tryAcquire(8, 8)!!.buffer)
    }

    @Test
    fun `a stale release after reacquisition does not free the buffer`() {
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!
        pool.release(lease)

        val again = pool.tryAcquire(4, 4)!!
        assertNotSame("every checkout gets its own lease", lease, again)
        assertSame(lease.buffer, again.buffer)

        // A duplicate of the earlier release arrives late, while the frame is in use again.
        pool.release(lease)

        assertEquals("the buffer is still checked out", 0, pool.available)
        assertNull("a second consumer must not receive the same frame", pool.tryAcquire(4, 4))
    }

    @Test
    fun `a lease from before a size change can never return to the pool`() {
        val pool = RgbaFramePool(capacity = 1)
        val old = pool.tryAcquire(4, 4)!!

        // Forces the pool to drop the 4x4 allocation and build an 8x8 one.
        pool.release(pool.tryAcquire(8, 8)!!)
        pool.release(old)

        assertEquals("a retired lease must not be pooled", 1, pool.available)

        // Even when the size returns to the old value, the retired lease stays out for good.
        val again = pool.tryAcquire(4, 4)!!
        assertEquals(0, pool.available)

        pool.release(old)

        assertEquals("a retired lease is dead, not merely mis-sized", 0, pool.available)
        pool.release(again)
        assertEquals(1, pool.available)
    }

    @Test
    fun `active leases never expose the same buffer`() {
        val pool = RgbaFramePool(capacity = 2)

        val first = pool.tryAcquire(4, 4)!!
        val second = pool.tryAcquire(4, 4)!!

        assertNotSame(first.buffer, second.buffer)

        pool.release(first)
        val recycled = pool.tryAcquire(4, 4)!!

        assertSame("reuse is preserved", first.buffer, recycled.buffer)
        assertNotSame("a recycled buffer must not alias a live lease", second.buffer, recycled.buffer)
    }

    @Test
    fun `borrows are counted and balanced`() {
        val pool = RgbaFramePool(capacity = 1)

        assertEquals(0, pool.borrowCount)
        assertTrue(pool.tryBorrow())
        assertTrue(pool.tryBorrow())
        assertEquals(2, pool.borrowCount)

        pool.endBorrow()
        assertEquals(1, pool.borrowCount)
        pool.endBorrow()
        assertEquals(0, pool.borrowCount)
    }

    @Test
    fun `an unbalanced endBorrow is inert and never goes negative`() {
        val pool = RgbaFramePool(capacity = 1)

        pool.endBorrow()
        pool.endBorrow()

        assertEquals(0, pool.borrowCount)
        assertTrue("still open and borrowable", pool.tryBorrow())
        assertEquals(1, pool.borrowCount)
    }

    @Test
    fun `close with no borrow disposes at once`() {
        val pool = RgbaFramePool(capacity = 2)
        pool.release(pool.tryAcquire(4, 4)!!)

        pool.close()

        assertTrue(pool.isClosed)
        assertTrue(pool.isDisposed)
        assertEquals("the free list is dropped", 0, pool.available)
        assertNull("a closed pool hands out nothing", pool.tryAcquire(4, 4))
        assertFalse("and cannot be borrowed", pool.tryBorrow())
    }

    @Test
    fun `close is idempotent`() {
        val pool = RgbaFramePool(capacity = 1)

        pool.close()
        pool.close()

        assertTrue(pool.isDisposed)
        assertEquals(0, pool.borrowCount)
    }

    @Test
    fun `a lease released after close retires instead of pooling`() {
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!

        pool.close()
        pool.release(lease)

        assertFalse("the release is accepted as terminal", lease.checkedOut)
        assertEquals("but the buffer is never pooled again", 0, pool.available)
        assertNull(pool.tryAcquire(4, 4))
    }

    @Test
    fun `disposal is deferred until the last borrow ends`() {
        val pool = RgbaFramePool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!
        pool.release(lease)
        assertTrue(pool.tryBorrow())

        pool.close()

        assertTrue("closing is immediate for new work", pool.isClosed)
        assertFalse("but the buffers are still held for the borrower", pool.isDisposed)
        assertEquals("and stay accounted for", 1, pool.available)
        assertNull(pool.tryAcquire(4, 4))
        assertFalse("no second borrower while closed", pool.tryBorrow())

        pool.endBorrow()

        assertTrue("the last borrower ends the pool's life", pool.isDisposed)
        assertEquals(0, pool.available)
        assertEquals(0, pool.borrowCount)
    }

    @Test
    fun `a release during the deferred window is inert`() {
        val pool = RgbaFramePool(capacity = 2)
        val lease = pool.tryAcquire(4, 4)!!
        assertTrue(pool.tryBorrow())
        pool.close()

        pool.release(lease)

        assertFalse(lease.checkedOut)
        assertEquals("nothing is added to a closing pool", 1, pool.available)
        assertFalse(pool.isDisposed)

        pool.endBorrow()

        assertTrue(pool.isDisposed)
        assertEquals("every buffer is gone", 0, pool.available)
    }

    @Test
    fun `concurrent acquires and releases never hand out one buffer twice`() {
        val pool = RgbaFramePool(capacity = 2)
        val threadCount = 4
        val iterations = 500

        // Identity, not equality: Buffer.equals compares content, and two distinct freshly-
        // allocated buffers are both zero-filled, so an equality set would report them as aliased.
        val active = Collections.synchronizedSet(
            Collections.newSetFromMap(IdentityHashMap<java.nio.ByteBuffer, Boolean>()),
        )
        val duplicates = AtomicInteger()
        val errors = AtomicInteger()
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)

        repeat(threadCount) {
            Thread {
                try {
                    start.await()
                    repeat(iterations) {
                        val lease = pool.tryAcquire(8, 8) ?: return@repeat
                        if (!active.add(lease.buffer)) duplicates.incrementAndGet()
                        Thread.yield()
                        active.remove(lease.buffer)
                        pool.release(lease)
                    }
                } catch (t: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }.start()
        }

        start.countDown()

        assertTrue("threads must finish", done.await(30, TimeUnit.SECONDS))
        assertEquals("no buffer may be leased twice at once", 0, duplicates.get())
        assertEquals(0, errors.get())
        assertEquals("every lease returns home", 2, pool.available)
        assertEquals("no extra allocation under contention", 2, pool.allocations)
    }

    @Test
    fun `rejects non positive sizes and capacities`() {
        assertThrows(IllegalArgumentException::class.java) { RgbaFramePool(capacity = 0) }
        assertThrows(IllegalArgumentException::class.java) {
            RgbaFramePool(capacity = 1).tryAcquire(0, 4)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RgbaFramePool(capacity = 1).tryAcquire(4, -1)
        }
    }
}
