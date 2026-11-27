package com.robin.carromai.vision.pipeline

import com.robin.carromai.capture.PreviewSessionGate
import java.util.concurrent.atomic.AtomicLong

/** A queued item that knows which capture session produced it. */
internal interface SessionTagged {
    val session: Long
}

/**
 * Single-slot queue that keeps the newest frame and drops the rest.
 *
 * The same rule the capture layer already uses (`maxImages = 2` + `acquireLatestImage()`): a newer
 * frame is always more interesting than a backlog of old ones for a live board. A slow analysis
 * pass therefore costs frames, never latency, and the producer is never blocked.
 *
 * Stale-session rejection lives here rather than in the consumer: a queued frame can outlive its
 * capture session (stop, restart, or a new consent), and analysing it would mix two sessions'
 * geometry. [open] issues the token, [close] retires it, and [poll] discards anything that is no
 * longer current - the same [PreviewSessionGate] rule that protects the preview, reused so there is
 * one tested definition of "stale" in the app.
 *
 * Plain Kotlin and generic over the frame type, so drop-oldest and staleness are unit-tested on the
 * JVM without a `Bitmap`, a looper or a service.
 */
internal class FrameQueue<T : SessionTagged>(
    private val gate: PreviewSessionGate = PreviewSessionGate(),
) {

    private val lock = Any()
    private var slot: T? = null

    private val replacedCount = AtomicLong()
    private val droppedStaleCount = AtomicLong()

    /** Frames displaced from the slot by a newer frame. */
    val replaced: Long
        get() = replacedCount.get()

    /** Frames discarded on poll because their session was no longer current. */
    val droppedStale: Long
        get() = droppedStaleCount.get()

    /** Starts a new session and returns its token; the previous token stops being valid. */
    fun open(): Long = gate.open()

    /** Retires [session] if it is still current. @return true when it was. */
    fun close(session: Long): Boolean = gate.close(session)

    /** True while [session] may still be analysed. */
    fun isOpen(session: Long): Boolean = gate.isOpen(session)

    /**
     * Offers a frame, keeping only the newest.
     *
     * @return the frame that was displaced, so the caller can account for it; null when the slot
     *   was empty.
     */
    fun offer(frame: T): T? {
        val displaced: T?
        synchronized(lock) {
            displaced = slot
            slot = frame
        }
        if (displaced != null) replacedCount.incrementAndGet()
        return displaced
    }

    /**
     * Takes the queued frame if it still belongs to an open session.
     *
     * @return null when the queue is empty or everything in it is stale.
     */
    fun poll(): T? {
        while (true) {
            val frame: T?
            synchronized(lock) {
                frame = slot
                slot = null
            }
            frame ?: return null

            if (gate.isOpen(frame.session)) return frame

            droppedStaleCount.incrementAndGet()
        }
    }

    /** Discards the queued frame, returning it so the caller can release what it holds. */
    fun clear(): T? {
        val pending: T?
        synchronized(lock) {
            pending = slot
            slot = null
        }
        return pending
    }
}
