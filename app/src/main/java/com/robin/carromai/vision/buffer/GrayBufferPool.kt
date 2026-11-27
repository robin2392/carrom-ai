package com.robin.carromai.vision.buffer

import com.robin.carromai.vision.model.GrayImage
import java.nio.ByteBuffer

/**
 * One borrowed buffer from a [GrayBufferPool].
 *
 * A lease is the unit of ownership, not the [image]. **Every acquisition returns a fresh lease
 * object**, and a lease is accepted for release at most once; that is what makes a stale reference
 * - one kept from a previous checkout of the same buffer - recognisable, where a flag on a reused
 * lease object would look legitimately checked out again.
 *
 * Three facts make release safe:
 *
 * - [owner] names the one pool allowed to accept a release, so a lease cannot drift into another
 *   pool that happens to use the same buffer dimensions.
 * - [generation] is bumped whenever the pool reallocates for a new size, so a lease from before that
 *   change is retired for good - it can never be released back into the new generation.
 * - [checkedOut] flips exactly once, when the pool hands the lease out and when it accepts it back.
 *   A release of a lease that is already back (or was never in use) is inert instead of silently
 *   freeing a buffer someone else is reading.
 *
 * Mutation of [checkedOut] happens only under the owning pool's lock.
 */
internal class GrayLease internal constructor(
    /** The only pool that may accept a release of this lease. */
    internal val owner: GrayBufferPool,
    /** Allocation generation; a size change retires every earlier lease. */
    internal val generation: Int,
    val image: GrayImage,
) {

    /** True while the lease is out of the pool. Guarded by [owner]'s lock. */
    internal var checkedOut: Boolean = true

    override fun toString(): String = "GrayLease(${image.width}x${image.height}, gen=$generation)"
}

/**
 * A tiny fixed-size pool of reusable grayscale buffers.
 *
 * Two buffers are enough for the depth-1 pipeline: one being converted while the analysis thread
 * still holds the previous one. When both are out, [tryAcquire] returns null and the caller drops
 * the frame - analysis must never make the frame source wait, because that source runs on the
 * capture thread.
 *
 * Reallocation happens only when the requested size changes (a resolution change, a rotation),
 * never per frame. [allocations] and [reallocations] exist so tests can prove that, and so the
 * numbers can be logged if allocation churn is ever suspected.
 *
 * ### Release rules
 * [release] is deliberately strict, because getting this wrong hands the same pixels to two
 * consumers at once:
 *
 * 1. the lease must belong to **this** pool (checked by identity, not by size),
 * 2. it must currently be checked out - a second release of an already-returned lease is ignored,
 * 3. it must be from the current allocation generation and match the current size; anything older
 *    is retired and dropped rather than pooled,
 * 4. its buffer must not already be free, as a belt-and-braces guard against double insertion.
 *
 * A rejected release leaves the lease dead (`checkedOut = false`) except for a foreign lease, whose
 * state belongs to its own pool.
 *
 * Thread-safe: acquire and release may come from different threads. No Android types, so the
 * lifecycle rules are unit-tested on the JVM.
 */
internal class GrayBufferPool(private val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val lock = Any()

    /** Free buffers, owned by the pool. A checked-out buffer is absent from this list. */
    private val free = ArrayList<GrayImage>(capacity)

    private var width = 0
    private var height = 0
    private var allocatedForSize = 0

    /** Bumped on every size change; leases from earlier generations can never return. */
    private var generation = 0

    /** Buffers created over the pool's lifetime. */
    var allocations: Int = 0
        private set

    /** How often a size change discarded the pooled buffers. */
    var reallocations: Int = 0
        private set

    /** Buffers currently free; the rest are leased out. */
    val available: Int
        get() = synchronized(lock) { free.size }

    /**
     * Borrows a buffer for a [width] x [height] image, or null when all [capacity] buffers are in
     * use. The returned lease is new on every call.
     */
    fun tryAcquire(width: Int, height: Int): GrayLease? {
        require(width > 0 && height > 0) { "size must be positive, was ${width}x$height" }

        synchronized(lock) {
            resizeIfNeeded(width, height)

            if (free.isEmpty() && allocatedForSize < capacity) allocate()
            if (free.isEmpty()) return null

            return GrayLease(this, generation, free.removeAt(free.size - 1))
        }
    }

    /**
     * Returns a lease to this pool, if this pool owns it and it is currently checked out.
     *
     * Foreign, duplicate, stale, retired and wrongly sized leases are ignored; see the class
     * documentation for the rules and why each one exists.
     */
    fun release(lease: GrayLease) {
        synchronized(lock) {
            // A lease belongs to exactly one pool. Being the same size is not ownership.
            if (lease.owner !== this) return
            // Already back, or a stale reference from an earlier checkout: a second reference to
            // the same buffer would hand it to two consumers at once.
            if (!lease.checkedOut) return

            lease.checkedOut = false

            // Retired by a size change: the buffer is the wrong shape for this pool now.
            if (lease.generation != generation) return
            if (lease.image.width != width || lease.image.height != height) return
            if (free.size >= capacity) return
            if (free.any { it === lease.image }) return

            free.add(lease.image)
        }
    }

    /** Discards pooled buffers and starts a new generation when the requested size changes. */
    private fun resizeIfNeeded(width: Int, height: Int) {
        if (this.width == width && this.height == height) return

        if (this.width != 0) reallocations++
        free.clear()
        allocatedForSize = 0
        generation++
        this.width = width
        this.height = height
    }

    /** Fills the pool up to [capacity]. Caller holds the lock. */
    private fun allocate() {
        while (allocatedForSize < capacity) {
            val pixels = width.toLong() * height
            require(pixels <= Int.MAX_VALUE) { "buffer for ${width}x$height is too large" }

            free.add(
                GrayImage(
                    width = width,
                    height = height,
                    stride = width,
                    buffer = ByteBuffer.allocateDirect(pixels.toInt()),
                ),
            )
            allocatedForSize++
            allocations++
        }
    }

    private companion object {
        /** One in conversion, one still being analysed. */
        const val DEFAULT_CAPACITY = 2
    }
}
