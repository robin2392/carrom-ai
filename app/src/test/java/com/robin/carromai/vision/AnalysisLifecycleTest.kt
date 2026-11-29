package com.robin.carromai.vision

import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.FramePixelFormat
import com.robin.carromai.vision.buffer.RgbaFramePool
import com.robin.carromai.vision.source.RawFrameSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Tests for the F1 ownership rules: capture owns the analysis session.
 *
 * The device verifies the visible half (frames keep flowing while the app is backgrounded); what is
 * testable here is the bookkeeping that makes it true: exactly one engine and one tap per capture
 * session, the tap detached before the engine is stopped, a restart building one fresh session, and
 * no lease left checked out when the session ends.
 */
class AnalysisLifecycleTest {

    /** Records what the lifecycle asked of it; its pool stands in for the engine's RGBA pool. */
    private class FakeEngine(val id: String) {
        val pool = RgbaFramePool(2)
        val attachCalls = ArrayList<RawFrameSink?>()

        val attached: Int
            get() = attachCalls.count { it != null }
    }

    /** The lifecycle wired to fakes, plus the event order every ordering assertion reads. */
    private class Harness {

        val events = ArrayList<String>()
        val engines = ArrayList<FakeEngine>()
        val taps = ArrayList<RawFrameSink>()
        var failNextEngine = false
        var failNextTap = false

        val lifecycle = AnalysisLifecycle<FakeEngine>(
            createEngine = {
                events += "create"
                if (failNextEngine) {
                    failNextEngine = false
                    null
                } else {
                    FakeEngine("engine-${engines.size}").also { engines += it }
                }
            },
            createTap = { engine, width, height ->
                if (failNextTap) {
                    failNextTap = false
                    throw IllegalStateException("no buffer memory for a tap")
                }
                RawFrameSink(
                    pool = engine.pool,
                    sourceWidth = width,
                    sourceHeight = height,
                    drainImmediately = false,
                    onQueued = {},
                    onLog = {},
                ).also { taps += it }
            },
            attachTap = { engine, tap ->
                events += if (tap == null) "detach:${engine.id}" else "attach:${engine.id}"
                engine.attachCalls += tap
            },
            stopEngine = { engine -> events += "stop:${engine.id}" },
            log = {},
        )

        /** The pool the tap of the currently bound engine borrows. */
        val activePool: RgbaFramePool
            get() = engines.last().pool
    }

    private fun info(frameIndex: Long, width: Int, height: Int) = FrameInfo(
        width = width,
        height = height,
        rowStride = width * 4,
        pixelStride = 4,
        timestampNanos = 1_000_000_000L * frameIndex,
        pixelFormat = FramePixelFormat.RGBA_8888,
        frameIndex = frameIndex,
    )

    private fun planeFor(width: Int, height: Int): ByteBuffer =
        ByteBuffer.allocateDirect(width * height * 4)

    private fun Harness.offerFrame(tap: RawFrameSink, frameIndex: Long, width: Int = 4, height: Int = 2) =
        tap.onFrame(info(frameIndex, width, height), planeFor(width, height))

    // --- One engine, one tap ----------------------------------------------------------------

    @Test
    fun `a capture session binds exactly one engine and one tap`() {
        val harness = Harness()

        val tap = harness.lifecycle.start(4, 2)

        assertEquals(1, harness.engines.size)
        assertEquals("the tap is attached exactly once", 1, harness.engines.single().attached)
        assertSame(tap, harness.lifecycle.activeTap())
        assertSame(harness.engines.single(), harness.lifecycle.activeEngine())
        assertTrue(harness.lifecycle.isBound())
        assertFalse(requireNotNull(tap).isClosed)
    }

    @Test
    fun `a repeated start reuses the running session instead of building a second one`() {
        val harness = Harness()
        val first = harness.lifecycle.start(4, 2)

        // Repeated requests: a re-sent start command, or a re-created Activity that also asks.
        val second = harness.lifecycle.start(4, 2)
        val third = harness.lifecycle.start(4, 2)

        assertEquals("no second engine may ever be started", 1, harness.engines.size)
        assertEquals(1, harness.engines.single().attached)
        assertSame(first, second)
        assertSame(first, third)
    }

    // --- Detach before stop ------------------------------------------------------------------

    @Test
    fun `stop detaches the tap before the engine is stopped`() {
        val harness = Harness()
        val tap = requireNotNull(harness.lifecycle.start(4, 2))
        harness.events.clear()

        harness.lifecycle.stop()

        assertEquals(listOf("detach:engine-0", "stop:engine-0"), harness.events)
        assertTrue("the tap must not stay open after its capture ended", tap.isClosed)
        assertFalse(harness.lifecycle.isBound())
        assertNull(harness.lifecycle.activeEngine())
        assertNull(harness.lifecycle.activeTap())
    }

    @Test
    fun `stop is idempotent and a stop with nothing bound is inert`() {
        val harness = Harness()

        harness.lifecycle.stop()
        assertTrue("stopping what never started must not create anything", harness.events.isEmpty())

        harness.lifecycle.start(4, 2)
        harness.lifecycle.stop()
        harness.events.clear()
        harness.lifecycle.stop()
        harness.lifecycle.stop()

        assertTrue("a second stop must not touch the already-stopped engine", harness.events.isEmpty())
        assertEquals(1, harness.engines.size)
    }

    // --- Restart builds one fresh session ----------------------------------------------------

    @Test
    fun `a capture restart creates exactly one new engine and tap`() {
        val harness = Harness()
        val firstTap = requireNotNull(harness.lifecycle.start(4, 2))
        harness.lifecycle.stop()
        harness.events.clear()

        val secondTap = requireNotNull(harness.lifecycle.start(4, 2))

        assertEquals(2, harness.engines.size)
        assertNotSame("a restart must build a fresh session", firstTap, secondTap)
        assertTrue("the previous session's tap is closed", firstTap.isClosed)
        assertSame(secondTap, harness.lifecycle.activeTap())
        assertSame(harness.engines.last(), harness.lifecycle.activeEngine())
        assertEquals(1, harness.engines.last().attached)
        assertEquals(listOf("create", "attach:engine-1"), harness.events)
    }

    @Test
    fun `a replaced engine keeps no reference to the previous tap`() {
        val harness = Harness()
        val firstTap = requireNotNull(harness.lifecycle.start(4, 2))
        val firstEngine = harness.engines.single()

        harness.lifecycle.stop()
        harness.lifecycle.start(4, 2)

        assertNull("the retired engine must be detached", firstEngine.attachCalls.last())
        assertNotSame(firstTap, harness.engines.last().attachCalls.last())
        assertEquals("only the live engine holds a tap", 1, harness.engines.last().attached)
    }

    // --- Rotation / resize keeps the connection ----------------------------------------------

    @Test
    fun `a resize updates the live tap and keeps the same engine and binding`() {
        val harness = Harness()
        val tap = requireNotNull(harness.lifecycle.start(4, 2))
        val engine = harness.engines.single()

        harness.lifecycle.resize(5, 3)

        assertSame(engine, harness.lifecycle.activeEngine())
        assertSame(tap, harness.lifecycle.activeTap())
        assertFalse("a rotation must not close the tap", tap.isClosed)

        // The tap now expects the new geometry: the queued old-size frame is retired, the new one
        // is accepted, which is exactly the phase-5 rule the device rotation test relies on.
        assertFalse("the old geometry is rejected", harness.offerFrame(tap, 1, 4, 2))
        assertEquals(1, tap.rejectedSize)
        assertTrue("the new geometry flows through the same tap", harness.offerFrame(tap, 2, 5, 3))
        assertEquals(1, tap.accepted)
    }

    @Test
    fun `a resize with no capture session bound is a no-op`() {
        val harness = Harness()

        harness.lifecycle.resize(5, 3)

        assertTrue(harness.events.isEmpty())
        assertFalse(harness.lifecycle.isBound())
    }

    // --- Shutdown releases what the session borrowed -----------------------------------------

    @Test
    fun `pending frames go back to the pool when the capture session ends`() {
        val harness = Harness()
        val tap = requireNotNull(harness.lifecycle.start(4, 2))
        val pool = harness.activePool

        assertTrue(harness.offerFrame(tap, 1))
        assertEquals("the queued frame is checked out", 1, pool.available)
        assertEquals(1, pool.borrowCount)

        harness.lifecycle.stop()

        assertEquals("the un-decoded frame is released by the close", 2, pool.available)
        assertEquals("the borrow ends with the session", 0, pool.borrowCount)
        assertFalse("the pool stays open for the engine to dispose in order", pool.isClosed)
    }

    // --- Failure paths ------------------------------------------------------------------------

    @Test
    fun `an engine that could not start leaves capture without a tap`() {
        val harness = Harness()
        harness.failNextEngine = true

        val tap = harness.lifecycle.start(4, 2)

        assertNull(tap)
        assertNull(harness.lifecycle.activeEngine())
        assertNull(harness.lifecycle.activeTap())
        assertTrue("no tap may be built for an engine that does not exist", harness.taps.isEmpty())

        // The next capture start is unaffected by the failed attempt.
        val retried = requireNotNull(harness.lifecycle.start(4, 2))
        assertEquals(1, harness.engines.size)
        assertEquals(1, harness.engines.single().attached)
        assertSame(harness.engines.single(), harness.lifecycle.activeEngine())
        assertFalse(retried.isClosed)
    }

    @Test
    fun `an engine left without a tap gets a fresh one instead of a second engine`() {
        val harness = Harness()
        harness.failNextTap = true

        // A tap that could not be built: the exception leaves the (still running) engine bound.
        val failed = runCatching { harness.lifecycle.start(4, 2) }
        assertTrue(failed.isFailure)
        val engine = harness.engines.single()
        assertSame(engine, harness.lifecycle.activeEngine())
        assertNull(harness.lifecycle.activeTap())

        // The next capture start repairs the binding instead of starting a second engine.
        val tap = requireNotNull(harness.lifecycle.start(4, 2))

        assertEquals("one engine, whatever happens to the tap", 1, harness.engines.size)
        assertSame(engine, harness.lifecycle.activeEngine())
        assertSame(tap, harness.lifecycle.activeTap())
        assertEquals(1, engine.attached)
    }
}
