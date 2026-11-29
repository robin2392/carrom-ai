package com.robin.carromai.vision.screen

/**
 * The request/answer identity of one **Analyze** tap, without Android in the way.
 *
 * ### What it guarantees
 * - every [request] takes a new, monotonic sequence id;
 * - an answer always carries the id and the timestamp of the request it answers, so a result can be
 *   traced to its frame instead of looking like a property of "now";
 * - once a newer request exists, the older one can never answer: its id is no longer pending, so a
 *   late frame from a superseded request is dropped rather than overwriting the newer result;
 * - an unreadable frame is skipped while the retry window is open, and accepted when it closes - the
 *   tap is never silently lost, and the panel can say what was wrong with the frame it did get.
 *
 * [clock] is injectable so the retry window can be tested without waiting.
 */
internal class AnalysisSequence(
    private val windowNanos: Long = DEFAULT_WINDOW_NANOS,
    private val clock: () -> Long = System::nanoTime,
) {

    /** The request waiting for a frame, or [NONE] when nothing is pending. */
    @Volatile
    private var pendingId: Long = NONE

    @Volatile
    private var requestedAt: Long = 0L

    @Volatile
    private var deadline: Long = 0L

    private var lastId: Long = 0L

    /** The id of the request currently waiting, or [NONE]. */
    val pending: Long
        get() = pendingId

    /** The most recent id handed out; 0 before the first tap. */
    val last: Long
        get() = lastId

    /** Starts a new request and supersedes any older one. Returns its sequence id. */
    @Synchronized
    fun request(): Long {
        val id = ++lastId
        requestedAt = clock()
        deadline = requestedAt + windowNanos
        pendingId = id
        return id
    }

    /**
     * Offers one analysed frame.
     *
     * Returns the request it answers, or null when nothing is pending, when the frame is unreadable
     * and the window is still open, or when this frame belongs to a request that was superseded.
     */
    @Synchronized
    fun answer(readable: Boolean): Answer? {
        if (pendingId == NONE) return null
        if (!readable && clock() < deadline) return null
        val id = pendingId
        val askedAt = requestedAt
        pendingId = NONE
        return Answer(id, askedAt)
    }

    /** Forgets the pending request: a capture session ended, so no frame can answer it any more. */
    @Synchronized
    fun clear() {
        pendingId = NONE
        requestedAt = 0L
        deadline = 0L
    }

    /** A published answer: which request, and when it was asked. */
    internal data class Answer(val sequenceId: Long, val requestedAtNanos: Long)

    companion object {
        /** No request is pending. */
        const val NONE: Long = 0L

        /** How long a tap keeps looking for a frame it can actually read: about 2.5 frames at 1 fps. */
        const val DEFAULT_WINDOW_NANOS: Long = 2_500_000_000L
    }
}
