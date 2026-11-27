package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Teardown rules the capture pipeline depends on: resources come apart in the reverse order they
 * were acquired (the `VirtualDisplay` before the reader it draws into), every step runs exactly
 * once no matter how many stop paths fire, and one failing release does not strand the others.
 */
class CaptureTeardownTest {

    @Test
    fun releasesInReverseAcquisitionOrder() {
        val order = ArrayList<String>()
        val teardown = CaptureTeardown()

        teardown.add("virtual display") { order += "virtual display" }
        teardown.add("frame reader") { order += "frame reader" }
        teardown.add("projection callback") { order += "projection callback" }

        teardown.releaseAll()

        assertEquals(
            "the last thing acquired must be the first thing released",
            listOf("projection callback", "frame reader", "virtual display"),
            order,
        )
    }

    @Test
    fun aPartiallyStartedSessionOnlyReleasesWhatWasAcquired() {
        val released = ArrayList<String>()
        val teardown = CaptureTeardown()

        // Startup failed after the reader was created but before the display existed.
        teardown.add("projection callback") { released += "projection callback" }
        teardown.add("frame reader") { released += "frame reader" }

        val report = teardown.releaseAll()

        assertEquals(listOf("frame reader", "projection callback"), released)
        assertEquals(listOf("frame reader", "projection callback"), report.released)
        assertTrue(report.failures.isEmpty())
    }

    @Test
    fun releaseAllIsIdempotent() {
        var calls = 0
        val teardown = CaptureTeardown()
        teardown.add("reader") { calls++ }

        val first = teardown.releaseAll()
        val second = teardown.releaseAll()

        assertEquals(1, calls)
        assertEquals(listOf("reader"), first.released)
        assertTrue("a second teardown must do nothing", second.isEmpty)
    }

    @Test
    fun registrationAfterReleaseIsRefused() {
        var calls = 0
        val teardown = CaptureTeardown()
        teardown.releaseAll()

        val accepted = teardown.add("late reader") { calls++ }
        teardown.releaseAll()

        assertFalse("the teardown cannot take ownership of a late resource", accepted)
        assertEquals(0, calls)
    }

    @Test
    fun aFailingStepDoesNotStopTheRemainingOnes() {
        val released = ArrayList<String>()
        val teardown = CaptureTeardown()

        teardown.add("display") { released += "display" }
        teardown.add("reader") { throw IllegalStateException("reader is wedged") }
        teardown.add("callback") { released += "callback" }

        val report = teardown.releaseAll()

        assertEquals(listOf("callback", "display"), released)
        assertEquals(listOf("callback", "display"), report.released)
        assertEquals(setOf("reader"), report.failures.keys)
        assertEquals("reader is wedged", report.failures.getValue("reader").message)
    }

    @Test
    fun anErrorDoesNotStopTheRemainingStepsEither() {
        val released = ArrayList<String>()
        val teardown = CaptureTeardown()

        teardown.add("display") { released += "display" }
        teardown.add("reader") { throw AssertionError("not a RuntimeException") }

        val report = teardown.releaseAll()

        assertEquals(listOf("display"), released)
        assertEquals(setOf("reader"), report.failures.keys)
    }

    @Test
    fun releaseOnAnEmptyTeardownIsHarmless() {
        val teardown = CaptureTeardown()

        val report = teardown.releaseAll()

        assertTrue(report.isEmpty)
        assertTrue(teardown.isReleased)
        assertEquals(0, teardown.pendingCount)
    }

    @Test
    fun tracksPendingStepsUntilRelease() {
        val teardown = CaptureTeardown()
        assertFalse(teardown.isReleased)
        assertEquals(0, teardown.pendingCount)

        teardown.add("display") {}
        teardown.add("reader") {}
        assertEquals(2, teardown.pendingCount)

        teardown.releaseAll()

        assertTrue(teardown.isReleased)
        assertEquals(0, teardown.pendingCount)
    }

    @Test
    fun concurrentTeardownsReleaseEachResourceExactlyOnce() {
        val calls = AtomicInteger(0)
        val teardown = CaptureTeardown()
        teardown.add("display") { calls.incrementAndGet() }
        teardown.add("reader") { calls.incrementAndGet() }

        val start = CountDownLatch(1)
        val done = CountDownLatch(THREADS)
        repeat(THREADS) {
            Thread {
                start.await()
                teardown.releaseAll()
                done.countDown()
            }.start()
        }

        start.countDown()
        assertTrue("teardown threads did not finish", done.await(5, TimeUnit.SECONDS))
        assertEquals("four stop paths must not double-release", 2, calls.get())
    }

    private companion object {
        const val THREADS = 4
    }
}
