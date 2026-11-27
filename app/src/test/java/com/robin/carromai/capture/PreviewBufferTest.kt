package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reuse rules of the buffer the capture thread packs preview pixels into: keep the allocation while
 * it is large enough, grow it only when the frame really needs more, and always hand it back
 * rewound with its full capacity exposed.
 */
class PreviewBufferTest {

    @Test
    fun reusesTheAllocationWhenItIsLargeEnough() {
        val buffer = PreviewBuffer(initialCapacity = 4096)

        val first = buffer.ensure(1000)
        val second = buffer.ensure(4000)

        assertSame("no rotation-sized frame should reallocate", first, second)
        assertEquals(0, buffer.reallocations)
        assertEquals(4096, buffer.capacity)
    }

    @Test
    fun growsWhenTheFrameNeedsMoreRoom() {
        val buffer = PreviewBuffer(initialCapacity = 64)

        val packed = buffer.ensure(500)

        assertEquals(1, buffer.reallocations)
        assertTrue(packed.capacity() >= 500)
        assertEquals(packed.capacity(), buffer.capacity)
    }

    @Test
    fun replacesTheAllocationInsteadOfGrowingItInPlace() {
        val buffer = PreviewBuffer(initialCapacity = 64)
        val before = buffer.ensure(64)

        val after = buffer.ensure(65)

        assertNotSame(before, after)
        assertEquals(1, buffer.reallocations)
    }

    @Test
    fun capacityDoublesSoRepeatedGrowthIsRare() {
        val buffer = PreviewBuffer(initialCapacity = 1024)

        buffer.ensure(1025)

        assertTrue(
            "a doubling allocation should comfortably exceed the request",
            buffer.capacity >= 2048,
        )
    }

    @Test
    fun restoresTheLimitNarrowedByThePreviousFrame() {
        val buffer = PreviewBuffer(initialCapacity = 1024)
        val packed = buffer.ensure(1024)
        // Mimic the reader narrowing the buffer to the bytes it actually wrote.
        packed.position(0)
        packed.limit(512)

        val reused = buffer.ensure(1024)

        assertSame(packed, reused)
        assertEquals(1024, reused.limit())
        assertEquals(0, reused.position())
    }

    @Test
    fun rewindsThePositionBeforeEveryUse() {
        val buffer = PreviewBuffer(initialCapacity = 256)
        val packed = buffer.ensure(256)
        repeat(100) { packed.put(it.toByte()) }

        buffer.ensure(256)

        assertEquals(0, packed.position())
    }

    @Test
    fun keepsPreviouslyWrittenBytesWhenReusing() {
        val buffer = PreviewBuffer(initialCapacity = 128)
        val packed = buffer.ensure(128)
        packed.put(0x7F)

        buffer.ensure(128)

        assertEquals("reuse must not clear the allocation", 0x7F.toByte(), packed.get(0))
    }

    @Test
    fun clearRestoresTheFullCapacity() {
        val buffer = PreviewBuffer(initialCapacity = 128)
        val packed = buffer.ensure(128)
        packed.limit(16)
        packed.position(4)

        buffer.clear()

        assertEquals(128, packed.limit())
        assertEquals(0, packed.position())
        assertEquals(0, buffer.reallocations)
    }

    @Test
    fun aFreshBufferStartsEmptyAndStaysReusable() {
        val buffer = PreviewBuffer()

        val packed = buffer.ensure(0)

        assertEquals(0, buffer.capacity)
        assertEquals(0, packed.remaining())
        assertTrue(buffer.ensure(2048).capacity() >= 2048)
    }

    @Test
    fun negativeSizesAreRejected() {
        val buffer = PreviewBuffer(initialCapacity = 16)

        assertThrows(IllegalArgumentException::class.java) { buffer.ensure(-1) }
    }
}
