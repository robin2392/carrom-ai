package com.robin.carromai.capture

import java.nio.ByteBuffer

/**
 * Turns one `Image.Plane` buffer into a tightly packed RGBA byte buffer, optionally downsampled.
 *
 * Why this is a separate, Android-free object: the arithmetic that actually breaks screen capture
 * (row padding, pixel stride, buffer position/limit, downsample rounding) is exactly the part worth
 * unit-testing on the JVM. The `Bitmap` itself is created by the reader, which only has to call
 * `Bitmap.copyPixelsFromBuffer` with the buffer this object filled.
 *
 * ### Layout contract
 * The source is a plane of `width x height` pixels, each [FrameInfo.pixelStride] bytes apart, with
 * rows [FrameInfo.rowStride] bytes apart. Rows may be **padded**: `rowStride` is frequently larger
 * than `width * 4` because the GPU aligns each row. The first four bytes of a pixel are taken as
 * R, G, B, A.
 *
 * The destination is filled with `outWidth * outHeight * 4` bytes (R, G, B, A per pixel), starting
 * at the destination's current position. The caller rewinds it before handing it to `Bitmap`.
 *
 * ### Buffer position and limit
 * Reading starts at `source.position()` and never goes past `source.limit()`, so a plane whose
 * buffer is a window into a larger allocation works unchanged. The source buffer is duplicated
 * before any absolute read, so the caller's position is left untouched.
 *
 * ### Colour order
 * `ImageReader` with `RGBA_8888` supplies R, G, B, A in that byte order, and `Bitmap` ARGB_8888
 * pixels are stored the same way, which is why the copy is a straight pass-through. That is a
 * platform detail, not a promise, so [copyPacked] can swap the red and blue bytes
 * ([swapRedBlue][copyPacked]) if a device turns out to order them the other way round. The default
 * (false) is the pass-through used everywhere in the docs and sample code, and is what the physical
 * device check confirms.
 */
object FrameConverter {

    /** Bytes per pixel in an `RGBA_8888` plane and in a packed destination. */
    const val BYTES_PER_PIXEL = 4

    /**
     * Integer sampling step that keeps the longer side of the image at or below [maxEdge].
     *
     * A 1080x2400 display with `maxEdge = 480` gives 5, i.e. 216x480 out of 1080x2400: nearest
     * neighbour, no second scaling pass, roughly 1/25th of the copy work.
     */
    fun downsampleStep(width: Int, height: Int, maxEdge: Int): Int {
        if (width <= 0 || height <= 0) return 1
        if (maxEdge <= 0) return 1
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return 1
        return (longest + maxEdge - 1) / maxEdge
    }

    /** Output width for [step]; rounds up so the last column is kept. */
    fun outputWidth(sourceWidth: Int, step: Int): Int {
        require(step >= 1) { "step must be >= 1, was $step" }
        if (sourceWidth <= 0) return 0
        return (sourceWidth + step - 1) / step
    }

    /** Output height for [step]; rounds up so the last row is kept. */
    fun outputHeight(sourceHeight: Int, step: Int): Int {
        require(step >= 1) { "step must be >= 1, was $step" }
        if (sourceHeight <= 0) return 0
        return (sourceHeight + step - 1) / step
    }

    /** Bytes a packed copy of [frame] at [step] needs in the destination buffer. */
    fun requiredBytes(frame: FrameInfo, step: Int): Int =
        outputWidth(frame.width, step) * outputHeight(frame.height, step) * BYTES_PER_PIXEL

    /**
     * Bytes the source plane must expose for [frame].
     *
     * Padded rows count in full for all but the last one, but the **last pixel only needs its four
     * RGBA bytes**: when `pixelStride > 4`, the interleave padding after that pixel (and any row
     * padding after it) may simply not exist at the end of the plane. Requiring a whole extra
     * `pixelStride` there would reject a plane that is exactly long enough.
     */
    fun requiredSourceBytes(frame: FrameInfo): Long {
        if (frame.width <= 0 || frame.height <= 0) return 0L
        val fullRows = frame.rowStride.toLong() * (frame.height - 1)
        val lastRow = (frame.width - 1).toLong() * frame.pixelStride + BYTES_PER_PIXEL
        return fullRows + lastRow
    }

    /**
     * Everything that would make [copyPacked] fail, or null when the frame can be converted.
     *
     * Returned as a message rather than thrown so the capture thread can log one line and drop the
     * frame: a malformed plane must never crash the service or the app.
     */
    fun validationProblem(
        frame: FrameInfo,
        source: ByteBuffer,
        step: Int,
        destination: ByteBuffer,
    ): String? {
        if (step < 1) return "step must be >= 1, was $step"
        if (frame.width <= 0 || frame.height <= 0) {
            return "invalid frame size ${frame.width}x${frame.height}"
        }
        if (frame.pixelFormat != FramePixelFormat.RGBA_8888) {
            return "unsupported pixel format ${frame.pixelFormatName}"
        }
        if (frame.pixelStride < BYTES_PER_PIXEL) {
            return "pixelStride ${frame.pixelStride} cannot hold an RGBA pixel"
        }
        if (frame.rowStride < frame.width * frame.pixelStride) {
            return "rowStride ${frame.rowStride} is shorter than a row of " +
                "${frame.width} x ${frame.pixelStride} byte pixels"
        }

        val neededSource = requiredSourceBytes(frame)
        if (source.remaining() < neededSource) {
            return "source exposes ${source.remaining()} readable bytes, $neededSource required"
        }

        val neededDestination = requiredBytes(frame, step)
        if (destination.remaining() < neededDestination) {
            return "destination has ${destination.remaining()} free bytes, " +
                "$neededDestination required"
        }

        return null
    }

    /**
     * Copies (and optionally downsamples) the plane into [destination], honouring `rowStride`,
     * `pixelStride`, `source.position()` and `source.limit()`.
     *
     * @param step 1 copies every pixel; n > 1 samples every n-th column and row (nearest
     *   neighbour), which is how the preview avoids full-resolution work.
     * @param swapRedBlue exchanges the R and B bytes of every output pixel. Alpha is untouched.
     * @return number of bytes written, always [requiredBytes] for this frame and step.
     * @throws IllegalArgumentException when [validationProblem] is not null.
     */
    fun copyPacked(
        frame: FrameInfo,
        source: ByteBuffer,
        step: Int,
        destination: ByteBuffer,
        swapRedBlue: Boolean = false,
    ): Int {
        validationProblem(frame, source, step, destination)?.let {
            throw IllegalArgumentException(it)
        }

        // Duplicate so absolute reads cannot move the caller's position and cannot read past its
        // limit; the duplicate inherits both.
        val plane = source.duplicate()
        val start = plane.position()
        var written = 0

        var row = 0
        while (row < frame.height) {
            val rowStart = start + row * frame.rowStride
            var column = 0
            while (column < frame.width) {
                val pixel = rowStart + column * frame.pixelStride
                val red = plane.get(pixel)
                val green = plane.get(pixel + 1)
                val blue = plane.get(pixel + 2)
                val alpha = plane.get(pixel + 3)

                destination.put(if (swapRedBlue) blue else red)
                destination.put(green)
                destination.put(if (swapRedBlue) red else blue)
                destination.put(alpha)

                written += BYTES_PER_PIXEL
                column += step
            }
            row += step
        }

        return written
    }
}
