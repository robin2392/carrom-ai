package com.robin.carromai.vision.pipeline

import com.robin.carromai.capture.FrameConverter
import com.robin.carromai.vision.buffer.RGBA_BYTES_PER_PIXEL
import com.robin.carromai.vision.buffer.RgbaFramePool
import com.robin.carromai.vision.model.GrayImage
import com.robin.carromai.vision.preprocess.RgbaGraySampler
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * The vision thread's raw-frame drain: poll one frame, sample it to grayscale, release it.
 *
 * ### Ownership, on every path
 * A frame taken from [RawFrameSource.poll] is owned by this class until the `finally` of [drain]
 * releases it - after the consumer callback, so a consumer may read the colour pixels, and before
 * [drain] returns, so no buffer outlives the call. There is exactly one release per polled frame:
 * decided decode, failed decode, stale session, stopped engine and throwing consumer all reach the
 * same `finally`.
 *
 * ### Newest wins
 * The depth-1 policy lives in the slot, not here: [drain] takes whatever single frame is waiting. A
 * second frame offered while one waits displaces it, and the displacing code releases the displaced
 * lease; a repeated [requestDrain] therefore cannot build a backlog - it finds an empty slot and
 * returns.
 *
 * ### Scheduling
 * [schedule] is the owner's way to post [drain] onto the vision looper. [requestDrain] asks it once
 * per call and reports whether anything was posted, so the caller decides what a refused post means.
 * Posting is always allowed while running, even if the slot turns out to be empty: a drain that finds
 * nothing is a cheap no-op, and doing it unconditionally removes the lost-wakeup window that "post
 * only when a frame is waiting" would introduce.
 *
 * ### Failure policy
 * A frame that cannot be sampled is logged, counted in [failures] and dropped; the next frame is
 * unaffected. Errors (`OutOfMemoryError` and friends) are deliberately not caught - the process is
 * in no state to keep analysing. The lease is released either way.
 *
 * Plain Kotlin (pool, sampler and slot are all JVM-testable), so the ownership rules are proven
 * without a looper, a device or a service. Runs on `carrom-vision` only, except [attach],
 * [start], [stop] and the counters.
 */
internal class RawFrameDrain(
    /** Owned by the analysis session; only released here, never closed. */
    private val pool: RgbaFramePool,
    /** Long edge of the analysis image; the sampling step is derived from it. */
    private val maxEdgePx: Int,
    private val logEveryFrames: Long = DEFAULT_LOG_EVERY_FRAMES,
    /** Posts [drain] onto the vision looper. Called from the capture thread, so it must not block. */
    private val schedule: () -> Boolean = { false },
    /** Receives each sampled frame. Runs on the vision thread; both [RawAnalysis.lease] and
     *  [RawAnalysis.analysis] are only valid for the duration of the call. */
    private val onDecoded: (RawAnalysis) -> Unit = {},
    private val onLog: (String) -> Unit = {},
) {

    /** The capture session's sink, or null when no capture session is feeding analysis. */
    @Volatile
    private var source: RawFrameSource? = null

    /** False once the engine has stopped; a drain that runs anyway releases and does not decode. */
    @Volatile
    private var running = false

    // Vision thread only: the destination is reused across frames and never touched by another thread.
    private var destination: GrayImage? = null

    private val decodedCount = AtomicLong()
    private val staleCount = AtomicLong()
    private val inactiveCount = AtomicLong()
    private val failureCount = AtomicLong()

    private val decodeLastNanos = AtomicLong()
    private val decodeMaxNanos = AtomicLong()
    private val decodeTotalNanos = AtomicLong()

    /** Frames sampled and handed to the consumer. */
    val decoded: Long
        get() = decodedCount.get()

    /** Frames released without decoding because their capture session had ended. */
    val stale: Long
        get() = staleCount.get()

    /** Frames released without decoding because analysis had stopped. */
    val inactive: Long
        get() = inactiveCount.get()

    /** Frames that could not be sampled. Each one still went back to the pool. */
    val failures: Long
        get() = failureCount.get()

    /** Installs the session's frame source, or null to detach it. */
    fun attach(source: RawFrameSource?) {
        this.source = source
    }

    /** Marks the drain live. Called when the analysis session starts. */
    fun start() {
        running = true
    }

    /**
     * Marks the drain stopped. A frame already polled is still released; nothing new is decoded.
     *
     * This is only the flag: the engine's ordered shutdown keeps the queued drain ahead of the pool's
     * disposal, so a drain that runs after this call can never find a disposed pool.
     */
    fun stop() {
        running = false
    }

    /** Asks the owner to post [drain]. @return true when the post was accepted. */
    fun requestDrain(): Boolean {
        if (!running) return false
        return schedule()
    }

    /**
     * Polls and samples one frame. Runs on the vision thread.
     *
     * @return true when a frame was sampled and delivered.
     */
    fun drain(): Boolean {
        val current = source ?: return false
        val frame = current.poll() ?: return false

        try {
            if (!running) {
                inactiveCount.incrementAndGet()
                return false
            }

            // A frame from a retired capture session would mix two sessions' geometry.
            if (!current.isOpen(frame.session)) {
                staleCount.incrementAndGet()
                return false
            }

            val info = frame.info
            if (info.width <= 0 || info.height <= 0) {
                fail("empty frame ${info.width}x${info.height}")
                return false
            }

            val step = stepFor(info.width, info.height)
            val target = destinationFor(info.width, info.height, step)
            if (target == null) {
                fail("no destination for ${info.width}x${info.height} at step $step")
                return false
            }

            // The lease is tightly packed: its row stride is exactly width * 4 bytes.
            val stride = info.width * RGBA_BYTES_PER_PIXEL
            val pixels = frame.lease.buffer
            RgbaGraySampler.problem(
                source = pixels,
                srcWidth = info.width,
                srcHeight = info.height,
                srcStride = stride,
                step = step,
                destination = target,
            )?.let {
                fail("frame ${info.frameIndex} not sampled: $it")
                return false
            }

            val startNanos = System.nanoTime()
            if (!RgbaGraySampler.sample(pixels, info.width, info.height, stride, step, target)) {
                fail("sampling refused ${info.width}x${info.height}")
                return false
            }
            val decodeNanos = System.nanoTime() - startNanos

            decodedCount.incrementAndGet()
            record(decodeNanos)

            // The consumer runs before the release below, so it may read the colour pixels.
            onDecoded(RawAnalysis(info, frame.session, frame.lease, target, decodeNanos))
            return true
        } catch (e: Exception) {
            // Recoverable: one bad frame must not end the frame stream.
            fail(e.message ?: e.javaClass.simpleName, e)
            return false
        } finally {
            // Exactly one owner, exactly one release - on every path above.
            pool.release(frame.lease)
            logIfDue()
        }
    }

    /** One line of counters, for the device logs and the diagnostics screen. */
    fun summary(): String {
        val done = decodedCount.get()
        val average = if (done == 0L) 0L else decodeTotalNanos.get() / done
        return "raw: decoded=$done stale=${staleCount.get()} inactive=${inactiveCount.get()} " +
            "failures=${failureCount.get()} " +
            "decode[avg=${millis(average)} last=${millis(decodeLastNanos.get())} " +
            "max=${millis(decodeMaxNanos.get())}] " +
            "pool[available=${pool.available} allocations=${pool.allocations} " +
            "closed=${pool.isClosed}]"
    }

    /**
     * Integer sampling step for [width] x [height], mirroring `FrameConverter.downsampleStep`:
     * nearest neighbour, no upscaling, last partial row and column kept.
     */
    private fun stepFor(width: Int, height: Int): Int =
        FrameConverter.downsampleStep(width, height, maxEdgePx)

    /** Reuses one destination, reallocated only when the sampled size changes. */
    private fun destinationFor(width: Int, height: Int, step: Int): GrayImage? {
        val size = RgbaGraySampler.outputSize(width, height, step)
        if (size.width <= 0 || size.height <= 0) return null

        val current = destination
        if (current != null && current.width == size.width && current.height == size.height) {
            return current
        }

        val created = GrayImage(
            width = size.width,
            height = size.height,
            stride = size.width,
            buffer = ByteBuffer.allocateDirect(size.width * size.height),
        )
        destination = created
        return created
    }

    private fun fail(reason: String, error: Throwable? = null) {
        failureCount.incrementAndGet()
        onLog("Raw frame dropped: $reason" + (error?.let { " (${it.javaClass.simpleName})" } ?: ""))
    }

    private fun record(nanos: Long) {
        decodeLastNanos.set(nanos)
        decodeTotalNanos.addAndGet(nanos)

        var currentMax = decodeMaxNanos.get()
        while (nanos > currentMax && !decodeMaxNanos.compareAndSet(currentMax, nanos)) {
            currentMax = decodeMaxNanos.get()
        }
    }

    private fun logIfDue() {
        val done = decodedCount.get()
        if (logEveryFrames <= 0L || done == 0L || done % logEveryFrames != 0L) return
        onLog("RawFrameDrain $done frames: ${summary()}")
    }

    private fun millis(nanos: Long): String =
        String.format(Locale.ROOT, "%.2fms", nanos / 1_000_000.0)

    internal companion object {
        /** One log line per 30 decoded frames: 15 s at 2 FPS. */
        const val DEFAULT_LOG_EVERY_FRAMES = 30L
    }
}
