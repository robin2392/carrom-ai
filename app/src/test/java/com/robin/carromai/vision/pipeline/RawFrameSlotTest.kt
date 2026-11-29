package com.robin.carromai.vision.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ownership tests for [RawFrameSlot] (proposal J6).
 *
 * The frame type stands in for a pooled lease: `id` identifies the buffer and [Recorder] is the
 * "release function". Every test ends by asserting that each offered frame was returned exactly once
 * and released exactly once, because a returned frame that nobody can find is a starved pool.
 */
class RawFrameSlotTest {

    private class Frame(val id: Int, override val session: Long) : SessionTagged {
        override fun toString(): String = "Frame($id, session=$session)"
    }

    /** Stands in for the pool: records releases and flags any double release. */
    private class Recorder {
        val released = ArrayList<Int>()
        private val seen = HashSet<Int>()

        fun release(frame: Frame) {
            if (!seen.add(frame.id)) duplicates.incrementAndGet()
            synchronized(released) { released += frame.id }
        }

        val duplicates = AtomicInteger()
    }

    // --- happy path ---------------------------------------------------------------------------

    @Test
    fun `an offered frame is polled back`() {
        val slot = RawFrameSlot<Frame>()
        val session = slot.open()
        val frame = Frame(1, session)

        assertNull(slot.offer(frame))
        assertTrue(slot.isOccupied)

        assertSame(frame, slot.poll())
        assertFalse(slot.isOccupied)
        assertNull(slot.poll())
    }

    @Test
    fun `an empty slot polls null and counts nothing`() {
        val slot = RawFrameSlot<Frame>()
        slot.open()

        assertNull(slot.poll())
        assertEquals(0, slot.replaced)
        assertEquals(0, slot.droppedStale)
    }

    @Test
    fun `a fresh frame is not counted as stale`() {
        val slot = RawFrameSlot<Frame>()
        val session = slot.open()
        slot.offer(Frame(1, session))

        assertEquals(1, slot.poll()!!.id)
        assertEquals(0, slot.droppedStale)
    }

    // --- displacement -------------------------------------------------------------------------

    @Test
    fun `a newer frame displaces the older one and hands it back for release`() {
        val slot = RawFrameSlot<Frame>()
        val recorder = Recorder()
        val session = slot.open()
        val first = Frame(1, session)
        val second = Frame(2, session)

        assertNull(slot.offer(first))
        val displaced = slot.offer(second)

        assertSame("the displaced frame is returned, never dropped", first, displaced)
        recorder.release(displaced!!)
        assertEquals(1, slot.replaced)

        // Only the newest survives, and it is still the one polled.
        assertSame(second, slot.poll())
        assertEquals(listOf(1), recorder.released)
        assertEquals(0, recorder.duplicates.get())
    }

    @Test
    fun `every offered frame is accounted for exactly once`() {
        val slot = RawFrameSlot<Frame>()
        val recorder = Recorder()
        val session = slot.open()

        // offer 1 -> held, offer 2 -> displaces 1, offer 3 -> displaces 2, poll -> takes 3, clear -> null.
        slot.offer(Frame(1, session))?.let(recorder::release)
        slot.offer(Frame(2, session))?.let(recorder::release)
        slot.offer(Frame(3, session))?.let(recorder::release)
        slot.poll()?.let(recorder::release)
        slot.clear()?.let(recorder::release)

        assertEquals("no frame may be lost or freed twice", listOf(1, 2, 3), recorder.released.sorted())
        assertEquals(0, recorder.duplicates.get())
        assertEquals(2, slot.replaced)
    }

    @Test
    fun `clear returns the held frame so the caller can release it`() {
        val slot = RawFrameSlot<Frame>()
        val recorder = Recorder()
        val session = slot.open()
        val frame = Frame(7, session)
        slot.offer(frame)

        val cleared = slot.clear()

        assertSame(frame, cleared)
        recorder.release(cleared!!)
        assertFalse(slot.isOccupied)
        assertNull("clear empties the slot", slot.poll())
        assertEquals(listOf(7), recorder.released)
    }

    @Test
    fun `clear on an empty slot returns null`() {
        assertNull(RawFrameSlot<Frame>().clear())
    }

    // --- staleness ----------------------------------------------------------------------------

    @Test
    fun `a stale frame is returned by poll, counted, and released by the caller`() {
        val slot = RawFrameSlot<Frame>()
        val recorder = Recorder()
        val session = slot.open()
        val frame = Frame(4, session)
        slot.offer(frame)

        assertTrue(slot.close(session))
        assertFalse(slot.isOpen(session))

        val polled = slot.poll()

        assertSame("a stale frame must come back, not vanish", frame, polled)
        assertEquals(1, slot.droppedStale)
        assertFalse("the caller is told to skip the decode", slot.isOpen(polled!!.session))

        recorder.release(polled)
        assertEquals("released exactly once", listOf(4), recorder.released)
        assertNull("and it is not returned twice", slot.poll())
        assertEquals(1, slot.droppedStale)
    }

    @Test
    fun `a frame from a superseded session is returned while the new session passes`() {
        val slot = RawFrameSlot<Frame>()
        val recorder = Recorder()
        val old = slot.open()
        slot.offer(Frame(1, old))
        val current = slot.open()

        val stale = slot.poll()
        assertEquals(1, stale!!.id)
        assertFalse(slot.isOpen(stale.session))
        recorder.release(stale)

        val fresh = Frame(2, current)
        slot.offer(fresh)
        val polled = slot.poll()!!
        assertSame(fresh, polled)
        assertTrue(slot.isOpen(polled.session))

        assertEquals(1, slot.droppedStale)
        assertEquals(listOf(1), recorder.released)
    }

    @Test
    fun `closing a superseded session leaves the current one valid`() {
        val slot = RawFrameSlot<Frame>()
        val old = slot.open()
        val current = slot.open()

        assertFalse("a late stop from an old session must not retire the new one", slot.close(old))
        assertTrue(slot.isOpen(current))

        assertTrue(slot.close(current))
        assertFalse(slot.isOpen(current))
    }

    @Test
    fun `a stale frame displaced by a newer one is returned by offer, not counted as stale`() {
        val slot = RawFrameSlot<Frame>()
        val recorder = Recorder()
        val old = slot.open()
        slot.offer(Frame(1, old))
        val current = slot.open()

        val displaced = slot.offer(Frame(2, current))

        assertEquals(
            "offer hands the old frame back even though its session died",
            1,
            displaced!!.id,
        )
        recorder.release(displaced)
        assertEquals(1, slot.replaced)
        assertEquals("poll is the only path that counts staleness", 0, slot.droppedStale)
        assertEquals(2, slot.poll()!!.id)
    }

    // --- concurrency --------------------------------------------------------------------------

    @Test
    fun `concurrent offers and polls never lose, duplicate or alias a frame`() {
        val slot = RawFrameSlot<Frame>()
        val session = slot.open()
        val threadCount = 4
        val perThread = 500
        val offered = AtomicInteger()

        // Identity set of the frames that have left the slot, to catch a frame handed out twice.
        val left = Collections.synchronizedSet(
            Collections.newSetFromMap(IdentityHashMap<Frame, Boolean>()),
        )
        val handedOutTwice = AtomicInteger()
        val polled = AtomicInteger()
        val cleared = AtomicInteger()

        fun take(frame: Frame?) {
            if (frame == null) return
            if (!left.add(frame)) handedOutTwice.incrementAndGet()
        }

        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount + 1)

        repeat(threadCount) { thread ->
            Thread {
                start.await()
                repeat(perThread) { index ->
                    take(slot.offer(Frame(thread * perThread + index, session)))
                    offered.incrementAndGet()
                }
                done.countDown()
            }.start()
        }

        Thread {
            start.await()
            repeat(threadCount * perThread) {
                val frame = slot.poll()
                if (frame != null) polled.incrementAndGet()
                take(frame)
            }
            done.countDown()
        }.start()

        start.countDown()
        assertTrue("threads must finish", done.await(30, TimeUnit.SECONDS))

        // Drain whatever is still waiting, then prove the accounting closes.
        val remaining = slot.clear()
        if (remaining != null) cleared.incrementAndGet()
        take(remaining)

        assertEquals("no frame may ever be handed out twice", 0, handedOutTwice.get())
        assertEquals(
            "every offered frame left the slot exactly once",
            offered.get(),
            left.size,
        )
        assertFalse(slot.isOccupied)

        // Each frame left through exactly one door: displaced by a newer offer, taken by poll, or
        // cleared at the end - and the counters must add up to what was offered.
        assertEquals(
            "displaced + polled + cleared must equal offered",
            offered.get().toLong(),
            slot.replaced + polled.get().toLong() + cleared.get().toLong(),
        )
    }
}
