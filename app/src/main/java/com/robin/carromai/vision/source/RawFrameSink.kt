package com.robin.carromai.vision.source

import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.FrameTap
import com.robin.carromai.capture.FrameThrottle
import com.robin.carromai.vision.buffer.RGBA_BYTES_PER_PIXEL
import com.robin.carromai.vision.buffer.RgbaFramePool
import com.robin.carromai.vision.buffer.RgbaLease
import com.robin.carromai.vision.pipeline.RawFrame
import com.robin.carromai.vision.pipeline.RawFrameSlot
import com.robin.carromai.vision.pipeline.RawFrameSource
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Copies full-resolution captured frames into the analysis pool, on the capture thread.
 *
 * This is the bridge between the two halves of M2.3.3: `FrameReader` calls [onFrame] inside its
 * `ImageReader` callback, this class copies the plane into a pooled RGBA buffer while the `Image` is
 * still open, and the lease is handed to the vision side through [RawFrameSlot]. Nothing blocks and
 * nothing is retained past the callback except the copy.
 *
 * ### Ownership, stated once
 * - The **pool belongs to the analysis session** ([com.robin.carromai.vision.pipeline.VisionEngine])
 *   and outlives every capture session. This sink **borrows** it via `tryBorrow()` and ends the
 *   borrow in [close]; it never disposes the pool.
 * - The **slot belongs to this sink**, one per capture session.
 * - A **lease has exactly one owner at every instant**: the sink until it is offered, the slot after
 *   that, and the pool after release. The `finally` in [onFrame] releases the lease on every path
 *   that does not hand it over, so a rejected, failed or throttled frame can never lose a buffer.
 *
 * ### Every rejection, and where the lease goes
 * | Rejection | Counter | Lease |
 * | --- | --- | --- |
 * | sink closed, or the pool was closed under us | — | never acquired |
 * | frame size differs from the expected geometry | [copiesRejectedSize] | never acquired |
 * | inside the 2 FPS interval | [copiesThrottled] | never acquired |
 * | both buffers are out with the decoder | [copiesDroppedNoBuffer] | `tryAcquire` returned null |
 * | copy validation or arithmetic failed | [copyFailures] | released in `finally` |
 * | displaced by a newer frame | [framesEvicted] | released by [onFrame] |
 * | cleared by [close] or [onSourceSizeChanged] | [framesCleared] | released by the clearing call |
 *
 * ### Log-only mode, and the engine consumer
 * With [drainImmediately] (the default) the sink is also its own consumer: it polls the slot and
 * returns the lease at once, so the copy is measured and nothing is decoded. That keeps
 * `available == capacity` observable in the log while the decode side does not exist yet. With the
 * engine draining, the sink is constructed with `drainImmediately = false`: it offers the frame,
 * wakes the engine through [onQueued], and the engine polls this sink (as a [RawFrameSource]) on
 * `carrom-vision`. The wake must therefore be cheap, non-blocking and non-throwing - it is a single
 * `Handler.post` - and a dropped wake costs nothing, because the next frame wakes the drain again.
 *
 * ### Threads (proposal §18.3)
 * [onFrame] runs on `carrom-capture`; [close] and [onSourceSizeChanged] run on main. Every field is
 * final, atomic, `@Volatile` with one writer, or confined to the capture thread - [throttle] is the
 * confined one, which is why main only *requests* a reset through [throttleResetPending].
 *
 * Plain Kotlin (no `android.*`) so the whole copy and ownership contract is unit-tested on the JVM;
 * the service injects its logger.
 */
internal class RawFrameSink(
    /** Borrowed, never owned. Created and disposed by the analysis session. */
    private val pool: RgbaFramePool,
    sourceWidth: Int,
    sourceHeight: Int,
    /** Minimum wall time between copied frames. 500 ms = 2 FPS. */
    private val intervalNanos: Long = DEFAULT_FRAME_INTERVAL_NANOS,
    private val logEveryCopies: Long = DEFAULT_LOG_EVERY_COPIES,
    /** Log-only consumer; see the class documentation. */
    private val drainImmediately: Boolean = true,
    /** Wakes the analysis drain after a frame is queued. Cheap, non-blocking, non-throwing. */
    private val onQueued: () -> Unit = {},
    private val onLog: (String) -> Unit = {},
) : FrameTap, RawFrameSource {

    private val slot = RawFrameSlot<RawFrame>()

    /** This sink's slot session; retired in [close]. */
    private val session = slot.open()

    /** The borrow that keeps the pool without owning it. False when the pool was already closed. */
    private val borrowed = pool.tryBorrow()

    /** The only cross-thread shutdown flag. */
    private val closed = AtomicBoolean(false)

    /** Capture thread only: `FrameThrottle` documents that it is not thread-safe. */
    private val throttle = FrameThrottle(intervalNanos)

    /** Main requests a throttle reset; the capture thread performs it (§18.3.2). */
    private val throttleResetPending = AtomicBoolean(false)

    /** Written by main during a resize, read by capture; `@Volatile` is the whole protocol. */
    @Volatile
    private var expectedWidth = sourceWidth

    @Volatile
    private var expectedHeight = sourceHeight

    private val copiesAccepted = AtomicLong()
    private val copiesThrottled = AtomicLong()
    private val copiesRejectedSize = AtomicLong()
    private val copiesDroppedNoBuffer = AtomicLong()
    private val copyFailures = AtomicLong()
    private val framesEvicted = AtomicLong()
    private val framesCleared = AtomicLong()

    private val copyNanosLast = AtomicLong()
    private val copyNanosMax = AtomicLong()
    private val copyNanosTotal = AtomicLong()

    /** Frames copied into the pool and handed to the slot. */
    val accepted: Long
        get() = copiesAccepted.get()

    /** Frames skipped by the 2 FPS gate. */
    val throttled: Long
        get() = copiesThrottled.get()

    /** Frames whose geometry did not match the expected source size. */
    val rejectedSize: Long
        get() = copiesRejectedSize.get()

    /** Frames dropped because both pooled buffers were in use. */
    val droppedNoBuffer: Long
        get() = copiesDroppedNoBuffer.get()

    /** Frames whose copy failed validation or threw. */
    val failures: Long
        get() = copyFailures.get()

    /** Leases released because a newer frame displaced them. */
    val evicted: Long
        get() = framesEvicted.get()

    /** Leases released by [close] or [onSourceSizeChanged]. */
    val cleared: Long
        get() = framesCleared.get()

    /** True once this sink has stopped, for any reason. */
    val isClosed: Boolean
        get() = closed.get()

    /** Frames displaced from the slot by a newer frame, for the drain's logs. */
    val replaced: Long
        get() = slot.replaced

    /** Frames the drain took after their session had already ended. */
    val droppedStale: Long
        get() = slot.droppedStale

    // --- RawFrameSource, called from the vision thread -----------------------------------------

    override fun poll(): RawFrame? = slot.poll()

    override fun isOpen(session: Long): Boolean = slot.isOpen(session)

    override fun onFrame(info: FrameInfo, plane: ByteBuffer): Boolean {
        if (closed.get() || !borrowed) return false

        // The engine can stop (and close the pool) while a capture session is still running. Stop
        // copying instead of hammering a closed pool with tryAcquire() on every display frame.
        if (pool.isClosed) {
            shutdown("pool closed by the analysis side")
            return false
        }

        // Requested by main, performed here: FrameThrottle must only ever be touched by this thread.
        if (throttleResetPending.getAndSet(false)) throttle.reset()

        // A frame from the old geometry can never be copied into a new-size buffer.
        if (info.width != expectedWidth || info.height != expectedHeight) {
            copiesRejectedSize.incrementAndGet()
            return false
        }

        if (!throttle.shouldEmit(info.timestampNanos)) {
            copiesThrottled.incrementAndGet()
            return false
        }

        // Non-blocking by contract: if the decoder holds both buffers, this frame is dropped and the
        // capture thread moves on. That is the steady-state path, not an error.
        val lease = pool.tryAcquire(info.width, info.height)
        if (lease == null) {
            copiesDroppedNoBuffer.incrementAndGet()
            return false
        }

        var handedOff = false
        try {
            val startNanos = System.nanoTime()
            if (!copyPlane(plane, info, lease)) {
                copyFailures.incrementAndGet()
                return false
            }
            recordCopy(System.nanoTime() - startNanos)

            val displaced = slot.offer(RawFrame(lease, info, session))
            // Ownership has moved to the slot from this point on.
            handedOff = true
            displaced?.let {
                pool.release(it.lease)
                framesEvicted.incrementAndGet()
            }

            if (drainImmediately) {
                drainLogOnly()
            } else {
                // Posting onto the vision looper. Contained because the capture thread is the
                // display's frame producer: a broken wake must cost this frame's analysis, never the
                // preview or the stream.
                runCatching { onQueued() }
            }

            copiesAccepted.incrementAndGet()
            logIfDue()
            return true
        } catch (e: RuntimeException) {
            copyFailures.incrementAndGet()
            return false
        } finally {
            // The one path that keeps a failed copy from leaking a buffer.
            if (!handedOff) pool.release(lease)
        }
    }

    /**
     * Ends the borrow and releases anything the slot still holds. Called on main at teardown.
     *
     * Idempotent: the second call does nothing, so every stop path may call it.
     */
    fun close() {
        val wasOpen = !closed.get()
        shutdown("closed")
        if (wasOpen) onLog("RawFrameSink closed: ${summary()}")
    }

    /**
     * New geometry for the next frames (a rotation or a display-size change). Called on main.
     *
     * A frame already waiting in the slot belongs to the old generation, so it is released here
     * rather than decoded against a mismatched destination.
     */
    fun onSourceSizeChanged(width: Int, height: Int) {
        expectedWidth = width
        expectedHeight = height
        throttleResetPending.set(true)

        val pending = slot.clear()
        if (pending != null) {
            pool.release(pending.lease)
            framesCleared.incrementAndGet()
        }
    }

    /** One line of counters for the periodic log. */
    fun summary(): String {
        val done = copiesAccepted.get()
        val average = if (done == 0L) 0L else copyNanosTotal.get() / done
        return "copied=$done throttled=${copiesThrottled.get()} " +
            "noBuffer=${copiesDroppedNoBuffer.get()} size=${copiesRejectedSize.get()} " +
            "failures=${copyFailures.get()} evicted=${framesEvicted.get()} " +
            "cleared=${framesCleared.get()} " +
            "copy[avg=${millis(average)} last=${millis(copyNanosLast.get())} " +
            "max=${millis(copyNanosMax.get())}] " +
            "pool[available=${pool.available} allocations=${pool.allocations} " +
            "closed=${pool.isClosed}] " +
            "slot[replaced=${slot.replaced} stale=${slot.droppedStale}]"
    }

    private fun shutdown(reason: String) {
        if (!closed.compareAndSet(false, true)) return

        slot.close(session)
        val pending = slot.clear()
        if (pending != null) {
            pool.release(pending.lease)
            framesCleared.incrementAndGet()
        }

        // Ends the borrow, and with it (if the pool is already closed) the pool's own disposal.
        if (borrowed) pool.endBorrow()

        onLog("RawFrameSink stopped: $reason")
    }

    /**
     * Copies the live plane into [lease], honouring `rowStride` and `pixelStride`.
     *
     * The destination is tightly packed: exactly `width * 4` bytes per row. When the source is
     * packed too (`pixelStride == 4`) a whole row moves in one bulk copy; a wider pixel stride falls
     * back to copying the R, G, B and A bytes of each pixel individually.
     *
     * @return false when the plane cannot supply a full frame; nothing is written in that case.
     */
    private fun copyPlane(plane: ByteBuffer, info: FrameInfo, lease: RgbaLease): Boolean {
        val width = info.width
        val height = info.height
        val rowStride = info.rowStride
        val pixelStride = info.pixelStride

        if (width <= 0 || height <= 0) return false
        if (pixelStride < RGBA_BYTES_PER_PIXEL) return false

        // Only the four bytes of the last pixel must exist: with a wide pixel stride the interleave
        // padding after it may be absent, and row padding after the last row certainly is.
        val shortestRow = (width - 1).toLong() * pixelStride + RGBA_BYTES_PER_PIXEL
        if (rowStride.toLong() < shortestRow) return false

        val required = (height - 1).toLong() * rowStride + shortestRow
        if (plane.limit().toLong() < required) return false
        if (lease.byteCount < width.toLong() * height * RGBA_BYTES_PER_PIXEL) return false

        val source = plane.duplicate()
        val destination = lease.buffer.duplicate()
        val rowBytes = width * RGBA_BYTES_PER_PIXEL

        if (pixelStride == RGBA_BYTES_PER_PIXEL) {
            var y = 0
            while (y < height) {
                val from = y * rowStride
                val to = y * rowBytes
                source.limit(from + rowBytes).position(from)
                destination.limit(to + rowBytes).position(to)
                destination.put(source)
                y++
            }
            return true
        }

        var y = 0
        while (y < height) {
            val from = y * rowStride
            val to = y * rowBytes
            var sourceIndex = from
            var destinationIndex = to
            var x = 0
            while (x < width) {
                destination.put(destinationIndex, source.get(sourceIndex))
                destination.put(destinationIndex + 1, source.get(sourceIndex + 1))
                destination.put(destinationIndex + 2, source.get(sourceIndex + 2))
                destination.put(destinationIndex + 3, source.get(sourceIndex + 3))
                x++
                sourceIndex += pixelStride
                destinationIndex += RGBA_BYTES_PER_PIXEL
            }
            y++
        }
        return true
    }

    /** Log-only consumer: takes the queued lease straight back to the pool. */
    private fun drainLogOnly() {
        val pending = poll() ?: return
        pool.release(pending.lease)
    }

    private fun recordCopy(nanos: Long) {
        copyNanosLast.set(nanos)
        copyNanosTotal.addAndGet(nanos)

        var currentMax = copyNanosMax.get()
        while (nanos > currentMax && !copyNanosMax.compareAndSet(currentMax, nanos)) {
            currentMax = copyNanosMax.get()
        }
    }

    private fun logIfDue() {
        val done = copiesAccepted.get()
        if (logEveryCopies <= 0L || done % logEveryCopies != 0L) return
        onLog("RawFrameSink $done frames: ${summary()}")
    }

    private fun millis(nanos: Long): String =
        String.format(java.util.Locale.ROOT, "%.2fms", nanos / 1_000_000.0)

    internal companion object {
        /** Two analysis frames per second, the milestone's ceiling. */
        const val DEFAULT_FRAME_INTERVAL_NANOS = 500_000_000L

        /** One log line every ten copied frames: 5 s at 2 FPS. */
        const val DEFAULT_LOG_EVERY_COPIES = 10L
    }
}
