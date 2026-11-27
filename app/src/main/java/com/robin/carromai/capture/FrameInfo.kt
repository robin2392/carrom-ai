package com.robin.carromai.capture

import java.util.Locale

/**
 * Pixel formats this app understands, with the same integer values as `android.graphics.PixelFormat`.
 *
 * They are repeated here as plain constants on purpose: [FrameInfo] and [FrameConverter] are plain
 * Kotlin so they can be unit-tested on the JVM, where touching `android.*` would fail.
 */
object FramePixelFormat {
    const val RGBA_8888 = 1
    const val RGBX_8888 = 2
    const val RGB_565 = 4
}

/**
 * Metadata for one captured screen frame, as reported by `ImageReader`/`Image`.
 *
 * This type carries **no pixels**: it describes the plane the pixels live in, so the frame can be
 * reported to the UI, logged and validated without keeping an `Image` alive. Holding an `Image`
 * outside the frame callback stalls the producer (with `maxImages = 2` the display would stop
 * delivering after two unclosed images), so the pipeline passes one of these around instead.
 *
 * A frame is described exactly as the platform reports it - nothing here is assumed:
 * - [width]/[height] are the captured display size in pixels (never hardcoded),
 * - [rowStride]/[pixelStride] come from `Image.Plane`, including any GPU row padding,
 * - [timestampNanos] is `Image.timestamp` when it is usable, otherwise the caller's monotonic
 *   fallback; [hasTimestamp] says which one it is.
 *
 * No `require(...)` checks here on purpose: instances are built inside a frame callback from
 * platform values, where throwing would kill the capture thread. [FrameConverter] validates
 * everything it consumes and reports a reason instead.
 */
data class FrameInfo(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val timestampNanos: Long,
    val pixelFormat: Int,
    /** Monotonic counter of frames acquired by the reader, starting at 0 for a new session. */
    val frameIndex: Long = 0L,
    /** Frames acquired and discarded by the throttle before this one. */
    val droppedFrames: Long = 0L,
) {

    /** Human-readable pixel format for logs and the preview label. */
    val pixelFormatName: String
        get() = when (pixelFormat) {
            FramePixelFormat.RGBA_8888 -> "RGBA_8888"
            FramePixelFormat.RGBX_8888 -> "RGBX_8888"
            FramePixelFormat.RGB_565 -> "RGB_565"
            else -> "UNKNOWN($pixelFormat)"
        }

    /** Bytes of pixel data in one row, excluding the row padding the GPU may add. */
    val bytesPerRow: Int
        get() = width * pixelStride

    /** Padding bytes at the end of each row. Zero when the plane is tightly packed. */
    val rowPaddingBytes: Int
        get() = (rowStride - bytesPerRow).coerceAtLeast(0)

    /** True when a row copy must skip trailing padding, i.e. the usual GPU case. */
    val hasRowPadding: Boolean
        get() = rowStride > bytesPerRow

    val pixelCount: Int
        get() = width * height

    /** Size of a tightly packed copy of the whole frame, in bytes. */
    val packedByteCount: Int
        get() = pixelCount * FrameConverter.BYTES_PER_PIXEL

    /** True when [timestampNanos] came from the platform rather than the caller's fallback. */
    val hasTimestamp: Boolean
        get() = timestampNanos > 0L

    val timestampMillis: Long
        get() = timestampNanos / NANOS_PER_MILLI

    /** One-line description for logs and the in-app metadata row. */
    fun describe(): String = String.format(
        Locale.ROOT,
        "%dx%d %s rowStride=%d pixelStride=%d frame=%d dropped=%d t=%dms%s",
        width,
        height,
        pixelFormatName,
        rowStride,
        pixelStride,
        frameIndex,
        droppedFrames,
        timestampMillis,
        if (hasRowPadding) " padded" else "",
    )

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
