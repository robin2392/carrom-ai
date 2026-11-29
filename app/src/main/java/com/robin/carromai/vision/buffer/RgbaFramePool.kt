package com.robin.carromai.vision.buffer

import java.nio.ByteBuffer

/** RGBA8888 in a packed `Int`-per-pixel layout, as `ImageReader` delivers it interleaved. */
internal const val RGBA_BYTES_PER_PIXEL = 4

/**
 * One borrowed full-resolution RGBA frame from an [RgbaFramePool].
 *
 * The lease is the unit of ownership, not [buffer]. **Every acquisition returns a fresh lease
 * object**, and a lease is accepted for release at most once; that is what makes a stale reference -
 * one kept from a previous checkout of the same buffer - recognisable, where a flag on a reused
 * lease object would look legitimately checked out again.
 *
 * Three facts make release safe, and they are [GrayLease]'s guards deliberately copied:
 *
 * - [owner] names the one pool allowed to accept a release, so a lease cannot drift into another
 *   pool that happens to use the same frame size.
 * - [generation] is bumped whenever the pool reallocates for a new size, so a lease from before that
 *   change is retired for good - it can never be released back into the new generation.
 * - [checkedOut] flips exactly once, when the pool hands the lease out and when it accepts it back.
 *   A release of a lease that is already back (or was never in use) is inert instead of silently
 *   freeing a frame someone else is decoding.
 *
 * The buffer is tightly packed: the row stride is exactly [strideBytes], with no padding, so a
 * consumer reads row `y` at `buffer.get(rowOffset + x * RGBA_BYTES_PER_PIXEL)`. Copying from a
 * padded platform plane into a lease is the caller's job.
 *
 * Mutation of [checkedOut] happens only under the owning pool's lock.
 */
internal class RgbaLease internal constructor(
    /** The only pool that may accept a release of this lease. */
    internal val owner: RgbaFramePool,
    /** Allocation generation; a size change retires every earlier lease. */
    internal val generation: Int,
    val width: Int,
    val height: Int,
    /** Direct, tightly packed, `width * height * RGBA_BYTES_PER_PIXEL` bytes. */
    val buffer: ByteBuffer,
) {

    /** True while the lease is out of the pool. Guarded by [owner]'s lock. */
    internal var checkedOut: Boolean = true

    /** Bytes in one packed row. Equal to the buffer's row stride. */
    val strideBytes: Int
        get() = width * RGBA_BYTES_PER_PIXEL

    /** Bytes owned by this lease. */
    val byteCount: Int
        get() = strideBytes * height

    override fun toString(): String = "RgbaLease(${width}x${height}, gen=$generation)"
}

/**
 * A tiny fixed-size pool of reusable full-resolution RGBA direct buffers.
 *
 * This is the app's only allocator of native frame memory: two buffers, so one frame can be queued
 * while the vision thread decodes the previous one. When both are out, [tryAcquire] returns `null`
 * and the caller drops the frame - analysis must never make the frame source wait, because that
 * source runs on the capture thread.
 *
 * Reallocation happens only when the requested size changes (a resolution change, a rotation),
 * never per frame. [allocations] and [reallocations] exist so tests can prove that, and so the
 * numbers can be logged at session start.
 *
 * ### Release rules
 * [release] is deliberately strict, because getting this wrong hands the same pixels to two
 * consumers at once:
 *
 * 1. the lease must belong to **this** pool (checked by identity, not by size),
 * 2. it must currently be checked out - a second release of an already-returned lease is ignored,
 * 3. it must be from the current allocation generation and match the current size; anything older
 *    is retired and dropped rather than pooled,
 * 4. its buffer must not already be free, as a belt-and-braces guard against double insertion,
 * 5. the pool must still be open. On a closed pool the release only flips [RgbaLease.checkedOut]
 *    and returns without touching the free list, so a lease that outlives the pool can never be
 *    re-handed to another frame - the buffer simply becomes garbage (proposal §18.4).
 *
 * A rejected release leaves the lease dead (`checkedOut = false`) except for a foreign lease, whose
 * state belongs to its own pool.
 *
 * ### Borrows and deferred close
 * The pool is owned by the analysis session and borrowed for the lifetime of a capture session
 * (`RawFrameSink.tryBorrow()` / `deallocate()`). [close] is therefore split in two:
 *
 * - it takes effect **immediately** for everything that matters: [tryAcquire] returns `null`,
 *   [tryBorrow] returns `false`, and releases retire their leases;
 * - the buffers themselves are dropped only when the last borrow has ended, so a borrower still
 *   inside its teardown never observes a pool whose memory disappeared mid-teardown.
 *
 * [isDisposed] reports the second, deferred fact. Borrow accounting is balance-checked rather than
 * trusted: an extra [endBorrow] is inert and can never drive the count negative, and [borrowCount]
 * exists so a leak of the borrow itself is observable instead of silent.
 *
 * Thread-safe: acquire and release may come from different threads. No Android types, so the
 * lifecycle rules are unit-tested on the JVM. Nothing but field and list assignment happens under
 * the lock - no copy, no decode, no I/O.
 */
internal class RgbaFramePool(private val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val lock = Any()

    /** Free buffers, owned by the pool. A checked-out buffer is absent from this list. */
    private val free = ArrayList<ByteBuffer>(capacity)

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

    /** Open borrows; disposal is deferred until this reaches zero. */
    private var borrows = 0

    /** No new lease and no new borrow from now on. */
    var isClosed: Boolean = false
        private set

    /** The free list has been dropped. True only after [close] and the last [endBorrow]. */
    var isDisposed: Boolean = false
        private set

    /** Buffers currently free; the rest are leased out. */
    val available: Int
        get() = synchronized(lock) { free.size }

    /** Open borrows, for a balance assertion by the owner. */
    val borrowCount: Int
        get() = synchronized(lock) { borrows }

    /**
     * Borrows a buffer for a [width] x [height] frame, or null when all [capacity] buffers are in
     * use or the pool is closed. The returned lease is new on every call.
     */
    fun tryAcquire(width: Int, height: Int): RgbaLease? {
        require(width > 0 && height > 0) { "size must be positive, was ${width}x$height" }

        synchronized(lock) {
            if (isClosed) return null

            resizeIfNeeded(width, height)

            if (free.isEmpty() && allocatedForSize < capacity) allocate()
            if (free.isEmpty()) return null

            return RgbaLease(
                owner = this,
                generation = generation,
                width = this.width,
                height = this.height,
                buffer = free.removeAt(free.size - 1),
            )
        }
    }

    /**
     * Returns a lease to this pool, if this pool owns it and it is currently checked out.
     *
     * Foreign, duplicate, stale, retired, wrongly sized and post-close leases are ignored; see the
     * class documentation for the rules and why each one exists.
     */
    fun release(lease: RgbaLease) {
        synchronized(lock) {
            // A lease belongs to exactly one pool. Being the same size is not ownership.
            if (lease.owner !== this) return
            // Already back, or a stale reference from an earlier checkout: a second reference to
            // the same frame would hand it to two consumers at once.
            if (!lease.checkedOut) return

            lease.checkedOut = false

            // Closed: the lease is dead and its buffer is garbage, never pooled again.
            if (isClosed) return

            // Retired by a size change: the buffer is the wrong shape for this pool now.
            if (lease.generation != generation) return
            if (lease.width != width || lease.height != height) return
            if (free.size >= capacity) return
            if (free.any { it === lease.buffer }) return

            free.add(lease.buffer)
        }
    }

    /**
     * Registers one borrower (the capture session's sink). Returns false once the pool is closed, in
     * which case the caller must **not** call [endBorrow].
     *
     * This grants no access to the buffers - [tryAcquire] already owns that decision - it only keeps
     * disposal from happening underneath a borrower.
     */
    fun tryBorrow(): Boolean =
        synchronized(lock) {
            if (isClosed) return false
            borrows++
            true
        }

    /**
     * Ends one borrow started by [tryBorrow]. Inert when there is no open borrow, so an unbalanced
     * call cannot drive the count negative; [borrowCount] is the way to detect that instead.
     */
    fun endBorrow() {
        synchronized(lock) {
            if (borrows == 0) return
            borrows--
            if (borrows == 0 && isClosed) dispose()
        }
    }

    /**
     * Closes the pool: no new lease, no new borrow, and every later release retires its buffer.
     *
     * The free list is dropped immediately when nobody is borrowing; otherwise the last [endBorrow]
     * does it (see the class documentation). Idempotent.
     */
    fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            if (borrows == 0) dispose()
        }
    }

    /** Drops the pooled buffers. Caller holds the lock; runs at most once. */
    private fun dispose() {
        if (isDisposed) return
        isDisposed = true
        free.clear()
        allocatedForSize = 0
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
            val bytes = this.width.toLong() * this.height * RGBA_BYTES_PER_PIXEL
            require(bytes <= Int.MAX_VALUE) { "buffer for ${this.width}x${this.height} is too large" }

            free.add(ByteBuffer.allocateDirect(bytes.toInt()))
            allocatedForSize++
            allocations++
        }
    }

    private companion object {
        /** One being decoded, one queued behind it. Configurable via the constructor. */
        const val DEFAULT_CAPACITY = 2
    }
}
