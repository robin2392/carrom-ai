package com.robin.carromai.vision.pipeline

import android.graphics.Bitmap
import com.robin.carromai.capture.FrameInfo
import com.robin.carromai.vision.model.GrayImage

/**
 * One preview frame offered to analysis.
 *
 * ### Ownership
 * [colour] is **borrowed**. It is the very bitmap `CapturePreview` published, so it stays valid
 * under that store's contract: immutable, never recycled, and replaced (not painted over) when a
 * newer frame arrives. Analysis therefore never recycles, mutates or draws into it - and keeps the
 * reference alive with the frame so that colour-based classification (black / white / queen coins)
 * can read it later. Losing colour would be a one-way door; deriving grayscale from it is not.
 *
 * The grayscale image is not part of the frame: it is created on the analysis thread from a pooled
 * buffer, because allocating it on the publishing thread (the main thread, here) would put conversion
 * cost where it does not belong.
 */
internal class AnalysisFrame(
    override val session: Long,
    val colour: Bitmap,
    val info: FrameInfo,
) : SessionTagged

/**
 * Result of analysing one frame.
 *
 * [analysis] is **engine-owned and reused**: it is valid only for the duration of the callback that
 * receives this object, and is overwritten by the next frame. Anything that needs to keep pixels
 * must copy them. [colour] is still the borrowed preview bitmap, untouched.
 */
internal class AnalysisOutcome(
    val frame: AnalysisFrame,
    val analysis: GrayImage,
    val convertNanos: Long,
    val resampleNanos: Long,
) {

    val session: Long
        get() = frame.session

    val colour: Bitmap
        get() = frame.colour

    val info: FrameInfo
        get() = frame.info

    val analysisSizeText: String
        get() = "${analysis.width}x${analysis.height}"

    override fun toString(): String =
        "AnalysisOutcome(frame=${info.frameIndex}, $analysisSizeText, " +
            "convert=${convertNanos / 1_000}us, resample=${resampleNanos / 1_000}us)"
}
