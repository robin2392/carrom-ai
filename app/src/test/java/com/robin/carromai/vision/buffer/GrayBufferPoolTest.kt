package com.robin.carromai.vision.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GrayBufferPoolTest {

    @Test
    fun `hands out distinct buffers up to capacity`() {
        val pool = GrayBufferPool(capacity = 2)

        val first = pool.tryAcquire(4, 4)
        val second = pool.tryAcquire(4, 4)

        assertNotSame(first!!.image, second!!.image)
        assertEquals(2, pool.allocations)
        assertEquals(0, pool.available)
    }

    @Test
    fun `returns null when every buffer is leased`() {
        val pool = GrayBufferPool(capacity = 2)

        pool.tryAcquire(4, 4)
        pool.tryAcquire(4, 4)

        assertNull("analysis must drop rather than wait", pool.tryAcquire(4, 4))
    }

    @Test
    fun `a released buffer is reused`() {
        val pool = GrayBufferPool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!

        assertEquals(0, pool.available)
        pool.release(lease)
        assertEquals(1, pool.available)

        assertSame("the buffer itself is reused", lease.image, pool.tryAcquire(4, 4)!!.image)
    }

    @Test
    fun `does not allocate per frame`() {
        val pool = GrayBufferPool(capacity = 2)

        repeat(50) {
            val lease = pool.tryAcquire(8, 6)!!
            pool.release(lease)
        }

        assertEquals(2, pool.allocations)
        assertEquals(0, pool.reallocations)
    }

    @Test
    fun `a size change reallocates exactly once`() {
        val pool = GrayBufferPool(capacity = 2)
        pool.release(pool.tryAcquire(4, 4)!!)

        pool.release(pool.tryAcquire(8, 8)!!)

        assertEquals(1, pool.reallocations)
        assertEquals(4, pool.allocations)
        assertEquals(8, pool.tryAcquire(8, 8)!!.image.width)
    }

    @Test
    fun `a duplicate release does not duplicate the buffer`() {
        val pool = GrayBufferPool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!

        pool.release(lease)
        pool.release(lease)

        assertEquals(1, pool.available)
    }

    @Test
    fun `a lease from another pool is ignored`() {
        val first = GrayBufferPool(capacity = 2)
        val second = GrayBufferPool(capacity = 2)
        val foreign = second.tryAcquire(8, 8)!!

        first.release(foreign)

        assertEquals("a foreign, wrongly sized lease must not enter the pool", 0, first.available)
    }

    @Test
    fun `a foreign lease with matching dimensions is ignored`() {
        val mine = GrayBufferPool(capacity = 2)
        val theirs = GrayBufferPool(capacity = 2)

        // Both pools are at 8x8, so the dimensions cannot tell the two leases apart.
        val myLease = mine.tryAcquire(8, 8)!!
        val theirLease = theirs.tryAcquire(8, 8)!!
        mine.release(myLease)

        mine.release(theirLease)

        assertEquals("ownership, not size, decides a release", 2, mine.available)
        assertSame(myLease.image, mine.tryAcquire(8, 8)!!.image)

        // The foreign pool still owns its lease and can take it back normally.
        theirs.release(theirLease)
        assertEquals(2, theirs.available)
        assertSame(theirLease.image, theirs.tryAcquire(8, 8)!!.image)
    }

    @Test
    fun `a stale release after reacquisition does not free the buffer`() {
        val pool = GrayBufferPool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!
        pool.release(lease)

        val again = pool.tryAcquire(4, 4)!!
        assertNotSame("every checkout gets its own lease", lease, again)
        assertSame(lease.image, again.image)

        // A duplicate of the earlier release arrives late, while the buffer is in use again.
        pool.release(lease)

        assertEquals("the buffer is still checked out", 0, pool.available)
        assertNull("a second consumer must not receive the same buffer", pool.tryAcquire(4, 4))
    }

    @Test
    fun `a duplicate release of a free lease does not grow the pool`() {
        val pool = GrayBufferPool(capacity = 1)
        val lease = pool.tryAcquire(4, 4)!!

        pool.release(lease)
        pool.release(lease)
        pool.release(lease)

        assertEquals(1, pool.available)
        assertSame(lease.image, pool.tryAcquire(4, 4)!!.image)
        assertEquals(0, pool.available)
    }

    @Test
    fun `a lease from before a size change can never return to the pool`() {
        val pool = GrayBufferPool(capacity = 1)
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
        val pool = GrayBufferPool(capacity = 2)

        val first = pool.tryAcquire(4, 4)!!
        val second = pool.tryAcquire(4, 4)!!

        assertNotSame(first.image, second.image)
        assertNotSame(first.image.buffer, second.image.buffer)

        pool.release(first)
        val recycled = pool.tryAcquire(4, 4)!!

        assertSame("reuse is preserved", first.image, recycled.image)
        assertNotSame("a recycled buffer must not alias a live lease", second.image, recycled.image)
    }

    @Test
    fun `concurrent acquires and releases never hand out one buffer twice`() {
        val pool = GrayBufferPool(capacity = 2)
        val threadCount = 4
        val iterations = 500

        val active = ConcurrentHashMap.newKeySet<com.robin.carromai.vision.model.GrayImage>()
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
                        if (!active.add(lease.image)) duplicates.incrementAndGet()
                        Thread.yield()
                        active.remove(lease.image)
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
        assertThrows(IllegalArgumentException::class.java) { GrayBufferPool(capacity = 0) }
        assertThrows(IllegalArgumentException::class.java) {
            GrayBufferPool(capacity = 1).tryAcquire(0, 4)
        }
    }
}
