package com.robin.carromai.vision.pipeline

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.capture.PreviewSessionGate
import com.robin.carromai.vision.buffer.GrayBufferPool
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
) {

    private val queue = FrameQueue<AnalysisFrame>(PreviewSessionGate())
    private val pool = GrayBufferPool(BUFFER_COUNT)
    private val lifecycleLock = Any()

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
     */
    fun stop() {
        synchronized(lifecycleLock) {
            running = false

            val captureThread = thread ?: return
            thread = null
            handler = null

            queue.clear()?.let { metrics.onDroppedInactive() }
            queue.close(session)
            session = NO_SESSION

            captureThread.quitSafely()
            Log.i(TAG, "Analysis thread stopped")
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

        /** Matches `PreviewSessionGate`'s "never issued" token. */
        const val NO_SESSION = 0L
    }
}
