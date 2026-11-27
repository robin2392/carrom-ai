package com.robin.carromai.capture

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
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

        if (!captureHandler.post(cleanup)) {
            // The thread already finished on its own; nothing else can be using the reader.
            Log.w(TAG, "Capture thread finished before release; cleaning up inline")
            cleanup.run()
        }
    }

    /**
     * `ImageReader` callback. Runs on the capture thread only.
     *
     * The `Image` is closed in `finally` on every path: the reader only has [MAX_IMAGES] buffers, so
     * a single leaked image would stop the display stream after one more frame.
     */
    private fun handleImage(imageReader: ImageReader) {
        if (released) return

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
    }
}
