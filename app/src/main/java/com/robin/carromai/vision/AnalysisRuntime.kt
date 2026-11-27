package com.robin.carromai.vision

import com.robin.carromai.vision.model.VisionConfig
import com.robin.carromai.vision.pipeline.VisionEngine
import com.robin.carromai.vision.source.PreviewBitmapSource

/**
 * Process-wide owner of the analysis pipeline, for the M2.3.2 bring-up wiring.
 *
 * It exists so the app screen can start and stop analysis with one call each, without knowing about
 * threads, pools or sources - and so nothing else in the app holds a reference to the engine. The
 * same reason `ScreenCaptureService.state` and `CapturePreview` are process-wide.
 *
 * Analysis is tied to the app's visibility **for this step only**, because the only available source
 * is the UI-gated preview flow. When the full-resolution source lands in M2.3.3, analysis will be
 * driven by capture state instead and this coupling disappears.
 */
internal object AnalysisRuntime {

    private val lock = Any()
    private var engine: VisionEngine? = null
    private var source: PreviewBitmapSource? = null

    /** Starts analysis if it is not already running. @return false when the thread could not start. */
    fun start(): Boolean = synchronized(lock) {
        if (engine != null) return true

        val created = VisionEngine(VisionConfig())
        if (!created.start()) return false

        val createdSource = PreviewBitmapSource(created)
        createdSource.start()

        engine = created
        source = createdSource
        true
    }

    /** Stops analysis and releases its thread and buffers. Safe to call repeatedly. */
    fun stop() {
        synchronized(lock) {
            source?.stop()
            source = null
            engine?.stop()
            engine = null
        }
    }
}
