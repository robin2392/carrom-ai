package com.robin.carromai.vision.pipeline

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.PreviewSessionGate
import com.robin.carromai.vision.buffer.GrayBufferPool
import com.robin.carromai.vision.buffer.RgbaFramePool
import com.robin.carromai.vision.model.AnalysisMetrics
import com.robin.carromai.vision.model.GrayImage
import com.robin.carromai.vision.model.VisionConfig
import com.robin.carromai.vision.preprocess.ArgbGrayConverter
import com.robin.carromai.vision.preprocess.GrayResampler
import java.nio.ByteBuffer

/**
 * The analysis pipeline: one thread, one queued frame, a pooled buffer, and timings.
 *
 * ### Thread model
 * Exactly one `HandlerThread` (`carrom-vision`) ever runs [drain], so the pooled buffer it borrows
 * has a single writer and the reusable scratch array needs no synchronisation. The publishing side
 * (the app's main thread, via the preview flow) only tags a frame with the current session and
 * posts; it never converts, allocates or waits.
 *
 * ### Frame policy
 * [FrameQueue] keeps the newest frame and drops the rest, mirroring `acquireLatestImage()` in the
 * capture layer: for a live board a fresh frame beats a backlog. If no pooled buffer is free the
 * frame is dropped rather than queued, so analysis can never apply back-pressure to the source.
 *
 * ### Session safety
 * Each [start] opens a session token. Frames queued for an older token (restart, capture stopped,
 * new consent) are discarded by the queue, so two sessions' pixels can never be mixed - the same
 * rule that protects the preview store.
 *
 * ### Failure policy
 * A frame that fails for an ordinary reason (a recycled bitmap, a malformed buffer, a consumer
 * exception) is caught, counted and logged, so one bad frame cannot end the frame stream - the same
 * protection `FrameReader` gives its capture looper. Fatal VM errors are deliberately **not**
 * caught: an `OutOfMemoryError` or another `Error` means the process is in no state to keep
 * analysing, and swallowing it would hide a dying app behind a counter.
 *
 * Android-facing by design (looper, `Bitmap`); all of the arithmetic it calls is plain Kotlin and
 * JVM-tested.
 */
internal class VisionEngine(
    private val config: VisionConfig,
    private val metrics: AnalysisMetrics = AnalysisMetrics(),
    /** Receives each analysed frame. Runs on the analysis thread; [AnalysisOutcome.analysis] is
     *  only valid for the duration of the call. */
    private val onAnalysis: (AnalysisOutcome) -> Unit = {},
    /** Receives each sampled raw frame. Runs on the analysis thread; both the lease and the grayscale
     *  image are only valid for the duration of the call. */
    private val onRawAnalysis: (RawAnalysis) -> Unit = {},
) {

    private val queue = FrameQueue<AnalysisFrame>(PreviewSessionGate())
    private val pool = GrayBufferPool(BUFFER_COUNT)

    /**
     * Full-resolution RGBA buffers, owned by this analysis session.
     *
     * Borrowed by the capture-side sink for one capture session and never disposed by it; this is
     * the only place the buffers are created and closed. Lazy on the inside: the first
     * `tryAcquire` allocates, so an analysis session that never sees a full-resolution frame costs
     * nothing.
     */
    private val framePool = RgbaFramePool(RGBA_POOL_CAPACITY)
    private val lifecycleLock = Any()

    /**
     * The raw-frame drain: polls the capture session's sink, samples to grayscale, releases the lease.
     *
     * Its frames come from `RawFrameSink` rather than from a queue here, because the sink owns the
     * slot that gives a displaced lease back to the pool (§18.2 ownership table). All the drain's
     * work - and every release - happens on this engine's thread.
     */
    private val rawDrain = RawFrameDrain(
        pool = framePool,
        maxEdgePx = config.analysisMaxEdgePx,
        logEveryFrames = config.logEveryFrames.toLong(),
        schedule = ::postRawDrain,
        onDecoded = onRawAnalysis,
        onLog = { line -> Log.i(TAG, line) },
    )

    private val rawDrainRunnable = Runnable { rawDrain.drain() }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var session: Long = NO_SESSION

    @Volatile
    private var running: Boolean = false

    // Analysis thread only: no lock needed, and none may be taken by another thread.
    private var argb = IntArray(0)
    private var destination: GrayImage? = null

    private val drainRunnable = Runnable { drain() }

    val isRunning: Boolean
        get() = running

    /**
     * Starts the analysis thread and opens a session.
     *
     * @return false only when the thread could not be created; repeated calls are harmless.
     */
    fun start(): Boolean {
        synchronized(lifecycleLock) {
            if (thread != null) return true

            val created = HandlerThread(THREAD_NAME)
            created.start()
            thread = created
            handler = Handler(created.looper)
            session = queue.open()
            running = true
            rawDrain.start()

            Log.i(
                TAG,
                "Analysis thread started (session $session, max edge " +
                    "${config.analysisMaxEdgePx}px, crop ${config.crop ?: "full frame"})",
            )
            return true
        }
    }

    /**
     * Stops analysis: the session is retired, any queued frame is discarded and the thread exits.
     *
     * At most one frame that is already being analysed can still reach the callback; consumers must
     * ignore outcomes once they have stopped listening, exactly like the preview contract.
     *
     * ### Ordered pool disposal
     * The pool is **not** closed here. Disposal is posted to the vision looper, so it runs behind
     * every drain already queued - including one that is mid-copy - and therefore after the final
     * drain's `finally` has returned its lease. Only when the thread is proven dead is the pool
     * closed on this thread, and if neither holds the pool is deliberately left alone (see
     * [PoolDisposal]).
     *
     * @return the vision thread whose termination proves every decode has finished, or null when
     *   analysis was not running (so a repeated call is a no-op). Callers must not block on it: the
     *   `Thread` is returned so a drain can be *observed*, never so it can be joined.
     */
    fun stop(): Thread? = synchronized(lifecycleLock) {
        running = false

        val visionThread = thread ?: return null
        val visionHandler = handler
        thread = null
        handler = null

        queue.clear()?.let { metrics.onDroppedInactive() }
        queue.close(session)
        session = NO_SESSION

        // No new raw frame is decoded from here on. A drain already queued still runs - ahead of the
        // disposal posted below - and releases the frame it polls, so nothing is left checked out.
        rawDrain.stop()

        disposePool(visionThread, visionHandler)

        visionThread.quitSafely()
        Log.i(TAG, "Analysis thread stopped (pool disposal ${disposePost.name.lowercase()})")
        visionThread
    }

    /** How far this session's pool-disposal attempt got. */
    @Volatile
    var disposePost: DisposePost = DisposePost.NOT_ATTEMPTED
        private set

    /**
     * Queues the pool's disposal behind the pending drains, or proves the thread is gone first.
     *
     * `quitSafely()` handles messages that are already due before it exits, so a runnable posted
     * before it is guaranteed to run after any drain that was queued earlier - which is exactly the
     * ordering the buffer needs. A refused post proves nothing about the running decode, so in that
     * case the decision is handed to [PoolDisposal] rather than guessed.
     */
    private fun disposePool(visionThread: Thread, visionHandler: Handler?) {
        disposePost = DisposePost.ATTEMPTING

        val dispose = Runnable {
            framePool.close()
            Log.i(TAG, "RGBA frame pool closed after the final drain returned its lease")
        }

        val accepted = try {
            visionHandler?.post(dispose) ?: false
        } catch (e: RuntimeException) {
            Log.w(TAG, "Posting the RGBA pool disposal failed", e)
            false
        }
        disposePost = if (accepted) DisposePost.ACCEPTED else DisposePost.FAILED

        when (PoolDisposal.decide(disposePost, visionThread.isAlive)) {
            DisposeAction.POSTED -> Unit

            DisposeAction.INLINE -> {
                framePool.close()
                Log.i(TAG, "RGBA frame pool closed inline; the vision thread had already exited")
            }

            DisposeAction.ABANDONED -> Log.w(
                TAG,
                "Not disposing the RGBA pool: the vision thread is alive and no disposal was queued",
            )
        }
    }

    /**
     * Offers the newest preview frame. Called from the publishing thread (main).
     *
     * @return false when analysis is not running; the frame is then ignored.
     */
    fun offer(colour: Bitmap, info: FrameInfo): Boolean {
        if (!running) return false

        val current = session
        if (current == NO_SESSION) return false

        val target = synchronized(lifecycleLock) { handler } ?: return false

        queue.offer(AnalysisFrame(current, colour, info))
        metrics.onOffered()

        // Always posted: a drain that finds nothing is a cheap no-op, and posting unconditionally
        // removes the lost-wakeup window that "post only when the slot was empty" would introduce.
        target.post(drainRunnable)
        return true
    }

    /**
     * Installs the capture session's frame source, or null to detach it. Called from main.
     *
     * Attaching does not wake the drain: the source wakes it per frame, and a stale attachment is
     * harmless because [RawFrameDrain.drain] finds an empty slot.
     */
    fun attachRawSource(source: RawFrameSource?) {
        rawDrain.attach(source)
    }

    /**
     * Wakes the raw drain. Called from the capture thread once a frame is queued.
     *
     * Non-blocking and contained: it only posts, and a refused post costs this frame's analysis, not
     * the capture stream. @return true when the post was accepted.
     */
    fun requestRawDrain(): Boolean = rawDrain.requestDrain()

    /** Posts the drain onto the vision looper. Called from the capture thread. */
    private fun postRawDrain(): Boolean {
        if (!running) return false

        val target = synchronized(lifecycleLock) { handler } ?: return false
        return try {
            target.post(rawDrainRunnable)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Posting the raw drain failed", e)
            false
        }
    }

    /**
     * The session's RGBA pool, for the capture-side `FrameTap` to borrow.
     *
     * The caller must call `tryBorrow()` and `endBorrow()`, and must never dispose it: closing is
     * [stop]'s job, and only after every borrower is done.
     */
    internal fun framePool(): RgbaFramePool = framePool

    /** Current counters and timings, including this queue's drop counts. */
    fun snapshot(): AnalysisMetrics.Snapshot = metrics.snapshot(queue.replaced, queue.droppedStale)

    /** Runs on the analysis thread only. */
    private fun drain() {
        val frame = queue.poll() ?: return

        if (!running) {
            metrics.onDroppedInactive()
            return
        }

        val colour = frame.colour
        val width = colour.width
        val height = colour.height
        if (width <= 0 || height <= 0) {
            metrics.onFailure("empty bitmap ${width}x$height")
            return
        }

        val lease = pool.tryAcquire(width, height)
        if (lease == null) {
            // Both buffers are still busy: drop, never wait for the capture/preview side.
            metrics.onDroppedNoBuffer()
            return
        }

        try {
            val convertStart = System.nanoTime()
            val pixels = argbScratch(width * height)
            colour.getPixels(pixels, 0, width, 0, 0, width, height)

            ArgbGrayConverter.problem(pixels.size, width, height, lease.image)?.let {
                metrics.onFailure(it)
                return
            }
            if (!ArgbGrayConverter.convert(pixels, width, height, lease.image)) {
                metrics.onFailure("grayscale conversion refused ${width}x$height")
                return
            }
            val convertNanos = System.nanoTime() - convertStart

            val target = destinationFor(lease.image)
            if (target == null) {
                metrics.onFailure("no destination for ${lease.image}")
                return
            }
            GrayResampler.problem(lease.image, target, config.crop, config.analysisMaxEdgePx)?.let {
                metrics.onFailure(it)
                return
            }

            val resampleStart = System.nanoTime()
            GrayResampler.resample(lease.image, target, config.crop, config.analysisMaxEdgePx)
            val resampleNanos = System.nanoTime() - resampleStart

            metrics.onAnalysed(convertNanos, resampleNanos)
            logIfDue()
            onAnalysis(AnalysisOutcome(frame, target, convertNanos, resampleNanos))
        } catch (e: Exception) {
            // Recoverable: report it and keep analysing the next frame. Errors (OutOfMemoryError,
            // StackOverflowError, ...) are intentionally left to propagate - they are not frame
            // failures and must not be recorded as if they were.
            metrics.onFailure(e.message ?: e.javaClass.simpleName)
            Log.w(TAG, "Analysis of frame ${frame.info.frameIndex} failed", e)
        } finally {
            // The lease is returned on every path, including the early returns above.
            pool.release(lease)
        }
    }

    /** Reused ARGB scratch; grown only when a larger frame arrives. */
    private fun argbScratch(pixels: Int): IntArray {
        val current = argb
        if (current.size >= pixels) return current
        val created = IntArray(pixels)
        argb = created
        return created
    }

    /** One reusable destination, reallocated only when the analysis size changes. */
    private fun destinationFor(source: GrayImage): GrayImage? {
        val region = GrayResampler.effectiveRegion(source, config.crop)
        if (region.isEmpty) return null

        val size = GrayResampler.outputSize(region, config.analysisMaxEdgePx)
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

    private fun logIfDue() {
        val snapshot = metrics.snapshot(queue.replaced, queue.droppedStale)
        if (snapshot.analysed % config.logEveryFrames != 0L) return
        Log.i(TAG, "frame ${snapshot.analysed}: ${snapshot.describe()}")
    }

    private companion object {
        const val TAG = "VisionEngine"
        const val THREAD_NAME = "carrom-vision"

        /** Two pooled buffers: one converting, one still being analysed. */
        const val BUFFER_COUNT = 2

        /** Two RGBA buffers: one queued, one being decoded. */
        const val RGBA_POOL_CAPACITY = 2

        /** Matches `PreviewSessionGate`'s "never issued" token. */
        const val NO_SESSION = 0L
    }
}
