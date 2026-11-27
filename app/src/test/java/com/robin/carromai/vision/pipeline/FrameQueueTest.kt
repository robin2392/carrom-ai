package com.robin.carromai.vision.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class FrameQueueTest {

    private data class TaggedFrame(val id: Int, override val session: Long) : SessionTagged

    @Test
    fun `an offered frame is polled back`() {
        val queue = FrameQueue<TaggedFrame>()
        val session = queue.open()
        val frame = TaggedFrame(1, session)

        assertNull(queue.offer(frame))

        assertSame(frame, queue.poll())
        assertNull(queue.poll())
    }

    @Test
    fun `a newer frame replaces the queued one`() {
        val queue = FrameQueue<TaggedFrame>()
        val session = queue.open()
        val first = TaggedFrame(1, session)
        val second = TaggedFrame(2, session)

        assertNull(queue.offer(first))
        assertSame(first, queue.offer(second))

        assertEquals(1, queue.replaced)
        assertSame(second, queue.poll())
    }

    @Test
    fun `the queue is empty before anything is offered`() {
        assertNull(FrameQueue<TaggedFrame>().poll())
    }

    @Test
    fun `a frame from a closed session is dropped`() {
        val queue = FrameQueue<TaggedFrame>()
        val session = queue.open()
        queue.offer(TaggedFrame(1, session))

        assertTrue(queue.close(session))

        assertNull(queue.poll())
        assertEquals(1, queue.droppedStale)
    }

    @Test
    fun `a frame from a superseded session is dropped while the new one passes`() {
        val queue = FrameQueue<TaggedFrame>()
        val old = queue.open()
        val current = queue.open()
        queue.offer(TaggedFrame(1, old))

        assertNull("an older session must never reach analysis", queue.poll())
        assertEquals(1, queue.droppedStale)

        val fresh = TaggedFrame(2, current)
        queue.offer(fresh)
        assertSame(fresh, queue.poll())
    }

    @Test
    fun `clearing returns the pending frame`() {
        val queue = FrameQueue<TaggedFrame>()
        val session = queue.open()
        val frame = TaggedFrame(1, session)
        queue.offer(frame)

        assertSame(frame, queue.clear())
        assertNull(queue.poll())
    }

    @Test
    fun `session validity follows the gate`() {
        val queue = FrameQueue<TaggedFrame>()
        val session = queue.open()

        assertTrue(queue.isOpen(session))
        queue.close(session)
        assertTrue(!queue.isOpen(session))
    }

    @Test
    fun `concurrent offers leave exactly one frame and count the rest as replaced`() {
        val queue = FrameQueue<TaggedFrame>()
        val session = queue.open()
        val threadCount = 4
        val perThread = 500
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)

        repeat(threadCount) { thread ->
            Thread {
                start.await()
                repeat(perThread) { index ->
                    queue.offer(TaggedFrame(thread * perThread + index, session))
                }
                done.countDown()
            }.start()
        }

        start.countDown()
        done.await()

        var drained = 0
        while (queue.poll() != null) drained++

        assertTrue("at most one frame can remain after all offers", drained <= 1)
        assertEquals(threadCount * perThread - drained, queue.replaced.toInt())
    }
}
