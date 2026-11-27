package com.robin.carromai.capture

import java.nio.ByteBuffer

/**
 * Reusable destination buffer for packed RGBA preview pixels.
 *
 * The capture thread converts up to two previews per second, and every conversion needs a
 * `width * height * 4` byte destination before it can be copied into a `Bitmap`. Allocating that on
 * every frame would churn the heap for no reason, so one buffer is kept and grown only when the
 * capture size (or the preview size) really changes - which is exactly what happens once per
 * rotation.
 *
 * Kept Android-free so its reuse rules can be unit-tested on the JVM.
 *
 * Not thread-safe by design: it is only ever touched from the capture thread.
 */
internal class PreviewBuffer(initialCapacity: Int = 0) {

    private var backing: ByteBuffer = ByteBuffer.allocate(initialCapacity.coerceAtLeast(0))

    /** How often the backing buffer had to be replaced, for diagnostics. */
    var reallocations: Int = 0
        private set

    val capacity: Int
        get() = backing.capacity()

    /**
     * Returns a buffer with room for [requiredBytes], reusing the existing allocation when it is
     * already large enough.
     *
     * The returned buffer is always rewound (position 0) and exposes its full capacity, because the
     * previous caller may have narrowed the limit to the bytes it actually wrote.
     *
     * @throws IllegalArgumentException when [requiredBytes] is negative.
     */
    fun ensure(requiredBytes: Int): ByteBuffer {
        require(requiredBytes >= 0) { "requiredBytes must be >= 0, was $requiredBytes" }

        if (backing.capacity() < requiredBytes) {
            val grown = maxOf(requiredBytes, maxOf(backing.capacity() * 2, MIN_CAPACITY))
            backing = ByteBuffer.allocate(grown)
            reallocations++
        } else if (backing.limit() != backing.capacity()) {
            backing.limit(backing.capacity())
        }

        backing.position(0)
        return backing
    }

    /** Drops any position/limit narrowing without touching the allocation. */
    fun clear() {
        backing.position(0)
        backing.limit(backing.capacity())
    }

    private companion object {
        /** Avoids re-growing a handful of times for the first small frames. */
        const val MIN_CAPACITY = 16 * 1024
    }
}
