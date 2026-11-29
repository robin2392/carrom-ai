package com.robin.carromai.vision.pipeline

import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.vision.buffer.RgbaLease
import com.robin.carromai.vision.model.GrayImage

/**
 * One full-resolution frame waiting for the vision thread.
 *
 * The lease is the unit of ownership: whoever holds this object owns the buffer, and exactly one
 * party holds it at a time - the sink until it is offered, the slot while it waits, the drain until
 * its `finally`, the pool afterwards. [session] is the sink's slot token, so a frame from a retired
 * capture session can be recognised and released instead of decoded.
 */
internal class RawFrame(
    val lease: RgbaLease,
    val info: FrameInfo,
    override val session: Long,
) : SessionTagged

/**
 * What the vision drain reads from. Implemented by `RawFrameSink`; the drain never imports the sink,
 * so the analysis side learns nothing about capture beyond "there may be a frame".
 *
 * Both calls must be cheap and non-blocking - [poll] takes the one waiting frame and [isOpen] reads
 * a session token - because they run on `carrom-vision` while a decode may follow.
 */
internal interface RawFrameSource {

    /**
     * Takes the newest waiting frame, or null when there is none.
     *
     * A frame whose session has already closed is still returned: its lease must be released by the
     * caller, which is the only party that can. Check [isOpen] before decoding.
     */
    fun poll(): RawFrame?

    /** True while frames from [session] may still be analysed. */
    fun isOpen(session: Long): Boolean
}

/**
 * Result of sampling one raw frame.
 *
 * [analysis] is **engine-owned and reused**: valid only for the duration of the callback that
 * receives this object. [lease] is still checked out while the callback runs - so a consumer may read
 * the full-resolution colour pixels - and is released immediately afterwards, so it must not be
 * retained either.
 */
internal class RawAnalysis(
    val info: FrameInfo,
    val session: Long,
    val lease: RgbaLease,
    val analysis: GrayImage,
    val decodeNanos: Long,
) {

    val analysisSizeText: String
        get() = "${analysis.width}x${analysis.height}"

    override fun toString(): String =
        "RawAnalysis(frame=${info.frameIndex}, $analysisSizeText, " +
            "decode=${decodeNanos / 1_000}us)"
}
