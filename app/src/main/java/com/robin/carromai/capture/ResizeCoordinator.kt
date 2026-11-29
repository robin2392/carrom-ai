package com.robin.carromai.capture

/**
 * The decisions of a surface swap (proposal §9.3), with no Android types in them.
 *
 * A rotation or a captured-content resize arrives as one or more `onCapturedContentResize`
 * callbacks, and recovering from it needs a multi-phase sequence across two threads: detach the
 * consumers, detach and resize the display, replace the `ImageReader`, attach the display to the new
 * surface, reset the consumers. This class owns only the *decisions* part of that: when a request
 * may start a swap, which epoch identifies it, when an epoch has gone stale, and which request was
 * waiting behind the one in flight. The API calls (and their failure handling) stay in
 * [CaptureSession] and [FrameReader], where they already live.
 *
 * ### Rules, all from §9.3 phase 0
 * - A request whose size equals the **current** geometry is ignored. This is what prevents a
 *   resize → callback → resize loop, and it also swallows the duplicate callbacks the rotation
 *   animation produces.
 * - **One swap in flight.** A request that arrives during a swap is remembered, newest wins, and is
 *   started by the completion of the one in flight.
 * - Every started swap gets a fresh, monotonically increasing **epoch**. Every phase re-checks it, so
 *   a phase that belongs to a superseded or released swap can never touch a buffer.
 * - [onRelease] ends everything: no further request starts, and every outstanding epoch is stale.
 *
 * Threads: main only, like the callbacks that drive it. No locks, no Android types, so the whole
 * race logic is unit-tested on the JVM (`ResizeCoordinatorTest`, proposal J7).
 */
internal class ResizeCoordinator(
    width: Int = 0,
    height: Int = 0,
) {

    /** What the caller must do after an `onCapturedContentResize`. */
    sealed interface Decision {

        /** Nothing to do: same geometry, invalid size, or already released. */
        object Ignored : Decision

        /** A swap is already running; this size is remembered as the newest pending request. */
        object Queued : Decision

        /** Start a swap for this epoch and geometry. */
        class Begin(val epoch: Long, val width: Int, val height: Int) : Decision
    }

    /** The geometry frames are currently being captured at. */
    var currentWidth: Int = width
        private set

    var currentHeight: Int = height
        private set

    /** Epoch of the swap in flight, or null. */
    var inFlight: Long? = null
        private set

    private var nextEpoch = 0L
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var released = false

    /**
     * Adopts the geometry a session actually started capturing at.
     *
     * Called once, from [CaptureSession.start] with the size the platform reported: without it the
     * first callback (which reports that same size) would look like a change and start a needless
     * swap.
     */
    fun configure(width: Int, height: Int) {
        if (released) return
        if (inFlight != null) return
        currentWidth = width
        currentHeight = height
    }

    /**
     * Offers a new captured size.
     *
     * @return [Decision.Begin] when the caller should start the swap now, [Decision.Queued] when one
     *   is already running, [Decision.Ignored] for a no-op.
     */
    fun request(width: Int, height: Int): Decision {
        if (released) return Decision.Ignored
        // A malformed size would resize the display into nothing.
        if (width <= 0 || height <= 0) return Decision.Ignored
        // Already capturing at this size: this is the loop guard, not an optimisation.
        if (width == currentWidth && height == currentHeight) return Decision.Ignored

        if (inFlight != null) {
            // Newest wins: any earlier pending request is simply overwritten.
            pendingWidth = width
            pendingHeight = height
            return Decision.Queued
        }

        return begin(width, height)
    }

    /**
     * Marks the swap for [epoch] as finished and adopts its geometry.
     *
     * @return the next swap to start when a request was waiting behind it, otherwise null.
     */
    fun complete(epoch: Long, width: Int, height: Int): Decision.Begin? {
        if (released || inFlight != epoch) return null

        inFlight = null
        currentWidth = width
        currentHeight = height
        return promote()
    }

    /**
     * Marks the swap for [epoch] as failed; the geometry stays as it was.
     *
     * @return the next swap to start when a request was waiting behind it, otherwise null.
     */
    fun abort(epoch: Long): Decision.Begin? {
        if (released || inFlight != epoch) return null

        inFlight = null
        return promote()
    }

    /** True when [epoch] may no longer touch anything: superseded, never started, or released. */
    fun isStale(epoch: Long): Boolean = released || inFlight != epoch

    /** True while [epoch]'s swap is the one still expected to finish. */
    fun isInFlight(epoch: Long): Boolean = !released && inFlight == epoch

    /** Ends the protocol. Every later request is ignored and every epoch is stale. */
    fun onRelease() {
        released = true
        inFlight = null
        pendingWidth = 0
        pendingHeight = 0
    }

    private fun begin(width: Int, height: Int): Decision.Begin {
        val epoch = ++nextEpoch
        inFlight = epoch
        return Decision.Begin(epoch, width, height)
    }

    /** Starts the newest pending request, if it is still a change; clears the pending slot. */
    private fun promote(): Decision.Begin? {
        val width = pendingWidth
        val height = pendingHeight
        pendingWidth = 0
        pendingHeight = 0

        if (width <= 0 || height <= 0) return null
        if (width == currentWidth && height == currentHeight) return null
        return begin(width, height)
    }
}
