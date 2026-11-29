package com.robin.carromai.vision

import com.robin.carromai.vision.source.RawFrameSink

/**
 * The capture-to-analysis binding: at most one analysis engine and at most one frame tap at a time.
 *
 * This is the part of F1 that can be proven without a device. The capture service starts analysis
 * when a capture session starts and stops it when that session ends; nothing about the app screen's
 * visibility reaches here, so backgrounding and resuming the Activity can no longer tear the raw
 * pipeline apart or leave a tap pointing at an engine that has been replaced.
 *
 * The rules it enforces, each with a reason:
 *
 * - **One engine per capture session.** [start] reuses a running engine instead of building a second
 *   one, so a repeated request (a second start, a re-created Activity that also asks) cannot produce
 *   two pools, two vision threads or two sets of decoded frames.
 * - **One tap, always attached to the live engine.** A tap is created for, and attached to, the
 *   engine this class currently holds. [stop] detaches it before the engine is stopped, so a stale
 *   tap can never outlive the session whose pool it borrowed.
 * - **Detach before stop.** The tap is closed (returning any frame still waiting to the pool it
 *   borrows) while that pool is still open, and only then is the engine stopped - which is what lets
 *   the engine's ordered pool disposal wait behind the last queued drain.
 * - **Every call is idempotent.** A stop with nothing running does nothing; a repeated start returns
 *   the tap already bound; a rotate/resize between the two only updates the tap's geometry.
 *
 * Generic over the engine so the ownership rules are unit-tested with a fake, while
 * [AnalysisRuntime] supplies the real `VisionEngine` and `RawFrameSink`. All state changes happen
 * under one lock; the engine and sink calls it makes are the same short, non-blocking ones the
 * service used to make directly on the main thread.
 */
internal class AnalysisLifecycle<E : Any>(
    /** Creates and starts an engine, or null when it could not be started. */
    private val createEngine: () -> E?,
    /** Builds the capture-side tap bound to [engine] for a [width] x [height] source. */
    private val createTap: (engine: E, width: Int, height: Int) -> RawFrameSink,
    /** Attaches the tap to the engine, or detaches it when [tap] is null. */
    private val attachTap: (engine: E, tap: RawFrameSink?) -> Unit,
    /** Stops [engine] and hands it to its owner's retirement bookkeeping. */
    private val stopEngine: (engine: E) -> Unit,
    private val log: (String) -> Unit = {},
) {

    private val lock = Any()

    /** The engine serving the active capture session, or null when there is none. */
    private var engine: E? = null

    /** The tap attached to [engine], or null when no capture session is bound. */
    private var tap: RawFrameSink? = null

    /** True while an engine and its tap are both live. */
    fun isBound(): Boolean = synchronized(lock) { engine != null && tap != null }

    /** The engine serving the active capture session, for diagnostics. */
    fun activeEngine(): E? = synchronized(lock) { engine }

    /** The tap attached to the active engine, for diagnostics. */
    fun activeTap(): RawFrameSink? = synchronized(lock) { tap }

    /**
     * Binds analysis to the capture session starting at [width] x [height].
     *
     * @return the tap the capture session should deliver frames to, or null when no engine could be
     *   started. Null is not an error: capture must run with or without analysis.
     */
    fun start(width: Int, height: Int): RawFrameSink? = synchronized(lock) {
        val existing = engine
        if (existing != null) {
            val current = tap
            if (current != null) {
                // A repeated start (a second Activity, a re-sent command): reuse, never rebuild.
                log("Analysis session already bound to this capture; tap reused")
                return current
            }

            // A running engine without a tap: attach one here rather than starting a second engine.
            val created = createTap(existing, width, height)
            tap = created
            attachTap(existing, created)
            log("Capture tap attached to the running analysis session at ${width}x$height")
            return created
        }

        // No engine, so any tap is an orphan from an interrupted teardown: release it first.
        dropTapLocked()

        val created = createEngine()
        if (created == null) {
            log("No analysis session for this capture; capture runs without a frame tap")
            return null
        }

        // Bound before the tap exists, so a tap is never attached to an engine this class lost track
        // of; a tap that failed to build leaves the engine reachable for the next attempt.
        engine = created
        val sink = createTap(created, width, height)
        tap = sink
        attachTap(created, sink)
        log("Analysis session started with the capture session at ${width}x$height")
        sink
    }

    /**
     * New source geometry (a rotation or a display resize) for the live tap.
     *
     * The engine is untouched: it accepts a frame of any size, so a rotation is never a reason to
     * rebuild the session or re-attach the tap.
     */
    fun resize(width: Int, height: Int) {
        synchronized(lock) {
            val current = tap ?: return
            current.onSourceSizeChanged(width, height)
            log("Capture tap now expects ${width}x$height")
        }
    }

    /**
     * Ends the capture session's analysis: the tap is detached and closed, then the engine stopped.
     *
     * Safe to call from every teardown path and any number of times.
     */
    fun stop() {
        synchronized(lock) {
            dropTapLocked()

            val stopping = engine ?: return
            engine = null
            stopEngine(stopping)
            log("Analysis session stopped with its capture session")
        }
    }

    /**
     * Closes the tap and detaches it from the engine, while the engine - and therefore the pool the
     * tap borrows - is still open. Closing first is what returns a frame the drain never took.
     */
    private fun dropTapLocked() {
        val current = tap ?: return
        tap = null
        current.close()
        engine?.let { attachTap(it, null) }
    }
}
