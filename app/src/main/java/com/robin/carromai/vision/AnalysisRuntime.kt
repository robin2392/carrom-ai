package com.robin.carromai.vision

import android.util.Log
import com.robin.carromai.vision.board.BoardDebug
import com.robin.carromai.vision.buffer.RGBA_BYTES_PER_PIXEL
import com.robin.carromai.vision.model.VisionConfig
import com.robin.carromai.vision.opencv.OpenCvFrameProcessor
import com.robin.carromai.vision.pipeline.VisionEngine
import com.robin.carromai.vision.source.PreviewBitmapSource
import com.robin.carromai.vision.screen.AnalyzeRequest
import com.robin.carromai.vision.source.RawFrameSink

/**
 * Process-wide owner of the analysis pipeline, driven by capture.
 *
 * ### Ownership (F1)
 * The analysis session belongs to the **capture session**, not to the app screen: [ScreenCaptureService]
 * calls [startCapture] when it starts capturing and [stopCapture] when that capture ends. Backgrounding,
 * resuming or re-creating the Activity therefore does not touch the engine or its frame tap, which is
 * what keeps full-resolution frames flowing into OpenCV while the app is not on screen.
 *
 * The lifecycle rules themselves live in [AnalysisLifecycle]: one engine and one tap at a time, the tap
 * detached before the engine is stopped, and every request idempotent.
 *
 * The preview bitmap source is still started with the session. It no longer gates anything: it only
 * feeds its low-resolution frames to the engine for the preview-side counters, and `CapturePreview`
 * simply stops publishing while the app is hidden.
 *
 * ### Why a stopped engine is not necessarily finished
 * [VisionEngine.stop] retires the session and posts the pool disposal behind the last queued drain
 * (§18.2), so it returns while its vision thread may still be running - by design, because waiting on
 * a codec from the main thread is how ANRs are made. The engine and everything it still owns are
 * therefore handed to [retired] instead of being dropped: they are released only once the thread is
 * provably dead. A start in between prunes whatever has finished and logs what is still winding down,
 * so a stop/start cycle can never free an engine that is still executing.
 */
internal object AnalysisRuntime {

    private const val TAG = "AnalysisRuntime"
    private const val TAG_OPENCV = "OpenCv"
    private const val TAG_FRAME_TAP = "RawFrameSink"

    /** The running session's preview source; stopped with the session that started it. */
    private var previewSource: PreviewBitmapSource? = null

    /** Stopped engines whose vision thread may still be alive; see the class comment. */
    private val retired = RetiredEngines<VisionEngine>()

    private val lifecycle = AnalysisLifecycle<VisionEngine>(
        createEngine = ::createEngine,
        createTap = { engine, width, height ->
            RawFrameSink(
                // Borrowed for this capture session only; the session still owns and closes it.
                pool = engine.framePool(),
                sourceWidth = width,
                sourceHeight = height,
                // The engine drains: the sink offers and wakes, it never decodes on the capture thread.
                drainImmediately = false,
                onQueued = engine::requestRawDrain,
                onLog = { line -> Log.i(TAG_FRAME_TAP, line) },
            )
        },
        attachTap = { engine, tap -> engine.attachRawSource(tap) },
        stopEngine = ::stopEngine,
        log = { line -> Log.i(TAG, line) },
    )

    /**
     * Binds analysis to a capture session that is about to start at [width] x [height].
     *
     * @return the tap the capture session must feed, or null when no engine could be started - capture
     *   then runs without analysis, which is a normal state.
     */
    fun startCapture(width: Int, height: Int): RawFrameSink? = lifecycle.start(width, height)

    /** New captured geometry for the live tap; the engine and the binding are kept. */
    fun resizeCapture(width: Int, height: Int) = lifecycle.resize(width, height)

    /** Ends analysis for the capture session that has ended. Safe to call repeatedly. */
    fun stopCapture() {
        lifecycle.stop()
        // The diagnostics overlay belongs to the session that produced it.
        BoardDebug.clear()
        // A result describes a frame from a capture that is over: keeping it would let the panel show
        // a stale plan after the user stopped capturing, which is exactly what the acceptance run did.
        AnalyzeRequest.clear()
    }

    /** How many stopped engines are still being retained; exposed for diagnostics. */
    internal fun retiringCount(): Int = retired.size

    /**
     * Builds and starts one engine. Runs under the lifecycle lock, on the caller's (main) thread.
     */
    private fun createEngine(): VisionEngine? {
        // Release engines that finished on their own before allocating this session's pool.
        val released = retired.prune()
        if (released > 0) {
            Log.i(TAG, "Released $released retired analysis engine(s); ${retired.size} still stopping")
        }

        //
        // The first OpenCV stage. It runs inside the raw drain's callback, i.e. on carrom-vision
        // while the lease is still checked out, and it keeps nothing: every Mat is released before
        // it returns. A frame of any size is accepted, so a rotation needs no new processor.
        val processor = OpenCvFrameProcessor(onLog = { line -> Log.i(TAG_OPENCV, line) })

        val created = VisionEngine(
            config = VisionConfig(),
            onRawAnalysis = { raw ->
                processor.process(
                    width = raw.info.width,
                    height = raw.info.height,
                    rowStride = raw.lease.strideBytes,
                    pixelStride = RGBA_BYTES_PER_PIXEL,
                    buffer = raw.lease.buffer,
                    frameIndex = raw.info.frameIndex,
                )
            },
        )
        if (!created.start()) return null

        val createdSource = PreviewBitmapSource(created)
        createdSource.start()
        previewSource = createdSource

        return created
    }

    /** Stops one engine and hands it to [retired] until its thread is provably gone. */
    private fun stopEngine(stopping: VisionEngine) {
        previewSource?.stop()
        previewSource = null

        // Clear leftovers from earlier stops first, so the count in the log is this stop's.
        retired.prune()

        val thread = stopping.stop()
        if (retired.retire(stopping, thread)) {
            Log.i(
                TAG,
                "Analysis engine retained until its thread terminates (${retired.size} retiring)",
            )
        } else {
            Log.i(TAG, "Analysis engine released: its vision thread has already terminated")
        }

        retired.prune()
    }
}
