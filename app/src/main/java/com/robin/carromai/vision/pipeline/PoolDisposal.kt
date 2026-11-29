package com.robin.carromai.vision.pipeline

/**
 * How far the "dispose the RGBA pool" message got, in the order the states occur.
 *
 * The distinction matters because a failed post is **not** proof that no decode is running: a
 * `Handler.post()` returns false as soon as the looper is quitting or gone, which says nothing about
 * a `drain` that is still inside the callback. The only fact that proves the vision thread is done
 * with its lease is `Thread.isAlive == false`.
 */
internal enum class DisposePost {
    /** No disposal has been attempted yet. */
    NOT_ATTEMPTED,

    /** A post is being attempted; neither accepted nor failed yet. */
    ATTEMPTING,

    /** The runnable is queued on the vision looper, behind every pending drain. */
    ACCEPTED,

    /** The post was refused or threw. Termination must now be proven some other way. */
    FAILED,
}

/** What [VisionEngine.stop] does with the pool, given [PoolDisposal.decide]. */
internal enum class DisposeAction {
    /** The vision thread is proven dead: nothing can be decoding, dispose now. */
    INLINE,

    /** The message is queued: it runs after the final drain has released its lease. */
    POSTED,

    /**
     * Termination could not be proven and the message never queued. Do **not** dispose: a buffer may
     * still be in use. The engine is already unreachable, so the pool is simply reclaimed with it.
     */
    ABANDONED,
}

/**
 * The one rule that decides when the full-resolution RGBA pool may be dropped.
 *
 * Kept as a pure function, away from handlers and threads, because getting it wrong is exactly how
 * a pool gets closed underneath a decode that is still reading a buffer.
 */
internal object PoolDisposal {

    /**
     * @param post how the disposal message attempt ended.
     * @param threadStillAlive `visionThread.isAlive` at the moment of the decision.
     */
    fun decide(post: DisposePost, threadStillAlive: Boolean): DisposeAction {
        // A dead thread cannot be inside `drain`, so its `finally` has already run.
        if (!threadStillAlive) return DisposeAction.INLINE

        // Still alive: only an accepted message is ordered after the final drain.
        if (post == DisposePost.ACCEPTED) return DisposeAction.POSTED

        // Alive, and nothing is queued. Disposing here could free a buffer mid-read, so don't.
        return DisposeAction.ABANDONED
    }
}
