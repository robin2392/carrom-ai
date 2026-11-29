package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Tests for the `FrameTap` seam (proposal §13.1 item 1).
 *
 * `FrameReader` itself needs an `ImageReader`, a looper and a surface, so it is verified on the
 * device; what is testable here is the rule that matters to it: the tap is called with the live
 * plane, its answer is reported, and nothing it does can escape back into the capture callback.
 */
class FrameTapTest {

    private fun info(frameIndex: Long = 3, width: Int = 8, height: Int = 4) = FrameInfo(
        width = width,
        height = height,
        rowStride = width * 4 + 16,
        pixelStride = 4,
        timestampNanos = 1_000_000_000L * frameIndex,
        pixelFormat = FramePixelFormat.RGBA_8888,
        frameIndex = frameIndex,
        droppedFrames = 1,
    )

    @Test
    fun `no tap registered is a silent no-op`() {
        val tap: FrameTap? = null
        val plane = ByteBuffer.allocateDirect(64)

        assertFalse(tap.deliver(info(), plane))
    }

    @Test
    fun `a tap that takes the frame is reported as taken`() {
        val tap = object : FrameTap {
            override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean = true
        }

        assertTrue(tap.deliver(info(), ByteBuffer.allocateDirect(64)))
    }

    @Test
    fun `a tap that declines the frame is normal`() {
        val tap = object : FrameTap {
            override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean = false
        }

        assertFalse(tap.deliver(info(), ByteBuffer.allocateDirect(64)))
    }

    @Test
    fun `the live plane and its metadata are handed over unchanged`() {
        val plane = ByteBuffer.allocateDirect(128)
        val expected = info(frameIndex = 42)
        var seenInfo: FrameInfo? = null
        var seenPlane: ByteBuffer? = null
        val tap = object : FrameTap {
            override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean {
                seenInfo = info
                seenPlane = plane
                return true
            }
        }

        tap.deliver(expected, plane)

        assertSame("the plane is passed through, not copied", plane, seenPlane)
        assertSame(expected, seenInfo)
        assertEquals(expected.rowStride, seenInfo!!.rowStride)
        assertEquals(42L, seenInfo!!.frameIndex)
    }

    @Test
    fun `a throwing tap is contained and reported`() {
        val failure = IllegalStateException("bad tap")
        var reported: Throwable? = null
        val tap = object : FrameTap {
            override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean = throw failure
        }

        val taken = tap.deliver(info(), ByteBuffer.allocateDirect(16)) { reported = it }

        assertFalse("a failed delivery is not a take", taken)
        assertSame(failure, reported)
    }

    @Test
    fun `an Error from a tap is contained too`() {
        var reported: Throwable? = null
        val tap = object : FrameTap {
            override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean =
                throw OutOfMemoryError("no native memory")
        }

        val taken = tap.deliver(info(), ByteBuffer.allocateDirect(16)) { reported = it }

        assertFalse("the capture thread must survive a consumer's Error", taken)
        assertTrue(reported is OutOfMemoryError)
    }

    @Test
    fun `delivery leaves the plane readable exactly as it was`() {
        val plane = ByteBuffer.allocateDirect(32)
        plane.put(0, 0x11)
        plane.position(4)
        val tap = object : FrameTap {
            override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean {
                assertEquals(0x11, plane.get(0).toInt() and 0xFF)
                plane.get(0)
                return false
            }
        }

        tap.deliver(info(), plane)

        assertEquals("the tap's absolute reads must not move the plane", 4, plane.position())
        assertEquals(32, plane.capacity())
    }
}
