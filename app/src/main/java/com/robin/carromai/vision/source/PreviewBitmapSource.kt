package com.robin.carromai.vision.source

import com.robin.carromai.capture.CapturePreview
import com.robin.carromai.vision.pipeline.VisionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Feeds analysis from the preview frames M2.2 already publishes.
 *
 * This is deliberately the **bring-up** source, not the production one: `CapturePreview.frame` only
 * updates while the app UI is visible and carries a bitmap shrunk for display (<= 480 px). It is the
 * right thing for M2.3.2 because it proves the pipeline, the pool and the threading without touching
 * a line of the capture layer; the full-resolution source arrives in M2.3.3.
 *
 * ### Ownership
 * The bitmap arrives under `CapturePreview`'s contract - immutable, replaced rather than mutated, and
 * never recycled by anyone. This source only passes the reference along with its `FrameInfo`; it
 * never recycles it, never draws into it, and never takes a copy of the pixels (the analysis thread
 * does the one conversion it needs).
 *
 * ### Threading
 * Collection happens on the main looper because the store publishes there; the callback does nothing
 * but tag and post, so no conversion cost lands on the main thread.
 *
 * Single-use per start/stop cycle: [stop] cancels the scope, and [start] creates a fresh one.
 */
internal class PreviewBitmapSource(private val engine: VisionEngine) {

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    /** @return false only when a collection is already running (repeated calls are harmless). */
    fun start(): Boolean {
        if (job != null) return true

        val created = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = created
        job = created.launch {
            CapturePreview.frame.collect { preview ->
                // Null means "no preview" (stopped, or cleared on session end): nothing to analyse.
                if (preview != null) engine.offer(preview.bitmap, preview.info)
            }
        }
        return true
    }

    /** Stops collecting. Frames already handed to the engine are dropped by its session check. */
    fun stop() {
        job?.cancel()
        job = null
        scope?.cancel()
        scope = null
    }
}
