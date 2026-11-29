package com.robin.carromai.capture

import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Owns exactly one media-projection capture session: the [MediaProjection], its callback, the
 * [VirtualDisplay] the system draws the mirrored screen into, and the [FrameReader] that display
 * draws through.
 *
 * A session is **single-use**, exactly like the consent that created it:
 * - Android requires fresh user consent for every capture, and
 * - Android 14+ throws `SecurityException` if [MediaProjection.createVirtualDisplay] is called
 *   twice on one `MediaProjection`.
 *
 * So a new capture always builds a new `CaptureSession`; this class is never reused. Within one
 * session there is exactly one projection, one virtual display and one frame reader: a resize
 * resizes that display, and a rotation replaces the reader (a later step) - never the projection.
 *
 * There are two ways a session ends, and they are handled differently on purpose:
 *
 * 1. **The app asks to stop** ([stopByApp]): the notification's Stop action, the in-app Stop
 *    button, or the service being destroyed. We call [MediaProjection.stop] ourselves, which is
 *    the documented way to end capture, then release everything.
 * 2. **The system ends it** ([MediaProjection.Callback.onStop]): the user taps the status-bar
 *    sharing chip, the screen locks, another app starts a projection, or the OS kills the session.
 *    The projection is *already* stopped here, so calling `stop()` again would be pointless and
 *    would risk re-entering the callback. This path only releases resources and reports upward.
 *
 * ### Ownership and teardown order
 * The reader is created first, because [MediaProjection.createVirtualDisplay] needs its surface.
 * Teardown therefore has to run the other way round: the **virtual display is released first**, so
 * the producer stops before the surface it was drawing into disappears, and only then
 * [FrameReader.release]. Both are registered in a [CaptureTeardown], which runs every step once,
 * newest first - so the order is a property of acquisition, not of the four call sites that can
 * stop a session. All of them funnel into [releaseResources], which is idempotent.
 *
 * Runs on the main thread; the callback is registered with a main-looper [Handler]. The frame
 * reader's own work happens on its capture thread; nothing here blocks on it.
 */
internal class CaptureSession(
    private val onSystemStopped: () -> Unit,
    private val onContentResized: (width: Int, height: Int) -> Unit,
    /**
     * A converted preview bitmap plus the metadata of the frame it came from.
     *
     * Runs on the capture thread, so it must only hand the bitmap off: nothing here may draw, wrap
     * in Compose state or otherwise touch the UI. Ownership of the bitmap transfers to the
     * callback, which never recycles it. Silent until [setPreviewActive] turns conversion on.
     */
    private val onPreview: (Bitmap, FrameInfo) -> Unit = { _, _ -> },
    /**
     * Optional second consumer of every captured frame, or null when analysis is not running.
     *
     * Registered on the reader before the first frame arrives and cleared by the reader's own
     * [FrameReader.release]. The session neither owns nor closes it: the service does, in the same
     * teardown funnel that ends the preview session.
     */
    private val frameTap: FrameTap? = null,
    /**
     * The projection can no longer put its display on a live surface; the session is unusable.
     *
     * Only reachable from a failed swap's attach phase (§9.3 phase 4): the display would otherwise
     * point at a released surface and every later frame would be lost silently.
     */
    private val onSwapFailed: () -> Unit = {},
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var frameReader: FrameReader? = null
    private var densityDpi: Int = 0

    /** True once the app itself asked for the stop, so the callback does not report it twice. */
    private var stopRequestedByApp = false

    /** Guards [releaseResources]; teardown must happen once even if four paths call it. */
    private var released = false

    /** Every acquired resource, released in reverse order by [releaseResources]. */
    private val teardown = CaptureTeardown()

    /** The swap decisions; seeded with the geometry the reader was created at (§9.3 phase 0). */
    private val resizeCoordinator = ResizeCoordinator()

    /** True while the projection and its display are live (false before start and after stop). */
    val isCapturing: Boolean
        get() = !released && virtualDisplay != null

    /**
     * Turns preview conversion on or off on the existing reader. Capture itself is unaffected: the
     * reader still acquires and closes every frame, it just stops copying pixels.
     *
     * Has no effect before [start] or after [release]; the caller applies the current visibility
     * again once a session has started.
     */
    fun setPreviewActive(active: Boolean) {
        frameReader?.setPreviewActive(active)
    }

    private val projectionCallback = object : MediaProjection.Callback() {

        /**
         * The session is over. Never call `projection.stop()` from here: it is already stopped,
         * and on some versions that re-enters this callback.
         */
        override fun onStop() {
            val appInitiated = stopRequestedByApp
            releaseResources()
            if (!appInitiated) {
                Log.i(TAG, "The system ended the capture session")
                onSystemStopped()
            }
        }

        /**
         * API 34+: the captured region changed size (rotation, or an app window being resized).
         * The correct response is to resize the existing display - never to create a second one.
         *
         * The whole recovery runs through [handleContentResize]: detach consumers, detach the
         * producer, resize, replace the reader, attach the producer, reset the consumers (§9.3).
         */
        override fun onCapturedContentResize(width: Int, height: Int) {
            Log.i(TAG, "Captured content is now ${width}x$height")
            handleContentResize(width, height)
        }
    }

    /**
     * Redeems the user's consent and starts mirroring.
     *
     * Must be called only after the `mediaProjection` foreground service is running (Android 14+
     * refuses [MediaProjection] otherwise) and with a consent that has never been used before.
     *
     * @return false when the platform refused, the session was already started or released, or the
     *   frame reader could not be created; the session is already torn down in every case.
     */
    fun start(projection: MediaProjection, width: Int, height: Int, densityDpi: Int): Boolean {
        if (released) {
            Log.w(TAG, "start() called on a released session")
            return false
        }
        if (frameReader != null || virtualDisplay != null) {
            // One session owns one display and one reader. A second start would need a second
            // consent anyway, so it is refused instead of silently building a second pipeline.
            Log.w(TAG, "start() called on an already started session")
            return false
        }

        this.projection = projection
        this.densityDpi = densityDpi

        return try {
            // Registered first so it runs last: empty the handler queue only after every other
            // resource is gone, so no queued callback can act on a half-released session.
            teardown.add(STEP_MAIN_HANDLER) { mainHandler.removeCallbacksAndMessages(null) }

            // Required before createVirtualDisplay(): without a registered callback Android
            // throws IllegalStateException (and on 14+ it also requires it to create the display).
            projection.registerCallback(projectionCallback, mainHandler)
            teardown.add(STEP_PROJECTION_CALLBACK) {
                projection.unregisterCallback(projectionCallback)
            }

            // The reader owns the capture thread and the surface the display mirrors into. It is
            // built at the size the platform actually reported - never a hardcoded resolution.
            // The preview callback is handed straight through: it is invoked on the capture thread
            // and decides there whether the frame should be delivered further.
            val reader = FrameReader(onPreview = onPreview)
            // Installed before start(), so it is in place before the first frame can arrive.
            reader.setFrameTap(frameTap)
            frameReader = reader
            if (!reader.start(width, height)) {
                Log.e(TAG, "Unable to start the frame reader for ${width}x$height")
                releaseResources()
                return false
            }
            // Registered as soon as the reader exists, so any failure below still stops its thread.
            teardown.add(STEP_FRAME_READER) { reader.release() }

            val target = reader.surface
            if (target == null) {
                Log.e(TAG, "The frame reader exposes no surface to mirror into")
                releaseResources()
                return false
            }

            val display = projection.createVirtualDisplay(
                "CarromAI capture",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                target,
                null,
                null,
            )
            if (display == null) {
                Log.e(TAG, "createVirtualDisplay() returned no display")
                releaseResources()
                return false
            }

            virtualDisplay = display
            // Registered last, so it is released first: the producer stops before its surface goes.
            teardown.add(STEP_VIRTUAL_DISPLAY) { display.release() }

            // The initial configuration is the coordinator's starting geometry, so the platform's
            // first callback for the same size is recognised as a no-op.
            resizeCoordinator.configure(width, height)

            Log.i(TAG, "Capturing ${width}x$height @${densityDpi}dpi into an ImageReader")
            true
        } catch (e: RuntimeException) {
            // SecurityException (consent reused/already used, FGS not running) or
            // IllegalStateException (no callback) - both are recoverable: report and tear down.
            Log.e(TAG, "Unable to start the capture session", e)
            releaseResources()
            false
        }
    }

    /**
     * App-initiated termination: the user asked us to stop.
     * Releases our resources first, then stops the projection itself.
     */
    fun stopByApp() {
        if (released) return

        Log.i(TAG, "Explicit stop: releasing the display, the frame reader and the projection")
        stopRequestedByApp = true
        val activeProjection = projection

        // Resources first, so a callback that lands in the same frame finds nothing to release.
        releaseResources()

        if (activeProjection != null) {
            runCatching { activeProjection.stop() }
                .onFailure { Log.w(TAG, "MediaProjection.stop() failed", it) }
        }
    }

    /**
     * Releases every acquired resource once, newest first: the virtual display, then the frame
     * reader (and its capture thread), then the projection callback, then the handler queue.
     *
     * Safe to call any number of times from any teardown path, including after a partial startup.
     */
    private fun releaseResources() {
        if (released) return
        released = true

        // Every outstanding swap epoch is stale from here on (§9.4 rule 2).
        resizeCoordinator.onRelease()

        // Cleared before anything is released, so a late resize or callback finds no live session.
        projection = null
        virtualDisplay = null
        frameReader = null

        val report = teardown.releaseAll()
        report.failures.forEach { (step, error) ->
            Log.w(TAG, "Releasing $step failed", error)
        }

        Log.i(
            TAG,
            "Capture session released (" + report.released.joinToString().ifEmpty { "nothing to release" } + ")",
        )
    }

    /**
     * Phase 0, and the entry point of every resize (proposal §9.3).
     *
     * Coalesces the callbacks a rotation produces: at most one swap runs at a time and the newest
     * pending size is the one that follows.
     */
    private fun handleContentResize(width: Int, height: Int) {
        if (released) return

        when (val decision = resizeCoordinator.request(width, height)) {
            is ResizeCoordinator.Decision.Ignored -> return

            is ResizeCoordinator.Decision.Queued -> {
                Log.i(TAG, "Resize to ${width}x$height queued; a swap is already running")
                return
            }

            is ResizeCoordinator.Decision.Begin -> beginSwap(decision)
        }
    }

    /** Phases 1-5 for one epoch. Every phase re-checks the epoch, so a stop or a newer swap wins. */
    private fun beginSwap(request: ResizeCoordinator.Decision.Begin) {
        val epoch = request.epoch
        val reader = frameReader
        if (reader == null) {
            // No reader to swap: the session is stopping.
            startNextSwap(resizeCoordinator.abort(epoch))
            return
        }

        // The watchdog: if the epoch never finishes, analysis stays paused and this is recorded - the
        // session is not killed over an unproven swap.
        mainHandler.postDelayed({ watchSwap(epoch) }, SWAP_WATCHDOG_MILLIS)

        reader.beginSurfaceSwap(epoch) { detached ->
            val display = virtualDisplay
            if (!detached || released || display == null) {
                // Phase 1 refused, or the session ended meanwhile: put the reader back as it was.
                reader.abortSurfaceSwap()
                startNextSwap(resizeCoordinator.abort(epoch))
                return@beginSurfaceSwap
            }

            // Phase 2: the producer must stop before its surface can be replaced (§9.6 A4).
            val detachedProducer = runCatching { display.setSurface(null) }.isSuccess
            if (!detachedProducer) {
                Log.w(TAG, "VirtualDisplay refused to detach its surface; keeping the old geometry")
                reader.abortSurfaceSwap()
                startNextSwap(resizeCoordinator.abort(epoch))
                return@beginSurfaceSwap
            }

            resizeDisplay(request.width, request.height)

            // Phase 3: replace the reader on the capture thread.
            reader.completeSurfaceSwap(epoch, request.width, request.height) { newSurface ->
                if (newSurface == null) {
                    // The old surface was never released and the display still targets it.
                    val restored = runCatching { display.setSurface(reader.surface) }.isSuccess
                    if (!restored) Log.w(TAG, "Unable to restore the previous capture surface")
                    startNextSwap(resizeCoordinator.abort(epoch))
                    return@completeSurfaceSwap
                }

                if (released) return@completeSurfaceSwap

                // Phase 4: attach the producer to the new surface.
                val attached = runCatching { display.setSurface(newSurface) }.isSuccess
                if (!attached) {
                    Log.e(TAG, "Unable to attach the resized capture surface; ending the session")
                    onSwapFailed()
                    return@completeSurfaceSwap
                }

                // Phase 5: the new geometry is live. Consumers reset before the next frame arrives.
                onContentResized(request.width, request.height)
                Log.i(TAG, "Capture configuration is now ${request.width}x${request.height}")

                startNextSwap(resizeCoordinator.complete(epoch, request.width, request.height))
            }
        }
    }

    /** Starts the newest request that was waiting behind a finished swap, if there is one. */
    private fun startNextSwap(next: ResizeCoordinator.Decision.Begin?) {
        if (released) return
        if (next == null) return
        beginSwap(next)
    }

    /** Records an epoch that never completed; the session keeps running (§9.3 watchdog row). */
    private fun watchSwap(epoch: Long) {
        if (released) return
        if (!resizeCoordinator.isInFlight(epoch)) return
        Log.w(TAG, "Resize epoch $epoch has not completed; analysis stays paused for that geometry")
    }

    private fun resizeDisplay(width: Int, height: Int) {
        val display = virtualDisplay ?: return
        runCatching { display.resize(width, height, densityDpi) }
            .onFailure { Log.w(TAG, "VirtualDisplay resize failed", it) }
    }

    private companion object {
        const val TAG = "CaptureSession"

        /** Teardown step names, in the order they are registered (so released in reverse). */
        const val STEP_MAIN_HANDLER = "main handler queue"
        const val STEP_PROJECTION_CALLBACK = "projection callback"
        const val STEP_FRAME_READER = "frame reader"
        const val STEP_VIRTUAL_DISPLAY = "virtual display"

        /** How long a swap may stay unfinished before it is reported (§9.3 watchdog). */
        const val SWAP_WATCHDOG_MILLIS = 2_000L
    }
}
