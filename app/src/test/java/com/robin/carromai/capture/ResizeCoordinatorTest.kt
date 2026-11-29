package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The swap state machine of proposal §9.3 phase 0, without a device.
 *
 * The point of the coordinator is that a rotation storm - the platform sends several
 * `onCapturedContentResize` callbacks during the animation - must start exactly one swap at a time,
 * in a well-defined order, and that a resize racing a stop can never touch a buffer.
 */
class ResizeCoordinatorTest {

    private fun coordinator(width: Int = 100, height: Int = 200): ResizeCoordinator =
        ResizeCoordinator().apply { configure(width, height) }

    @Test
    fun `the initial capture configuration is not a resize`() {
        val coordinator = coordinator(1080, 2400)

        val decision = coordinator.request(1080, 2400)

        assertTrue("the platform's first callback repeats the start size", decision is ResizeCoordinator.Decision.Ignored)
        assertNull(coordinator.inFlight)
        assertEquals(1080, coordinator.currentWidth)
        assertEquals(2400, coordinator.currentHeight)
    }

    @Test
    fun `a size change without an orientation change starts a swap`() {
        val coordinator = coordinator(1080, 2400)

        val decision = coordinator.request(1080, 2200)

        assertTrue(decision is ResizeCoordinator.Decision.Begin)
        decision as ResizeCoordinator.Decision.Begin
        assertEquals(1080, decision.width)
        assertEquals(2200, decision.height)
        assertEquals(decision.epoch, coordinator.inFlight)
        assertTrue(coordinator.isInFlight(decision.epoch))
    }

    @Test
    fun `a rotation adopts the swapped dimensions`() {
        val coordinator = coordinator(1080, 2400)
        val begin = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin

        assertNull("nothing was waiting behind it", coordinator.complete(begin.epoch, 2400, 1080))
        assertEquals(2400, coordinator.currentWidth)
        assertEquals(1080, coordinator.currentHeight)
        assertNull(coordinator.inFlight)
        assertFalse(coordinator.isInFlight(begin.epoch))
    }

    @Test
    fun `only one swap runs at a time and the newest pending request follows`() {
        val coordinator = coordinator(1080, 2400)

        val first = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin
        assertTrue(coordinator.request(2200, 1080) is ResizeCoordinator.Decision.Queued)
        assertTrue(coordinator.request(2400, 1000) is ResizeCoordinator.Decision.Queued)
        assertEquals("the epoch must not change while a swap is in flight", first.epoch, coordinator.inFlight)

        val next = coordinator.complete(first.epoch, 2400, 1080)

        assertEquals("newest wins: the second queued size is dropped", 2400, next?.width)
        assertEquals(1000, next?.height)
        assertEquals(first.epoch + 1, next?.epoch)
        assertEquals(next?.epoch, coordinator.inFlight)
    }

    @Test
    fun `a duplicate of the size just adopted is not swapped again`() {
        val coordinator = coordinator(1080, 2400)
        val begin = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin
        assertTrue(coordinator.request(2400, 1080) is ResizeCoordinator.Decision.Queued)

        assertNull("the pending request equals the new geometry", coordinator.complete(begin.epoch, 2400, 1080))
    }

    @Test
    fun `a request that repeats the current size is ignored even while a swap runs`() {
        val coordinator = coordinator(1080, 2400)
        coordinator.request(2400, 1080)

        assertTrue(coordinator.request(1080, 2400) is ResizeCoordinator.Decision.Ignored)
    }

    @Test
    fun `an out-of-date epoch cannot complete the swap`() {
        val coordinator = coordinator(1080, 2400)
        val begin = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin

        assertNull(coordinator.complete(begin.epoch - 1, 2400, 1080))
        assertNull(coordinator.complete(begin.epoch + 7, 2400, 1080))
        assertEquals("the geometry must not move on a stale epoch", 1080, coordinator.currentWidth)
        assertEquals(begin.epoch, coordinator.inFlight)
        assertTrue(coordinator.isStale(begin.epoch - 1))
    }

    @Test
    fun `an aborted swap keeps the old geometry and starts the pending one`() {
        val coordinator = coordinator(1080, 2400)
        val first = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin
        coordinator.request(1272, 2772)

        val next = coordinator.abort(first.epoch)

        assertEquals("the failed resize changed nothing", 1080, coordinator.currentWidth)
        assertEquals(2400, coordinator.currentHeight)
        assertEquals(1272, next?.width)
        assertEquals(2772, next?.height)
        assertEquals(first.epoch + 1, next?.epoch)
    }

    @Test
    fun `an aborted swap with nothing pending leaves the session unchanged`() {
        val coordinator = coordinator(1080, 2400)
        val begin = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin

        assertNull(coordinator.abort(begin.epoch))
        assertNull(coordinator.inFlight)
        assertEquals(1080, coordinator.currentWidth)
    }

    @Test
    fun `an abort for a stale epoch is inert`() {
        val coordinator = coordinator(1080, 2400)
        val begin = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin

        assertNull(coordinator.abort(begin.epoch - 1))
        assertEquals(begin.epoch, coordinator.inFlight)
    }

    @Test
    fun `a malformed size is ignored`() {
        val coordinator = coordinator(1080, 2400)

        assertTrue(coordinator.request(0, 100) is ResizeCoordinator.Decision.Ignored)
        assertTrue(coordinator.request(-1, 100) is ResizeCoordinator.Decision.Ignored)
        assertTrue(coordinator.request(100, 0) is ResizeCoordinator.Decision.Ignored)
        assertNull(coordinator.inFlight)
    }

    @Test
    fun `a release during a resize makes every later phase stale`() {
        val coordinator = coordinator(1080, 2400)
        val begin = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin

        coordinator.onRelease()

        assertTrue("the epoch in flight is stale after the session ends", coordinator.isStale(begin.epoch))
        assertFalse(coordinator.isInFlight(begin.epoch))
        assertNull("a late completion must not adopt geometry", coordinator.complete(begin.epoch, 2400, 1080))
        assertNull(coordinator.abort(begin.epoch))
        assertTrue(coordinator.request(1080, 2200) is ResizeCoordinator.Decision.Ignored)
        assertEquals(1080, coordinator.currentWidth)
    }

    @Test
    fun `a request after release never starts a swap`() {
        val coordinator = coordinator(1080, 2400)
        coordinator.onRelease()

        assertTrue(coordinator.request(2400, 1080) is ResizeCoordinator.Decision.Ignored)
        assertNull(coordinator.inFlight)
    }

    @Test
    fun `six rapid changes start exactly two swaps in order`() {
        val coordinator = coordinator(1080, 2400)

        val first = coordinator.request(2400, 1080) as ResizeCoordinator.Decision.Begin
        repeat(5) { index ->
            assertTrue(coordinator.request(2000 + index, 1000 + index) is ResizeCoordinator.Decision.Queued)
        }

        val second = coordinator.complete(first.epoch, 2400, 1080) as ResizeCoordinator.Decision.Begin
        assertEquals("the last of the rapid requests is the one that runs", 2004, second.width)
        assertEquals(1004, second.height)
        assertNull(coordinator.complete(second.epoch, 2004, 1004))
        assertEquals(2004, coordinator.currentWidth)
    }
}
