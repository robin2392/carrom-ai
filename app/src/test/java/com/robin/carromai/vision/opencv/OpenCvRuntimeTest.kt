package com.robin.carromai.vision.opencv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The load contract: exactly one attempt per process, the answer cached either way, and no failure
 * escaping as an exception.
 *
 * This is the part of OpenCV initialisation that can be proven without a native library, and it is
 * the part that decides whether a device with the wrong ABI crashes or simply reports "OpenCV
 * unavailable".
 */
class OpenCvRuntimeTest {

    @Test
    fun `nothing has been attempted before the first call`() {
        val runtime = OpenCvRuntime { true }

        assertFalse(runtime.isLoaded)
        assertEquals(0, runtime.attempts)
        assertNull(runtime.lastFailure)
    }

    @Test
    fun `a successful load is remembered and never repeated`() {
        val calls = AtomicInteger()
        val runtime = OpenCvRuntime { calls.incrementAndGet(); true }

        assertTrue(runtime.ensureLoaded())
        assertTrue(runtime.ensureLoaded())
        assertTrue(runtime.ensureLoaded())

        assertEquals("the loader must run once", 1, calls.get())
        assertEquals(1, runtime.attempts)
        assertTrue(runtime.isLoaded)
        assertNull(runtime.lastFailure)
    }

    @Test
    fun `a failed load is remembered and never retried`() {
        val calls = AtomicInteger()
        val runtime = OpenCvRuntime { calls.incrementAndGet(); false }

        assertFalse(runtime.ensureLoaded())
        assertFalse(runtime.ensureLoaded())

        assertEquals("a retry would only spam the log", 1, calls.get())
        assertEquals(1, runtime.attempts)
        assertNotNull("the failure reason must survive", runtime.lastFailure)
        assertFalse(runtime.isLoaded)
    }

    @Test
    fun `a link error is contained instead of escaping`() {
        val runtime = OpenCvRuntime { throw UnsatisfiedLinkError("dlopen failed: library not found") }

        assertFalse(runtime.ensureLoaded())
        assertFalse(runtime.ensureLoaded())
        assertTrue(runtime.lastFailure!!.contains("UnsatisfiedLinkError"))
        assertTrue(runtime.lastFailure!!.contains("library not found"))
    }

    @Test
    fun `an arbitrary throwable is contained too`() {
        val runtime = OpenCvRuntime { throw OutOfMemoryError("no native memory") }

        assertFalse(runtime.ensureLoaded())
        assertTrue(runtime.lastFailure!!.contains("OutOfMemoryError"))
    }

    @Test
    fun `concurrent callers perform exactly one load`() {
        val calls = AtomicInteger()
        val runtime = OpenCvRuntime {
            calls.incrementAndGet()
            Thread.sleep(20)
            true
        }
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val results = java.util.Collections.synchronizedList(mutableListOf<Boolean>())

        repeat(8) {
            Thread {
                start.await()
                results += runtime.ensureLoaded()
                done.countDown()
            }.start()
        }

        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))

        assertEquals("no frame may trigger a second dlopen", 1, calls.get())
        assertEquals(8, results.size)
        assertTrue(results.all { it })
    }
}
