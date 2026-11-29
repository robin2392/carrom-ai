package com.robin.carromai.capture

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Owns the frame side of a MediaProjection session: the capture thread, the [ImageReader] the
 * `VirtualDisplay` draws into, its [Surface], and the throttled conversion into preview bitmaps.
 *
 * ### Thread ownership
 * There is exactly **one** thread that touches frames: the `HandlerThread` created in [start].
 * The [ImageReader.OnImageAvailableListener] is registered with that thread's looper, so
 * [handleImage] never runs on the main thread. Rules that follow from it:
 *
 * - `ImageReader`, `Surface`, the listener and the reused [PreviewBuffer] are only mutated from the
 *   capture thread, except while [start] holds the lock before any producer exists.
 * - [release] does not close anything from the caller's thread. It flips a `@Volatile` flag under
 *   the lock, then **posts the actual cleanup onto the capture thread**. Because that thread runs
 *   the listener too, cleanup can never interleave with a callback that is already in progress; a
 *   callback that was queued before the flag was set simply sees `released == true` and closes its
 *   `Image` without touching anything else.
 * - The image itself is closed in a `finally`, so rejected frames, validation failures, conversion
 *   exceptions and callback exceptions all release their buffer back to the reader.
 *
 * ### Buffers
 * `ImageReader` is created with [MAX_IMAGES] buffers: the producer fills one while we hold at most
 * one other, and `acquireLatestImage()` discards stale frames instead of queueing them (which is
 * why a slow conversion can never build a backlog). The plane is **never** retained beyond the
 * callback; only the plain [FrameInfo] metadata survives.
 *
 * ### Preview
 * Every acquired frame is measured, but only frames that pass [throttle] are converted, and only
 * while [setPreviewActive] has been called with `true`. The conversion samples the plane down to at
 * most [DEFAULT_PREVIEW_MAX_EDGE_PX] on the long edge, using [FrameConverter], and fills a new
 * `Bitmap` that is handed to the caller - ownership of that bitmap transfers to the UI, so it is
 * never recycled here.
 *
 * ### Tap
 * An optional [FrameTap] receives **every** acquired frame, before the preview gate and independent
 * of [setPreviewActive], so analysis never depends on whether the bubble is visible. It is called
 * inside the callback with the live plane, owns nothing, and cannot affect the preview or the frame
 * stream: see [FrameTap] for the contract and [deliver] for the containment rule. With no tap
 * registered the callback behaves exactly as it did before the tap existed.
 *
 * Single-use, like the projection that feeds it: after [release] a new reader is needed. Rotation
 * therefore replaces the reader, not the projection.
 *
 * Owned by `CaptureSession`, which creates exactly one reader per session, hands [surface] to the
 * `VirtualDisplay` it creates, and calls [release] only once that display has been released. No
 * other code may call [start] or [release].
 */
internal class FrameReader(
    private val throttle: FrameThrottle = FrameThrottle(DEFAULT_PREVIEW_INTERVAL_NANOS),
    private val maxPreviewEdgePx: Int = DEFAULT_PREVIEW_MAX_EDGE_PX,
    /**
     * Swaps red and blue while packing. `RGBA_8888` planes and `ARGB_8888` bitmaps normally agree
     * on byte order, so this stays `false` unless the physical-device colour check says otherwise.
     */
    private val swapRedBlue: Boolean = false,
    /** Metadata for every frame that passed the throttle. Called on the capture thread. */
    private val onFrame: (FrameInfo) -> Unit = { _ -> },
    /** A new preview bitmap plus the metadata of the frame it came from. Capture thread. */
    private val onPreview: (Bitmap, FrameInfo) -> Unit = { _, _ -> },
) {

    private val lock = Any()

    @Volatile
    private var released = false

    @Volatile
    private var previewActive = false

    @Volatile
    private var previewFailures = 0L

    /** The optional second consumer; read on the capture thread, replaced from the main thread. */
    @Volatile
    private var tap: FrameTap? = null

    /**
     * True while a surface swap owns the reader (proposal §9.3 phase 1).
     *
     * Written on the capture thread only, read there by [handleImage]: a callback that was already
     * queued when the listener was detached sees this flag and drops its frame instead of delivering
     * old geometry to the next configuration's consumers.
     */
    @Volatile
    private var swapInProgress = false

    /** Epoch of the swap currently in progress; every phase re-checks it (§9.4 rule 2). */
    @Volatile
    private var swapEpoch = 0L

    /** Deliveries of swap results go back to the thread that owns the display. */
    private val mainHandler = Handler(Looper.getMainLooper())

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var reader: ImageReader? = null
    private var target: Surface? = null
    private var previewBuffer = PreviewBuffer()

    /** Frames acquired so far; capture thread only. */
    private var acquiredFrames = 0L

    /**
     * Frames not converted: throttled out, skipped while the preview is inactive, or lost to a
     * failed conversion. A backgrounded app therefore looks like it is dropping frames, which is
     * intended - they are still acquired and closed, just never copied. Capture thread only.
     */
    private var droppedFrames = 0L

    val isReleased: Boolean
        get() = released

    val previewFailureCount: Long
        get() = previewFailures

    /** The surface to hand to `createVirtualDisplay`, or null before [start] / after [release]. */
    val surface: Surface?
        get() = synchronized(lock) { target }

    /**
     * Creates the capture thread and the reader at the real capture size reported by the platform.
     *
     * @return false when the reader could not be created; nothing is left running in that case.
     */
    fun start(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) {
            Log.e(TAG, "Refusing to start a frame reader for ${width}x$height")
            return false
        }

        synchronized(lock) {
            if (released) {
                Log.w(TAG, "start() called on a released frame reader")
                return false
            }
            if (reader != null) {
                Log.w(TAG, "start() called twice; keeping the first reader")
                return true
            }

            val captureThread = HandlerThread(THREAD_NAME).apply { start() }
            val captureHandler = Handler(captureThread.looper)

            val imageReader = try {
                ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unable to create an ImageReader for ${width}x$height", e)
                captureThread.quitSafely()
                return false
            }

            try {
                imageReader.setOnImageAvailableListener(::handleImage, captureHandler)
                target = imageReader.surface
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unable to register the frame listener", e)
                runCatching { imageReader.close() }
                    .onFailure { Log.w(TAG, "ImageReader close failed", it) }
                captureThread.quitSafely()
                return false
            }

            thread = captureThread
            handler = captureHandler
            reader = imageReader
            acquiredFrames = 0L
            droppedFrames = 0L
            previewFailures = 0L
            // No producer exists yet, so resetting the gate here cannot race a callback.
            throttle.reset()

            Log.i(
                TAG,
                "Frame reader ready: ${width}x$height RGBA_8888, $MAX_IMAGES buffers, " +
                    "preview <= ${maxPreviewEdgePx}px every ${DEFAULT_PREVIEW_INTERVAL_NANOS / 1_000_000}ms",
            )
            return true
        }
    }

    /**
     * Turns preview conversion on or off. Off (the default) is the backgrounded case: frames are
     * still acquired and closed, but nothing is copied, allocated or reported.
     *
     * Switching off cannot cancel a conversion that is already running: because the flag is read on
     * the capture thread, **at most one more** [onPreview] delivery can arrive after this call
     * returns - and likewise after [release]. The consumer must ignore previews once it has stopped
     * listening instead of assuming silence; dropping a bitmap is harmless, waiting for one is not.
     */
    fun setPreviewActive(active: Boolean) {
        if (released) return
        val wasActive = previewActive
        previewActive = active
        if (active && !wasActive) {
            // Show the preview immediately instead of waiting out the remainder of the interval.
            // Posted so the gate still only ever changes on the capture thread.
            handler?.post { throttle.reset() }
        }
    }

    /**
     * Registers or clears the optional [FrameTap]. Called from the main thread.
     *
     * Delivery reads the field once per frame on the capture thread, so clearing it cannot
     * interrupt a delivery that is already running: **at most one more** frame may still reach the
     * old tap after this returns - the same contract as [setPreviewActive]. The tap must therefore
     * tolerate a call after it considers itself closed. [release] clears it as well, so a released
     * reader never keeps a sink alive.
     */
    fun setFrameTap(tap: FrameTap?) {
        if (released && tap != null) return
        this.tap = tap
    }

    // --- Surface swap (proposal §9.3 phases 1, 3 and the abort path) ------------------------------

    /**
     * Phase 1: detaches the frame listener so no new frame is delivered while the reader is replaced.
     *
     * Runs on the capture thread, the only thread that may touch the listener, so it cannot
     * interleave with a callback. A callback already queued sees [swapInProgress] and drops its
     * frame, which is why the detach needs no wait on that thread.
     *
     * @param onDetached called on the main thread with false when the reader is released, was never
     *   started, or the capture thread is no longer accepting work - in every case there is nothing
     *   to swap.
     */
    fun beginSurfaceSwap(epoch: Long, onDetached: (Boolean) -> Unit) {
        val captureHandler = synchronized(lock) { handler }
        if (released || captureHandler == null) {
            deliverToMain { onDetached(false) }
            return
        }

        val task = Runnable {
            if (released) {
                deliverToMain { onDetached(false) }
                return@Runnable
            }

            swapEpoch = epoch
            swapInProgress = true
            val current = synchronized(lock) { reader }
            runCatching { current?.setOnImageAvailableListener(null, null) }
                .onFailure { Log.w(TAG, "Detaching the frame listener failed", it) }

            deliverToMain { onDetached(!released) }
        }

        if (!postToCapture(captureHandler, task)) {
            deliverToMain { onDetached(false) }
        }
    }

    /**
     * Phase 3: builds the reader for the new size and retires the old one.
     *
     * The whole replacement runs on the capture thread - the same thread that owns the reader and
     * runs every callback - so it can never interleave with a frame. The old listener stays detached
     * on success; the new reader's listener is registered before its surface is handed out, so the
     * first frame of the new geometry is delivered rather than lost.
     *
     * @param onSwapped called on the main thread with the new surface, or null when the swap did not
     *   happen (stale epoch, released reader, or a reader that could not be created). In the null
     *   case the old geometry is kept and the old listener is re-attached.
     */
    fun completeSurfaceSwap(
        epoch: Long,
        width: Int,
        height: Int,
        onSwapped: (Surface?) -> Unit,
    ) {
        val captureHandler = synchronized(lock) { handler }
        if (released || captureHandler == null) {
            deliverToMain { onSwapped(null) }
            return
        }

        val task = Runnable {
            // A superseded epoch must not touch the reader the newer epoch now owns.
            if (released || epoch != swapEpoch) {
                deliverToMain { onSwapped(null) }
                return@Runnable
            }

            val oldReader: ImageReader?
            val oldSurface: Surface?
            synchronized(lock) {
                oldReader = reader
                oldSurface = target
            }

            val newReader = try {
                ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unable to create an ImageReader for ${width}x$height", e)
                null
            }

            if (newReader == null) {
                keepOldGeometry(epoch, oldReader, captureHandler)
                deliverToMain { onSwapped(null) }
                return@Runnable
            }

            try {
                newReader.setOnImageAvailableListener(::handleImage, captureHandler)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Unable to register the new frame listener", e)
                runCatching { newReader.close() }
                    .onFailure { Log.w(TAG, "New ImageReader close failed", it) }
                keepOldGeometry(epoch, oldReader, captureHandler)
                deliverToMain { onSwapped(null) }
                return@Runnable
            }

            val newSurface = newReader.surface
            synchronized(lock) {
                reader = newReader
                target = newSurface
            }
            swapInProgress = false

            // The old reader and its surface are only touched now: the display no longer targets
            // them (phase 2 detached the producer) and no callback can be running on this thread.
            runCatching { oldReader?.close() }
                .onFailure { Log.w(TAG, "Old ImageReader close failed", it) }
            runCatching { oldSurface?.release() }
                .onFailure { Log.w(TAG, "Old capture surface release failed", it) }

            // New geometry: the next frame must not wait out the previous interval.
            throttle.reset()

            Log.i(TAG, "Frame reader swapped to ${width}x$height (epoch $epoch)")
            deliverToMain { onSwapped(newSurface) }
        }

        if (!postToCapture(captureHandler, task)) {
            deliverToMain { onSwapped(null) }
        }
    }

    /**
     * Aborts a swap that will not complete (phase 2 refused, or the caller gave up).
     *
     * Re-attaches the listener of whichever reader is current. Safe to call twice and after a
     * release, because both cases are checked on the capture thread.
     */
    fun abortSurfaceSwap() {
        val captureHandler = synchronized(lock) { handler } ?: return

        val task = Runnable {
            swapInProgress = false
            if (released) return@Runnable

            val current = synchronized(lock) { reader }
            val handler = synchronized(lock) { this.handler }
            if (current != null && handler != null) {
                runCatching { current.setOnImageAvailableListener(::handleImage, handler) }
                    .onFailure { Log.w(TAG, "Re-attaching the frame listener failed", it) }
            }
        }

        postToCapture(captureHandler, task)
    }

    /** Restores the listener of the reader that is still current and ends the swap. */
    private fun keepOldGeometry(epoch: Long, oldReader: ImageReader?, captureHandler: Handler) {
        swapInProgress = false
        if (released) return
        if (epoch != swapEpoch) return

        runCatching { oldReader?.setOnImageAvailableListener(::handleImage, captureHandler) }
            .onFailure { Log.w(TAG, "Restoring the frame listener failed", it) }
        Log.w(TAG, "Reader swap for epoch $epoch failed; keeping the previous geometry")
    }

    /** Posts to the capture thread. False when it is gone, which is not proof of anything else. */
    private fun postToCapture(captureHandler: Handler, task: Runnable): Boolean =
        try {
            captureHandler.post(task)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Posting the swap phase failed", e)
            false
        }

    private fun deliverToMain(callback: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback()
        } else {
            mainHandler.post(callback)
        }
    }

    /**
     * Idempotent teardown.
     *
     * ### Precondition
     * Call this **after** the `VirtualDisplay` has been released, so the producer is gone before the
     * surface it was drawing into disappears.
     *
     * ### Asynchronous
     * This method returns **before** the reader, surface and capture thread are actually closed:
     * cleanup is posted to the capture thread so it cannot interleave with a callback in progress.
     * The surface is therefore still nullable-but-not-closed for a moment after the call, and at
     * most one in-flight preview may still be delivered (see [setPreviewActive]).
     */
    fun release() {
        val captureThread: HandlerThread?
        val captureHandler: Handler?
        val imageReader: ImageReader?
        val targetSurface: Surface?

        synchronized(lock) {
            if (released) return
            released = true
            captureThread = thread
            captureHandler = handler
            imageReader = reader
            targetSurface = target
            thread = null
            handler = null
            reader = null
            target = null
            // A delivery already in flight keeps its own reference; no new one can start.
            tap = null
        }

        if (captureHandler == null) {
            Log.i(TAG, "Frame reader released (it was never started)")
            return
        }

        val cleanup = Runnable {
            // Runs on the capture thread, so it cannot race an in-flight callback.
            runCatching { imageReader?.setOnImageAvailableListener(null, null) }
                .onFailure { Log.w(TAG, "Could not detach the frame listener", it) }
            runCatching { imageReader?.close() }
                .onFailure { Log.w(TAG, "ImageReader close failed", it) }
            runCatching { targetSurface?.release() }
                .onFailure { Log.w(TAG, "Capture surface release failed", it) }
            previewBuffer.clear()
            runCatching { captureThread?.quitSafely() }
                .onFailure { Log.w(TAG, "Capture thread shutdown failed", it) }
            Log.i(TAG, "Frame reader released")
        }

        if (captureHandler.looper.isCurrentThread) {
            cleanup.run()
            return
        }

        // A failed post is NOT proof that no callback is running: `post()` returns false as soon as
        // the looper is quitting or gone, which says nothing about a `handleImage` call that is
        // still executing. Cleaning up inline here would close the reader and release the surface
        // underneath a live callback. The cleanup therefore runs on no thread until the capture
        // thread is proven terminated, and until then it stays retained by the watcher.
        val postingThread = captureThread
        if (postingThread == null) {
            Log.w(TAG, "Capture handler exists without a thread; not cleaning up inline")
            return
        }

        val posted = try {
            captureHandler.post(cleanup)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Posting the capture cleanup failed", e)
            false
        }

        if (!posted) {
            Log.w(
                TAG,
                "Capture thread is not accepting the cleanup; waiting for proven termination",
            )
            drainWatcher.watch(THREAD_NAME, postingThread) { cleanup.run() }
        }
    }

    /**
     * `ImageReader` callback. Runs on the capture thread only.
     *
     * The `Image` is closed in `finally` on every path: the reader only has [MAX_IMAGES] buffers, so
     * a single leaked image would stop the display stream after one more frame.
     */
    private fun handleImage(imageReader: ImageReader) {
        // A callback queued before the listener was detached must not deliver old geometry to the
        // consumers of the new configuration (§9.3 phase 1).
        if (released || swapInProgress) return

        val image = try {
            imageReader.acquireLatestImage()
        } catch (e: RuntimeException) {
            // IllegalStateException once the reader is closing, or a starved producer.
            Log.w(TAG, "acquireLatestImage() failed", e)
            return
        } ?: return

        try {
            if (released) return

            val plane = image.planes.firstOrNull()
            if (plane == null) {
                droppedFrames++
                Log.w(TAG, "Frame ${acquiredFrames} has no plane")
                return
            }

            val info = FrameInfo(
                width = image.width,
                height = image.height,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride,
                timestampNanos = resolveTimestamp(image.timestamp),
                pixelFormat = image.format,
                frameIndex = acquiredFrames,
                droppedFrames = droppedFrames,
            )
            acquiredFrames++

            // First consumer: the optional tap, on every acquired frame and before the preview
            // gate, so analysis keeps working while the bubble is hidden. Its own containment keeps
            // a failing tap from costing the preview this frame; the Image is still closed below.
            val currentTap = tap
            if (currentTap != null) {
                currentTap.deliver(info, plane.buffer) { failure ->
                    Log.w(TAG, "Frame tap failed for frame ${info.frameIndex}", failure)
                }
            }

            if (!previewActive || !throttle.shouldEmit(info.timestampNanos)) {
                droppedFrames++
                return
            }

            val preview = buildPreview(info, plane.buffer)

            // Cheap hand-off. Anything costly belongs in the caller's own downstream thread.
            try {
                onFrame(info)
                if (preview != null) onPreview(preview, info)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Frame consumer failed", e)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to process a captured frame", e)
        } catch (e: Throwable) {
            // Anything that is not a RuntimeException (an Error, or a checked throwable surfacing
            // from a plugin) would otherwise escape the looper and kill the capture thread, which
            // ends the frame stream silently. Swallow, log, and let the next frame try again.
            Log.e(TAG, "Unexpected throwable while processing a captured frame", e)
        } finally {
            image.close()
        }
    }

    /**
     * Copies the plane into a downsampled `Bitmap`, or returns null when the frame cannot be used.
     *
     * Failures are logged and counted, never thrown: a malformed plane must not silence capture.
     */
    private fun buildPreview(info: FrameInfo, plane: ByteBuffer): Bitmap? {
        try {
            val step = FrameConverter.downsampleStep(info.width, info.height, maxPreviewEdgePx)
            val outWidth = FrameConverter.outputWidth(info.width, step)
            val outHeight = FrameConverter.outputHeight(info.height, step)
            val required = FrameConverter.requiredBytes(info, step)

            val packed = previewBuffer.ensure(required)
            val problem = FrameConverter.validationProblem(info, plane, step, packed)
            if (problem != null) {
                previewFailures++
                Log.w(TAG, "Frame ${info.frameIndex} not converted: $problem")
                return null
            }

            val written = FrameConverter.copyPacked(info, plane, step, packed, swapRedBlue)
            if (written != required) {
                previewFailures++
                Log.w(TAG, "Frame ${info.frameIndex} packed $written bytes, expected $required")
                return null
            }

            packed.position(0)
            packed.limit(required)
            val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(packed)
            return bitmap
        } catch (e: RuntimeException) {
            previewFailures++
            Log.w(TAG, "Preview conversion failed for frame ${info.frameIndex}", e)
            return null
        } catch (e: OutOfMemoryError) {
            // A preview bitmap is ~1 MB; losing one must not take the capture service down.
            previewFailures++
            Log.w(TAG, "Preview bitmap allocation failed for frame ${info.frameIndex}", e)
            return null
        }
    }

    /** `Image.timestamp` is sometimes 0; the monotonic fallback keeps the throttle meaningful. */
    private fun resolveTimestamp(imageTimestampNanos: Long): Long =
        if (imageTimestampNanos > 0L) imageTimestampNanos else SystemClock.elapsedRealtimeNanos()

    internal companion object {
        private const val TAG = "FrameReader"
        private const val THREAD_NAME = "carrom-capture"

        /** One buffer being filled while we hold the other; `acquireLatestImage` drops the rest. */
        private const val MAX_IMAGES = 2

        /** Two preview frames per second, the M2.2 budget. */
        const val DEFAULT_PREVIEW_INTERVAL_NANOS = 500_000_000L

        /** Long edge of the preview bitmap handed to the UI. */
        const val DEFAULT_PREVIEW_MAX_EDGE_PX = 480

        /**
         * Posts the watcher's probes. A **dedicated** handler, deliberately not the one
         * `CaptureSession` owns: that session empties its own queue as its last teardown step, which
         * would silently cancel an unresolved drain and lose the retained reader and surface.
         */
        private val watcherHandler by lazy { Handler(Looper.getMainLooper()) }

        /**
         * Process-wide observer for capture threads whose cleanup could not be enqueued. Process-
         * wide and permanent on purpose: it is the retention root that keeps an unresolved drain's
         * reader, surface and cleanup reachable after the `FrameReader` itself has been dropped.
         */
        private val drainWatcher = CaptureDrainWatcher(
            schedule = { delayMillis, task -> watcherHandler.postDelayed(task, delayMillis) },
            onUnproven = { label ->
                Log.w(TAG, "Capture thread termination unproven for $label; retaining resources")
            },
        )
    }
}
